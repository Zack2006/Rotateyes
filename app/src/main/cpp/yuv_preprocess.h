#pragma once

#include <cstdint>
#include <vector>

namespace rotateyes {

struct PreprocessedFrame {
    std::vector<uint8_t> bgr;   // Packed BGR uint8 [dstW * dstH * 3]
    std::vector<uint8_t> rgba;  // Optional packed RGBA uint8 [dstW * dstH * 4] for debug overlay
    int dstWidth = 0;
    int dstHeight = 0;
    float meanLuma = 0.0f;
};

/**
 * Single-pass YUV_420_888 -> rotated, downsampled BGR uint8 conversion with optional
 * robust percentile + gamma low-light contrast enhancement.
 *
 * cwRotateDeg must be one of {0, 90, 180, 270}.
 */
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
    bool expandPartialFaceCanvas = false
);

/**
 * Applies adaptive low-light percentile stretch + gamma lift in-place on packed BGR pixels.
 */
void applyLowLightBoostBgr(uint8_t* bgr, int width, int height, bool aggressive = false);

} // namespace rotateyes
