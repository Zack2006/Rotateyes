// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

#include "yuv_preprocess.h"
#include "yunet_ncnn.h"

#include <new>
#include <vector>

namespace {
constexpr const char* kTag = "RotateyesNative";
}

extern "C" {

JNIEXPORT jlong JNICALL
Java_dev_rotateyes_vision_impl_NcnnYuNetNative_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jobject assetManagerObj,
    jstring paramAssetPath,
    jstring binAssetPath,
    jint numThreads
) {
    if (!assetManagerObj || !paramAssetPath || !binAssetPath) return 0;
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManagerObj);
    if (!mgr) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "AAssetManager_fromJava returned null");
        return 0;
    }

    const char* paramStr = env->GetStringUTFChars(paramAssetPath, nullptr);
    if (!paramStr) return 0;
    const char* binStr = env->GetStringUTFChars(binAssetPath, nullptr);
    if (!binStr) {
        env->ReleaseStringUTFChars(paramAssetPath, paramStr);
        return 0;
    }

    auto* engine = new (std::nothrow) rotateyes::YuNetNcnnEngine();
    const bool ok = engine && engine->loadFromAssets(mgr, paramStr, binStr, static_cast<int>(numThreads));

    env->ReleaseStringUTFChars(paramAssetPath, paramStr);
    env->ReleaseStringUTFChars(binAssetPath, binStr);

    if (!ok) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "Failed to load YuNet ncnn model from assets");
        delete engine;
        return 0;
    }

    __android_log_print(ANDROID_LOG_INFO, kTag, "YuNet ncnn engine initialized (threads=%d)", numThreads);
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT jobject JNICALL
Java_dev_rotateyes_vision_impl_NcnnYuNetNative_nativeDetectYuv(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray yPlaneArr,
    jbyteArray uPlaneArr,
    jbyteArray vPlaneArr,
    jint srcWidth,
    jint srcHeight,
    jint yRowStride,
    jint uvRowStride,
    jint uvPixelStride,
    jint cwRotateDeg,
    jint maxLongEdge,
    jfloat scoreThreshold,
    jfloat nmsThreshold,
    jboolean enhanceLowLight,
    jboolean returnPreviewRgba,
    jboolean expandPartialFaceCanvas
) {
    if (handle == 0 || !yPlaneArr || !uPlaneArr || !vPlaneArr) {
        return nullptr;
    }

    auto* engine = reinterpret_cast<rotateyes::YuNetNcnnEngine*>(handle);
    if (!engine->isLoaded()) return nullptr;

    const jsize yLen = env->GetArrayLength(yPlaneArr);
    const jsize uLen = env->GetArrayLength(uPlaneArr);
    const jsize vLen = env->GetArrayLength(vPlaneArr);

    jbyte* yBytes = env->GetByteArrayElements(yPlaneArr, nullptr);
    if (!yBytes) return nullptr;
    jbyte* uBytes = env->GetByteArrayElements(uPlaneArr, nullptr);
    if (!uBytes) {
        env->ReleaseByteArrayElements(yPlaneArr, yBytes, JNI_ABORT);
        return nullptr;
    }
    jbyte* vBytes = env->GetByteArrayElements(vPlaneArr, nullptr);
    if (!vBytes) {
        env->ReleaseByteArrayElements(yPlaneArr, yBytes, JNI_ABORT);
        env->ReleaseByteArrayElements(uPlaneArr, uBytes, JNI_ABORT);
        return nullptr;
    }

    rotateyes::PreprocessedFrame pre = rotateyes::preprocessYuvToRotatedBgr(
        reinterpret_cast<const uint8_t*>(yBytes), static_cast<size_t>(yLen),
        reinterpret_cast<const uint8_t*>(uBytes), static_cast<size_t>(uLen),
        reinterpret_cast<const uint8_t*>(vBytes), static_cast<size_t>(vLen),
        static_cast<int>(srcWidth),
        static_cast<int>(srcHeight),
        static_cast<int>(yRowStride),
        static_cast<int>(uvRowStride),
        static_cast<int>(uvPixelStride),
        static_cast<int>(cwRotateDeg),
        static_cast<int>(maxLongEdge),
        enhanceLowLight == JNI_TRUE,
        returnPreviewRgba == JNI_TRUE,
        expandPartialFaceCanvas == JNI_TRUE
    );

    env->ReleaseByteArrayElements(yPlaneArr, yBytes, JNI_ABORT);
    env->ReleaseByteArrayElements(uPlaneArr, uBytes, JNI_ABORT);
    env->ReleaseByteArrayElements(vPlaneArr, vBytes, JNI_ABORT);

    if (pre.dstWidth <= 0 || pre.dstHeight <= 0) {
        return nullptr;
    }

    std::vector<rotateyes::YuNetFace> faces = engine->detectBgr(
        pre.bgr.data(),
        pre.dstWidth,
        pre.dstHeight,
        static_cast<float>(scoreThreshold),
        static_cast<float>(nmsThreshold)
    );

    std::vector<float> flat;
    flat.reserve(faces.size() * 15);
    for (const auto& f : faces) {
        flat.push_back(f.x);
        flat.push_back(f.y);
        flat.push_back(f.w);
        flat.push_back(f.h);
        for (int k = 0; k < 10; ++k) {
            flat.push_back(f.landmarks[k]);
        }
        flat.push_back(f.score);
    }

    jfloatArray flatArr = env->NewFloatArray(static_cast<jsize>(flat.size()));
    if (!flatArr) return nullptr;
    if (!flat.empty()) {
        env->SetFloatArrayRegion(flatArr, 0, static_cast<jsize>(flat.size()), flat.data());
        if (env->ExceptionCheck()) return nullptr;
    }

    jbyteArray previewArr = nullptr;
    if (returnPreviewRgba == JNI_TRUE && !pre.rgba.empty()) {
        previewArr = env->NewByteArray(static_cast<jsize>(pre.rgba.size()));
        if (!previewArr) return nullptr;
        env->SetByteArrayRegion(
            previewArr,
            0,
            static_cast<jsize>(pre.rgba.size()),
            reinterpret_cast<const jbyte*>(pre.rgba.data())
        );
        if (env->ExceptionCheck()) return nullptr;
    }

    jclass outputCls = env->FindClass("dev/rotateyes/vision/impl/NativeProbeOutput");
    if (!outputCls) {
        return nullptr;
    }
    jmethodID ctor = env->GetMethodID(outputCls, "<init>", "([FIIF[B)V");
    if (!ctor) {
        return nullptr;
    }

    return env->NewObject(
        outputCls,
        ctor,
        flatArr,
        static_cast<jint>(pre.dstWidth),
        static_cast<jint>(pre.dstHeight),
        static_cast<jfloat>(pre.meanLuma),
        previewArr
    );
}

JNIEXPORT void JNICALL
Java_dev_rotateyes_vision_impl_NcnnYuNetNative_nativeRelease(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jlong handle
) {
    if (handle != 0) {
        auto* engine = reinterpret_cast<rotateyes::YuNetNcnnEngine*>(handle);
        delete engine;
    }
}

} // extern "C"
