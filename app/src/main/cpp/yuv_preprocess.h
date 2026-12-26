// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#pragma once

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <vector>

namespace rotateyes {

/**
 * Compiler-barrier memory scrub (API 29+ safe; avoids dead-store elimination on Clang/GCC).
 */
inline void secureZero(void* ptr, std::size_t len) noexcept {
    if (!ptr || len == 0) return;
    std::memset(ptr, 0, len);
#if defined(__GNUC__) || defined(__clang__)
    asm volatile("" : : "r"(ptr) : "memory");
#endif
}

struct PreprocessedFrame {
    std::vector<uint8_t> bgr;   // Packed BGR uint8 [dstW * dstH * 3]
    int dstWidth = 0;
    int dstHeight = 0;
    float meanLuma = 0.0f;
};

/**
 * Canvas padding strategy for edge-cropped faces:
 * - None: raw rotated & scaled frame.
 * - NeutralBorder: smooth edge-to-border-mean fade on all 4 sides with ZERO mirroring;
 *   recovers top-cropped (missing forehead) and bottom-cropped (missing chin) faces without
 *   ever fabricating 90°/270° mirrored artifacts.
 * - MirrorSides: horizontal BORDER_REFLECT_101 + black vertical border for last-resort
 *   left/right vertical-split half-face recovery.
 */
enum class CanvasExpandMode : int {
    None = 0,
    NeutralBorder = 1,
    MirrorSides = 2
};

/**
 * Single-pass YUV_420_888 -> rotated, downsampled BGR uint8 conversion with optional
 * robust percentile + gamma low-light contrast enhancement and canvas expansion.
 *
 * cwRotateDeg must be one of {0, 90, 180, 270}.
 */
PreprocessedFrame preprocessYuvToRotatedBgr(
    const uint8_t* yPlane,
    std::size_t ySize,
    const uint8_t* uPlane,
    std::size_t uSize,
    const uint8_t* vPlane,
    std::size_t vSize,
    int srcWidth,
    int srcHeight,
    int yRowStride,
    int uvRowStride,
    int uvPixelStride,
    int cwRotateDeg,
    int maxLongEdge,
    bool enhanceLowLight,
    CanvasExpandMode expandMode
);

PreprocessedFrame preprocessYuvToRotatedBgr(
    const uint8_t* yPlane,
    std::size_t ySize,
    const uint8_t* uPlane,
    std::size_t uSize,
    const uint8_t* vPlane,
    std::size_t vSize,
    int srcWidth,
    int srcHeight,
    int yRowStride,
    int uvRowStride,
    int uvPixelStride,
    int cwRotateDeg,
    int maxLongEdge,
    bool enhanceLowLight,
    bool expandPartialFaceCanvas = false
);

/**
 * Applies adaptive low-light percentile stretch + gamma lift in-place on packed BGR pixels.
 */
void applyLowLightBoostBgr(uint8_t* bgr, int width, int height, bool aggressive = false);

struct YuvFrameView {
    const uint8_t* yPlane = nullptr;
    std::size_t ySize = 0;
    const uint8_t* uPlane = nullptr;
    std::size_t uSize = 0;
    const uint8_t* vPlane = nullptr;
    std::size_t vSize = 0;
    int yRowStride = 0;
    int uvRowStride = 0;
    int uvPixelStride = 0;
};

struct FusedYuvFrame {
    std::vector<uint8_t> yPlane; // Compact width * height
    std::vector<uint8_t> uPlane; // Compact uvW * uvH
    std::vector<uint8_t> vPlane; // Compact uvW * uvH
    int width = 0;
    int height = 0;
    int uvWidth = 0;
    int uvHeight = 0;
    float rawMeanLuma = 0.0f;    // Un-enhanced physical mean luma of reference frame
    int alignedFrames = 0;       // Count of frames fused (including reference)
    int droppedFrames = 0;       // Count of frames rejected by motion/shake gate
};

/**
 * Multi-frame (N = 1..8) low-light restoration kernel in compact YUV_420_888 space:
 * 1. Pre-downsamples high-resolution inputs (max(width, height) > 384) via 2x2 box
 *    passes until the long edge is <= 384 (keeping min edge >= 32), returning compact
 *    output dimensions and scrubbing all temporary buffers.
 * 2. Picks the best-exposed reference frame and computes physical rawMeanLuma.
 * 3. Registers translations using exposure-normalized block comparisons, rejects
 *    shake on original pixels and accumulates motion-gated 10-bit Y by row.
 * 4. Estimates residual 8-bit luma noise sigma via trimmed 2x2 diagonal residuals
 *    and selects a 3x3 (clean/low-noise), 5x5 (medium noise or >=3 aligned frames),
 *    or 7x7 (1-2 frames with heavy shot noise) two-pass box filter. Smooths chroma.
 * 5. Applies pure linear shadow mapping when span <= 96*4, smoothly transitions to a
 *    concave-upward rational curve when lit midtones/bright-screen faces widen the
 *    span, compresses highlights smoothly into [236, 250], and applies restrained
 *    4x4 tiled CLAHE only in bimodal backlight.
 *
 * Temporary pixel buffers and tone tables are scrubbed. The caller owns the
 * input and returned planes and is responsible for clearing them after use.
 */
FusedYuvFrame fuseAndRestoreDarkBurst(
    const YuvFrameView* frames,
    int numFrames,
    int width,
    int height
);

} // namespace rotateyes

