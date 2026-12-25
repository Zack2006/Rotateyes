// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#include "yuv_preprocess.h"

#include <algorithm>
#include <array>
#include <cmath>

namespace rotateyes {

namespace {

inline uint8_t clampByte(int v) {
    if (v < 0) return 0;
    if (v > 255) return 255;
    return static_cast<uint8_t>(v);
}

inline int normalizeRotation(int deg) {
    int r = ((deg % 360) + 360) % 360;
    if (r == 90 || r == 180 || r == 270) return r;
    return 0;
}

} // namespace

void applyLowLightBoostBgr(uint8_t* bgr, int width, int height, bool aggressive) {
    const int pixelCount = width * height;
    if (pixelCount <= 0) return;

    std::array<int, 256> hist{};
    for (int i = 0; i < pixelCount; ++i) {
        const int b = bgr[i * 3 + 0];
        const int g = bgr[i * 3 + 1];
        const int r = bgr[i * 3 + 2];
        const int luma = (b + (g << 1) + r) >> 2;
        hist[luma]++;
    }

    const int lowTarget = std::max(1, pixelCount / 50);        // 2nd percentile
    const int highTarget = std::max(lowTarget + 1, pixelCount - pixelCount / 50); // 98th percentile

    int acc = 0;
    int pLow = 0;
    int pHigh = 255;
    bool foundLow = false;
    for (int v = 0; v < 256; ++v) {
        acc += hist[v];
        if (!foundLow && acc >= lowTarget) {
            pLow = v;
            foundLow = true;
        }
        if (acc >= highTarget) {
            pHigh = v;
            break;
        }
    }

    // Clamp minimum dynamic range so pure sensor noise in pitch darkness doesn't explode
    const int minRange = aggressive ? 22 : 28;
    const float denom = static_cast<float>(std::max(pHigh - pLow, minRange));
    const float gamma = aggressive ? 0.45f : 0.52f;

    std::array<uint8_t, 256> lut{};
    for (int v = 0; v < 256; ++v) {
        float norm = (static_cast<float>(v - pLow)) / denom;
        norm = std::clamp(norm, 0.0f, 1.0f);
        const float lifted = std::pow(norm, gamma);
        lut[v] = clampByte(static_cast<int>(lifted * 255.0f + 0.5f));
    }

    const int totalBytes = pixelCount * 3;
    for (int i = 0; i < totalBytes; ++i) {
        bgr[i] = lut[bgr[i]];
    }
}

namespace {

/**
 * Expands a rotated BGR frame for partial-face / half-face / edge-cropped / close-up recovery:
 * - Left & right borders (+38% width): HORIZONTAL mirror reflection (preserves 100% upright
 *   vertical polarity while reconstructing edge-bisected half-faces into symmetric two-eye faces).
 * - Top & bottom borders (+30% height): CONSTANT dark zero padding (NEVER vertical mirror so
 *   180° polarity is never inverted; gives CNN anchors room for forehead+eyes, eyes+nose, or
 *   nose+mouth cropped faces and zooms out overly close-up faces).
 */
void expandCanvasForPartialFaces(PreprocessedFrame& frame) {
    const int srcW = frame.dstWidth;
    const int srcH = frame.dstHeight;
    if (srcW < 17 || srcH < 12 || frame.bgr.size() < static_cast<size_t>(srcW) * srcH * 3) {
        return;
    }

    const int padX = std::clamp((srcW * 38) / 100, 16, srcW - 1);
    const int padY = std::clamp((srcH * 30) / 100, 12, srcH);
    const int newW = srcW + 2 * padX;
    const int newH = srcH + 2 * padY;

    std::vector<uint8_t> expanded(static_cast<size_t>(newW) * newH * 3, 0);

    for (int sy = 0; sy < srcH; ++sy) {
        const uint8_t* srcRow = frame.bgr.data() + static_cast<size_t>(sy) * srcW * 3;
        uint8_t* dstRow = expanded.data() + static_cast<size_t>(sy + padY) * newW * 3;

        // Center: original pixels
        std::copy(srcRow, srcRow + static_cast<size_t>(srcW) * 3, dstRow + static_cast<size_t>(padX) * 3);

        // Left border: horizontal reflection across x = 0 (BORDER_REFLECT_101)
        for (int i = 0; i < padX; ++i) {
            const int mirrorX = std::clamp(padX - i, 0, srcW - 1);
            dstRow[i * 3 + 0] = srcRow[mirrorX * 3 + 0];
            dstRow[i * 3 + 1] = srcRow[mirrorX * 3 + 1];
            dstRow[i * 3 + 2] = srcRow[mirrorX * 3 + 2];
        }

        // Right border: horizontal reflection across x = srcW - 1 (BORDER_REFLECT_101)
        for (int i = 0; i < padX; ++i) {
            const int mirrorX = std::clamp(srcW - 2 - i, 0, srcW - 1);
            const int dstX = padX + srcW + i;
            dstRow[dstX * 3 + 0] = srcRow[mirrorX * 3 + 0];
            dstRow[dstX * 3 + 1] = srcRow[mirrorX * 3 + 1];
            dstRow[dstX * 3 + 2] = srcRow[mirrorX * 3 + 2];
        }
    }

    secureZero(frame.bgr.data(), frame.bgr.size());
    frame.bgr = std::move(expanded);
    frame.dstWidth = newW;
    frame.dstHeight = newH;
}

} // namespace

PreprocessedFrame preprocessYuvToRotatedBgr(
    const uint8_t* yPlane,
    size_t ySize,
    const uint8_t* uPlane,
    size_t uSize,
    const uint8_t* vPlane,
    size_t vSize,
    int srcWidth,
    int srcHeight,
    int yRowStride,
    int uvRowStride,
    int uvPixelStride,
    int cwRotateDeg,
    int maxLongEdge,
    bool enhanceLowLight,
    bool expandPartialFaceCanvas
) {
    PreprocessedFrame out;
    if (!yPlane || !uPlane || !vPlane || srcWidth <= 0 || srcHeight <= 0) {
        return out;
    }

    // Android permits row padding and a short final row (only the last sample must exist).
    // Validate once in 64 bits before computing offsets, including on armeabi-v7a.
    if (yRowStride < srcWidth || uvRowStride <= 0 || uvPixelStride <= 0) return out;
    const uint64_t chromaBytes = static_cast<uint64_t>((srcWidth - 1) / 2) * uvPixelStride + 1;
    const uint64_t yRequired = static_cast<uint64_t>(srcHeight - 1) * yRowStride + srcWidth;
    const uint64_t uvRequired = static_cast<uint64_t>((srcHeight - 1) / 2) * uvRowStride + chromaBytes;
    if (chromaBytes > static_cast<uint64_t>(uvRowStride) || yRequired > ySize ||
        uvRequired > uSize || uvRequired > vSize) return out;

    const int rot = normalizeRotation(cwRotateDeg);
    const int rotSrcW = (rot == 90 || rot == 270) ? srcHeight : srcWidth;
    const int rotSrcH = (rot == 90 || rot == 270) ? srcWidth : srcHeight;

    int dstW = rotSrcW;
    int dstH = rotSrcH;
    const int longEdge = std::max(rotSrcW, rotSrcH);
    // This is a low-resolution inference path (normally <= 256px), including canvas growth.
    if (longEdge > 4096 && (maxLongEdge <= 32 || maxLongEdge > 4096)) return out;
    if (maxLongEdge > 32 && longEdge > maxLongEdge) {
        const float scale = static_cast<float>(maxLongEdge) / static_cast<float>(longEdge);
        dstW = std::max(32, static_cast<int>(std::lround(rotSrcW * scale)) & ~1);
        dstH = std::max(32, static_cast<int>(std::lround(rotSrcH * scale)) & ~1);
    }

    out.dstWidth = dstW;
    out.dstHeight = dstH;
    out.bgr.resize(static_cast<size_t>(dstW) * dstH * 3);

    uint64_t lumaSum = 0;
    const float scaleX = static_cast<float>(rotSrcW) / static_cast<float>(dstW);
    const float scaleY = static_cast<float>(rotSrcH) / static_cast<float>(dstH);

    // Rotation by a multiple of 90° is separable: each destination axis contributes
    // independent Y/UV byte offsets. Hoist resampling and rotation out of the pixel loop.
    struct Offsets { size_t y; size_t uv; };
    const auto sample = [=](int coord, int extent, float scale, bool reverse, bool row) {
        const int pos = std::min(extent - 1, static_cast<int>((coord + 0.5f) * scale));
        const size_t src = static_cast<size_t>(reverse ? extent - 1 - pos : pos);
        return Offsets{src * (row ? yRowStride : 1), (src >> 1) * (row ? uvRowStride : uvPixelStride)};
    };
    const bool transposed = rot == 90 || rot == 270;
    constexpr int kStackColLimit = 512;
    Offsets stackColumns[kStackColLimit];
    std::vector<Offsets> heapColumns;
    Offsets* columns = stackColumns;
    if (dstW > kStackColLimit) {
        heapColumns.resize(static_cast<size_t>(dstW));
        columns = heapColumns.data();
    }
    for (int dx = 0; dx < dstW; ++dx) {
        columns[dx] = sample(dx, rotSrcW, scaleX, rot == 90 || rot == 180, transposed);
    }

    for (int dy = 0; dy < dstH; ++dy) {
        const auto base = sample(dy, rotSrcH, scaleY, rot == 180 || rot == 270, !transposed);
        uint8_t* dstRow = out.bgr.data() + static_cast<size_t>(dy) * dstW * 3;

        for (int dx = 0; dx < dstW; ++dx) {
            const size_t yIdx = base.y + columns[dx].y;
            const size_t uvIdx = base.uv + columns[dx].uv;
            const int yVal = yPlane[yIdx];
            const int uVal = static_cast<int>(uPlane[uvIdx]) - 128;
            const int vVal = static_cast<int>(vPlane[uvIdx]) - 128;

            lumaSum += static_cast<uint64_t>(yVal);

            // Standard BT.601 full-range YUV -> RGB integer approximation
            const int r = yVal + ((359 * vVal) >> 8);
            const int g = yVal - ((88 * uVal + 183 * vVal) >> 8);
            const int b = yVal + ((454 * uVal) >> 8);

            dstRow[dx * 3 + 0] = clampByte(b);
            dstRow[dx * 3 + 1] = clampByte(g);
            dstRow[dx * 3 + 2] = clampByte(r);
        }
    }

    out.meanLuma = static_cast<float>(lumaSum) / static_cast<float>(dstW * dstH);

    if (enhanceLowLight) {
        applyLowLightBoostBgr(out.bgr.data(), dstW, dstH, expandPartialFaceCanvas);
    }

    if (expandPartialFaceCanvas) {
        expandCanvasForPartialFaces(out);
    }

    return out;
}

namespace {

template <typename T>
struct VectorScrubGuard {
    std::vector<T>& buf;
    ~VectorScrubGuard() {
        if (!buf.empty()) {
            secureZero(buf.data(), buf.size() * sizeof(T));
        }
    }
};

bool isValidYuvView(const YuvFrameView& f, int width, int height) {
    if (!f.yPlane || !f.uPlane || !f.vPlane || width < 32 || height < 32 ||
        width > 4096 || height > 4096 || f.yRowStride < width ||
        f.uvRowStride <= 0 || f.uvPixelStride <= 0) {
        return false;
    }
    const uint64_t chromaBytes = static_cast<uint64_t>((width - 1) / 2) * f.uvPixelStride + 1;
    const uint64_t yRequired = static_cast<uint64_t>(height - 1) * f.yRowStride + width;
    const uint64_t uvRequired = static_cast<uint64_t>((height - 1) / 2) * f.uvRowStride + chromaBytes;
    return chromaBytes <= static_cast<uint64_t>(f.uvRowStride) &&
           yRequired <= f.ySize && uvRequired <= f.uSize && uvRequired <= f.vSize;
}

float computeMeanLuma(const YuvFrameView& f, int width, int height) {
    uint64_t sum = 0;
    for (int y = 0; y < height; ++y) {
        const uint8_t* row = f.yPlane + static_cast<size_t>(y) * f.yRowStride;
        for (int x = 0; x < width; ++x) {
            sum += row[x];
        }
    }
    return static_cast<float>(sum) / static_cast<float>(static_cast<uint64_t>(width) * height);
}

void buildBoxThumbnail4x(const YuvFrameView& f, int width, int height, std::vector<uint16_t>& thumb, int& tw, int& th) {
    tw = width / 4;
    th = height / 4;
    thumb.resize(static_cast<size_t>(tw) * th);
    for (int ty = 0; ty < th; ++ty) {
        const int sy0 = ty * 4;
        for (int tx = 0; tx < tw; ++tx) {
            const int sx0 = tx * 4;
            int acc = 0;
            for (int oy = 0; oy < 4; ++oy) {
                const uint8_t* row = f.yPlane + static_cast<size_t>(sy0 + oy) * f.yRowStride + sx0;
                acc += row[0] + row[1] + row[2] + row[3];
            }
            thumb[static_cast<size_t>(ty) * tw + tx] = static_cast<uint16_t>(acc); // 0..4080 (16x)
        }
    }
}

struct RegistrationResult {
    int dx = 0;
    int dy = 0;
    float normalizedMad = 0.0f;
};

RegistrationResult estimateTranslationShift(
    const YuvFrameView& ref,
    const std::vector<uint16_t>& refThumb,
    int tw,
    int th,
    const YuvFrameView& cand,
    int width,
    int height,
    float gain
) {
    int coarseDx = 0;
    int coarseDy = 0;
    if (tw >= 12 && th >= 12) {
        std::vector<uint16_t> candThumb;
        VectorScrubGuard<uint16_t> candThumbGuard{candThumb};
        int ctw = 0;
        int cth = 0;
        buildBoxThumbnail4x(cand, width, height, candThumb, ctw, cth);

        const int gainFixed = std::clamp(static_cast<int>(std::lround(gain * 256.0f)), 128, 640);
        uint64_t bestErr = UINT64_MAX;
        for (int tdy = -2; tdy <= 2; ++tdy) {
            for (int tdx = -2; tdx <= 2; ++tdx) {
                uint64_t err = 0;
                for (int ty = 2; ty < th - 2; ++ty) {
                    const uint16_t* refRow = refThumb.data() + static_cast<size_t>(ty) * tw;
                    const uint16_t* candRow = candThumb.data() + static_cast<size_t>(ty + tdy) * tw;
                    for (int tx = 2; tx < tw - 2; ++tx) {
                        const int scaled = std::min(4080, (static_cast<int>(candRow[tx + tdx]) * gainFixed) >> 8);
                        err += static_cast<uint64_t>(std::abs(scaled - static_cast<int>(refRow[tx])));
                    }
                }
                if (err < bestErr) {
                    bestErr = err;
                    coarseDx = tdx * 4;
                    coarseDy = tdy * 4;
                }
            }
        }
    }

    const int maxShift = std::min(10, std::min(width, height) / 4);
    const int minDx = std::max(-maxShift, coarseDx - 2);
    const int maxDx = std::min(maxShift, coarseDx + 2);
    const int minDy = std::max(-maxShift, coarseDy - 2);
    const int maxDy = std::min(maxShift, coarseDy + 2);

    const int gainFixed = std::clamp(static_cast<int>(std::lround(gain * 256.0f)), 128, 640);
    int bestDx = 0;
    int bestDy = 0;
    uint64_t bestErr = UINT64_MAX;
    uint64_t sampleCount = 0;

    for (int dy = minDy; dy <= maxDy; ++dy) {
        for (int dx = minDx; dx <= maxDx; ++dx) {
            uint64_t err = 0;
            uint64_t count = 0;
            for (int y = maxShift; y < height - maxShift; y += 2) {
                const uint8_t* refRow = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
                const uint8_t* candRow = cand.yPlane + static_cast<size_t>(y + dy) * cand.yRowStride;
                for (int x = maxShift; x < width - maxShift; x += 2) {
                    const int scaled = std::min(255, (static_cast<int>(candRow[x + dx]) * gainFixed) >> 8);
                    err += static_cast<uint64_t>(std::abs(scaled - static_cast<int>(refRow[x])));
                    ++count;
                }
            }
            if (count > 0 && err < bestErr) {
                bestErr = err;
                bestDx = dx;
                bestDy = dy;
                sampleCount = count;
            }
        }
    }

    RegistrationResult res;
    res.dx = bestDx;
    res.dy = bestDy;
    res.normalizedMad = (sampleCount > 0)
        ? static_cast<float>(bestErr) / static_cast<float>(sampleCount)
        : 255.0f;
    return res;
}

void smoothChroma3x3(const std::vector<uint8_t>& src, std::vector<uint8_t>& dst, int w, int h) {
    dst.resize(static_cast<size_t>(w) * h);
    if (w < 3 || h < 3) {
        dst = src;
        return;
    }
    for (int y = 0; y < h; ++y) {
        const int ym = std::max(0, y - 1);
        const int yp = std::min(h - 1, y + 1);
        const uint8_t* r0 = src.data() + static_cast<size_t>(ym) * w;
        const uint8_t* r1 = src.data() + static_cast<size_t>(y) * w;
        const uint8_t* r2 = src.data() + static_cast<size_t>(yp) * w;
        uint8_t* outRow = dst.data() + static_cast<size_t>(y) * w;
        for (int x = 0; x < w; ++x) {
            const int xm = std::max(0, x - 1);
            const int xp = std::min(w - 1, x + 1);
            const int sum =
                r0[xm] + (r0[x] << 1) + r0[xp] +
                (r1[xm] << 1) + (r1[x] << 2) + (r1[xp] << 1) +
                r2[xm] + (r2[x] << 1) + r2[xp];
            outRow[x] = static_cast<uint8_t>((sum + 8) >> 4);
        }
    }
}

} // namespace

FusedYuvFrame fuseAndRestoreDarkBurst(
    const YuvFrameView* frames,
    int numFrames,
    int width,
    int height
) {
    FusedYuvFrame out;
    if (!frames || numFrames <= 0 || numFrames > 8 || width < 32 || height < 32 ||
        width > 4096 || height > 4096) {
        return out;
    }

    std::vector<int> validIndices;
    std::vector<float> means;
    validIndices.reserve(static_cast<size_t>(numFrames));
    means.reserve(static_cast<size_t>(numFrames));
    for (int i = 0; i < numFrames; ++i) {
        if (isValidYuvView(frames[i], width, height)) {
            validIndices.push_back(i);
            means.push_back(computeMeanLuma(frames[i], width, height));
        }
    }
    if (validIndices.empty()) {
        return out;
    }

    // Step 1: Pick the best-exposed frame as primary reference (on ties within 1.5 luma, prefer later settled AE).
    int bestPos = 0;
    float maxMean = means[0];
    for (size_t i = 1; i < validIndices.size(); ++i) {
        if (means[i] > maxMean) {
            maxMean = means[i];
            bestPos = static_cast<int>(i);
        }
    }
    for (size_t i = static_cast<size_t>(bestPos) + 1; i < validIndices.size(); ++i) {
        if (means[i] >= maxMean - 1.5f) {
            bestPos = static_cast<int>(i);
        }
    }

    struct RefPlan {
        int pos = 0;
        int aligned = 1;
        std::vector<RegistrationResult> regs;
        std::vector<uint8_t> accepted;
    };

    auto evaluateReference = [&](int candPos) -> RefPlan {
        RefPlan plan;
        plan.pos = candPos;
        plan.aligned = 1;
        plan.regs.resize(validIndices.size());
        plan.accepted.assign(validIndices.size(), 0);
        plan.accepted[static_cast<size_t>(candPos)] = 1;

        const YuvFrameView& candRef = frames[validIndices[static_cast<size_t>(candPos)]];
        const float candRefMean = means[static_cast<size_t>(candPos)];
        std::vector<uint16_t> thumb;
        VectorScrubGuard<uint16_t> thumbGuard{thumb};
        int tw = 0;
        int th = 0;
        buildBoxThumbnail4x(candRef, width, height, thumb, tw, th);

        const float shakeRejectMad = std::clamp(0.42f * candRefMean + 8.0f, 10.0f, 28.0f);
        for (size_t i = 0; i < validIndices.size(); ++i) {
            if (static_cast<int>(i) == candPos) continue;
            const YuvFrameView& cand = frames[validIndices[i]];
            const float gain = std::clamp((candRefMean + 2.0f) / (means[i] + 2.0f), 0.5f, 2.5f);
            const RegistrationResult reg = estimateTranslationShift(
                candRef, thumb, tw, th, cand, width, height, gain
            );
            plan.regs[i] = reg;
            if (reg.normalizedMad <= shakeRejectMad) {
                plan.accepted[i] = 1;
                ++plan.aligned;
            }
        }
        return plan;
    };

    RefPlan chosenPlan;
    if (validIndices.size() >= 2) {
        chosenPlan = evaluateReference(bestPos);
        // If the primary reference disagreed with every other frame in a >=3-frame burst (e.g. sudden
        // shake or glare on the last frame), test up to 2 alternative bright references for consensus.
        if (chosenPlan.aligned == 1 && validIndices.size() >= 3) {
            std::vector<int> altOrder;
            altOrder.reserve(validIndices.size() - 1);
            for (size_t i = 0; i < validIndices.size(); ++i) {
                if (static_cast<int>(i) != bestPos) {
                    altOrder.push_back(static_cast<int>(i));
                }
            }
            std::sort(altOrder.begin(), altOrder.end(), [&](int a, int b) {
                const float diff = means[static_cast<size_t>(a)] - means[static_cast<size_t>(b)];
                if (std::abs(diff) > 1.5f) return diff > 0.0f;
                return a > b;
            });
            const size_t maxAlts = std::min<size_t>(2, altOrder.size());
            for (size_t k = 0; k < maxAlts; ++k) {
                RefPlan alt = evaluateReference(altOrder[k]);
                if (alt.aligned > chosenPlan.aligned) {
                    chosenPlan = std::move(alt);
                    if (chosenPlan.aligned >= static_cast<int>(validIndices.size()) - 1) {
                        break;
                    }
                }
            }
        }
        bestPos = chosenPlan.pos;
    }

    const int refFrameIdx = validIndices[static_cast<size_t>(bestPos)];
    const float refMean = means[static_cast<size_t>(bestPos)];
    const YuvFrameView& ref = frames[refFrameIdx];

    const size_t pixelCount = static_cast<size_t>(width) * height;
    const int uvW = (width + 1) / 2;
    const int uvH = (height + 1) / 2;
    const int uvMaxX = (width - 1) / 2;
    const int uvMaxY = (height - 1) / 2;
    const size_t uvCount = static_cast<size_t>(uvW) * uvH;

    // Step 2 & 3: Motion-gated 10-bit Y & 8-bit UV accumulation using the winning registration plan.
    std::vector<uint16_t> y10(pixelCount, 0);
    std::vector<uint8_t> uFused(uvCount, 128);
    std::vector<uint8_t> vFused(uvCount, 128);
    VectorScrubGuard<uint16_t> y10Guard{y10};
    VectorScrubGuard<uint8_t> uFusedGuard{uFused};
    VectorScrubGuard<uint8_t> vFusedGuard{vFused};

    int alignedCount = 1;
    int droppedCount = 0;

    if (validIndices.size() == 1) {
        for (int y = 0; y < height; ++y) {
            const uint8_t* srcRow = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
            uint16_t* dstRow = y10.data() + static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                dstRow[x] = static_cast<uint16_t>(static_cast<int>(srcRow[x]) << 2);
            }
        }
        for (int cy = 0; cy < uvH; ++cy) {
            const int sy = std::min(cy, uvMaxY);
            const size_t rowOff = static_cast<size_t>(sy) * ref.uvRowStride;
            for (int cx = 0; cx < uvW; ++cx) {
                const int sx = std::min(cx, uvMaxX);
                const size_t off = rowOff + static_cast<size_t>(sx) * ref.uvPixelStride;
                uFused[static_cast<size_t>(cy) * uvW + cx] = ref.uPlane[off];
                vFused[static_cast<size_t>(cy) * uvW + cx] = ref.vPlane[off];
            }
        }
    } else {
        std::vector<uint32_t> ySum(pixelCount, 0);
        std::vector<uint32_t> wSum(pixelCount, 0);
        std::vector<uint32_t> uSum(uvCount, 0);
        std::vector<uint32_t> vSum(uvCount, 0);
        std::vector<uint32_t> uvWSum(uvCount, 0);
        VectorScrubGuard<uint32_t> ySumGuard{ySum};
        VectorScrubGuard<uint32_t> wSumGuard{wSum};
        VectorScrubGuard<uint32_t> uSumGuard{uSum};
        VectorScrubGuard<uint32_t> vSumGuard{vSum};
        VectorScrubGuard<uint32_t> uvWSumGuard{uvWSum};

        constexpr uint32_t kBaseWeight = 256u;
        for (int y = 0; y < height; ++y) {
            const uint8_t* refRow = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
            const size_t rowBase = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                ySum[rowBase + x] = (static_cast<uint32_t>(refRow[x]) << 2) * kBaseWeight;
                wSum[rowBase + x] = kBaseWeight;
            }
        }
        for (int cy = 0; cy < uvH; ++cy) {
            const int sy = std::min(cy, uvMaxY);
            const size_t rowOff = static_cast<size_t>(sy) * ref.uvRowStride;
            const size_t dstBase = static_cast<size_t>(cy) * uvW;
            for (int cx = 0; cx < uvW; ++cx) {
                const int sx = std::min(cx, uvMaxX);
                const size_t off = rowOff + static_cast<size_t>(sx) * ref.uvPixelStride;
                uSum[dstBase + cx] = static_cast<uint32_t>(ref.uPlane[off]) * kBaseWeight;
                vSum[dstBase + cx] = static_cast<uint32_t>(ref.vPlane[off]) * kBaseWeight;
                uvWSum[dstBase + cx] = kBaseWeight;
            }
        }

        const float tau = std::clamp(0.25f * refMean + 6.5f, 7.0f, 28.0f);
        const float tauHi = tau * 2.5f;
        const float invSpan = 1.0f / std::max(1.0f, tauHi - tau);

        for (size_t i = 0; i < validIndices.size(); ++i) {
            if (static_cast<int>(i) == bestPos) continue;
            if (!chosenPlan.accepted[i]) {
                ++droppedCount;
                continue;
            }
            ++alignedCount;

            const YuvFrameView& cand = frames[validIndices[i]];
            const float candMean = means[i];
            const float gain = std::clamp((refMean + 2.0f) / (candMean + 2.0f), 0.5f, 2.5f);
            const RegistrationResult& reg = chosenPlan.regs[i];

            const float frameQuality = std::clamp((candMean + 2.0f) / (refMean + 2.0f), 0.35f, 1.0f);
            const uint32_t maxFrameWeight = static_cast<uint32_t>(std::lround(frameQuality * kBaseWeight));
            const int gainFixed10 = std::clamp(static_cast<int>(std::lround(gain * 1024.0f)), 512, 2560); // 4x * 256

            const int yStart = std::max(0, -reg.dy);
            const int yEnd = std::min(height, height - reg.dy);
            const int xStart = std::max(0, -reg.dx);
            const int xEnd = std::min(width, width - reg.dx);

            for (int y = yStart; y < yEnd; ++y) {
                const uint8_t* refRow = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
                const uint8_t* candRow = cand.yPlane + static_cast<size_t>(y + reg.dy) * cand.yRowStride;
                const size_t dstBase = static_cast<size_t>(y) * width;
                for (int x = xStart; x < xEnd; ++x) {
                    const int refY = refRow[x];
                    const int candScaled10 = std::min(1020, (static_cast<int>(candRow[x + reg.dx]) * gainFixed10) >> 8);
                    const float diff = std::abs(candScaled10 * 0.25f - static_cast<float>(refY));
                    uint32_t w = 0;
                    if (diff <= tau) {
                        w = maxFrameWeight;
                    } else if (diff < tauHi) {
                        const float t = (tauHi - diff) * invSpan;
                        w = static_cast<uint32_t>(std::lround(maxFrameWeight * t * t));
                    }
                    if (w > 0) {
                        ySum[dstBase + x] += static_cast<uint32_t>(candScaled10) * w;
                        wSum[dstBase + x] += w;
                    }
                }
            }

            const int uvDx = reg.dx / 2;
            const int uvDy = reg.dy / 2;
            const int uvYStart = std::max(0, -uvDy);
            const int uvYEnd = std::min(uvH, uvH - uvDy);
            const int uvXStart = std::max(0, -uvDx);
            const int uvXEnd = std::min(uvW, uvW - uvDx);
            constexpr int kUvTau = 18;
            constexpr int kUvTauHi = 42;

            for (int cy = uvYStart; cy < uvYEnd; ++cy) {
                const int refSy = std::min(cy, uvMaxY);
                const int candSy = std::min(cy + uvDy, uvMaxY);
                const size_t refRowOff = static_cast<size_t>(refSy) * ref.uvRowStride;
                const size_t candRowOff = static_cast<size_t>(candSy) * cand.uvRowStride;
                const size_t dstBase = static_cast<size_t>(cy) * uvW;
                for (int cx = uvXStart; cx < uvXEnd; ++cx) {
                    const int refSx = std::min(cx, uvMaxX);
                    const int candSx = std::min(cx + uvDx, uvMaxX);
                    const size_t refOff = refRowOff + static_cast<size_t>(refSx) * ref.uvPixelStride;
                    const size_t candOff = candRowOff + static_cast<size_t>(candSx) * cand.uvPixelStride;
                    const int ru = ref.uPlane[refOff];
                    const int rv = ref.vPlane[refOff];
                    const int cu = cand.uPlane[candOff];
                    const int cv = cand.vPlane[candOff];
                    const int chromaDiff = std::abs(cu - ru) + std::abs(cv - rv);
                    uint32_t w = 0;
                    if (chromaDiff <= kUvTau) {
                        w = maxFrameWeight;
                    } else if (chromaDiff < kUvTauHi) {
                        const float t = static_cast<float>(kUvTauHi - chromaDiff) / static_cast<float>(kUvTauHi - kUvTau);
                        w = static_cast<uint32_t>(std::lround(maxFrameWeight * t));
                    }
                    if (w > 0) {
                        uSum[dstBase + cx] += static_cast<uint32_t>(cu) * w;
                        vSum[dstBase + cx] += static_cast<uint32_t>(cv) * w;
                        uvWSum[dstBase + cx] += w;
                    }
                }
            }
        }

        for (size_t i = 0; i < pixelCount; ++i) {
            const uint32_t ws = std::max(1u, wSum[i]);
            y10[i] = static_cast<uint16_t>(std::min(1020u, (ySum[i] + (ws >> 1)) / ws));
        }
        for (size_t i = 0; i < uvCount; ++i) {
            const uint32_t ws = std::max(1u, uvWSum[i]);
            uFused[i] = clampByte(static_cast<int>((uSum[i] + (ws >> 1)) / ws));
            vFused[i] = clampByte(static_cast<int>((vSum[i] + (ws >> 1)) / ws));
        }
    }

    // Step 4: Two-pass edge-preserving 3x3 bilateral denoise on 10-bit Y (effective 5x5 support)
    // + gentle 3x3 chroma denoise. Stronger pre-lift noise suppression preserves macro facial
    // geometry (eyes/nose/mouth vs cheeks/background) without turning shot noise into blotches.
    auto runBilateral3x3 = [&](const std::vector<uint16_t>& src, std::vector<uint16_t>& dst, float sigmaR10) {
        dst.resize(pixelCount);
        const float invTwoSigmaSq = 1.0f / (2.0f * sigmaR10 * sigmaR10);
        std::array<uint16_t, 1021> rangeLut{};
        for (int d = 0; d <= 1020; ++d) {
            const float w = std::exp(-static_cast<float>(d * d) * invTwoSigmaSq);
            rangeLut[static_cast<size_t>(d)] = static_cast<uint16_t>(std::lround(w * 256.0f));
        }
        for (int y = 0; y < height; ++y) {
            const int ym = std::max(0, y - 1);
            const int yp = std::min(height - 1, y + 1);
            const uint16_t* r0 = src.data() + static_cast<size_t>(ym) * width;
            const uint16_t* r1 = src.data() + static_cast<size_t>(y) * width;
            const uint16_t* r2 = src.data() + static_cast<size_t>(yp) * width;
            uint16_t* dstRow = dst.data() + static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const int xm = std::max(0, x - 1);
                const int xp = std::min(width - 1, x + 1);
                const int c = r1[x];
                uint32_t acc = static_cast<uint32_t>(c) * (4u * 256u);
                uint32_t wTot = 4u * 256u;

                auto tap = [&](int v, uint32_t spatialW) {
                    const uint32_t rw = rangeLut[static_cast<size_t>(std::abs(v - c))];
                    const uint32_t w = spatialW * rw;
                    acc += static_cast<uint32_t>(v) * w;
                    wTot += w;
                };
                tap(r0[xm], 1u); tap(r0[x], 2u); tap(r0[xp], 1u);
                tap(r1[xm], 2u);                 tap(r1[xp], 2u);
                tap(r2[xm], 1u); tap(r2[x], 2u); tap(r2[xp], 1u);

                dstRow[x] = static_cast<uint16_t>(std::min(1020u, (acc + (wTot >> 1)) / wTot));
            }
        }
    };

    std::vector<uint16_t> yMid(pixelCount, 0);
    std::vector<uint16_t> yDenoised(pixelCount, 0);
    VectorScrubGuard<uint16_t> yMidGuard{yMid};
    VectorScrubGuard<uint16_t> yDenoisedGuard{yDenoised};

    const float sigmaPass1 = (alignedCount == 1)
        ? (refMean < 25.0f ? 72.0f : 56.0f)
        : std::clamp(50.0f / std::sqrt(static_cast<float>(alignedCount) * 0.5f), 28.0f, 50.0f);
    runBilateral3x3(y10, yMid, sigmaPass1);
    runBilateral3x3(yMid, yDenoised, sigmaPass1 * 0.65f);

    std::vector<uint8_t> uSmooth;
    std::vector<uint8_t> vSmooth;
    VectorScrubGuard<uint8_t> uSmoothGuard{uSmooth};
    VectorScrubGuard<uint8_t> vSmoothGuard{vSmooth};
    smoothChroma3x3(uFused, uSmooth, uvW, uvH);
    smoothChroma3x3(vFused, vSmooth, uvW, uvH);

    // Step 5a: Monotonic 10-bit global shadow stretch (p02..p96 with noise-floor guard).
    // Preserves global face-vs-background luminance hierarchy expected by YuNet & BlazeFace.
    std::array<int, 1021> hist10{};
    for (size_t i = 0; i < pixelCount; ++i) {
        hist10[std::min<uint16_t>(1020, yDenoised[i])]++;
    }
    const int lowTarget = std::max(1, static_cast<int>(pixelCount / 50));            // 2nd percentile
    const int medTarget = std::max(lowTarget + 1, static_cast<int>(pixelCount / 2)); // 50th percentile
    const int highTarget = std::max(medTarget + 1, static_cast<int>(pixelCount - pixelCount / 25)); // 96th percentile
    int acc = 0;
    int pLow10 = 0;
    int pMed10 = 0;
    int pHigh10 = 1020;
    bool gotLow = false;
    bool gotMed = false;
    for (int v = 0; v <= 1020; ++v) {
        acc += hist10[static_cast<size_t>(v)];
        if (!gotLow && acc >= lowTarget) {
            pLow10 = v;
            gotLow = true;
        }
        if (!gotMed && acc >= medTarget) {
            pMed10 = v;
            gotMed = true;
        }
        if (acc >= highTarget) {
            pHigh10 = v;
            break;
        }
    }

    const bool isBimodalBacklight = (pHigh10 >= 720) && (pMed10 < 180); // p96 >= 180 & median < 45 in 8-bit
    const int minRange10 = 80; // >= 20 in 8-bit units: prevents snow amplification in covered lenses
    const float denom10 = static_cast<float>(std::max(pHigh10 - pLow10, minRange10));
    const float baseGamma = (refMean < 22.0f) ? 0.44f
        : (refMean < 45.0f ? 0.50f : (refMean < 55.0f ? 0.60f : 0.72f));

    std::array<uint8_t, 1021> baseLut{};
    for (int v = 0; v <= 1020; ++v) {
        const float norm = std::clamp(static_cast<float>(v - pLow10) / denom10, 0.0f, 1.0f);
        baseLut[static_cast<size_t>(v)] = clampByte(static_cast<int>(std::pow(norm, baseGamma) * 255.0f + 0.5f));
    }

    out.width = width;
    out.height = height;
    out.uvWidth = uvW;
    out.uvHeight = uvH;
    out.rawMeanLuma = refMean;
    out.alignedFrames = alignedCount;
    out.droppedFrames = droppedCount;
    out.yPlane.resize(pixelCount);
    out.uPlane.resize(uvCount);
    out.vPlane.resize(uvCount);

    if (!isBimodalBacklight) {
        // Uniform dark scene: pure monotonic global shadow stretch preserves natural shading gradients.
        for (size_t i = 0; i < pixelCount; ++i) {
            out.yPlane[i] = baseLut[std::min<uint16_t>(1020, yDenoised[i])];
        }
    } else {
        // Step 5b: Bimodal backlight only — apply restrained 4x4 Tiled CLAHE (clipLimit=1.8, max blend 0.45)
        // so bright lamps/windows cannot crush foreground shadow faces while retaining global shading.
        std::vector<uint8_t> yBase(pixelCount, 0);
        VectorScrubGuard<uint8_t> yBaseGuard{yBase};
        for (size_t i = 0; i < pixelCount; ++i) {
            yBase[i] = baseLut[std::min<uint16_t>(1020, yDenoised[i])];
        }

        constexpr int kTilesX = 4;
        constexpr int kTilesY = 4;
        uint8_t tileLuts[kTilesY][kTilesX][256];

        for (int ty = 0; ty < kTilesY; ++ty) {
            const int y0 = (ty * height) / kTilesY;
            const int y1 = ((ty + 1) * height) / kTilesY;
            for (int tx = 0; tx < kTilesX; ++tx) {
                const int x0 = (tx * width) / kTilesX;
                const int x1 = ((tx + 1) * width) / kTilesX;
                const int tilePixels = std::max(1, (x1 - x0) * (y1 - y0));

                std::array<int, 256> tileHist{};
                std::array<int, 256> rawTileHist{};
                for (int y = y0; y < y1; ++y) {
                    const size_t rowBase = static_cast<size_t>(y) * width;
                    for (int x = x0; x < x1; ++x) {
                        tileHist[yBase[rowBase + x]]++;
                        rawTileHist[std::min<int>(255, yDenoised[rowBase + x] >> 2)]++;
                    }
                }

                const int rLowTarget = std::max(1, tilePixels / 20);
                const int rHighTarget = std::max(rLowTarget + 1, tilePixels - tilePixels / 20);
                int rAcc = 0;
                int rLow = 0;
                int rHigh = 255;
                bool gotRLow = false;
                for (int v = 0; v < 256; ++v) {
                    rAcc += rawTileHist[static_cast<size_t>(v)];
                    if (!gotRLow && rAcc >= rLowTarget) {
                        rLow = v;
                        gotRLow = true;
                    }
                    if (rAcc >= rHighTarget) {
                        rHigh = v;
                        break;
                    }
                }
                const int rawSpread = std::max(0, rHigh - rLow);
                const float claheStrength = 0.45f * std::clamp(static_cast<float>(rawSpread - 4) / 10.0f, 0.0f, 1.0f);

                const int clipLimit = std::max(2, static_cast<int>(std::lround(1.8f * tilePixels / 256.0f)));
                int excess = 0;
                for (int v = 0; v < 256; ++v) {
                    if (tileHist[static_cast<size_t>(v)] > clipLimit) {
                        excess += tileHist[static_cast<size_t>(v)] - clipLimit;
                        tileHist[static_cast<size_t>(v)] = clipLimit;
                    }
                }
                const int addPerBin = excess / 256;
                int rem = excess - addPerBin * 256;
                for (int v = 0; v < 256; ++v) {
                    tileHist[static_cast<size_t>(v)] += addPerBin;
                }
                if (rem > 0) {
                    const int step = std::max(1, 256 / rem);
                    for (int v = 0; v < 256 && rem > 0; v += step) {
                        tileHist[static_cast<size_t>(v)]++;
                        --rem;
                    }
                }

                int cdf = 0;
                int cdfMin = -1;
                int totalAfterClip = 0;
                for (int v = 0; v < 256; ++v) totalAfterClip += tileHist[static_cast<size_t>(v)];
                for (int v = 0; v < 256; ++v) {
                    cdf += tileHist[static_cast<size_t>(v)];
                    if (cdfMin < 0 && cdf > 0) cdfMin = cdf;
                    const int denom = std::max(1, totalAfterClip - std::max(0, cdfMin));
                    const float eq = (cdfMin >= 0)
                        ? (static_cast<float>(cdf - cdfMin) * 255.0f / static_cast<float>(denom))
                        : static_cast<float>(v);
                    const float blended = (1.0f - claheStrength) * static_cast<float>(v) + claheStrength * eq;
                    tileLuts[ty][tx][v] = clampByte(static_cast<int>(blended + 0.5f));
                }
            }
        }

        std::vector<int> tx0Arr(static_cast<size_t>(width));
        std::vector<int> tx1Arr(static_cast<size_t>(width));
        std::vector<int> wxArr(static_cast<size_t>(width));
        for (int x = 0; x < width; ++x) {
            const float fx = (static_cast<float>(x) + 0.5f) * static_cast<float>(kTilesX) / static_cast<float>(width) - 0.5f;
            const float clampedFx = std::clamp(fx, 0.0f, static_cast<float>(kTilesX - 1));
            const int i0 = static_cast<int>(clampedFx);
            const int i1 = std::min(kTilesX - 1, i0 + 1);
            tx0Arr[static_cast<size_t>(x)] = i0;
            tx1Arr[static_cast<size_t>(x)] = i1;
            wxArr[static_cast<size_t>(x)] = static_cast<int>(std::lround((clampedFx - static_cast<float>(i0)) * 256.0f));
        }

        for (int y = 0; y < height; ++y) {
            const float fy = (static_cast<float>(y) + 0.5f) * static_cast<float>(kTilesY) / static_cast<float>(height) - 0.5f;
            const float clampedFy = std::clamp(fy, 0.0f, static_cast<float>(kTilesY - 1));
            const int ty0 = static_cast<int>(clampedFy);
            const int ty1 = std::min(kTilesY - 1, ty0 + 1);
            const int wy = static_cast<int>(std::lround((clampedFy - static_cast<float>(ty0)) * 256.0f));
            const int invWy = 256 - wy;

            const size_t rowBase = static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                const uint8_t v = yBase[rowBase + x];
                const int tx0 = tx0Arr[static_cast<size_t>(x)];
                const int tx1 = tx1Arr[static_cast<size_t>(x)];
                const int wx = wxArr[static_cast<size_t>(x)];
                const int invWx = 256 - wx;

                const int top = tileLuts[ty0][tx0][v] * invWx + tileLuts[ty0][tx1][v] * wx;
                const int bot = tileLuts[ty1][tx0][v] * invWx + tileLuts[ty1][tx1][v] * wx;
                const int val = (top * invWy + bot * wy + 32768) >> 16;
                out.yPlane[rowBase + x] = clampByte(val);
            }
        }
        secureZero(tileLuts, sizeof(tileLuts));
    }

    // Step 5c: Shadow-safe chroma recombination preserving natural skin hues without color blotches.
    for (int cy = 0; cy < uvH; ++cy) {
        const int sy = std::min(height - 1, cy * 2);
        const size_t yRowBase = static_cast<size_t>(sy) * width;
        const size_t uvRowBase = static_cast<size_t>(cy) * uvW;
        for (int cx = 0; cx < uvW; ++cx) {
            const int sx = std::min(width - 1, cx * 2);
            const int yIn = yDenoised[yRowBase + sx] >> 2;
            const int yOut = out.yPlane[yRowBase + sx];
            const float chromaGain = (yIn < 12)
                ? (0.55f + (static_cast<float>(yIn) / 12.0f) * 0.30f)
                : std::clamp(
                    0.75f + 0.25f * std::sqrt(static_cast<float>(yOut + 4) / static_cast<float>(yIn + 4)),
                    0.75f,
                    1.35f
                );
            const int du = static_cast<int>(uSmooth[uvRowBase + cx]) - 128;
            const int dv = static_cast<int>(vSmooth[uvRowBase + cx]) - 128;
            out.uPlane[uvRowBase + cx] = clampByte(128 + static_cast<int>(std::lround(du * chromaGain)));
            out.vPlane[uvRowBase + cx] = clampByte(128 + static_cast<int>(std::lround(dv * chromaGain)));
        }
    }

    return out;
}

} // namespace rotateyes

