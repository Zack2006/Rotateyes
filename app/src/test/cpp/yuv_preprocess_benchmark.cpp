// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

// Build from the project root. For older revisions use the benchmark and preprocessor from the same revision.
// g++ -std=c++17 -O3 -include cstddef app/src/test/cpp/yuv_preprocess_benchmark.cpp app/src/main/cpp/yuv_preprocess.cpp -o yuv_bench
// Compare median process CPU time over multiple alternating runs on the same host.
// This measures only preprocessing. Android camera latency and model inference are excluded.
#include "../../main/cpp/yuv_preprocess.h"
#include <cstdio>
#include <ctime>

int main() {
    constexpr int stride = 336, height = 240;
    std::vector<uint8_t> y(stride * height), u(stride * height / 2), v(stride * height / 2);
    for (size_t i = 0; i < y.size(); ++i) y[i] = i * 47;
    for (size_t i = 0; i < u.size(); ++i) {
        u[i] = i * 29;
        v[i] = i * 7;
    }

    unsigned long long checksum = 0;
    const auto start = std::clock();
    for (int i = 0; i < 100; ++i) {
        for (int rotation : {0, 90, 180, 270}) {
            const auto frame = rotateyes::preprocessYuvToRotatedBgr(
                y.data(), y.size(), u.data(), u.size(), v.data(), v.size(),
                320, height, stride, stride, 2, rotation, 256, false,
                rotateyes::CanvasExpandMode::None
            );
            if (frame.bgr.empty()) return 1;
            // Keep the same sampled red pixels as the earlier RGBA benchmark.
            const auto pixel = (i * 157 + rotation * 22) % (frame.bgr.size() / 3);
            checksum += frame.bgr[pixel * 3 + 2] + frame.meanLuma;
        }
    }
    const double totalMs = (std::clock() - start) * 1e3 / CLOCKS_PER_SEC;
    std::printf("%.1f ms per 400 conversions, checksum %llu\n", totalMs, checksum);
    return checksum == 100747 ? 0 : 1;
}
