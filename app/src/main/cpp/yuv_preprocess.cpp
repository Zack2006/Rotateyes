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

void applyLowLightBoostBgr(uint8_t* bgr, int width, int height) {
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
    const float denom = static_cast<float>(std::max(pHigh - pLow, 28));
    constexpr float kGamma = 0.52f;

    std::array<uint8_t, 256> lut{};
    for (int v = 0; v < 256; ++v) {
        float norm = (static_cast<float>(v - pLow)) / denom;
        norm = std::clamp(norm, 0.0f, 1.0f);
        const float lifted = std::pow(norm, kGamma);
        lut[v] = clampByte(static_cast<int>(lifted * 255.0f + 0.5f));
    }

    const int totalBytes = pixelCount * 3;
    for (int i = 0; i < totalBytes; ++i) {
        bgr[i] = lut[bgr[i]];
    }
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
    bool emitRgba
) {
    PreprocessedFrame out;
    if (!yPlane || !uPlane || !vPlane || srcWidth <= 0 || srcHeight <= 0) {
        return out;
    }

    const int rot = normalizeRotation(cwRotateDeg);
    const int rotSrcW = (rot == 90 || rot == 270) ? srcHeight : srcWidth;
    const int rotSrcH = (rot == 90 || rot == 270) ? srcWidth : srcHeight;

    int dstW = rotSrcW;
    int dstH = rotSrcH;
    const int longEdge = std::max(rotSrcW, rotSrcH);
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

    for (int dy = 0; dy < dstH; ++dy) {
        const int ry = std::min(rotSrcH - 1, static_cast<int>((dy + 0.5f) * scaleY));
        uint8_t* dstRow = out.bgr.data() + static_cast<size_t>(dy) * dstW * 3;

        for (int dx = 0; dx < dstW; ++dx) {
            const int rx = std::min(rotSrcW - 1, static_cast<int>((dx + 0.5f) * scaleX));

            int sx = rx;
            int sy = ry;
            switch (rot) {
                case 90:
                    sx = ry;
                    sy = srcHeight - 1 - rx;
                    break;
                case 180:
                    sx = srcWidth - 1 - rx;
                    sy = srcHeight - 1 - ry;
                    break;
                case 270:
                    sx = srcWidth - 1 - ry;
                    sy = rx;
                    break;
                default:
                    break;
            }

            sx = std::clamp(sx, 0, srcWidth - 1);
            sy = std::clamp(sy, 0, srcHeight - 1);

            const size_t yIdx = static_cast<size_t>(sy) * yRowStride + sx;
            const size_t uvIdx = static_cast<size_t>(sy >> 1) * uvRowStride + static_cast<size_t>(sx >> 1) * uvPixelStride;

            const int yVal = (yIdx < ySize) ? static_cast<int>(yPlane[yIdx]) : 0;
            const int uVal = (uvIdx < uSize) ? static_cast<int>(uPlane[uvIdx]) - 128 : 0;
            const int vVal = (uvIdx < vSize) ? static_cast<int>(vPlane[uvIdx]) - 128 : 0;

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
        applyLowLightBoostBgr(out.bgr.data(), dstW, dstH);
    }

    if (emitRgba) {
        const size_t pixelCount = static_cast<size_t>(dstW) * dstH;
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
