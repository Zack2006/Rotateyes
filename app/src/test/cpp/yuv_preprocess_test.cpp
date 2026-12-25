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
                rot, 256, false, false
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
        // replicated borders and single final rounding at both filter sizes.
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
            const int k = n >= 3 ? 5 : 7;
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
    }
}

