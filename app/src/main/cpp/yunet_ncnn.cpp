// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#include "yunet_ncnn.h"

#include "cpu.h"

#include <algorithm>
#include <cmath>

namespace rotateyes {

namespace {
constexpr int kDivisor = 32;
constexpr int kStrides[3] = {8, 16, 32};
constexpr const char* kClsNames[3] = {"out0", "out1", "out2"};
constexpr const char* kObjNames[3] = {"out3", "out4", "out5"};
constexpr const char* kBboxNames[3] = {"out6", "out7", "out8"};
constexpr const char* kKpsNames[3] = {"out9", "out10", "out11"};
} // namespace

YuNetNcnnEngine::~YuNetNcnnEngine() {
    net_.clear();
    loaded_ = false;
}

void YuNetNcnnEngine::configureOptions(int numThreads) {
    numThreads_ = std::clamp(numThreads, 1, 4);
    // Pin tiny single-shot models to big cores on Android big.LITTLE SoCs to avoid sync stalls
    ncnn::set_cpu_powersave(2);
    net_.opt.num_threads = numThreads_;
    net_.opt.use_vulkan_compute = false;
    net_.opt.use_fp16_packed = true;
    net_.opt.use_fp16_storage = true;
    net_.opt.use_fp16_arithmetic = true;
    net_.opt.use_packing_layout = true;
    net_.opt.lightmode = true;
}

#ifdef __ANDROID__
bool YuNetNcnnEngine::loadFromAssets(
    AAssetManager* assetManager,
    const char* paramPath,
    const char* binPath,
    int numThreads
) {
    if (!assetManager || !paramPath || !binPath) return false;
    loaded_ = false;
    net_.clear();
    configureOptions(numThreads);
    if (net_.load_param(assetManager, paramPath) != 0) {
        return false;
    }
    if (net_.load_model(assetManager, binPath) != 0) {
        net_.clear();
        return false;
    }
    loaded_ = true;
    return true;
}
#endif

bool YuNetNcnnEngine::loadFromFiles(
    const char* paramPath,
    const char* binPath,
    int numThreads
) {
    if (!paramPath || !binPath) return false;
    loaded_ = false;
    net_.clear();
    configureOptions(numThreads);
    if (net_.load_param(paramPath) != 0) {
        return false;
    }
    if (net_.load_model(binPath) != 0) {
        net_.clear();
        return false;
    }
    loaded_ = true;
    return true;
}

float YuNetNcnnEngine::computeIoU(const YuNetFace& a, const YuNetFace& b) {
    const float xx1 = std::max(a.x, b.x);
    const float yy1 = std::max(a.y, b.y);
    const float xx2 = std::min(a.x + a.w, b.x + b.w);
    const float yy2 = std::min(a.y + a.h, b.y + b.h);

    const float interW = std::max(0.0f, xx2 - xx1);
    const float interH = std::max(0.0f, yy2 - yy1);
    const float inter = interW * interH;
    const float unionArea = a.w * a.h + b.w * b.h - inter;
    return unionArea > 1e-6f ? (inter / unionArea) : 0.0f;
}

std::vector<YuNetFace> YuNetNcnnEngine::detectBgr(
    const uint8_t* bgr,
    int width,
    int height,
    float scoreThreshold,
    float nmsThreshold,
    int topK
) const {
    std::vector<YuNetFace> results;
    if (!loaded_ || !bgr || width <= 0 || height <= 0 || topK <= 0) {
        return results;
    }

    // Pad bottom & right with zeros to multiple of 32 (exact OpenCV FaceDetectorYN contract)
    const int padW = ((width - 1) / kDivisor + 1) * kDivisor;
    const int padH = ((height - 1) / kDivisor + 1) * kDivisor;

    // YuNet expects float32 BGR in [0, 255] with no mean/std normalization
    ncnn::Mat in = ncnn::Mat::from_pixels(bgr, ncnn::Mat::PIXEL_BGR, width, height);
    if (in.empty()) return results;
    ncnn::Mat inPad;
    if (padW != width || padH != height) {
        ncnn::copy_make_border(
            in,
            inPad,
            0,
            padH - height,
            0,
            padW - width,
            ncnn::BORDER_CONSTANT,
            0.0f
        );
    } else {
        inPad = in;
    }

    ncnn::Extractor ex = net_.create_extractor();
    if (inPad.empty() || ex.input("in0", inPad) != 0) return results;

    std::vector<YuNetFace> candidates;
    for (int sIdx = 0; sIdx < 3; ++sIdx) {
        ncnn::Mat clsMat, objMat, bboxMat, kpsMat;
        if (ex.extract(kClsNames[sIdx], clsMat) != 0) continue;
        if (ex.extract(kObjNames[sIdx], objMat) != 0) continue;
        if (ex.extract(kBboxNames[sIdx], bboxMat) != 0) continue;
        if (ex.extract(kKpsNames[sIdx], kpsMat) != 0) continue;

        const int stride = kStrides[sIdx];
        const int cols = padW / stride;
        const int rows = padH / stride;
        const int anchors = rows * cols;

        if (clsMat.h < anchors || objMat.h < anchors || bboxMat.h < anchors || kpsMat.h < anchors ||
            clsMat.w < 1 || objMat.w < 1 || bboxMat.w < 4 || kpsMat.w < 10) {
            continue;
        }

        for (int r = 0; r < rows; ++r) {
            for (int c = 0; c < cols; ++c) {
                const int idx = r * cols + c;

                const float clsScore = std::clamp(clsMat.row(idx)[0], 0.0f, 1.0f);
                const float objScore = std::clamp(objMat.row(idx)[0], 0.0f, 1.0f);
                const float score = std::sqrt(clsScore * objScore);
                if (!std::isfinite(score) || score < scoreThreshold) continue;

                const float* bRow = bboxMat.row(idx);
                const float cx = (static_cast<float>(c) + bRow[0]) * stride;
                const float cy = (static_cast<float>(r) + bRow[1]) * stride;
                const float w = std::exp(bRow[2]) * stride;
                const float h = std::exp(bRow[3]) * stride;

                if (!std::isfinite(cx) || !std::isfinite(cy) ||
                    !std::isfinite(w) || !std::isfinite(h) || w <= 0.f || h <= 0.f) continue;

                YuNetFace face;
                face.x = cx - w * 0.5f;
                face.y = cy - h * 0.5f;
                face.w = w;
                face.h = h;
                face.score = score;

                const float* kRow = kpsMat.row(idx);
                for (int n = 0; n < 5; ++n) {
                    face.landmarks[2 * n] = (kRow[2 * n] + static_cast<float>(c)) * stride;
                    face.landmarks[2 * n + 1] = (kRow[2 * n + 1] + static_cast<float>(r)) * stride;
                }
                if (std::all_of(face.landmarks, face.landmarks + 10, [](float value) {
                    return std::isfinite(value);
                })) candidates.push_back(face);
            }
        }
    }

    if (candidates.empty()) return results;

    std::sort(
        candidates.begin(),
        candidates.end(),
        [](const YuNetFace& a, const YuNetFace& b) { return a.score > b.score; }
    );

    if (static_cast<int>(candidates.size()) > topK) {
        candidates.resize(static_cast<size_t>(topK));
    }

    std::vector<uint8_t> suppressed(candidates.size(), 0);
    for (size_t i = 0; i < candidates.size(); ++i) {
        if (suppressed[i]) continue;
        results.push_back(candidates[i]);
        for (size_t j = i + 1; j < candidates.size(); ++j) {
            if (suppressed[j]) continue;
            if (computeIoU(candidates[i], candidates[j]) > nmsThreshold) {
                suppressed[j] = 1;
            }
        }
    }

    return results;
}

} // namespace rotateyes
