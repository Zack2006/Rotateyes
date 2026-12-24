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
    bool emitRgba,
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
    std::vector<Offsets> columns(dstW);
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

    if (emitRgba) {
        const size_t pixelCount = static_cast<size_t>(out.dstWidth) * out.dstHeight;
        out.rgba.resize(pixelCount * 4);
        for (size_t i = 0; i < pixelCount; ++i) {
            out.rgba[i * 4 + 0] = out.bgr[i * 3 + 2]; // R
            out.rgba[i * 4 + 1] = out.bgr[i * 3 + 1]; // G
            out.rgba[i * 4 + 2] = out.bgr[i * 3 + 0]; // B
            out.rgba[i * 4 + 3] = 255;                // A
        }
    }

    return out;
}

} // namespace rotateyes
