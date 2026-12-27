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

template <typename T>
struct TableScrubGuard {
    T& table;
    ~TableScrubGuard() { secureZero(&table, sizeof(table)); }
};

// The center of an expanded frame can have a larger row stride. Only original
// pixels may contribute to the contrast estimate, never the synthetic borders.
void boostBgrRows(uint8_t* bgr, int width, int height, int stride, bool aggressive) {
    const int pixelCount = width * height;
    std::array<int, 256> hist{};
    TableScrubGuard<decltype(hist)> histGuard{hist};
    for (int y = 0; y < height; ++y) {
        const auto* row = bgr + static_cast<size_t>(y) * stride;
        for (int x = 0; x < width * 3; x += 3) {
            const int luma = (row[x] + (row[x + 1] << 1) + row[x + 2]) >> 2;
            ++hist[luma];
        }
    }

    const int lowTarget = std::max(1, pixelCount / 50);        // 2nd percentile
    const int medTarget = std::max(1, pixelCount / 2);         // 50th percentile
    const int highTarget = std::max(lowTarget + 1, pixelCount - pixelCount / 50); // 98th percentile

    int acc = 0;
    int pLow = 0;
    int pMed = 0;
    int pHigh = 255;
    bool foundLow = false;
    bool foundMed = false;
    for (int v = 0; v < 256; ++v) {
        acc += hist[v];
        if (!foundLow && acc >= lowTarget) {
            pLow = v;
            foundLow = true;
        }
        if (!foundMed && acc >= medTarget) {
            pMed = v;
            foundMed = true;
        }
        if (acc >= highTarget) {
            pHigh = v;
            break;
        }
    }

    // Clamp minimum dynamic range so pure sensor noise in pitch darkness doesn't explode.
    // When a dark bedroom (pMed < 24) has a bright screen-lit pillow or lamp stealing p98
    // (pHigh > 75), lift shadows a bit harder so the dark face beside it stays legible.
    const int minRange = aggressive ? 22 : 28;
    const float denom = static_cast<float>(std::max(pHigh - pLow, minRange));
    const bool darkSceneBrightDistractor = (pMed < 24 && pHigh > 75);
    const float gamma = darkSceneBrightDistractor
        ? (aggressive ? 0.38f : 0.44f)
        : (aggressive ? 0.45f : 0.52f);

    std::array<uint8_t, 256> lut{};
    TableScrubGuard<decltype(lut)> lutGuard{lut};
    for (int v = 0; v < 256; ++v) {
        float norm = (static_cast<float>(v - pLow)) / denom;
        norm = std::clamp(norm, 0.0f, 1.0f);
        const float lifted = std::pow(norm, gamma);
        lut[v] = clampByte(static_cast<int>(lifted * 255.0f + 0.5f));
    }

    // Base the frame chroma cap on min(pHigh, pMed * 2) so a bright pillow or small lamp
    // cannot disable dark-current purple suppression across a genuinely dark room.
    const int darknessRef = std::min(pHigh, pMed * 2);
    const int frameCapQ8 = (darknessRef < 44) ? 64
        : (darknessRef < 72) ? (64 + ((darknessRef - 44) * 192) / 28)
        : 256;

    std::array<int, 256> chromaQ8Lut{};
    TableScrubGuard<decltype(chromaQ8Lut)> chromaGuard{chromaQ8Lut};
    for (int v = 0; v < 256; ++v) {
        const int pixelChromaQ8 = (v <= 12) ? 0
            : (v < 38) ? ((v - 12) * 256) / 26
            : 256;
        chromaQ8Lut[static_cast<size_t>(v)] = std::min(pixelChromaQ8, frameCapQ8);
    }

    for (int y = 0; y < height; ++y) {
        auto* row = bgr + static_cast<size_t>(y) * stride;
        for (int x = 0; x < width * 3; x += 3) {
            const int b = row[x];
            const int g = row[x + 1];
            const int r = row[x + 2];
            const int luma = (b + (g << 1) + r) >> 2;
            const int yOut = lut[luma];
            const int chromaQ8 = chromaQ8Lut[luma];
            row[x] = clampByte(yOut + (((b - luma) * chromaQ8) >> 8));
            row[x + 1] = clampByte(yOut + (((g - luma) * chromaQ8) >> 8));
            row[x + 2] = clampByte(yOut + (((r - luma) * chromaQ8) >> 8));
        }
    }
}

constexpr std::array<int, 42> makeDarkChromaQ8Lut() {
    std::array<int, 42> lut{};
    for (int y = 0; y < 42; ++y) {
        lut[static_cast<size_t>(y)] = (y <= 12) ? 0 : ((y - 12) * 256) / 30;
    }
    return lut;
}

constexpr std::array<int, 42> kDarkChromaQ8 = makeDarkChromaQ8Lut();

float computeVisibleMeanLuma(const uint8_t* yPlane, int width, int height, int yRowStride) {
    uint64_t sum = 0;
    for (int y = 0; y < height; ++y) {
        const uint8_t* row = yPlane + static_cast<size_t>(y) * yRowStride;
        for (int x = 0; x < width; ++x) {
            sum += row[x];
        }
    }
    return static_cast<float>(sum) / static_cast<float>(static_cast<uint64_t>(width) * height);
}

inline int whenExpandPadX(CanvasExpandMode mode, int dstW) {
    switch (mode) {
        case CanvasExpandMode::NeutralBorder:
            return std::min(dstW / 2, std::max(14, dstW * 26 / 100));
        case CanvasExpandMode::MirrorSides:
            return std::clamp(dstW * 38 / 100, 16, dstW - 1);
        case CanvasExpandMode::None:
        default:
            return 0;
    }
}

inline int whenExpandPadY(CanvasExpandMode mode, int dstH) {
    switch (mode) {
        case CanvasExpandMode::NeutralBorder:
            return std::min(dstH / 2, std::max(14, dstH * 28 / 100));
        case CanvasExpandMode::MirrorSides:
            return std::clamp(dstH * 30 / 100, 12, dstH);
        case CanvasExpandMode::None:
        default:
            return 0;
    }
}

} // namespace

void applyLowLightBoostBgr(uint8_t* bgr, int width, int height, bool aggressive) {
    if (!bgr || width <= 0 || height <= 0 ||
        static_cast<uint64_t>(width) * height > INT32_MAX / 3) return;
    boostBgrRows(bgr, width, height, width * 3, aggressive);
}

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
    CanvasExpandMode expandMode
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

    // Allocate the final canvas before writing any pixels. An allocation
    // failure can no longer release an unscrubbed intermediate face image.
    // The padded path also avoids copying and wiping a second BGR buffer.
    const bool canExpand = dstW >= 17 && dstH >= 12;
    const CanvasExpandMode activeExpand = canExpand ? expandMode : CanvasExpandMode::None;
    const int padX = whenExpandPadX(activeExpand, dstW);
    const int padY = whenExpandPadY(activeExpand, dstH);
    out.dstWidth = dstW + 2 * padX;
    out.dstHeight = dstH + 2 * padY;
    const int stride = out.dstWidth * 3;
    out.bgr.resize(static_cast<size_t>(stride) * out.dstHeight);
    auto* center = out.bgr.data() + static_cast<size_t>(padY) * stride + 3 * padX;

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

    // On genuinely dark frames with enhanceLowLight, attenuate deep-shadow UV bias BEFORE
    // BT.601 conversion so CMOS dark-current magenta shift cannot clamp G to 0 and invert
    // true facial luminance prior to boostBgrRows.
    bool attenuateDarkChroma = false;
    if (enhanceLowLight) {
        uint32_t gridSum = 0;
        for (int gy = 0; gy < 8; ++gy) {
            const int sy = std::min(srcHeight - 1, static_cast<int>(((gy * 2 + 1ULL) * srcHeight) / 16));
            const uint8_t* yRow = yPlane + static_cast<size_t>(sy) * yRowStride;
            for (int gx = 0; gx < 8; ++gx) {
                const int sx = std::min(srcWidth - 1, static_cast<int>(((gx * 2 + 1ULL) * srcWidth) / 16));
                gridSum += yRow[sx];
            }
        }
        attenuateDarkChroma = (gridSum < 48u * 64u);
    }

    // Exact orientation-invariant visible-frame meanLuma: when no downsampling occurs,
    // every visible Y sample is visited once in the conversion loop; when downsampling,
    // compute exact mean across all visible source Y samples so even-ratio phase shifts
    // (e.g. 640->320) can never alter dark-frame gating by scan order.
    const bool visitAllVisible = (dstW == rotSrcW && dstH == rotSrcH);
    uint64_t lumaSum = 0;

    auto convertRows = [&](auto attenuateTag, auto accumTag) {
        constexpr bool kAttenuate = decltype(attenuateTag)::value;
        constexpr bool kAccum = decltype(accumTag)::value;
        for (int dy = 0; dy < dstH; ++dy) {
            const auto base = sample(dy, rotSrcH, scaleY, rot == 180 || rot == 270, !transposed);
            uint8_t* dstRow = center + static_cast<size_t>(dy) * stride;

            for (int dx = 0; dx < dstW; ++dx) {
                const size_t yIdx = base.y + columns[dx].y;
                const size_t uvIdx = base.uv + columns[dx].uv;
                const int yVal = yPlane[yIdx];
                int uVal = static_cast<int>(uPlane[uvIdx]) - 128;
                int vVal = static_cast<int>(vPlane[uvIdx]) - 128;

                if constexpr (kAccum) {
                    lumaSum += static_cast<uint64_t>(yVal);
                }

                if constexpr (kAttenuate) {
                    if (yVal < 42) {
                        const int chromaQ8 = kDarkChromaQ8[static_cast<size_t>(yVal)];
                        uVal = (uVal * chromaQ8) >> 8;
                        vVal = (vVal * chromaQ8) >> 8;
                    }
                }

                // Standard BT.601 full-range YUV -> RGB integer approximation
                const int r = yVal + ((359 * vVal) >> 8);
                const int g = yVal - ((88 * uVal + 183 * vVal) >> 8);
                const int b = yVal + ((454 * uVal) >> 8);

                dstRow[dx * 3 + 0] = clampByte(b);
                dstRow[dx * 3 + 1] = clampByte(g);
                dstRow[dx * 3 + 2] = clampByte(r);
            }
        }
    };

    if (attenuateDarkChroma) {
        if (visitAllVisible) convertRows(std::true_type{}, std::true_type{});
        else convertRows(std::true_type{}, std::false_type{});
    } else {
        if (visitAllVisible) convertRows(std::false_type{}, std::true_type{});
        else convertRows(std::false_type{}, std::false_type{});
    }

    out.meanLuma = visitAllVisible
        ? static_cast<float>(lumaSum) / static_cast<float>(static_cast<uint64_t>(srcWidth) * srcHeight)
        : computeVisibleMeanLuma(yPlane, srcWidth, srcHeight, yRowStride);

    if (enhanceLowLight) {
        boostBgrRows(center, dstW, dstH, stride, activeExpand != CanvasExpandMode::None);
    }

    if (activeExpand == CanvasExpandMode::MirrorSides) {
        // Reflect the sides (BORDER_REFLECT_101) for left/right cropped half-faces. Keep
        // black above/below the frame to preserve the 180-degree polarity.
        for (int y = 0; y < dstH; ++y) {
            auto* row = center + static_cast<size_t>(y) * stride;
            for (int i = 1; i <= padX; ++i) {
                std::memcpy(row - i * 3, row + i * 3, 3);
                std::memcpy(row + (dstW - 1 + i) * 3, row + (dstW - 1 - i) * 3, 3);
            }
        }
    } else if (activeExpand == CanvasExpandMode::NeutralBorder) {
        // Smooth edge-clamped fade toward the frame's neutral perimeter mean on all 4 sides:
        // gives top-cropped (missing forehead) and bottom-cropped (missing chin) faces clean
        // detector anchor room with zero harsh black cliff and zero mirroring artifacts.
        const int fadeLen = std::max(10, std::min(padX, padY));
        constexpr int kStackAlphaLimit = 256;
        int stackAlpha[kStackAlphaLimit];
        std::vector<int> heapAlpha;
        int* alphaLut = stackAlpha;
        if (fadeLen + 1 > kStackAlphaLimit) {
            try {
                heapAlpha.resize(static_cast<size_t>(fadeLen + 1));
            } catch (...) {
                if (!out.bgr.empty()) secureZero(out.bgr.data(), out.bgr.size());
                throw;
            }
            alphaLut = heapAlpha.data();
        }
        for (int d = 0; d <= fadeLen; ++d) {
            alphaLut[d] = std::min(256, (d * 256) / fadeLen);
        }

        uint64_t sumB = 0, sumG = 0, sumR = 0;
        uint64_t count = 0;
        const auto accum = [&](const uint8_t* px) {
            sumB += px[0];
            sumG += px[1];
            sumR += px[2];
            ++count;
        };
        const uint8_t* topRow = center;
        const uint8_t* botRow = center + static_cast<size_t>(dstH - 1) * stride;
        for (int x = 0; x < dstW; ++x) {
            accum(topRow + x * 3);
            accum(botRow + x * 3);
        }
        for (int y = 1; y + 1 < dstH; ++y) {
            const uint8_t* row = center + static_cast<size_t>(y) * stride;
            accum(row);
            accum(row + (dstW - 1) * 3);
        }
        const int avgB = count ? static_cast<int>(sumB / count) : 64;
        const int avgG = count ? static_cast<int>(sumG / count) : 64;
        const int avgR = count ? static_cast<int>(sumR / count) : 64;

        const auto blendPixel = [&](uint8_t* dstPx, const uint8_t* edgePx, int dist) {
            const int alpha = (dist >= fadeLen) ? 256 : alphaLut[dist];
            const int inv = 256 - alpha;
            dstPx[0] = static_cast<uint8_t>((edgePx[0] * inv + avgB * alpha + 128) >> 8);
            dstPx[1] = static_cast<uint8_t>((edgePx[1] * inv + avgG * alpha + 128) >> 8);
            dstPx[2] = static_cast<uint8_t>((edgePx[2] * inv + avgR * alpha + 128) >> 8);
        };

        // Top and bottom border bands (full width)
        auto fillHorizontalBand = [&](int pyStart, int pyEnd, const uint8_t* srcRow, bool isTop) {
            for (int py = pyStart; py < pyEnd; ++py) {
                const int distY = isTop ? (padY - py) : (py - (padY + dstH - 1));
                uint8_t* dstRow = out.bgr.data() + static_cast<size_t>(py) * stride;
                for (int px = 0; px < padX; ++px) {
                    blendPixel(dstRow + px * 3, srcRow, std::max(padX - px, distY));
                }
                for (int cx = 0; cx < dstW; ++cx) {
                    blendPixel(dstRow + (padX + cx) * 3, srcRow + cx * 3, distY);
                }
                const uint8_t* rightEdge = srcRow + (dstW - 1) * 3;
                for (int i = 1; i <= padX; ++i) {
                    blendPixel(dstRow + (padX + dstW - 1 + i) * 3, rightEdge, std::max(i, distY));
                }
            }
        };
        fillHorizontalBand(0, padY, topRow, true);
        fillHorizontalBand(padY + dstH, out.dstHeight, botRow, false);

        // Middle band: fill only left and right border strips, skipping center pixels completely
        for (int cy = 0; cy < dstH; ++cy) {
            const uint8_t* srcRow = center + static_cast<size_t>(cy) * stride;
            uint8_t* dstRow = out.bgr.data() + static_cast<size_t>(padY + cy) * stride;
            for (int px = 0; px < padX; ++px) {
                blendPixel(dstRow + px * 3, srcRow, padX - px);
            }
            const uint8_t* rightEdge = srcRow + (dstW - 1) * 3;
            for (int i = 1; i <= padX; ++i) {
                blendPixel(dstRow + (padX + dstW - 1 + i) * 3, rightEdge, i);
            }
        }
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
    return computeVisibleMeanLuma(f.yPlane, width, height, f.yRowStride);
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
    const std::vector<uint16_t>& candThumbRaw,
    int tw,
    int th,
    const YuvFrameView& cand,
    int width,
    int height,
    float gain
) {
    const int gainFixed = std::clamp(static_cast<int>(std::lround(gain * 256.0f)), 128, 640);
    int coarseDx = 0;
    int coarseDy = 0;
    int coarseDistance = 0;
    if (tw >= 12 && th >= 12) {
        std::vector<uint16_t> scaledThumb;
        VectorScrubGuard<uint16_t> scaledGuard{scaledThumb};
        const uint16_t* candThumbPtr = candThumbRaw.data();
        // Every offset uses the same exposure correction. Normalize each
        // sample once instead of recomputing it for all 25 candidate shifts.
        if (gainFixed != 256) {
            scaledThumb.resize(candThumbRaw.size());
            for (size_t i = 0; i < candThumbRaw.size(); ++i) {
                scaledThumb[i] = static_cast<uint16_t>(std::min(4080, (candThumbRaw[i] * gainFixed + 128) >> 8));
            }
            candThumbPtr = scaledThumb.data();
        }
        // All three absolute-error sums fit even at the 4096x4096 input
        // limit. A 4x4 tile sums at most 16*255 and covers 16 pixels.
        static_assert(4096ull * 4096 * 255 <= UINT32_MAX);
        uint32_t bestErr = UINT32_MAX;
        for (int tdy = -2; tdy <= 2; ++tdy) {
            for (int tdx = -2; tdx <= 2; ++tdx) {
                uint32_t err = 0;
                for (int ty = 2; ty < th - 2; ++ty) {
                    const uint16_t* refRow = refThumb.data() + static_cast<size_t>(ty) * tw;
                    const uint16_t* candRow = candThumbPtr + static_cast<size_t>(ty + tdy) * tw;
                    for (int tx = 2; tx < tw - 2; ++tx) {
                        err += std::abs(candRow[tx + tdx] - refRow[tx]);
                    }
                    // Strictly greater pruning preserves exact distance tie-breaking.
                    if (err > bestErr) break;
                }
                const int distance = tdx * tdx + tdy * tdy;
                if (err < bestErr || (err == bestErr && distance < coarseDistance)) {
                    coarseDistance = distance;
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

    // Compare small blocks rather than isolated pixels, which lock onto sensor
    // noise in very dim scenes. Include zero even when the coarse search missed it.
    const auto blockError = [&](int dx, int dy, uint64_t limit) -> uint64_t {
        uint64_t err = 0;
        for (int y = maxShift; y + 1 < height - maxShift; y += 4) {
            const uint8_t* a = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
            const uint8_t* b = cand.yPlane + static_cast<size_t>(y + dy) * cand.yRowStride;
            const uint8_t* a1 = a + ref.yRowStride;
            const uint8_t* b1 = b + cand.yRowStride;
            for (int x = maxShift; x + 1 < width - maxShift; x += 4) {
                const int u = x + dx;
                const int s = a[x] + a[x + 1] + a1[x] + a1[x + 1];
                const int t = b[u] + b[u + 1] + b1[u] + b1[u + 1];
                err += static_cast<uint64_t>(std::abs(s - std::min(1020, (t * gainFixed + 128) >> 8)));
            }
            if (err > limit) break;
        }
        return err;
    };
    const uint64_t staticErr = blockError(0, 0, UINT64_MAX);
    uint64_t bestErr = staticErr;
    RegistrationResult res;
    for (int dy = minDy; dy <= maxDy; ++dy) {
        for (int dx = minDx; dx <= maxDx; ++dx) {
            if (dx == 0 && dy == 0) continue;
            const uint64_t err = blockError(dx, dy, bestErr);
            if (err < bestErr || (err == bestErr && dx * dx + dy * dy < res.dx * res.dx + res.dy * res.dy)) {
                bestErr = err;
                res.dx = dx;
                res.dy = dy;
            }
        }
    }
    // Do not shift a static scene just to fit a small fluctuation in shot noise.
    if (bestErr * 100 >= staticErr * 99) {
        res.dx = 0;
        res.dy = 0;
    }

    // Reject motion on raw pixels, not the denoised blocks. Alternating noise
    // or a checkerboard can have a perfectly matching block average.
    uint32_t absError = 0;
    for (int y = maxShift; y < height - maxShift; ++y) {
        const auto* a = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
        const auto* b = cand.yPlane + static_cast<size_t>(y + res.dy) * cand.yRowStride;
        for (int x = maxShift; x < width - maxShift; ++x) {
            const int scaled = std::min(255, (b[x + res.dx] * gainFixed + 128) >> 8);
            absError += std::abs(a[x] - scaled);
        }
    }
    res.normalizedMad = static_cast<float>(absError) /
        static_cast<float>((width - 2 * maxShift) * (height - 2 * maxShift));
    return res;
}

constexpr uint16_t kBaseWeight = 256;
constexpr int kMaxFrames = 8;
static_assert(kMaxFrames * kBaseWeight <= UINT16_MAX);
static_assert(kMaxFrames * kBaseWeight * 1020ull <= UINT32_MAX);

struct AlignedInput {
    const YuvFrameView* frame;
    int dx;
    int dy;
    int gainFixed10;
    std::array<uint16_t, 1021> yWeights{};   // 10-bit luma distance
    std::array<uint16_t, 511> uvWeights{};   // |du| + |dv|
};

void prepareInput(AlignedInput& input, const YuvFrameView& frame, const RegistrationResult& reg,
                  float refMean, float candMean) {
    input.frame = &frame;
    input.dx = reg.dx;
    input.dy = reg.dy;
    const float gain = std::clamp((refMean + 2.0f) / (candMean + 2.0f), 0.5f, 2.5f);
    input.gainFixed10 = static_cast<int>(std::lround(gain * 1024.0f)); // 4x * 256

    // Precompute the motion gate once per frame, instead of rounding a floating
    // point weight at every pixel. Entries beyond the cutoffs stay zero.
    const float quality = std::clamp((candMean + 2.0f) / (refMean + 2.0f), 0.35f, 1.0f);
    const auto maxWeight = static_cast<uint16_t>(std::lround(quality * kBaseWeight));
    const float tau = std::clamp(0.25f * refMean + 6.5f, 7.0f, 28.0f);
    const float tauHi = tau * 2.5f;
    for (int d = 0; d < tauHi * 4; ++d) {
        const float t = std::min(1.0f, (tauHi - 0.25f * d) / (tauHi - tau));
        input.yWeights[d] = static_cast<uint16_t>(std::lround(maxWeight * t * t));
    }
    constexpr int kUvTau = 18;
    constexpr int kUvTauHi = 42;
    for (int d = 0; d < kUvTauHi; ++d) {
        const float t = std::min(1.0f, static_cast<float>(kUvTauHi - d) / (kUvTauHi - kUvTau));
        input.uvWeights[d] = static_cast<uint16_t>(std::lround(maxWeight * t));
    }
}

// Process one row at a time: only O(width) scratch sums, and the reference
// contributes everywhere, including outside the valid overlap of a shifted input.
void fuseAligned(const YuvFrameView& ref, const std::vector<AlignedInput>& inputs,
                 int width, int height, std::vector<uint16_t>& y10,
                 std::vector<uint8_t>& uFused, std::vector<uint8_t>& vFused) {
    const int uvW = (width + 1) / 2;
    const int uvH = (height + 1) / 2;
    std::vector<uint32_t> ySum(width), uSum(uvW), vSum(uvW);
    std::vector<uint16_t> weights(width);
    VectorScrubGuard<uint32_t> yGuard{ySum}, uGuard{uSum}, vGuard{vSum};
    VectorScrubGuard<uint16_t> weightsGuard{weights};

    for (int y = 0; y < height; ++y) {
        const auto* refRow = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
        for (int x = 0; x < width; ++x) {
            ySum[x] = (refRow[x] << 2) * kBaseWeight;
            weights[x] = kBaseWeight;
        }
        for (const auto& input : inputs) {
            const int sy = y + input.dy;
            if (sy < 0 || sy >= height) continue;
            const auto& cand = *input.frame;
            const auto* row = cand.yPlane + static_cast<size_t>(sy) * cand.yRowStride;
            const int end = std::min(width, width - input.dx);
            for (int x = std::max(0, -input.dx); x < end; ++x) {
                const int scaled = std::min(1020, (row[x + input.dx] * input.gainFixed10 + 128) >> 8);
                const uint16_t w = input.yWeights[std::abs(scaled - (refRow[x] << 2))];
                ySum[x] += scaled * w;
                weights[x] += w;
            }
        }
        auto* dst = y10.data() + static_cast<size_t>(y) * width;
        for (int x = 0; x < width; ++x) {
            dst[x] = static_cast<uint16_t>((ySum[x] + weights[x] / 2) / weights[x]);
        }
    }
    for (int y = 0; y < uvH; ++y) {
        const size_t refRow = static_cast<size_t>(y) * ref.uvRowStride;
        for (int x = 0; x < uvW; ++x) {
            const size_t off = refRow + static_cast<size_t>(x) * ref.uvPixelStride;
            uSum[x] = ref.uPlane[off] * kBaseWeight;
            vSum[x] = ref.vPlane[off] * kBaseWeight;
            weights[x] = kBaseWeight;
        }
        for (const auto& input : inputs) {
            const int sy = y + input.dy / 2;
            if (sy < 0 || sy >= uvH) continue;
            const auto& cand = *input.frame;
            const size_t row = static_cast<size_t>(sy) * cand.uvRowStride;
            const int dx = input.dx / 2;
            const int end = std::min(uvW, uvW - dx);
            for (int x = std::max(0, -dx); x < end; ++x) {
                const size_t refOff = refRow + static_cast<size_t>(x) * ref.uvPixelStride;
                const size_t off = row + static_cast<size_t>(x + dx) * cand.uvPixelStride;
                const int u = cand.uPlane[off];
                const int v = cand.vPlane[off];
                const int dist = std::abs(u - ref.uPlane[refOff]) + std::abs(v - ref.vPlane[refOff]);
                const uint16_t w = input.uvWeights[dist];
                uSum[x] += u * w;
                vSum[x] += v * w;
                weights[x] += w;
            }
        }
        const size_t dst = static_cast<size_t>(y) * uvW;
        for (int x = 0; x < uvW; ++x) {
            uFused[dst + x] = static_cast<uint8_t>((uSum[x] + weights[x] / 2) / weights[x]);
            vFused[dst + x] = static_cast<uint8_t>((vSum[x] + weights[x] / 2) / weights[x]);
        }
    }
}

struct OwnedYuvFrame {
    std::vector<uint8_t> y;
    std::vector<uint8_t> u;
    std::vector<uint8_t> v;
    VectorScrubGuard<uint8_t> yGuard{y};
    VectorScrubGuard<uint8_t> uGuard{u};
    VectorScrubGuard<uint8_t> vGuard{v};
    int width = 0;
    int height = 0;
    int uvWidth = 0;
    int uvHeight = 0;

    OwnedYuvFrame() = default;
    OwnedYuvFrame(const OwnedYuvFrame&) = delete;
    OwnedYuvFrame& operator=(const OwnedYuvFrame&) = delete;

    void scrub() noexcept {
        if (!y.empty()) secureZero(y.data(), y.size());
        if (!u.empty()) secureZero(u.data(), u.size());
        if (!v.empty()) secureZero(v.data(), v.size());
    }

    YuvFrameView view() const {
        return YuvFrameView{
            y.data(), y.size(),
            u.data(), u.size(),
            v.data(), v.size(),
            width, uvWidth, 1
        };
    }
};

void downsampleBox2x(const YuvFrameView& src, int srcW, int srcH, OwnedYuvFrame& dst) {
    const int dstW = srcW / 2;
    const int dstH = srcH / 2;
    const int srcUvW = (srcW + 1) / 2;
    const int srcUvH = (srcH + 1) / 2;
    const int dstUvW = (dstW + 1) / 2;
    const int dstUvH = (dstH + 1) / 2;

    // An equal-sized workspace is fully overwritten below without any
    // allocation. Wipe prior contents before any resize could release them.
    if (dst.width != dstW || dst.height != dstH) dst.scrub();
    dst.width = dstW;
    dst.height = dstH;
    dst.uvWidth = dstUvW;
    dst.uvHeight = dstUvH;
    dst.y.resize(static_cast<size_t>(dstW) * dstH);
    dst.u.resize(static_cast<size_t>(dstUvW) * dstUvH);
    dst.v.resize(static_cast<size_t>(dstUvW) * dstUvH);

    for (int dy = 0; dy < dstH; ++dy) {
        const uint8_t* r0 = src.yPlane + static_cast<size_t>(dy * 2) * src.yRowStride;
        const uint8_t* r1 = r0 + src.yRowStride;
        uint8_t* outRow = dst.y.data() + static_cast<size_t>(dy) * dstW;
        for (int dx = 0; dx < dstW; ++dx) {
            const int sx = dx * 2;
            outRow[dx] = static_cast<uint8_t>((r0[sx] + r0[sx + 1] + r1[sx] + r1[sx + 1] + 2) >> 2);
        }
    }

    for (int cy = 0; cy < dstUvH; ++cy) {
        const int sy0 = std::min(cy * 2, srcUvH - 1);
        const int sy1 = std::min(cy * 2 + 1, srcUvH - 1);
        const size_t r0 = static_cast<size_t>(sy0) * src.uvRowStride;
        const size_t r1 = static_cast<size_t>(sy1) * src.uvRowStride;
        uint8_t* outU = dst.u.data() + static_cast<size_t>(cy) * dstUvW;
        uint8_t* outV = dst.v.data() + static_cast<size_t>(cy) * dstUvW;
        for (int cx = 0; cx < dstUvW; ++cx) {
            const size_t sx0 = static_cast<size_t>(std::min(cx * 2, srcUvW - 1)) * src.uvPixelStride;
            const size_t sx1 = static_cast<size_t>(std::min(cx * 2 + 1, srcUvW - 1)) * src.uvPixelStride;
            const int uSum = src.uPlane[r0 + sx0] + src.uPlane[r0 + sx1] +
                             src.uPlane[r1 + sx0] + src.uPlane[r1 + sx1];
            const int vSum = src.vPlane[r0 + sx0] + src.vPlane[r0 + sx1] +
                             src.vPlane[r1 + sx0] + src.vPlane[r1 + sx1];
            outU[cx] = static_cast<uint8_t>((uSum + 2) >> 2);
            outV[cx] = static_cast<uint8_t>((vSum + 2) >> 2);
        }
    }
}

struct LitForeground {
    bool midtonePresent = false;
    bool brightFacePresent = false;
};

// Detect textured lit subjects (midtone screen-lit faces in [96, 180) or close-up
// bright-screen faces occupying >= 8% in [180, 240]) before spatial smoothing, while
// rejecting flat lamp patches and small (< 8%) bright bulbs.
LitForeground assessLitForeground(const std::vector<uint16_t>& y10, int width, int height) {
    constexpr int kMidLo = 96, kMidHi = 180;
    constexpr int kBrightLo = 180, kBrightHi = 240;
    std::array<int, kMidHi - kMidLo> midHist{};
    std::array<int, kBrightHi - kBrightLo + 1> brightHist{};
    TableScrubGuard<decltype(midHist)> midGuard{midHist};
    TableScrubGuard<decltype(brightHist)> brightGuard{brightHist};

    int samples = 0, dark = 0, midCount = 0, brightCount = 0;
    const int step = std::max(1, std::max(width, height) / 64);
    for (int y = 0; y < height; y += step) {
        const auto* row = y10.data() + static_cast<size_t>(y) * width;
        for (int x = 0; x < width; x += step) {
            const int value = row[x] >> 2;
            ++samples;
            if (value < 45) ++dark;
            if (value >= kMidLo && value < kMidHi) {
                ++midHist[static_cast<size_t>(value - kMidLo)];
                ++midCount;
            } else if (value >= kBrightLo && value <= kBrightHi) {
                ++brightHist[static_cast<size_t>(value - kBrightLo)];
                ++brightCount;
            }
        }
    }
    if (samples == 0 || dark * 2 < samples) return {};

    auto trimmedSpread = [](const auto& hist, int count) -> int {
        int lo = 0;
        int hi = static_cast<int>(hist.size()) - 1;
        for (int trim = count / 10; lo < hi && (trim -= hist[static_cast<size_t>(lo)]) >= 0; ) ++lo;
        for (int trim = count / 10; hi > lo && (trim -= hist[static_cast<size_t>(hi)]) >= 0; ) --hi;
        return hi - lo;
    };

    LitForeground res;
    if (midCount > samples / 50 && trimmedSpread(midHist, midCount) >= 10) {
        res.midtonePresent = true;
    }
    if (brightCount * 100 >= samples * 8 && trimmedSpread(brightHist, brightCount) >= 10) {
        res.brightFacePresent = true;
    }
    return res;
}

// Estimates global residual 8-bit luma noise sigma on the 10-bit fused frame via
// 2x2 diagonal residuals |a + d - b - c| (cancels linear shading slopes).
// Excludes near-saturated highlights (>= 245) and trims the top 15% tail to resist
// sharp edges and fine facial corners.
float estimateResidualNoise8Bit(const std::vector<uint16_t>& y10, int width, int height) {
    if (width < 2 || height < 2) return 0.0f;
    std::array<int, 256> diagHist{};
    TableScrubGuard<decltype(diagHist)> histGuard{diagHist};
    const int step = std::max(1, std::max(width, height) / 64);
    int samples = 0;
    for (int y = 0; y + 1 < height; y += step) {
        const uint16_t* r0 = y10.data() + static_cast<size_t>(y) * width;
        const uint16_t* r1 = r0 + width;
        for (int x = 0; x + 1 < width; x += step) {
            const int a = r0[x];
            const int b = r0[x + 1];
            const int c = r1[x];
            const int d = r1[x + 1];
            if (a >= 245 * 4 || b >= 245 * 4 || c >= 245 * 4 || d >= 245 * 4) continue;
            const int diag = std::min(255, std::abs(a + d - b - c));
            ++diagHist[static_cast<size_t>(diag)];
            ++samples;
        }
    }
    if (samples == 0) return 0.0f;
    // Keep the lowest 85% residuals to reject strong edges/corners.
    // For i.i.d. Gaussian noise with 8-bit sigma (10-bit sigma_10 = 4 * sigma):
    //   E[|a + d - b - c|] = 8 * sqrt(2/pi) * sigma ≈ 6.383 * sigma
    //   E[|a + d - b - c| | <= q_0.85] ≈ 4.845 * sigma
    const int keep = std::max(1, (samples * 85 + 50) / 100);
    int remaining = keep;
    uint64_t diagSum = 0;
    for (int v = 0; v < 256 && remaining > 0; ++v) {
        const int take = std::min(remaining, diagHist[static_cast<size_t>(v)]);
        diagSum += static_cast<uint64_t>(take) * static_cast<uint64_t>(v);
        remaining -= take;
    }
    return static_cast<float>(diagSum) / (static_cast<float>(keep) * 4.845f);
}

template <int Kernel, uint32_t Divisor>
inline void horizontalSum(const uint32_t* columns, uint16_t* row, int width) {
    constexpr int radius = Kernel / 2;
    uint32_t sum = (radius + 1) * columns[0];
    for (int x = 1; x <= radius; ++x) sum += columns[x];
    for (int x = 0; x < width; ++x) {
        row[x] = static_cast<uint16_t>((sum + Divisor / 2) / Divisor);
        sum -= columns[std::max(x - radius, 0)];
        sum += columns[std::min(x + radius + 1, width - 1)];
    }
}

// Keep the first pass unnormalised so 10-bit differences survive both
// filters. The second pass trails the first by one radius, allowing the
// source pixels to be overwritten immediately after their final use.
template <int Kernel>
void denoiseLuma(std::vector<uint16_t>& pixels, int width, int height) {
    constexpr int radius = Kernel / 2;
    if (width <= radius || height <= radius) return;
    constexpr uint32_t area = Kernel * Kernel;
    constexpr uint32_t divisor = area * area;
    static_assert((Kernel % 2) == 1 && 1020u * area <= UINT16_MAX);
    static_assert(1020ull * divisor + divisor / 2 <= UINT32_MAX);
    std::vector<uint16_t> ring(static_cast<size_t>(width) * Kernel);
    std::vector<uint32_t> columns(static_cast<size_t>(width) * 2);
    VectorScrubGuard<uint16_t> ringGuard{ring};
    VectorScrubGuard<uint32_t> columnsGuard{columns};
    auto* first = columns.data();
    auto* second = first + width;

    const auto row = [&](int y) { return pixels.data() + static_cast<size_t>(y) * width; };
    for (int dy = -radius; dy <= radius; ++dy) {
        const auto* src = row(std::max(dy, 0));
        for (int x = 0; x < width; ++x) first[x] += src[x];
    }

    const auto filtered = [&](int y) {
        return ring.data() + static_cast<size_t>(y % Kernel) * width;
    };
    for (int y = 0; y < height + radius; ++y) {
        // The first and last intermediate rows extend past the image edge.
        auto* mid = filtered(std::min(y, height - 1));
        if (y < height) horizontalSum<Kernel, 1>(first, mid, width);
        if (y == 0) {
            for (int x = 0; x < width; ++x) second[x] = (radius + 1) * mid[x];
        } else {
            for (int x = 0; x < width; ++x) second[x] += mid[x];
        }

        // Retire the original row before writing the second pass in place.
        if (y + 1 < height) {
            const auto* leaving = row(std::max(0, y - radius));
            const auto* entering = row(std::min(height - 1, y + radius + 1));
            for (int x = 0; x < width; ++x) first[x] = first[x] - leaving[x] + entering[x];
        }
        if (y < radius) continue;
        horizontalSum<Kernel, divisor>(second, row(y - radius), width);
        if (y + 1 == height + radius) break;
        const auto* leaving = filtered(std::max(0, y - 2 * radius));
        for (int x = 0; x < width; ++x) second[x] -= leaving[x];
    }
}

void smoothChroma3x3(const std::vector<uint8_t>& src, std::vector<uint8_t>& dst, int w, int h) {
    // The caller provides pre-sized planes (at least 16x16 after subsampling).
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
    if (!frames || numFrames <= 0 || numFrames > kMaxFrames || width < 32 || height < 32 ||
        width > 4096 || height > 4096) {
        return out;
    }

    std::array<YuvFrameView, kMaxFrames> workViews{};
    size_t validCount = 0;
    for (int i = 0; i < numFrames; ++i) {
        if (isValidYuvView(frames[i], width, height)) {
            workViews[validCount++] = frames[i];
        }
    }
    if (!validCount) return out;

    // Pre-downsample high-resolution bursts (e.g. 640x480 / 1280x720) via 2x2 box passes
    // so registration, 10-bit fusion, denoising, and tone mapping operate on compact frames.
    int workW = width;
    int workH = height;
    int downsamplePasses = 0;
    while (std::max(workW, workH) > 384 && workW >= 64 && workH >= 64) {
        workW /= 2;
        workH /= 2;
        ++downsamplePasses;
    }

    std::array<OwnedYuvFrame, kMaxFrames> downsampledFrames;
    if (downsamplePasses > 0) {
        // Keep the two largest workspaces shared across a burst. Reusing a
        // final vector for e.g. 1920x1080 -> 960x540 -> 480x270 -> 240x135
        // would retain a 960x540 capacity in *every* burst frame. With just
        // one input, keep alternating with its output to avoid a third buffer.
        std::array<OwnedYuvFrame, 2> scratch;
        for (size_t i = 0; i < validCount; ++i) {
            int curW = width;
            int curH = height;
            YuvFrameView curView = workViews[i];
            for (int p = 0; p < downsamplePasses; ++p) {
                const int remaining = downsamplePasses - p;
                const bool useOutput = remaining == 1 || (validCount == 1 && remaining % 2 == 1);
                auto& target = useOutput ? downsampledFrames[i] : scratch[p % 2];
                downsampleBox2x(curView, curW, curH, target);
                curW = target.width;
                curH = target.height;
                curView = target.view();
            }
            workViews[i] = downsampledFrames[i].view();
        }
        width = workW;
        height = workH;
    }

    std::array<float, kMaxFrames> means{};
    for (size_t i = 0; i < validCount; ++i) {
        means[i] = computeMeanLuma(workViews[i], width, height);
    }

    // Choose the latest settled frame within 1.5 levels of the brightest
    // remaining reference. Pairwise "near ties" are not a strict sort order.
    std::array<bool, kMaxFrames> tried{};
    const auto nextReference = [&]() {
        float peak = 0;
        for (size_t i = 0; i < validCount; ++i) {
            if (!tried[i]) peak = std::max(peak, means[i]);
        }
        int picked = 0;
        for (size_t i = 0; i < validCount; ++i) {
            if (!tried[i] && means[i] >= peak - 1.5f) picked = static_cast<int>(i);
        }
        tried[picked] = true;
        return picked;
    };

    struct RefPlan {
        int pos = 0;
        int aligned = 1;
        std::array<RegistrationResult, kMaxFrames> regs{};
        std::array<bool, kMaxFrames> accepted{};
    };

    std::array<std::vector<uint16_t>, kMaxFrames> thumbs;
    struct ThumbsScrubGuard {
        std::array<std::vector<uint16_t>, kMaxFrames>& arr;
        ~ThumbsScrubGuard() {
            for (auto& v : arr) {
                if (!v.empty()) secureZero(v.data(), v.size() * sizeof(uint16_t));
            }
        }
    } thumbsGuard{thumbs};
    int thumbW = 0;
    int thumbH = 0;
    if (validCount >= 2 && width / 4 >= 12 && height / 4 >= 12) {
        for (size_t i = 0; i < validCount; ++i) {
            buildBoxThumbnail4x(workViews[i], width, height, thumbs[i], thumbW, thumbH);
        }
    }

    auto evaluateReference = [&](int candPos) -> RefPlan {
        RefPlan plan;
        plan.pos = candPos;
        plan.accepted[static_cast<size_t>(candPos)] = true;

        const YuvFrameView& candRef = workViews[static_cast<size_t>(candPos)];
        const float candRefMean = means[static_cast<size_t>(candPos)];
        const auto& refThumb = thumbs[static_cast<size_t>(candPos)];

        const float shakeRejectMad = std::clamp(0.42f * candRefMean + 8.0f, 10.0f, 28.0f);
        for (size_t i = 0; i < validCount; ++i) {
            if (static_cast<int>(i) == candPos) continue;
            const YuvFrameView& cand = workViews[i];
            const float gain = std::clamp((candRefMean + 2.0f) / (means[i] + 2.0f), 0.5f, 2.5f);
            const RegistrationResult reg = estimateTranslationShift(
                candRef, refThumb, thumbs[i], thumbW, thumbH, cand, width, height, gain
            );
            plan.regs[i] = reg;
            if (reg.normalizedMad <= shakeRejectMad) {
                plan.accepted[i] = true;
                ++plan.aligned;
            }
        }
        return plan;
    };

    RefPlan chosenPlan;
    if (validCount >= 2) {
        chosenPlan = evaluateReference(nextReference());
        if (chosenPlan.aligned == 1 && validCount >= 3) {
            for (int k = 0; k < 2; ++k) {
                const RefPlan alt = evaluateReference(nextReference());
                if (alt.aligned > chosenPlan.aligned) chosenPlan = alt;
                if (chosenPlan.aligned >= static_cast<int>(validCount) - 1) break;
            }
        }
    }
    const int bestPos = chosenPlan.pos;
    const float refMean = means[static_cast<size_t>(bestPos)];
    const YuvFrameView& ref = workViews[static_cast<size_t>(bestPos)];

    const size_t pixelCount = static_cast<size_t>(width) * height;
    const int uvW = (width + 1) / 2;
    const int uvH = (height + 1) / 2;
    const size_t uvCount = static_cast<size_t>(uvW) * uvH;

    // Motion-gated 10-bit Y and 8-bit UV accumulation using the winning registration plan.
    std::vector<uint16_t> y10(pixelCount, 0);
    std::vector<uint8_t> uFused(uvCount, 128);
    std::vector<uint8_t> vFused(uvCount, 128);
    VectorScrubGuard<uint16_t> y10Guard{y10};
    VectorScrubGuard<uint8_t> uFusedGuard{uFused};
    VectorScrubGuard<uint8_t> vFusedGuard{vFused};

    const int alignedCount = chosenPlan.aligned;
    const int droppedCount = static_cast<int>(validCount) - alignedCount;

    if (alignedCount == 1) {
        for (int y = 0; y < height; ++y) {
            const uint8_t* srcRow = ref.yPlane + static_cast<size_t>(y) * ref.yRowStride;
            uint16_t* dstRow = y10.data() + static_cast<size_t>(y) * width;
            for (int x = 0; x < width; ++x) {
                dstRow[x] = static_cast<uint16_t>(static_cast<int>(srcRow[x]) << 2);
            }
        }
        for (int cy = 0; cy < uvH; ++cy) {
            const size_t rowOff = static_cast<size_t>(cy) * ref.uvRowStride;
            if (ref.uvPixelStride == 1) {
                std::memcpy(uFused.data() + static_cast<size_t>(cy) * uvW, ref.uPlane + rowOff, uvW);
                std::memcpy(vFused.data() + static_cast<size_t>(cy) * uvW, ref.vPlane + rowOff, uvW);
                continue;
            }
            for (int cx = 0; cx < uvW; ++cx) {
                const size_t off = rowOff + static_cast<size_t>(cx) * ref.uvPixelStride;
                uFused[static_cast<size_t>(cy) * uvW + cx] = ref.uPlane[off];
                vFused[static_cast<size_t>(cy) * uvW + cx] = ref.vPlane[off];
            }
        }
    } else {
        std::vector<AlignedInput> inputs(static_cast<size_t>(alignedCount - 1));
        VectorScrubGuard<AlignedInput> inputsGuard{inputs};
        size_t index = 0;
        for (size_t i = 0; i < validCount; ++i) {
            if (static_cast<int>(i) == bestPos || !chosenPlan.accepted[i]) continue;
            prepareInput(inputs[index++], workViews[i], chosenPlan.regs[i], refMean, means[i]);
        }
        fuseAligned(ref, inputs, width, height, y10, uFused, vFused);
    }

    // Assess lit foreground texture and true residual shot noise before spatial filtering.
    const auto litFg = assessLitForeground(y10, width, height);
    const float noiseEst = estimateResidualNoise8Bit(y10, width, height);
    if (noiseEst < 2.2f) {
        denoiseLuma<3>(y10, width, height);
    } else if (alignedCount >= 3 || noiseEst < 4.0f) {
        denoiseLuma<5>(y10, width, height);
    } else {
        denoiseLuma<7>(y10, width, height);
    }
    const auto& yDenoised = y10;

    // Measure the shadow range after smoothing, before reducing Y to 8 bits.
    // Preserve the existing backlight gate: p96 >= 180 and median < 45.
    std::array<int, 1021> hist10{};
    TableScrubGuard<decltype(hist10)> histGuard{hist10};
    for (const uint16_t value : yDenoised) ++hist10[value];
    int darkCount = 0;
    int brightCount = 0;
    for (int v = 0; v < 45 * 4; ++v) darkCount += hist10[v];
    for (int v = 180 * 4; v <= 1020; ++v) brightCount += hist10[v];
    const bool darkMedian = darkCount >= static_cast<int>(pixelCount / 2);
    const bool isBimodalBacklight = darkMedian && brightCount > static_cast<int>(pixelCount / 25);

    // In predominantly dark scenes, keep small bulbs and windows out of the p02..p98
    // estimate while preserving screen-lit midtones and close-up bright-screen faces.
    // Non-dark rooms always retain the full [0, 1020] range.
    int shadowEnd = 1020;
    if (darkMedian) {
        if (litFg.brightFacePresent) {
            shadowEnd = 240 * 4;
        } else if (litFg.midtonePresent) {
            shadowEnd = 180 * 4 - 1;
        } else {
            shadowEnd = 96 * 4 - 1;
        }
    }
    int shadowCount = 0;
    for (int v = 0; v <= shadowEnd; ++v) shadowCount += hist10[v];
    const int trim = std::max(1, shadowCount / 50);
    int shadowLo = 0;
    int shadowHi = shadowEnd;
    int left = trim;
    int right = trim;
    while (shadowLo < shadowEnd && (left -= hist10[shadowLo]) > 0) ++shadowLo;
    while (shadowHi > 0 && (right -= hist10[shadowHi]) > 0) --shadowHi;
    const int span = std::max(40, shadowHi - shadowLo);

    // Keep pure linear mapping for normal dark rooms (span <= 96*4) and non-dark rooms.
    // When lit midtones / bright-screen faces / soft halos widen a dark room's span,
    // smoothly engage a concave-upward physical rational curve f(t) = 12 + 224*(1+k)*t/(1+k*t)
    // in Q4 fixed-point (k = kNum / 16) so dark faces are lifted rather than crushed, while
    // screen-lit facial gradation stays cleanly separated.
    int kNum = 0;
    if (darkMedian && span > 96 * 4) {
        const int over = span - 96 * 4;
        kNum = std::min(22, (over * 20 + 64) / 128);
    }
    const int shoulderStart = std::min(1020, shadowLo + span);
    const int64_t shoulderKnee = std::max<int64_t>(128, (1020 - shoulderStart) / 3);

    std::array<uint8_t, 1021> baseLut{};
    TableScrubGuard<decltype(baseLut)> baseGuard{baseLut};
    for (int v = 0; v <= 1020; ++v) {
        const int level = std::max(v - shadowLo, 0);
        if (level <= span) {
            if (kNum == 0) {
                baseLut[v] = static_cast<uint8_t>(12 + (224 * level + span / 2) / span);
            } else {
                const int64_t num = 224LL * (16 + kNum) * level;
                const int64_t denom = 16LL * span + static_cast<int64_t>(kNum) * level;
                baseLut[v] = static_cast<uint8_t>(12 + (num + denom / 2) / denom);
            }
        } else {
            // Smooth rational highlight shoulder into [236, 250] — zero hard clip cliff.
            const int64_t excess = level - span;
            const int64_t denom = excess + shoulderKnee;
            baseLut[v] = static_cast<uint8_t>(236 + (14LL * excess + denom / 2) / denom);
        }
    }

    // Allocate everything before writing pixels to the returned planes. The
    // caller owns these planes only after a successful return.
    struct TileBlendX { int left, right, weight; };
    std::vector<TileBlendX> xBlends(isBimodalBacklight ? width : 0);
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

    for (size_t i = 0; i < pixelCount; ++i) {
        out.yPlane[i] = baseLut[yDenoised[i]];
    }
    if (isBimodalBacklight) {
        // All tile maps are built before applying them, so the second pass
        // can safely update each output pixel in place.
        constexpr int kTilesX = 4;
        constexpr int kTilesY = 4;
        uint8_t tileLuts[kTilesY][kTilesX][256];
        TableScrubGuard<decltype(tileLuts)> tileGuard{tileLuts};

        for (int ty = 0; ty < kTilesY; ++ty) {
            const int y0 = (ty * height) / kTilesY;
            const int y1 = ((ty + 1) * height) / kTilesY;
            for (int tx = 0; tx < kTilesX; ++tx) {
                const int x0 = (tx * width) / kTilesX;
                const int x1 = ((tx + 1) * width) / kTilesX;
                const int tilePixels = std::max(1, (x1 - x0) * (y1 - y0));

                std::array<int, 256> tileHist{};
                std::array<int, 256> rawTileHist{};
                TableScrubGuard<decltype(tileHist)> tileHistGuard{tileHist};
                TableScrubGuard<decltype(rawTileHist)> rawTileHistGuard{rawTileHist};
                for (int y = y0; y < y1; ++y) {
                    const size_t rowBase = static_cast<size_t>(y) * width;
                    for (int x = x0; x < x1; ++x) {
                        tileHist[out.yPlane[rowBase + x]]++;
                        rawTileHist[yDenoised[rowBase + x] >> 2]++;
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

        for (int x = 0; x < width; ++x) {
            const float fx = (static_cast<float>(x) + 0.5f) * static_cast<float>(kTilesX) / static_cast<float>(width) - 0.5f;
            const float clampedFx = std::clamp(fx, 0.0f, static_cast<float>(kTilesX - 1));
            const int i0 = static_cast<int>(clampedFx);
            const int i1 = std::min(kTilesX - 1, i0 + 1);
            xBlends[x] = {i0, i1, static_cast<int>(std::lround((clampedFx - static_cast<float>(i0)) * 256.0f))};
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
                const uint8_t v = out.yPlane[rowBase + x];
                const auto [tx0, tx1, wx] = xBlends[x];
                const int invWx = 256 - wx;

                const int top = tileLuts[ty0][tx0][v] * invWx + tileLuts[ty0][tx1][v] * wx;
                const int bot = tileLuts[ty1][tx0][v] * invWx + tileLuts[ty1][tx1][v] * wx;
                const int val = (top * invWy + bot * wy + 32768) >> 16;
                out.yPlane[rowBase + x] = clampByte(val);
            }
        }
    }

    // Chroma smoothing and gain adjustment can share the output planes.
    smoothChroma3x3(uFused, out.uPlane, uvW, uvH);
    smoothChroma3x3(vFused, out.vPlane, uvW, uvH);
    // Outside local equalization, chroma gain is a pure function of
    // the filtered 10-bit Y value. Tabulate once per frame.
    // On high-ISO dark bedroom scenes (darkMedian && refMean < 32), cap chroma instead
    // of amplifying CMOS purple dark-current shift up to 1.35x across facial pixels.
    const float darkChromaCap = (darkMedian && refMean < 32.0f)
        ? std::clamp(0.24f + (refMean - 10.0f) * (0.76f / 22.0f), 0.24f, 1.0f)
        : 1.0f;
    const auto gainFor = [darkChromaCap](int yIn, int yOut) {
        if (yIn <= 8) return 0.0f;
        const float rawGain = (yIn < 24)
            ? (static_cast<float>(yIn - 8) / 16.0f) * 0.75f
            : std::clamp(0.75f + 0.25f * std::sqrt(
                static_cast<float>(yOut + 4) / static_cast<float>(yIn + 4)), 0.75f, 1.35f);
        return std::min(rawGain, darkChromaCap);
    };
    std::array<float, 1021> gains;
    TableScrubGuard<decltype(gains)> gainGuard{gains};
    if (!isBimodalBacklight) {
        for (int v = 0; v <= 1020; ++v) gains[v] = gainFor(v >> 2, baseLut[v]);
    }
    for (int cy = 0; cy < uvH; ++cy) {
        const size_t yRowBase = static_cast<size_t>(cy * 2) * width;
        const size_t uvRowBase = static_cast<size_t>(cy) * uvW;
        for (int cx = 0; cx < uvW; ++cx) {
            const size_t i = yRowBase + 2 * cx;
            const int raw = yDenoised[i];
            const float chromaGain = isBimodalBacklight ? gainFor(raw >> 2, out.yPlane[i]) : gains[raw];
            const int du = static_cast<int>(out.uPlane[uvRowBase + cx]) - 128;
            const int dv = static_cast<int>(out.vPlane[uvRowBase + cx]) - 128;
            out.uPlane[uvRowBase + cx] = clampByte(128 + static_cast<int>(std::lround(du * chromaGain)));
            out.vPlane[uvRowBase + cx] = clampByte(128 + static_cast<int>(std::lround(dv * chromaGain)));
        }
    }

    return out;
}

} // namespace rotateyes

