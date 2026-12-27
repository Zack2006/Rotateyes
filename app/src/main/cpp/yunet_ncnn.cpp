// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#include "yunet_ncnn.h"
#include "yuv_preprocess.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <exception>
#include <limits>
#include <memory>

namespace rotateyes {

namespace {
constexpr int kDivisor = 32;
constexpr int kStrides[3] = {8, 16, 32};
constexpr const char* kInputName = "in0";
constexpr const char* kClsNames[3] = {"out0", "out1", "out2"};
constexpr const char* kObjNames[3] = {"out3", "out4", "out5"};
constexpr const char* kBboxNames[3] = {"out6", "out7", "out8"};
constexpr const char* kKpsNames[3] = {"out9", "out10", "out11"};

constexpr size_t kAllocAlign = NCNN_MALLOC_ALIGN > 16 ? NCNN_MALLOC_ALIGN : 16;
constexpr size_t kAllocHeaderBytes = kAllocAlign;
constexpr size_t kAllocOverreadBytes = NCNN_MALLOC_OVERREAD;
static_assert(kAllocHeaderBytes >= sizeof(size_t) && (kAllocHeaderBytes % kAllocAlign) == 0);

// The input's own allocator always erases it on release. Only scrub early
// on an exceptional unwind, in case third-party code leaked a tensor alias.
struct InputUnwindGuard {
    ncnn::Mat& mat;
    ~InputUnwindGuard() {
        if (std::uncaught_exceptions() && !mat.empty() && mat.data) {
            secureZero(mat.data, mat.total() * mat.elemsize);
        }
    }
};
} // namespace

void* ScrubbingAllocator::fastMalloc(size_t size) {
    if (size > std::numeric_limits<size_t>::max() - kAllocHeaderBytes - kAllocOverreadBytes) {
        return nullptr;
    }
    const size_t total = kAllocHeaderBytes + size + kAllocOverreadBytes;
    void* raw = nullptr;
    if (posix_memalign(&raw, kAllocAlign, total) != 0 || !raw) {
        return nullptr;
    }
    std::memcpy(raw, &size, sizeof(size));
    return static_cast<uint8_t*>(raw) + kAllocHeaderBytes;
}

void ScrubbingAllocator::fastFree(void* ptr) {
    if (!ptr) return;
    uint8_t* base = static_cast<uint8_t*>(ptr) - kAllocHeaderBytes;
    size_t size = 0;
    std::memcpy(&size, base, sizeof(size));
    secureZero(base, kAllocHeaderBytes + size + kAllocOverreadBytes);
    std::free(base);
}

YuNetNcnnEngine::~YuNetNcnnEngine() {
    net_.clear();
    loaded_ = false;
}

void YuNetNcnnEngine::configureOptions(int numThreads) {
    numThreads_ = std::clamp(numThreads, 1, 4);
    net_.opt.num_threads = numThreads_;
    // Minimal OpenMP spin window avoids burning big/mid cores after each ~4ms one-shot inference,
    // without calling process-wide set_cpu_powersave() which leaks affinity onto JVM/UI threads.
    net_.opt.openmp_blocktime = 1;
    net_.opt.use_vulkan_compute = false;
    net_.opt.use_fp16_packed = true;
    net_.opt.use_fp16_storage = true;
    net_.opt.use_fp16_arithmetic = true;
    net_.opt.use_packing_layout = true;
    net_.opt.lightmode = true;
    // Route all intermediate feature maps & workspaces through the lock-free scrubbing allocator.
    net_.opt.blob_allocator = &allocator_;
    net_.opt.workspace_allocator = &allocator_;
    net_.opt.use_local_pool_allocator = false;
}

bool YuNetNcnnEngine::cacheBlobIndices() {
    const auto& blobs = net_.blobs();
    auto findBlob = [&blobs](const char* name) -> int {
        for (size_t i = 0; i < blobs.size(); ++i) {
            if (blobs[i].name == name) {
                return static_cast<int>(i);
            }
        }
        return -1;
    };

    inBlobIdx_ = findBlob(kInputName);
    if (inBlobIdx_ < 0) return false;
    for (int s = 0; s < 3; ++s) {
        clsBlobIdx_[s] = findBlob(kClsNames[s]);
        objBlobIdx_[s] = findBlob(kObjNames[s]);
        bboxBlobIdx_[s] = findBlob(kBboxNames[s]);
        kpsBlobIdx_[s] = findBlob(kKpsNames[s]);
        if (clsBlobIdx_[s] < 0 || objBlobIdx_[s] < 0 ||
            bboxBlobIdx_[s] < 0 || kpsBlobIdx_[s] < 0) {
            return false;
        }
    }
    return true;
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
    // Own the handles in our exception-enabled translation unit. The prebuilt
    // library's path overloads close them only on normal return.
    using Asset = std::unique_ptr<AAsset, decltype(&AAsset_close)>;
    {
        Asset param(AAssetManager_open(assetManager, paramPath, AASSET_MODE_BUFFER), AAsset_close);
        if (!param || net_.load_param(param.get()) != 0) return false;
    }
    {
        Asset weights(AAssetManager_open(assetManager, binPath, AASSET_MODE_BUFFER), AAsset_close);
        if (!weights || net_.load_model(weights.get()) != 0 || !cacheBlobIndices()) {
            net_.clear();
            return false;
        }
    }
    loaded_ = true;
    return true;
}
#endif

#ifndef __ANDROID__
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
    if (net_.load_model(binPath) != 0 || !cacheBlobIndices()) {
        net_.clear();
        return false;
    }
    loaded_ = true;
    return true;
}
#endif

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

std::optional<std::vector<YuNetFace>> YuNetNcnnEngine::detectBgr(
    const uint8_t* bgr,
    int width,
    int height,
    float scoreThreshold,
    float nmsThreshold,
    int topK
) const {
    return detectBgrRotated(bgr, width, height, 0, scoreThreshold, nmsThreshold, topK);
}

std::optional<std::vector<YuNetFace>> YuNetNcnnEngine::detectBgrRotated(
    const uint8_t* bgr,
    int srcWidth,
    int srcHeight,
    int relCwRotateDeg,
    float scoreThreshold,
    float nmsThreshold,
    int topK
) const {
    std::vector<YuNetFace> results;
    if (!loaded_ || !bgr || srcWidth <= 0 || srcHeight <= 0 || srcWidth > 4096 || srcHeight > 4096 ||
        topK <= 0 || !std::isfinite(scoreThreshold) || !std::isfinite(nmsThreshold)) {
        return std::nullopt;
    }

    int rot = ((relCwRotateDeg % 360) + 360) % 360;
    if (rot != 0 && rot != 90 && rot != 180 && rot != 270) rot = 0;

    const int width = (rot == 90 || rot == 270) ? srcHeight : srcWidth;
    const int height = (rot == 90 || rot == 270) ? srcWidth : srcHeight;

    // Pad bottom & right with zeros to multiple of 32 (exact OpenCV FaceDetectorYN contract).
    // YuNet expects planar float32 BGR [0, 255] with no mean/std normalization; populate a single
    // padded tensor directly (with 16x16 cache-blocked transpose on 90°/270°) to avoid allocating
    // and scrubbing any intermediate rotated BGR or float32 mats.
    const int padW = ((width - 1) / kDivisor + 1) * kDivisor;
    const int padH = ((height - 1) / kDivisor + 1) * kDivisor;

    ncnn::Mat in(padW, padH, 3, sizeof(float), &allocator_);
    if (in.empty()) return std::nullopt;
    InputUnwindGuard inGuard{in};

    float* chB = static_cast<float*>(in.data);
    float* chG = chB + in.cstep;
    float* chR = chG + in.cstep;
    const int rightPad = padW - width;

    if (rot == 0) {
        for (int y = 0; y < height; ++y) {
            const uint8_t* srcRow = bgr + static_cast<size_t>(y) * srcWidth * 3;
            const size_t rowOff = static_cast<size_t>(y) * padW;
            float* dstB = chB + rowOff;
            float* dstG = chG + rowOff;
            float* dstR = chR + rowOff;
            for (int x = 0; x < width; ++x) {
                const size_t s = static_cast<size_t>(x) * 3;
                dstB[x] = static_cast<float>(srcRow[s + 0]);
                dstG[x] = static_cast<float>(srcRow[s + 1]);
                dstR[x] = static_cast<float>(srcRow[s + 2]);
            }
            if (rightPad > 0) {
                std::fill_n(dstB + width, rightPad, 0.0f);
                std::fill_n(dstG + width, rightPad, 0.0f);
                std::fill_n(dstR + width, rightPad, 0.0f);
            }
        }
    } else if (rot == 180) {
        for (int y = 0; y < height; ++y) {
            const uint8_t* srcRow = bgr + static_cast<size_t>(srcHeight - 1 - y) * srcWidth * 3;
            const size_t rowOff = static_cast<size_t>(y) * padW;
            float* dstB = chB + rowOff;
            float* dstG = chG + rowOff;
            float* dstR = chR + rowOff;
            for (int x = 0; x < width; ++x) {
                const size_t s = static_cast<size_t>(srcWidth - 1 - x) * 3;
                dstB[x] = static_cast<float>(srcRow[s + 0]);
                dstG[x] = static_cast<float>(srcRow[s + 1]);
                dstR[x] = static_cast<float>(srcRow[s + 2]);
            }
            if (rightPad > 0) {
                std::fill_n(dstB + width, rightPad, 0.0f);
                std::fill_n(dstG + width, rightPad, 0.0f);
                std::fill_n(dstR + width, rightPad, 0.0f);
            }
        }
    } else {
        // 90° CW: dst(x, y) = src(sx = y, sy = srcHeight - 1 - x)
        // 270° CW: dst(x, y) = src(sx = srcWidth - 1 - y, sy = x)
        constexpr int kTile = 16;
        const size_t srcStride = static_cast<size_t>(srcWidth) * 3;
        if (rot == 90) {
            for (int ty = 0; ty < height; ty += kTile) {
                const int yEnd = std::min(height, ty + kTile);
                for (int tx = 0; tx < width; tx += kTile) {
                    const int xEnd = std::min(width, tx + kTile);
                    for (int y = ty; y < yEnd; ++y) {
                        const size_t dstRow = static_cast<size_t>(y) * padW;
                        const size_t sxOff = static_cast<size_t>(y) * 3;
                        for (int x = tx; x < xEnd; ++x) {
                            const uint8_t* px = bgr + static_cast<size_t>(srcHeight - 1 - x) * srcStride + sxOff;
                            chB[dstRow + x] = static_cast<float>(px[0]);
                            chG[dstRow + x] = static_cast<float>(px[1]);
                            chR[dstRow + x] = static_cast<float>(px[2]);
                        }
                    }
                }
            }
        } else {
            for (int ty = 0; ty < height; ty += kTile) {
                const int yEnd = std::min(height, ty + kTile);
                for (int tx = 0; tx < width; tx += kTile) {
                    const int xEnd = std::min(width, tx + kTile);
                    for (int y = ty; y < yEnd; ++y) {
                        const size_t dstRow = static_cast<size_t>(y) * padW;
                        const size_t sxOff = static_cast<size_t>(srcWidth - 1 - y) * 3;
                        for (int x = tx; x < xEnd; ++x) {
                            const uint8_t* px = bgr + static_cast<size_t>(x) * srcStride + sxOff;
                            chB[dstRow + x] = static_cast<float>(px[0]);
                            chG[dstRow + x] = static_cast<float>(px[1]);
                            chR[dstRow + x] = static_cast<float>(px[2]);
                        }
                    }
                }
            }
        }
        if (rightPad > 0) {
            for (int y = 0; y < height; ++y) {
                const size_t rowOff = static_cast<size_t>(y) * padW + width;
                std::fill_n(chB + rowOff, rightPad, 0.0f);
                std::fill_n(chG + rowOff, rightPad, 0.0f);
                std::fill_n(chR + rowOff, rightPad, 0.0f);
            }
        }
    }

    if (padH > height) {
        const size_t tailOff = static_cast<size_t>(height) * padW;
        const size_t tailCount = static_cast<size_t>(padH - height) * padW;
        std::fill_n(chB + tailOff, tailCount, 0.0f);
        std::fill_n(chG + tailOff, tailCount, 0.0f);
        std::fill_n(chR + tailOff, tailCount, 0.0f);
    }

    ncnn::Extractor ex = net_.create_extractor();
    if (ex.input(inBlobIdx_, in) != 0) return std::nullopt;

    const float clampedThreshold = std::max(0.0f, scoreThreshold);
    const float threshSq = clampedThreshold * clampedThreshold;
    std::vector<YuNetFace> candidates;
    candidates.reserve(32);
    struct CandidateScrubGuard {
        std::vector<YuNetFace>& vec;
        ~CandidateScrubGuard() {
            if (!vec.empty()) secureZero(vec.data(), vec.size() * sizeof(YuNetFace));
        }
    } candGuard{candidates};

    for (int sIdx = 0; sIdx < 3; ++sIdx) {
        const int stride = kStrides[sIdx];
        const int cols = padW / stride;
        const int rows = padH / stride;
        const int anchors = rows * cols;

        // A missing scale must not become a false negative or allow an
        // incomplete set of candidates to decide the final orientation.
        const auto extractHead = [&](int index, ncnn::Mat& output, int columns) {
            return ex.extract(index, output) == 0 && !output.empty() &&
                output.elemsize == sizeof(float) && output.elempack == 1 &&
                output.h >= anchors && output.w >= columns;
        };
        ncnn::Mat clsMat, objMat;
        if (!extractHead(clsBlobIdx_[sIdx], clsMat, 1) ||
            !extractHead(objBlobIdx_[sIdx], objMat, 1)) return std::nullopt;

        // Lazily extract bbox & landmark heads only when at least one anchor clears threshSq.
        // On non-face orientations (3 of 4 in every probe), bbox/kps heads are never evaluated!
        bool headsLoaded = false;
        ncnn::Mat bboxMat, kpsMat;

        for (int r = 0; r < rows; ++r) {
            for (int c = 0; c < cols; ++c) {
                const int idx = r * cols + c;

                const float clsRaw = clsMat.row(idx)[0];
                const float objRaw = objMat.row(idx)[0];
                if (!std::isfinite(clsRaw) || !std::isfinite(objRaw)) return std::nullopt;
                const float clsScore = std::clamp(clsRaw, 0.0f, 1.0f);
                const float objScore = std::clamp(objRaw, 0.0f, 1.0f);
                const float scoreSq = clsScore * objScore;
                if (scoreSq < threshSq) continue;

                const float score = std::sqrt(scoreSq);
                if (!std::isfinite(score) || score < clampedThreshold) continue;

                if (!headsLoaded) {
                    if (!extractHead(bboxBlobIdx_[sIdx], bboxMat, 4) ||
                        !extractHead(kpsBlobIdx_[sIdx], kpsMat, 10)) return std::nullopt;
                    headsLoaded = true;
                }

                const float* bRow = bboxMat.row(idx);
                if (!std::isfinite(bRow[0]) || !std::isfinite(bRow[1]) ||
                    !std::isfinite(bRow[2]) || !std::isfinite(bRow[3])) continue;
                const float cx = (static_cast<float>(c) + bRow[0]) * stride;
                const float cy = (static_cast<float>(r) + bRow[1]) * stride;
                const float w = std::exp(std::clamp(bRow[2], -10.0f, 10.0f)) * stride;
                const float h = std::exp(std::clamp(bRow[3], -10.0f, 10.0f)) * stride;

                if (!std::isfinite(cx) || !std::isfinite(cy) ||
                    !std::isfinite(w) || !std::isfinite(h) || w <= 0.f || h <= 0.f) continue;

                YuNetFace face;
                face.x = cx - w * 0.5f;
                face.y = cy - h * 0.5f;
                face.w = w;
                face.h = h;
                face.score = score;

                // Discard phantom detections anchored completely inside the mod-32 zero-padding strip.
                if (face.x >= static_cast<float>(width) || face.y >= static_cast<float>(height) ||
                    face.x + face.w <= 0.0f || face.y + face.h <= 0.0f) continue;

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
