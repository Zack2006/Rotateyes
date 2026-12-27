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

using rotateyes::CanvasExpandMode;
using rotateyes::preprocessYuvToRotatedBgr;

int main() {
    // Invalid layout must be rejected even if an oversized backing array would hide it.
    const std::vector<uint8_t> gray(64, 128);
    auto fromGray = [&](int width, int height, int yStride, int uvStride, int step) {
        return preprocessYuvToRotatedBgr(
            gray.data(), gray.size(), gray.data(), gray.size(), gray.data(), gray.size(),
            width, height, yStride, uvStride, step, 90, 256, false, CanvasExpandMode::MirrorSides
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
    uint64_t visibleYTotal = 0;
    for (int row = 0; row < height; ++row) {
        for (int col = 0; col < width; ++col) {
            visibleYTotal += y[static_cast<size_t>(row) * yStride + col];
        }
    }
    const float expectedVisibleMeanLuma =
        static_cast<float>(visibleYTotal) / static_cast<float>(width * height);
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
                width, height, yStride, uvStride, stride, rotation, edge, enhance,
                partial ? CanvasExpandMode::MirrorSides : CanvasExpandMode::None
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
                        const int i = row * frame.dstWidth + col;
                        assert(frame.bgr[i*3] == std::clamp(Y + ((454 * U) >> 8), 0, 255));
                        assert(frame.bgr[i*3+1] == std::clamp(Y - ((88 * U + 183 * V) >> 8), 0, 255));
                        assert(frame.bgr[i*3+2] == std::clamp(Y + ((359 * V) >> 8), 0, 255));
                    }
                }
                assert(frame.meanLuma == expectedVisibleMeanLuma);
                const auto partial = convert(rotation, edge, true, true);
                assert(partial.dstWidth > frame.dstWidth && partial.dstHeight > frame.dstHeight);
                assert(partial.bgr.size() == size_t(partial.dstWidth) * partial.dstHeight * 3);
                assert(partial.meanLuma == frame.meanLuma);
                assert(partial.bgr[0] == 0 && partial.bgr.back() == 0);
                // The single-buffer expansion must match boost-then-pad:
                // padding cannot affect the histogram or introduce a vertical reflection.
                auto expected = frame.bgr;
                rotateyes::applyLowLightBoostBgr(expected.data(), frame.dstWidth, frame.dstHeight, true);
                const int left = (partial.dstWidth - frame.dstWidth) / 2;
                const int top = (partial.dstHeight - frame.dstHeight) / 2;
                for (int py = 0; py < partial.dstHeight; ++py) {
                    const int row = py - top;
                    for (int px = 0; px < partial.dstWidth; ++px) {
                        int x = std::abs(px - left);
                        if (x >= frame.dstWidth) x = 2 * (frame.dstWidth - 1) - x;
                        for (int k = 0; k < 3; ++k) {
                            const int value = (row < 0 || row >= frame.dstHeight)
                                ? 0 : expected[(row * frame.dstWidth + x) * 3 + k];
                            assert(partial.bgr[(py * partial.dstWidth + px) * 3 + k] == value);
                        }
                    }
                }
            }
        }
        v.pop_back();
        assert(convert(0, 256, false, false).bgr.empty());
        v.push_back(0);
        u.pop_back();
        assert(convert(90, 64, false, true).bgr.empty());
        u.push_back(0);
        const uint8_t savedY = y.back();
        y.pop_back();
        assert(convert(270, 256, true, false).bgr.empty());
        y.push_back(savedY);
    }

    // Issue #1 Item #6: Even-ratio downsampling (640x480 -> 320x240) with alternating columns
    // (even=56, odd=54) must report the exact orientation-invariant visible meanLuma = 55.0f
    // across all 4 rotations so scan order never flips the 55.0f low-light gate!
    {
        constexpr int w = 640, h = 480, yS = 656;
        std::vector<uint8_t> yp(static_cast<size_t>(h - 1) * yS + w, 255); // padded bytes = 255 must be excluded!
        std::vector<uint8_t> uv(static_cast<size_t>(w / 2) * (h / 2), 128);
        for (int r = 0; r < h; ++r) {
            for (int c = 0; c < w; ++c) {
                yp[static_cast<size_t>(r) * yS + c] = (c & 1) ? 54 : 56;
            }
        }
        for (int rot : {0, 90, 180, 270}) {
            const auto out = preprocessYuvToRotatedBgr(
                yp.data(), yp.size(), uv.data(), uv.size(), uv.data(), uv.size(),
                w, h, yS, w / 2, 1, rot, 320, false, CanvasExpandMode::None
            );
            assert(!out.bgr.empty());
            assert(out.meanLuma == 55.0f);
        }
    }

    // Exact 4-way BGR rotation symmetry proof for 320x240 -> 256x192 & 320x240 -> 320x240
    // (both unboosted and boosted): rotating rot=0 BGR clockwise by {90, 180, 270} MUST be
    // 100% bit-for-bit identical to running preprocessYuvToRotatedBgr directly at {90, 180, 270}.
    {
        constexpr int sw = 320, sh = 240, ys = 336;
        std::vector<uint8_t> yp(static_cast<size_t>(sh - 1) * ys + sw);
        std::vector<uint8_t> up(static_cast<size_t>(sw / 2) * (sh / 2));
        std::vector<uint8_t> vp(static_cast<size_t>(sw / 2) * (sh / 2));
        for (size_t i = 0; i < yp.size(); ++i) yp[i] = static_cast<uint8_t>((i * 37 + 5) % 60);
        for (size_t i = 0; i < up.size(); ++i) {
            up[i] = static_cast<uint8_t>(110 + (i * 19) % 45);
            vp[i] = static_cast<uint8_t>(105 + (i * 23) % 50);
        }
        for (int maxEdge : {256, 320}) {
            for (bool boost : {false, true}) {
                const auto base = preprocessYuvToRotatedBgr(
                    yp.data(), yp.size(), up.data(), up.size(), vp.data(), vp.size(),
                    sw, sh, ys, sw / 2, 1, 0, maxEdge, boost, CanvasExpandMode::None
                );
                for (int rot : {90, 180, 270}) {
                    const auto direct = preprocessYuvToRotatedBgr(
                        yp.data(), yp.size(), up.data(), up.size(), vp.data(), vp.size(),
                        sw, sh, ys, sw / 2, 1, rot, maxEdge, boost, CanvasExpandMode::None
                    );
                    assert(direct.meanLuma == base.meanLuma);
                    const int expW = (rot == 90 || rot == 270) ? base.dstHeight : base.dstWidth;
                    const int expH = (rot == 90 || rot == 270) ? base.dstWidth : base.dstHeight;
                    assert(direct.dstWidth == expW && direct.dstHeight == expH);
                    for (int dy = 0; dy < expH; ++dy) {
                        for (int dx = 0; dx < expW; ++dx) {
                            int sx = dx, sy = dy;
                            if (rot == 90) { sx = dy; sy = base.dstHeight - 1 - dx; }
                            else if (rot == 180) { sx = base.dstWidth - 1 - dx; sy = base.dstHeight - 1 - dy; }
                            else if (rot == 270) { sx = base.dstWidth - 1 - dy; sy = dx; }
                            const size_t dIdx = (static_cast<size_t>(dy) * expW + dx) * 3;
                            const size_t sIdx = (static_cast<size_t>(sy) * base.dstWidth + sx) * 3;
                            assert(direct.bgr[dIdx + 0] == base.bgr[sIdx + 0]);
                            assert(direct.bgr[dIdx + 1] == base.bgr[sIdx + 1]);
                            assert(direct.bgr[dIdx + 2] == base.bgr[sIdx + 2]);
                        }
                    }
                }
            }
        }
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

        // A dim room can contain a lit face entirely above the original
        // shadow band. Distinct features must not collapse into one level.
        auto flatScene = [&](uint8_t value) {
            auto scene = f0;
            std::fill(scene.y.begin(), scene.y.end(), value);
            return scene;
        };
        auto screen = flatScene(10);
        for (int row = 24; row < 72; ++row) {
            for (int col = 32; col < 96; ++col) {
                screen.y[row * fyStride + col] = static_cast<uint8_t>(100 + (col - 32) / 16 * 16);
            }
        }
        const auto litView = viewOf(screen);
        const auto lit = fuseAndRestoreDarkBurst(&litView, 1, fw, fh);
        assert(lit.rawMeanLuma < 55.f);
        for (int col : {40, 56, 72}) {
            assert(lit.yPlane[48 * fw + col + 16] > lit.yPlane[48 * fw + col] + 10);
        }

        // A flat patch in the same midtone band is not a lit face. Keep
        // enough contrast to resolve the dark subject next to it.
        auto lamp = flatScene(10);
        for (int row = 0; row < 18; ++row) {
            for (int col = 0; col < 20; ++col) lamp.y[row * fyStride + col] = 140;
        }
        for (int row = 36; row < 60; ++row) {
            for (int col = 48; col < 80; ++col) lamp.y[row * fyStride + col] = 20;
        }
        const auto lampView = viewOf(lamp);
        const auto withLamp = fuseAndRestoreDarkBurst(&lampView, 1, fw, fh);
        assert(withLamp.rawMeanLuma < 55.f);
        assert(withLamp.yPlane[48 * fw + 64] > withLamp.yPlane[48 * fw + 16] + 100);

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
                rot, 256, false, CanvasExpandMode::None
            );
            assert(!bgr.bgr.empty());
        }

        // 7. Reject truncated last rows, even when some other frames in the
        // burst remain usable. Invalid layouts do not count as camera shake.
        assert(fuseAndRestoreDarkBurst(&oddView, 9, ow, oh).yPlane.empty());
        YuvFrameView broken[3] = {oddView, oddView, oddView};
        --broken[0].ySize;
        --broken[1].vSize;
        broken[2].uvPixelStride = std::numeric_limits<int>::max();
        assert(fuseAndRestoreDarkBurst(broken, 3, ow, oh).yPlane.empty());
        broken[2] = oddView;
        const auto recovered = fuseAndRestoreDarkBurst(broken, 3, ow, oh);
        assert(recovered.alignedFrames == 1 && recovered.droppedFrames == 0);
        assert(recovered.yPlane == oddFused.yPlane);

        // 8. Ties on flat Y must select zero shift. Any phantom offset leaves
        // a border of reference-only chroma instead of the uniform blend.
        auto flat = f0;
        std::fill(flat.y.begin(), flat.y.end(), 16);
        auto tinted = flat;
        std::fill(tinted.u.begin(), tinted.u.end(), 140);
        YuvFrameView tied[] = {viewOf(tinted), viewOf(flat)};
        const auto blend = fuseAndRestoreDarkBurst(tied, 2, fw, fh);
        assert(blend.alignedFrames == 2 && blend.uPlane.front() > 128);
        for (uint8_t u : blend.uPlane) assert(u == blend.uPlane.front());

        // Near ties are not transitive. The latest frame within 1.5 levels
        // of the brightest (20) is 19, even though 18 is within 1.5 of 19.
        auto high = flat, mid = flat, low = flat;
        std::fill(high.y.begin(), high.y.end(), 20);
        std::fill(mid.y.begin(), mid.y.end(), 19);
        std::fill(low.y.begin(), low.y.end(), 18);
        YuvFrameView ramp[] = {viewOf(high), viewOf(mid), viewOf(low)};
        const auto settled = fuseAndRestoreDarkBurst(ramp, 3, fw, fh);
        assert(settled.rawMeanLuma == 19 && settled.alignedFrames == 3);

        // 9. A checkerboard can match every 2x2 and 4x4 block average while
        // being unusable at the pixel level. The output must be the reference.
        auto checker = flat;
        for (int row = 0; row < fh; ++row) {
            for (int col = 0; col < fw; ++col) {
                checker.y[row * fyStride + col] = ((row + col) & 1) ? 32 : 0;
            }
        }
        YuvFrameView mismatch[] = {viewOf(checker), viewOf(flat)};
        const auto rejected = fuseAndRestoreDarkBurst(mismatch, 2, fw, fh);
        assert(rejected.alignedFrames == 1 && rejected.droppedFrames == 1);
        assert(rejected.yPlane == fuseAndRestoreDarkBurst(mismatch + 1, 1, fw, fh).yPlane);

        // Force the same 20/19/18 near tie when choosing an alternate after
        // the brightest frame fails to match any other frame.
        for (auto& px : checker.y) if (px == 32) px = 50;
        YuvFrameView alternate[] = {viewOf(high), viewOf(mid), viewOf(low), viewOf(checker)};
        const auto consensus = fuseAndRestoreDarkBurst(alternate, 4, fw, fh);
        assert(consensus.rawMeanLuma == 19 && consensus.alignedFrames == 3 && consensus.droppedFrames == 1);
        assert(consensus.yPlane == settled.yPlane);

        // 10. Known translations in both axes must reproduce a stationary
        // burst exactly, down to the eyes. Borders contain constant background.
        auto translated = [&](int dx, int dy) {
            auto buf = flat;
            for (int row = 0; row < fh; ++row) {
                for (int col = 0; col < fw; ++col) {
                    buf.y[row * fyStride + col] = static_cast<uint8_t>(synthPattern(col - dx, row - dy));
                }
            }
            return buf;
        };
        const auto left = translated(-4, 3), right = translated(4, -3), center = translated(0, 0);
        YuvFrameView shifted[] = {viewOf(left), viewOf(right), viewOf(center)};
        YuvFrameView stationary[] = {viewOf(center), viewOf(center), viewOf(center)};
        const auto aligned = fuseAndRestoreDarkBurst(shifted, 3, fw, fh);
        assert(aligned.alignedFrames == 3);
        assert(aligned.yPlane == fuseAndRestoreDarkBurst(stationary, 3, fw, fh).yPlane);

        // 11. Independent two-dimensional convolution checks the sliding sums,
        // replicated borders and single final rounding across all three adaptive
        // kernel sizes (3x3 clean, 5x5 >=3 frames noisy, 7x7 1-2 frames noisy).
        // The 8-level background dominates both percentiles, so the minimum
        // 10-level stretch applies. No pixel can leave that range.
        std::fill(oy.begin(), oy.end(), 8);
        oy.front() = 17;
        oy.back() = 16;
        oy[ow / 2] = 14;
        oy[ow * (oh / 2) + ow / 2] = 15;
        auto naiveBox = [&](const std::vector<int>& src, int radius) {
            std::vector<int> sums(src.size());
            for (int row = 0; row < oh; ++row) {
                for (int col = 0; col < ow; ++col) {
                    for (int dy = -radius; dy <= radius; ++dy) {
                        for (int dx = -radius; dx <= radius; ++dx) {
                            sums[row * ow + col] += src[std::clamp(row + dy, 0, oh - 1) * ow +
                                                       std::clamp(col + dx, 0, ow - 1)];
                        }
                    }
                }
            }
            return sums;
        };
        YuvFrameView copies[8];
        std::fill_n(copies, 8, oddView);
        for (int n : {1, 2, 3, 8}) {
            // Clean impulse frame (noiseEst < 2.2) uses the 3x3 kernel for sharp detail.
            const int k = 3;
            const int denom = k * k * k * k;
            const std::vector<int> src(oy.begin(), oy.end());
            const auto sums = naiveBox(naiveBox(src, k / 2), k / 2);
            const auto restored = fuseAndRestoreDarkBurst(copies, n, ow, oh);
            assert(restored.alignedFrames == n && restored.yPlane.size() == src.size());
            for (size_t i = 0; i < sums.size(); ++i) {
                const int y10 = (sums[i] * 4 + denom / 2) / denom;
                assert(restored.yPlane[i] == 12 + (224 * (y10 - 8 * 4) + 20) / 40);
            }
        }
        // High-frequency noisy background (mean 8, +/-6 checkerboard => noiseEst >> 4.0)
        // exercises 7x7 for n=1,2 and 5x5 for n=3,8 with identical exact convolution check.
        std::vector<uint8_t> oyNoisy(static_cast<size_t>(ow) * oh);
        for (int row = 0; row < oh; ++row) {
            for (int col = 0; col < ow; ++col) {
                oyNoisy[static_cast<size_t>(row) * ow + col] = ((row + col) & 1) ? 2 : 14;
            }
        }
        oyNoisy.front() = 17;
        oyNoisy.back() = 16;
        oyNoisy[ow / 2] = 14;
        oyNoisy[ow * (oh / 2) + ow / 2] = 15;
        YuvFrameView noisyOddView{oyNoisy.data(), oyNoisy.size(), ou.data(), ou.size(), ov.data(), ov.size(), ow, (ow + 1) / 2, 1};
        YuvFrameView noisyCopies[8];
        std::fill_n(noisyCopies, 8, noisyOddView);
        for (int n : {1, 2, 3, 8}) {
            const int k = n >= 3 ? 5 : 7;
            const int denom = k * k * k * k;
            const std::vector<int> src(oyNoisy.begin(), oyNoisy.end());
            const auto sums = naiveBox(naiveBox(src, k / 2), k / 2);
            const auto restored = fuseAndRestoreDarkBurst(noisyCopies, n, ow, oh);
            assert(restored.alignedFrames == n && restored.yPlane.size() == src.size());
            for (size_t i = 0; i < sums.size(); ++i) {
                const int y10 = (sums[i] * 4 + denom / 2) / denom;
                const int level = std::max(y10 - 8 * 4, 0);
                assert(restored.yPlane[i] == 12 + (224 * level + 20) / 40);
            }
        }

        // 12. Dark face (Y=18..36) + 5% soft-edged lamp halo (Y=110..150):
        // concave-upward rational tone mapping MUST lift dark face contrast (> 30 levels)
        // rather than crushing shadows like a downward-convex curve.
        {
            auto haloScene = flatScene(8);
            // 5% soft-edged lamp halo in upper-left corner (~614 of 12288 pixels): smooth gradient 110..150
            for (int row = 0; row < 24; ++row) {
                for (int col = 0; col < 26; ++col) {
                    const float dist = std::hypot(static_cast<float>(col - 12), static_cast<float>(row - 12)) / 18.0f;
                    const int v = std::clamp(static_cast<int>(std::lround(150.0f - 40.0f * dist)), 110, 150);
                    haloScene.y[static_cast<size_t>(row) * fyStride + col] = static_cast<uint8_t>(v);
                }
            }
            // Dark face in center: cheek Y=36, eye region Y=18
            for (int row = 32; row < 76; ++row) {
                for (int col = 44; col < 88; ++col) {
                    const bool eye = (row >= 44 && row <= 50 && ((col >= 52 && col <= 60) || (col >= 70 && col <= 78)));
                    haloScene.y[static_cast<size_t>(row) * fyStride + col] = eye ? 18 : 36;
                }
            }
            const auto haloView = viewOf(haloScene);
            const auto haloOut = fuseAndRestoreDarkBurst(&haloView, 1, fw, fh);
            const int eyeOut = haloOut.yPlane[47 * fw + 56];
            const int cheekOut = haloOut.yPlane[62 * fw + 66];
            assert(cheekOut - eyeOut > 30);
        }

        // 13. Bright-screen close-up face (Y=180..220 4 steps + dark background Y=10):
        // all 4 facial gradation steps must remain distinct without collapsing into clipped white.
        {
            auto brightFace = flatScene(10);
            for (int row = 20; row < 76; ++row) {
                for (int col = 28; col < 100; ++col) {
                    const int band = (col - 28) / 18; // 0, 1, 2, 3
                    brightFace.y[static_cast<size_t>(row) * fyStride + col] = static_cast<uint8_t>(180 + band * 13);
                }
            }
            const auto bfView = viewOf(brightFace);
            const auto bfOut = fuseAndRestoreDarkBurst(&bfView, 1, fw, fh);
            assert(bfOut.rawMeanLuma < 80.0f);
            const int s0 = bfOut.yPlane[48 * fw + 37];
            const int s1 = bfOut.yPlane[48 * fw + 55];
            const int s2 = bfOut.yPlane[48 * fw + 73];
            const int s3 = bfOut.yPlane[48 * fw + 91];
            assert(s1 >= s0 + 5);
            assert(s2 >= s1 + 5);
            assert(s3 >= s2 + 5);
            assert(s3 - s0 >= 18);
        }

        // 14. High-resolution 640x480 burst automatically pre-downsamples 2x2 to 320x240,
        // preserves sharp facial contrast and chroma, and returns exact compact dimensions.
        {
            constexpr int hw = 640, hh = 480;
            constexpr int hUvW = hw / 2, hUvH = hh / 2;
            std::vector<uint8_t> hy(static_cast<size_t>(hw) * hh, 8);
            std::vector<uint8_t> hu(static_cast<size_t>(hUvW) * hUvH, 120);
            std::vector<uint8_t> hv(static_cast<size_t>(hUvW) * hUvH, 138);
            // Draw face (Y=26) and dark eyes (Y=10) at 640x480 coordinates
            for (int r = 140; r < 340; ++r) {
                for (int c = 220; c < 420; ++c) {
                    const bool leftEye = (r >= 200 && r <= 220 && c >= 260 && c <= 290);
                    const bool rightEye = (r >= 200 && r <= 220 && c >= 350 && c <= 380);
                    hy[static_cast<size_t>(r) * hw + c] = (leftEye || rightEye) ? 10 : 26;
                }
            }
            YuvFrameView hiView{hy.data(), hy.size(), hu.data(), hu.size(), hv.data(), hv.size(), hw, hUvW, 1};
            YuvFrameView hiBurst[2] = {hiView, hiView};
            const auto hiOut = fuseAndRestoreDarkBurst(hiBurst, 2, hw, hh);
            assert(hiOut.width == 320 && hiOut.height == 240);
            assert(hiOut.uvWidth == 160 && hiOut.uvHeight == 120);
            assert(hiOut.yPlane.size() == 320u * 240u);
            assert(hiOut.uPlane.size() == 160u * 120u);
            assert(hiOut.vPlane.size() == 160u * 120u);
            assert(hiOut.alignedFrames == 2 && hiOut.droppedFrames == 0);
            // At 320x240, left eye is at (130..145, 100..110), cheek at (160, 135), bg at (20, 20)
            const int dsBg = hiOut.yPlane[20 * 320 + 20];
            const int dsEye = hiOut.yPlane[105 * 320 + 137];
            const int dsCheek = hiOut.yPlane[135 * 320 + 160];
            assert(dsCheek > dsBg + 120);
            assert(dsCheek > dsEye + 100);
            // Feeds directly into preprocessYuvToRotatedBgr using compact output dims
            const auto hiBgr = preprocessYuvToRotatedBgr(
                hiOut.yPlane.data(), hiOut.yPlane.size(),
                hiOut.uPlane.data(), hiOut.uPlane.size(),
                hiOut.vPlane.data(), hiOut.vPlane.size(),
                hiOut.width, hiOut.height, hiOut.width, hiOut.uvWidth, 1,
                270, 256, false, CanvasExpandMode::None
            );
            assert(!hiBgr.bgr.empty());
        }

        // 15. Low-noise 320x240 small face (3-4px tall eyes, clean sensor):
        // must route to lightweight 3x3 denoise and preserve sharp eye-socket vs cheek contrast.
        {
            constexpr int sw = 320, sh = 240;
            constexpr int sUvW = sw / 2, sUvH = sh / 2;
            std::vector<uint8_t> sy(static_cast<size_t>(sw) * sh, 6);
            std::vector<uint8_t> su(static_cast<size_t>(sUvW) * sUvH, 128);
            std::vector<uint8_t> sv(static_cast<size_t>(sUvW) * sUvH, 128);
            // Small ~52x60 face centered at (160, 120) with 4px-tall eye sockets (Y=12) on cheek (Y=26)
            for (int r = 90; r < 150; ++r) {
                for (int c = 134; c < 186; ++c) {
                    const bool leftEye = (r >= 108 && r < 112 && c >= 144 && c < 152);
                    const bool rightEye = (r >= 108 && r < 112 && c >= 168 && c < 176);
                    sy[static_cast<size_t>(r) * sw + c] = (leftEye || rightEye) ? 12 : 26;
                }
            }
            YuvFrameView smView{sy.data(), sy.size(), su.data(), su.size(), sv.data(), sv.size(), sw, sUvW, 1};
            const auto smOut = fuseAndRestoreDarkBurst(&smView, 1, sw, sh);
            assert(smOut.width == sw && smOut.height == sh);
            // Under 7x7 two-pass (13x13 footprint), a 4px eye would be nearly obliterated;
            // under 3x3 two-pass (5x5 footprint), eye center stays deeply darker than cheek.
            const int eyeCenter = smOut.yPlane[110 * sw + 148];
            const int cheek = smOut.yPlane[125 * sw + 160];
            assert(cheek - eyeCenter > 100);
        }

        // 16. 1280x720 multi-pass 2x2 downsampling (to 320x180) + non-dark room guard:
        // a non-dark room (median >= 45) with textured midtones must keep full [0, 1020] range
        // instead of clamping highlights down to shadowEnd = 719.
        {
            constexpr int w720 = 1280, h720 = 720;
            constexpr int uvW720 = w720 / 2, uvH720 = h720 / 2;
            std::vector<uint8_t> y720(static_cast<size_t>(w720) * h720, 12);
            std::vector<uint8_t> u720(static_cast<size_t>(uvW720) * uvH720, 128);
            std::vector<uint8_t> v720(static_cast<size_t>(uvW720) * uvH720, 128);
            for (int r = 200; r < 520; ++r) {
                for (int c = 440; c < 840; ++c) {
                    y720[static_cast<size_t>(r) * w720 + c] = 32;
                }
            }
            YuvFrameView view720{y720.data(), y720.size(), u720.data(), u720.size(), v720.data(), v720.size(), w720, uvW720, 1};
            const auto out720 = fuseAndRestoreDarkBurst(&view720, 1, w720, h720);
            assert(out720.width == 320 && out720.height == 180);
            assert(out720.uvWidth == 160 && out720.uvHeight == 90);
            assert(out720.yPlane[90 * 320 + 160] > out720.yPlane[10 * 320 + 10] + 120);

            // Non-dark room (median ~65) containing both textured midtones (110..150) and bright window (195..230)
            auto brightRoom = flatScene(65);
            for (int row = 0; row < 48; ++row) {
                for (int col = 0; col < 64; ++col) {
                    brightRoom.y[static_cast<size_t>(row) * fyStride + col] = static_cast<uint8_t>(110 + (col / 16) * 12);
                }
            }
            for (int row = 48; row < 96; ++row) {
                for (int col = 64; col < 128; ++col) {
                    brightRoom.y[static_cast<size_t>(row) * fyStride + col] = (col < 96) ? 195 : 230;
                }
            }
            const auto brView = viewOf(brightRoom);
            const auto brOut = fuseAndRestoreDarkBurst(&brView, 1, fw, fh);
            const int hi195 = brOut.yPlane[72 * fw + 80];
            const int hi230 = brOut.yPlane[72 * fw + 112];
            assert(hi230 - hi195 >= 35);
        }

        // Three reduction passes, an odd final plane and four different
        // exposures. Every 8x8 source block encodes one compact sample.
        // Shared scratch must never alias a previous frame's final planes.
        {
            constexpr int w = 1545, h = 521, n = 4;
            struct Planes { std::vector<uint8_t> y, u, v; };
            Planes raw[n], compact[n];
            YuvFrameView large[n], small[n];
            auto make = [](Planes& data, int width, int height, int scale, int idx) {
                const int uvW = (width + 1) / 2;
                const int uvH = (height + 1) / 2;
                const int step = scale == 1 ? 1 : 2;
                const int uvStride = uvW * step + 3;
                data.y.resize(width * height);
                data.u.resize((uvH - 1) * uvStride + (uvW - 1) * step + 1);
                data.v.resize(data.u.size());
                for (int y = 0; y < height; ++y) {
                    for (int x = 0; x < width; ++x) {
                        data.y[y * width + x] = 12 + ((x / scale + y / scale) % 17) + idx * 2;
                    }
                }
                for (int y = 0; y < uvH; ++y) {
                    for (int x = 0; x < uvW; ++x) {
                        const int offset = y * uvStride + x * step;
                        data.u[offset] = 114 + (x / scale) % 15 + idx;
                        data.v[offset] = 136 - (y / scale) % 8 - idx;
                    }
                }
                return YuvFrameView{data.y.data(), data.y.size(), data.u.data(), data.u.size(),
                                    data.v.data(), data.v.size(), width, uvStride, step};
            };
            for (int i = 0; i < n; ++i) {
                large[i] = make(raw[i], w, h, 8, i);
                small[i] = make(compact[i], w / 8, h / 8, 1, i);
            }
            for (int count : {1, n}) {
                const auto actual = fuseAndRestoreDarkBurst(large, count, w, h);
                const auto expected = fuseAndRestoreDarkBurst(small, count, w / 8, h / 8);
                assert(actual.width == w / 8 && actual.height == h / 8);
                assert(actual.alignedFrames == count && actual.droppedFrames == 0);
                assert(actual.yPlane == expected.yPlane && actual.rawMeanLuma == expected.rawMeanLuma);
                assert(actual.uPlane == expected.uPlane && actual.vPlane == expected.vPlane);
            }
        }
    }

    // ---- CanvasExpandMode::NeutralBorder tests (Pass 3A vertical-crop canvas expansion) ----
    {
        using rotateyes::CanvasExpandMode;

        // 1. Bright asymmetric frame: verify exact unperturbed center, non-zero smooth fade on all
        //    4 sides, zero horizontal mirroring of interior pixels, and invariant meanLuma.
        constexpr int nw = 64, nh = 48;
        std::vector<uint8_t> ny(static_cast<size_t>(nw) * nh, 160);
        std::vector<uint8_t> nu(static_cast<size_t>(nw / 2) * (nh / 2), 128);
        std::vector<uint8_t> nv(static_cast<size_t>(nw / 2) * (nh / 2), 128);
        // Put a distinctive interior dark bar at x=2..6 (away from left edge x=0 which stays Y=160)
        // so MirrorSides would mirror that dark bar onto the left pad, while NeutralBorder must NOT.
        for (int r = 0; r < nh; ++r) {
            for (int c = 2; c <= 6; ++c) {
                ny[static_cast<size_t>(r) * nw + c] = 20;
            }
        }
        const auto base = preprocessYuvToRotatedBgr(
            ny.data(), ny.size(), nu.data(), nu.size(), nv.data(), nv.size(),
            nw, nh, nw, nw / 2, 1, 0, 256, false, CanvasExpandMode::None
        );
        const auto neutral = preprocessYuvToRotatedBgr(
            ny.data(), ny.size(), nu.data(), nu.size(), nv.data(), nv.size(),
            nw, nh, nw, nw / 2, 1, 0, 256, false, CanvasExpandMode::NeutralBorder
        );
        assert(neutral.dstWidth > base.dstWidth && neutral.dstHeight > base.dstHeight);
        assert(neutral.bgr.size() == static_cast<size_t>(neutral.dstWidth) * neutral.dstHeight * 3);
        assert(neutral.meanLuma == base.meanLuma);

        const int padX = (neutral.dstWidth - base.dstWidth) / 2;
        const int padY = (neutral.dstHeight - base.dstHeight) / 2;
        assert(padX >= 14 && padY >= 14);

        // Center region matches unpadded frame bit-for-bit
        for (int r = 0; r < base.dstHeight; ++r) {
            for (int c = 0; c < base.dstWidth; ++c) {
                for (int k = 0; k < 3; ++k) {
                    const size_t nIdx = (static_cast<size_t>(r + padY) * neutral.dstWidth + (c + padX)) * 3 + k;
                    const size_t bIdx = (static_cast<size_t>(r) * base.dstWidth + c) * 3 + k;
                    assert(neutral.bgr[nIdx] == base.bgr[bIdx]);
                }
            }
        }
        // Top and bottom borders stay bright & smooth (never harsh Y=0 black cliff!)
        assert(neutral.bgr[0] > 100 && neutral.bgr[1] > 100 && neutral.bgr[2] > 100);
        assert(neutral.bgr.back() > 100);
        // Left border at (padX - 4, padY + 24) must NOT reflect the interior Y=20 bar at x=4!
        const size_t leftPadIdx = (static_cast<size_t>(padY + 24) * neutral.dstWidth + (padX - 4)) * 3;
        assert(neutral.bgr[leftPadIdx] > 120);

        // 2. Boosted NeutralBorder keeps histogram strictly isolated to real center pixels
        const auto neutralBoost = preprocessYuvToRotatedBgr(
            ny.data(), ny.size(), nu.data(), nu.size(), nv.data(), nv.size(),
            nw, nh, nw, nw / 2, 1, 90, 256, true, CanvasExpandMode::NeutralBorder
        );
        auto baseBoost = preprocessYuvToRotatedBgr(
            ny.data(), ny.size(), nu.data(), nu.size(), nv.data(), nv.size(),
            nw, nh, nw, nw / 2, 1, 90, 256, false, CanvasExpandMode::None
        );
        rotateyes::applyLowLightBoostBgr(baseBoost.bgr.data(), baseBoost.dstWidth, baseBoost.dstHeight, true);
        const int bPadX = (neutralBoost.dstWidth - baseBoost.dstWidth) / 2;
        const int bPadY = (neutralBoost.dstHeight - baseBoost.dstHeight) / 2;
        for (int r = 0; r < baseBoost.dstHeight; ++r) {
            for (int c = 0; c < baseBoost.dstWidth; ++c) {
                for (int k = 0; k < 3; ++k) {
                    const size_t nIdx = (static_cast<size_t>(r + bPadY) * neutralBoost.dstWidth + (c + bPadX)) * 3 + k;
                    const size_t bIdx = (static_cast<size_t>(r) * baseBoost.dstWidth + c) * 3 + k;
                    assert(neutralBoost.bgr[nIdx] == baseBoost.bgr[bIdx]);
                }
            }
        }

        // 3. Small expandable frame (20x14 where dstW/2 < 14 and dstH/2 < 14): zero clamp UB
        std::vector<uint8_t> sy(20 * 14, 90);
        std::vector<uint8_t> suv(10 * 7, 128);
        const auto smallNeutral = preprocessYuvToRotatedBgr(
            sy.data(), sy.size(), suv.data(), suv.size(), suv.data(), suv.size(),
            20, 14, 20, 10, 1, 0, 256, false, CanvasExpandMode::NeutralBorder
        );
        assert(smallNeutral.dstWidth == 20 + 2 * 10);
        assert(smallNeutral.dstHeight == 14 + 2 * 7);
        assert(smallNeutral.bgr.size() == static_cast<size_t>(smallNeutral.dstWidth) * smallNeutral.dstHeight * 3);
    }

    // ---- Dark CMOS magenta/purple dark-current suppression tests ----
    {
        using rotateyes::CanvasExpandMode;
        using rotateyes::YuvFrameView;
        using rotateyes::fuseAndRestoreDarkBurst;

        // Reproduce dark-room CMOS purple dark-current bias: dark background (Y=4, U=152, V=152)
        // surrounding a genuinely brighter face patch (Y=18, U=128, V=128).
        // Without dark chroma suppression, G clamps to 0 while R/B explode to ~255 neon purple,
        // inverting face-vs-background contrast!
        constexpr int dw = 64, dh = 48;
        std::vector<uint8_t> dy(static_cast<size_t>(dw) * dh, 4);
        std::vector<uint8_t> du(static_cast<size_t>(dw / 2) * (dh / 2), 152);
        std::vector<uint8_t> dv(static_cast<size_t>(dw / 2) * (dh / 2), 152);
        for (int r = 12; r < 36; ++r) {
            for (int c = 20; c < 44; ++c) {
                dy[static_cast<size_t>(r) * dw + c] = 18;
            }
        }
        for (int r = 6; r < 18; ++r) {
            for (int c = 10; c < 22; ++c) {
                du[static_cast<size_t>(r) * (dw / 2) + c] = 128;
                dv[static_cast<size_t>(r) * (dw / 2) + c] = 128;
            }
        }

        const auto boosted = preprocessYuvToRotatedBgr(
            dy.data(), dy.size(), du.data(), du.size(), dv.data(), dv.size(),
            dw, dh, dw, dw / 2, 1, 0, 256, true, CanvasExpandMode::None
        );
        assert(boosted.dstWidth == dw && boosted.dstHeight == dh);
        // Background pixel (2, 2) must stay calm & neutral gray (NO neon purple R/B >> G explosion!)
        const size_t bgIdx = (static_cast<size_t>(2) * dw + 2) * 3;
        const int bgB = boosted.bgr[bgIdx];
        const int bgG = boosted.bgr[bgIdx + 1];
        const int bgR = boosted.bgr[bgIdx + 2];
        assert(std::abs(bgB - bgG) <= 4 && std::abs(bgR - bgG) <= 4);
        assert(bgG < 40);

        // Center face pixel (32, 24) must be clearly brighter than purple-biased dark background!
        const size_t faceIdx = (static_cast<size_t>(24) * dw + 32) * 3;
        const int faceG = boosted.bgr[faceIdx + 1];
        assert(faceG > bgG + 100);

        // Stage 4A/4B dark rescue must zero out deep-shadow (Y <= 8) CMOS purple bias AND strongly
        // neutralize mid-shadow facial pixels (Y=24) under high-ISO magenta cast instead of boosting 1.35x.
        std::vector<uint8_t> dyFace = dy;
        std::vector<uint8_t> duAll(static_cast<size_t>(dw / 2) * (dh / 2), 152);
        std::vector<uint8_t> dvAll(static_cast<size_t>(dw / 2) * (dh / 2), 152);
        for (int r = 12; r < 36; ++r) {
            for (int c = 20; c < 44; ++c) {
                dyFace[static_cast<size_t>(r) * dw + c] = 24;
            }
        }
        YuvFrameView darkView{dyFace.data(), dyFace.size(), duAll.data(), duAll.size(), dvAll.data(), dvAll.size(), dw, dw / 2, 1};
        const auto darkFused = fuseAndRestoreDarkBurst(&darkView, 1, dw, dh);
        assert(darkFused.uPlane[1 * (dw / 2) + 1] == 128);
        assert(darkFused.vPlane[1 * (dw / 2) + 1] == 128);
        const int faceU = darkFused.uPlane[12 * (dw / 2) + 16];
        const int faceV = darkFused.vPlane[12 * (dw / 2) + 16];
        assert(std::abs(faceU - 128) <= 8 && std::abs(faceV - 128) <= 8);

        // Dark room with a bright white pillow (~16% of frame at Y=140) stealing p98 must STILL keep
        // dark-current purple crushed on the adjacent dark face (Y=24, U=152, V=152) and lift face G cleanly.
        std::vector<uint8_t> pillowY = dyFace;
        for (int r = 0; r < dh; ++r) {
            for (int c = 0; c < 10; ++c) {
                pillowY[static_cast<size_t>(r) * dw + c] = 140;
            }
        }
        const auto pillowBoost = preprocessYuvToRotatedBgr(
            pillowY.data(), pillowY.size(), duAll.data(), duAll.size(), dvAll.data(), dvAll.size(),
            dw, dh, dw, dw / 2, 1, 0, 256, true, CanvasExpandMode::None
        );
        const size_t pFaceIdx = (static_cast<size_t>(24) * dw + 32) * 3;
        const int pFaceB = pillowBoost.bgr[pFaceIdx];
        const int pFaceG = pillowBoost.bgr[pFaceIdx + 1];
        const int pFaceR = pillowBoost.bgr[pFaceIdx + 2];
        assert(pFaceG >= 85);
        assert(std::abs(pFaceR - pFaceG) <= 18 && std::abs(pFaceB - pFaceG) <= 18);
    }
}




