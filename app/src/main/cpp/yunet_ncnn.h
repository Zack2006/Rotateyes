// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#pragma once

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#ifdef __ANDROID__
#include <android/asset_manager.h>
#endif

#include "net.h"

namespace rotateyes {

struct YuNetFace {
    float x = 0.f;
    float y = 0.f;
    float w = 0.f;
    float h = 0.f;
    // Landmarks: [rightEye, leftEye, nose, rightMouth, leftMouth]
    float landmarks[10] = {0.f};
    float score = 0.f;
};

/**
 * Lock-free, thread-safe, self-scrubbing ncnn allocator:
 * - Avoids PoolAllocator mutexes (eliminating lock-leak deadlocks across -fno-exceptions frames).
 * - Scrubs all tensor payloads (including shallow conv_0 feature maps) with secureZero() on free.
 */
class ScrubbingAllocator final : public ncnn::Allocator {
public:
    ScrubbingAllocator() = default;
    ~ScrubbingAllocator() override = default;

    void* fastMalloc(size_t size) override;
    void fastFree(void* ptr) override;
};

/**
 * High-efficiency Tencent ncnn runner for OpenCV Zoo YuNet (dynamic H/W, FP16).
 * Compiles identically on Android ARM64/ARMv7 and Linux x86_64 for host parity testing.
 */
class YuNetNcnnEngine {
public:
    YuNetNcnnEngine() = default;
    YuNetNcnnEngine(const YuNetNcnnEngine&) = delete;
    YuNetNcnnEngine& operator=(const YuNetNcnnEngine&) = delete;
    ~YuNetNcnnEngine();

#ifdef __ANDROID__
    bool loadFromAssets(
        AAssetManager* assetManager,
        const char* paramPath,
        const char* binPath,
        int numThreads = 2
    );
#endif

#ifndef __ANDROID__
    bool loadFromFiles(
        const char* paramPath,
        const char* binPath,
        int numThreads = 2
    );
#endif

    /**
     * Detects faces from packed BGR uint8 [width * height * 3].
     * nullopt means inference failed. An empty vector is a valid negative observation.
     * Matches OpenCV FaceDetectorYN (BGR [0..255], bottom-right zero pad to multiple of 32).
     */
    std::optional<std::vector<YuNetFace>> detectBgr(
        const uint8_t* bgr,
        int width,
        int height,
        float scoreThreshold = 0.62f,
        float nmsThreshold = 0.30f,
        int topK = 500
    ) const;

    /**
     * Detects faces directly from a packed BGR uint8 [srcWidth * srcHeight * 3] frame rotated
     * clockwise by relCwRotateDeg in {0, 90, 180, 270}, without allocating an intermediate BGR buffer.
     * Output face coordinates are in the rotated frame dimensions.
     */
    std::optional<std::vector<YuNetFace>> detectBgrRotated(
        const uint8_t* bgr,
        int srcWidth,
        int srcHeight,
        int relCwRotateDeg,
        float scoreThreshold = 0.62f,
        float nmsThreshold = 0.30f,
        int topK = 500
    ) const;

    bool isLoaded() const { return loaded_; }

private:
    void configureOptions(int numThreads);
    bool cacheBlobIndices();
    static float computeIoU(const YuNetFace& a, const YuNetFace& b);

    // Declared before net_ so net_ is always destroyed while allocator_ is still alive.
    mutable ScrubbingAllocator allocator_;
    ncnn::Net net_;
    bool loaded_ = false;
    int numThreads_ = 2;
    int inBlobIdx_ = -1;
    int clsBlobIdx_[3] = {-1, -1, -1};
    int objBlobIdx_[3] = {-1, -1, -1};
    int bboxBlobIdx_[3] = {-1, -1, -1};
    int kpsBlobIdx_[3] = {-1, -1, -1};
};

} // namespace rotateyes
