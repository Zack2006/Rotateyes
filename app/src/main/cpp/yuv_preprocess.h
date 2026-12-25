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
 * Single-pass YUV_420_888 -> rotated, downsampled BGR uint8 conversion with optional
 * robust percentile + gamma low-light contrast enhancement.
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
    bool expandPartialFaceCanvas = false
);

/**
 * Applies adaptive low-light percentile stretch + gamma lift in-place on packed BGR pixels.
 */
void applyLowLightBoostBgr(uint8_t* bgr, int width, int height, bool aggressive = false);

} // namespace rotateyes
