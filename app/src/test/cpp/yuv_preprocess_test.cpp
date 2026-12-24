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
            width, height, yStride, uvStride, step, 90, 256, false, false, true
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
    assert(tiny.rgba.empty() && tiny.meanLuma == 128);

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
                width, height, yStride, uvStride, stride, rotation, edge, enhance, true, partial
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
                        for (int k = 0; k < 3; ++k) assert(frame.rgba[i*4+k] == frame.bgr[i*3+2-k]);
                        assert(frame.rgba[i*4+3] == 255);
                    }
                }
                assert(frame.meanLuma == float(luma) / (frame.dstWidth * frame.dstHeight));
                const auto partial = convert(rotation, edge, true, true);
                assert(partial.dstWidth > frame.dstWidth && partial.dstHeight > frame.dstHeight);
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
}
