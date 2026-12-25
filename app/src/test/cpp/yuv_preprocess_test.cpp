// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

// Host test: g++ -std=c++17 app/src/{test/cpp/yuv_preprocess_test,main/cpp/yuv_preprocess}.cpp -o yuv_test && ./yuv_test
#include "../../main/cpp/yuv_preprocess.h"
#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstdint>
#include <limits>
#include <vector>

using rotateyes::preprocessYuvToRotatedBgr;

int main() {
    // Invalid layout must be rejected even if an oversized backing array would hide it.
    const std::vector<uint8_t> gray(64, 128);
    auto fromGray = [&](int width, int height, int yStride, int uvStride, int step) {
        return preprocessYuvToRotatedBgr(
            gray.data(), gray.size(), gray.data(), gray.size(), gray.data(), gray.size(),
            width, height, yStride, uvStride, step, 90, 256, false, true
        );
    };
    assert(fromGray(4, 4, 3, 4, 2).bgr.empty());
    assert(fromGray(4, 4, 4, 2, 2).bgr.empty());
    assert(fromGray(4, 4, 4, 4, 0).bgr.empty());
    assert(fromGray(4, 4, 4, 4, -1).bgr.empty());
    assert(fromGray(4, 4, 4, 4, std::numeric_limits<int>::max()).bgr.empty());
    assert(fromGray(4, 4, std::numeric_limits<int>::max(), 4, 2).bgr.empty());
    assert(fromGray(0, 4, 4, 4, 2).bgr.empty());
    const auto tiny = fromGray(1, 1, 1, 1, 1);
    assert(tiny.bgr == std::vector<uint8_t>(3, 128));
    assert(tiny.meanLuma == 128);

    // Odd sizes, padded rows, no trailing padding, both planar and interleaved chroma.
    constexpr int width = 89, height = 53, yStride = 96;
    std::vector<uint8_t> y((height - 1) * yStride + width);
    for (size_t i = 0; i < y.size(); ++i) y[i] = i * 7;
    for (int stride : {1, 2}) {
        const int uvStride = 48 * stride;
        const size_t uvSize = (height / 2) * uvStride + (width / 2) * stride + 1;
        std::vector<uint8_t> u(uvSize), v(uvSize);
        for (size_t i = 0; i < uvSize; ++i) {
            u[i] = i * 13;
            v[i] = i * 27;
        }
        auto convert = [&](int rotation, int edge, bool enhance, bool partial) {
            return preprocessYuvToRotatedBgr(
                y.data(), y.size(), u.data(), u.size(), v.data(), v.size(),
                width, height, yStride, uvStride, stride, rotation, edge, enhance, partial
            );
        };
        for (int rotation : {0, 90, 180, 270}) {
            const bool swapped = rotation == 90 || rotation == 270;
            for (int edge : {64, 256}) {
                const auto frame = convert(rotation, edge, false, false);
                const int outW = edge == 64 ? 64 : width;
                const int outH = edge == 64 ? 38 : height;
                assert(frame.dstWidth == (swapped ? outH : outW));
                assert(frame.dstHeight == (swapped ? outW : outH));
                assert(frame.bgr.size() == size_t(frame.dstWidth) * frame.dstHeight * 3);
                const float sx = float(swapped ? height : width) / frame.dstWidth;
                const float sy = float(swapped ? width : height) / frame.dstHeight;
                unsigned luma = 0;
                for (int row = 0; row < frame.dstHeight; ++row) {
                    for (int col = 0; col < frame.dstWidth; ++col) {
                        const int rx = int((col + 0.5f) * sx), ry = int((row + 0.5f) * sy);
                        int x = rx, z = ry;
                        if (rotation == 90) { x = ry; z = height - 1 - rx; }
                        if (rotation == 180) { x = width - 1 - rx; z = height - 1 - ry; }
                        if (rotation == 270) { x = width - 1 - ry; z = rx; }
                        const int Y = y[z * yStride + x];
                        const int c = (z / 2) * uvStride + (x / 2) * stride;
                        const int U = u[c] - 128, V = v[c] - 128;
                        luma += Y;
                        const int i = row * frame.dstWidth + col;
                        assert(frame.bgr[i*3] == std::clamp(Y + ((454 * U) >> 8), 0, 255));
                        assert(frame.bgr[i*3+1] == std::clamp(Y - ((88 * U + 183 * V) >> 8), 0, 255));
                        assert(frame.bgr[i*3+2] == std::clamp(Y + ((359 * V) >> 8), 0, 255));
                    }
                }
                assert(frame.meanLuma == float(luma) / (frame.dstWidth * frame.dstHeight));
                const auto partial = convert(rotation, edge, true, true);
                assert(partial.dstWidth > frame.dstWidth && partial.dstHeight > frame.dstHeight);
                assert(partial.bgr.size() == size_t(partial.dstWidth) * partial.dstHeight * 3);
                assert(partial.meanLuma == frame.meanLuma);
                assert(partial.bgr[0] == 0 && partial.bgr.back() == 0);
            }
        }
        v.pop_back();
        assert(convert(0, 256, false, false).bgr.empty());
        v.push_back(0);
        u.pop_back();
        assert(convert(90, 64, false, true).bgr.empty());
        u.push_back(0);
        y.pop_back();
        assert(convert(270, 256, true, false).bgr.empty());
        y.push_back(0);
    }

    // ---- Dark-rescue multi-frame fusion & restoration tests ----
    {
        using rotateyes::FusedYuvFrame;
        using rotateyes::YuvFrameView;
        using rotateyes::fuseAndRestoreDarkBurst;

        // 1. Invalid inputs rejected cleanly
        assert(fuseAndRestoreDarkBurst(nullptr, 1, 64, 64).yPlane.empty());
        YuvFrameView emptyView{};
        assert(fuseAndRestoreDarkBurst(&emptyView, 0, 64, 64).yPlane.empty());
        assert(fuseAndRestoreDarkBurst(&emptyView, 1, 16, 16).yPlane.empty());

        // 2. Multi-frame noisy dark face-like pattern with shifted hand tremor + AE ramp + 1 shaken outlier
        constexpr int fw = 128, fh = 96;
        constexpr int fyStride = 136; // padded stride
        constexpr int fuvPixel = 2;
        constexpr int fuvStride = 68 * fuvPixel;
        const size_t fySize = static_cast<size_t>(fh - 1) * fyStride + fw;
        const size_t fuvSize = static_cast<size_t>((fh - 1) / 2) * fuvStride +
                               static_cast<size_t>((fw - 1) / 2) * fuvPixel + 1;

        auto synthPattern = [](int x, int y) -> float {
            // Dark bedroom background (Y=4), dim face oval (Y=18), darker eye sockets (Y=7), mouth (Y=8)
            const float dx = (x - 64.0f) / 24.0f;
            const float dy = (y - 48.0f) / 30.0f;
            if (dx * dx + dy * dy > 1.0f) return 4.0f;
            const bool leftEye = (x >= 52 && x <= 58 && y >= 38 && y <= 43);
            const bool rightEye = (x >= 70 && x <= 76 && y >= 38 && y <= 43);
            const bool mouth = (x >= 56 && x <= 72 && y >= 58 && y <= 62);
            if (leftEye || rightEye) return 7.0f;
            if (mouth) return 8.0f;
            return 18.0f;
        };

        auto makeFrame = [&](int shiftX, int shiftY, float gain, uint32_t seed, bool scramble) {
            struct Buf {
                std::vector<uint8_t> y, u, v;
            };
            Buf b;
            b.y.assign(fySize, 0);
            b.u.assign(fuvSize, 128);
            b.v.assign(fuvSize, 128);
            uint32_t rng = seed;
            auto nextNoise = [&]() -> float {
                rng = rng * 1664525u + 1013904223u;
                // Zero-mean pseudo-noise in [-4.5, +4.5]
                return (static_cast<float>(rng & 0xFFu) / 255.0f - 0.5f) * 9.0f;
            };
            for (int row = 0; row < fh; ++row) {
                for (int col = 0; col < fw; ++col) {
                    int px;
                    if (scramble) {
                        px = ((row ^ col) * 19 + static_cast<int>(seed)) & 0xFF;
                    } else {
                        const int sx = std::clamp(col - shiftX, 0, fw - 1);
                        const int sy = std::clamp(row - shiftY, 0, fh - 1);
                        px = std::clamp(static_cast<int>(std::lround(synthPattern(sx, sy) * gain + nextNoise())), 0, 255);
                    }
                    b.y[static_cast<size_t>(row) * fyStride + col] = static_cast<uint8_t>(px);
                }
            }
            return b;
        };

        auto f0 = makeFrame(0, 0, 0.80f, 101u, false);   // dimmer AE ramp frame
        auto f1 = makeFrame(3, -2, 0.92f, 202u, false);  // shifted by (+3, -2)
        auto f2 = makeFrame(-4, 2, 1.00f, 303u, false);  // reference (brightest & shifted)

        // Inject a localized blink outlier in f1 on one small patch (should be motion-gated out)
        // Note: f1 is shifted by (+3, -2), so ref eye (52..58, 38..43) maps to f1 (55..61, 36..41)
        for (int row = 36; row <= 41; ++row) {
            for (int col = 55; col <= 61; ++col) {
                f1.y[static_cast<size_t>(row) * fyStride + col] = 180;
            }
        }

        auto viewOf = [&](const auto& buf) -> YuvFrameView {
            YuvFrameView v;
            v.yPlane = buf.y.data(); v.ySize = buf.y.size();
            v.uPlane = buf.u.data(); v.uSize = buf.u.size();
            v.vPlane = buf.v.data(); v.vSize = buf.v.size();
            v.yRowStride = fyStride;
            v.uvRowStride = fuvStride;
            v.uvPixelStride = fuvPixel;
            return v;
        };

        YuvFrameView burst[3] = {viewOf(f0), viewOf(f1), viewOf(f2)};
        const FusedYuvFrame fused = fuseAndRestoreDarkBurst(burst, 3, fw, fh);
        assert(fused.width == fw && fused.height == fh);
        assert(fused.yPlane.size() == static_cast<size_t>(fw) * fh);
        assert(fused.uPlane.size() == static_cast<size_t>((fw + 1) / 2) * ((fh + 1) / 2));
        assert(fused.rawMeanLuma > 3.0f && fused.rawMeanLuma < 25.0f);
        assert(fused.alignedFrames == 3);
        assert(fused.droppedFrames == 0);
        // Motion-gated anti-ghosting: f1's localized 180 outlier over the left eye must NOT blow out the eye socket
        // Remember reference f2 is shifted by (-4, 2), so left eye is at (52-4..58-4, 38+2..43+2) = (48..54, 40..45)
        const int fusedEyeLuma = fused.yPlane[42 * fw + 51];
        const int fusedCheekLuma = fused.yPlane[50 * fw + 60];
        assert(fusedCheekLuma > fusedEyeLuma + 15);

        // 3. Dedicated shake-rejection & consensus reference recovery when the last frame is violently shaken
        auto c1 = makeFrame(4, -3, 2.00f, 22u, false);  // earlier AE ramp, shifted by (+4, -3)
        auto c2 = makeFrame(-3, 4, 2.20f, 33u, false);  // mid AE ramp, shifted by (-3, +4)
        auto c0 = makeFrame(0, 0, 2.50f, 11u, false);   // settled clean frame: bg ~10, face ~45, mean ~16.5
        auto cBad = makeFrame(0, 0, 1.00f, 44u, false);
        // Corrupt cBad with strong dark checkerboard shake (mean ~15.0 within 1.5 of c0, MAD vs c0 > shakeRejectMad)
        for (int row = 0; row < fh; ++row) {
            for (int col = 0; col < fw; ++col) {
                cBad.y[static_cast<size_t>(row) * fyStride + col] = ((row / 4 + col / 4) & 1) ? 30 : 0;
            }
        }
        YuvFrameView cleanBurst[4] = {viewOf(c1), viewOf(c2), viewOf(c0), viewOf(cBad)};
        const FusedYuvFrame cleanFused = fuseAndRestoreDarkBurst(cleanBurst, 4, fw, fh);
        assert(cleanFused.alignedFrames == 3);
        assert(cleanFused.droppedFrames == 1);
        // Verify monotonic shading hierarchy preserved on unshifted c0 coordinates: cheeks brighter than eyes & background!
        const int bgLuma = cleanFused.yPlane[5 * fw + 5];
        const int eyeLuma = cleanFused.yPlane[40 * fw + 55];
        const int cheekLuma = cleanFused.yPlane[48 * fw + 64];
        assert(cheekLuma > bgLuma + 40);
        assert(cheekLuma > eyeLuma + 15);

        // 4. Pitch-black covered lens safety: tiny [0..2] noise must NOT blow up into bright TV static
        auto pitchBlack = makeFrame(0, 0, 0.0f, 99u, false);
        for (size_t i = 0; i < pitchBlack.y.size(); ++i) pitchBlack.y[i] = static_cast<uint8_t>(i % 3);
        YuvFrameView pbView = viewOf(pitchBlack);
        const FusedYuvFrame pbOut = fuseAndRestoreDarkBurst(&pbView, 1, fw, fh);
        assert(pbOut.width == fw && pbOut.height == fh);
        uint64_t pbSum = 0;
        for (uint8_t px : pbOut.yPlane) pbSum += px;
        const float pbMean = static_cast<float>(pbSum) / static_cast<float>(pbOut.yPlane.size());
        assert(pbMean < 55.0f); // stays calm & dark instead of exploding to ~128 snow

        // 5. Bimodal backlight (bright lamp corner >= 220 + dark face at Y=16..28) lifts face contrast
        auto backlit = makeFrame(0, 0, 1.0f, 77u, false);
        for (int row = 0; row < fh; ++row) {
            for (int col = 0; col < fw; ++col) {
                const bool lamp = (row < 24 && col < 36);
                const uint8_t px = lamp ? 245 : static_cast<uint8_t>(std::lround(synthPattern(col, row)));
                backlit.y[static_cast<size_t>(row) * fyStride + col] = px;
            }
        }
        YuvFrameView blView = viewOf(backlit);
        const FusedYuvFrame blOut = fuseAndRestoreDarkBurst(&blView, 1, fw, fh);
        assert(blOut.width == fw && blOut.height == fh);
        const int blCheek = blOut.yPlane[48 * fw + 64];
        const int blBg = blOut.yPlane[85 * fw + 115];
        assert(blCheek > blBg + 12);

        // 6. Odd dimensions compact output feeds cleanly into preprocessYuvToRotatedBgr at all 4 rotations
        constexpr int ow = 65, oh = 49;
        std::vector<uint8_t> oy(static_cast<size_t>(ow) * oh, 12);
        std::vector<uint8_t> ou(static_cast<size_t>((ow + 1) / 2) * ((oh + 1) / 2), 128);
        std::vector<uint8_t> ov(static_cast<size_t>((ow + 1) / 2) * ((oh + 1) / 2), 128);
        YuvFrameView oddView{oy.data(), oy.size(), ou.data(), ou.size(), ov.data(), ov.size(), ow, (ow + 1) / 2, 1};
        const FusedYuvFrame oddFused = fuseAndRestoreDarkBurst(&oddView, 1, ow, oh);
        assert(oddFused.width == ow && oddFused.height == oh);
        for (int rot : {0, 90, 180, 270}) {
            const auto bgr = preprocessYuvToRotatedBgr(
                oddFused.yPlane.data(), oddFused.yPlane.size(),
                oddFused.uPlane.data(), oddFused.uPlane.size(),
                oddFused.vPlane.data(), oddFused.vPlane.size(),
                oddFused.width, oddFused.height,
                oddFused.width, oddFused.uvWidth, 1,
                rot, 256, false, false
            );
            assert(!bgr.bgr.empty());
        }
    }
}

