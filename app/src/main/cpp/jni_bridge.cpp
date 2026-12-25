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
jclass gOutputClass = nullptr;
jmethodID gOutputCtor = nullptr;
jclass gFusedOutputClass = nullptr;
jmethodID gFusedOutputCtor = nullptr;

struct BgrScrubGuard {
    std::vector<uint8_t>& buf;
    ~BgrScrubGuard() {
        if (!buf.empty()) {
            rotateyes::secureZero(buf.data(), buf.size());
        }
    }
};
} // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* /* reserved */) {
    JNIEnv* env = nullptr;
    if (!vm || vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass localCls = env->FindClass("dev/rotateyes/vision/impl/NativeProbeOutput");
    if (localCls) {
        gOutputClass = reinterpret_cast<jclass>(env->NewGlobalRef(localCls));
        gOutputCtor = env->GetMethodID(localCls, "<init>", "([FIIF[B)V");
        env->DeleteLocalRef(localCls);
    }
    jclass localFusedCls = env->FindClass("dev/rotateyes/vision/impl/NativeFusedYuvOutput");
    if (localFusedCls) {
        gFusedOutputClass = reinterpret_cast<jclass>(env->NewGlobalRef(localFusedCls));
        gFusedOutputCtor = env->GetMethodID(localFusedCls, "<init>", "([B[B[BIIFII)V");
        env->DeleteLocalRef(localFusedCls);
    }
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void* /* reserved */) {
    JNIEnv* env = nullptr;
    if (vm && vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK && env) {
        if (gOutputClass) {
            env->DeleteGlobalRef(gOutputClass);
            gOutputClass = nullptr;
        }
        gOutputCtor = nullptr;
        if (gFusedOutputClass) {
            env->DeleteGlobalRef(gFusedOutputClass);
            gFusedOutputClass = nullptr;
        }
        gFusedOutputCtor = nullptr;
    }
}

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
    jboolean returnBgr,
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
        expandPartialFaceCanvas == JNI_TRUE
    );
    // Guarantee pre.bgr is scrubbed on EVERY exit path (including OOM / JNI exceptions).
    BgrScrubGuard bgrScrub{pre.bgr};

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

    jbyteArray bgrArr = nullptr;
    if (returnBgr == JNI_TRUE && !pre.bgr.empty()) {
        bgrArr = env->NewByteArray(static_cast<jsize>(pre.bgr.size()));
        if (!bgrArr) return nullptr;
        env->SetByteArrayRegion(
            bgrArr,
            0,
            static_cast<jsize>(pre.bgr.size()),
            reinterpret_cast<const jbyte*>(pre.bgr.data())
        );
        if (env->ExceptionCheck()) return nullptr;
    }

    jclass outputCls = gOutputClass;
    jmethodID ctor = gOutputCtor;
    jclass fallbackLocalCls = nullptr;
    if (!outputCls || !ctor) {
        fallbackLocalCls = env->FindClass("dev/rotateyes/vision/impl/NativeProbeOutput");
        if (!fallbackLocalCls) return nullptr;
        ctor = env->GetMethodID(fallbackLocalCls, "<init>", "([FIIF[B)V");
        if (!ctor) {
            env->DeleteLocalRef(fallbackLocalCls);
            return nullptr;
        }
        outputCls = fallbackLocalCls;
    }

    jobject result = env->NewObject(
        outputCls,
        ctor,
        flatArr,
        static_cast<jint>(pre.dstWidth),
        static_cast<jint>(pre.dstHeight),
        static_cast<jfloat>(pre.meanLuma),
        bgrArr
    );
    if (fallbackLocalCls) {
        env->DeleteLocalRef(fallbackLocalCls);
    }
    return result;
}

JNIEXPORT jobject JNICALL
Java_dev_rotateyes_vision_impl_NcnnYuNetNative_nativeFuseAndRestoreDarkBurst(
    JNIEnv* env,
    jobject /* thiz */,
    jobjectArray yPlanesObj,
    jobjectArray uPlanesObj,
    jobjectArray vPlanesObj,
    jintArray yRowStridesObj,
    jintArray uvRowStridesObj,
    jintArray uvPixelStridesObj,
    jint width,
    jint height
) {
    if (!yPlanesObj || !uPlanesObj || !vPlanesObj ||
        !yRowStridesObj || !uvRowStridesObj || !uvPixelStridesObj) {
        return nullptr;
    }
    const jsize n = env->GetArrayLength(yPlanesObj);
    if (n <= 0 || n > 8 ||
        env->GetArrayLength(uPlanesObj) != n ||
        env->GetArrayLength(vPlanesObj) != n ||
        env->GetArrayLength(yRowStridesObj) != n ||
        env->GetArrayLength(uvRowStridesObj) != n ||
        env->GetArrayLength(uvPixelStridesObj) != n) {
        return nullptr;
    }

    jint* yStrides = env->GetIntArrayElements(yRowStridesObj, nullptr);
    jint* uvStrides = env->GetIntArrayElements(uvRowStridesObj, nullptr);
    jint* uvPixStrides = env->GetIntArrayElements(uvPixelStridesObj, nullptr);
    if (!yStrides || !uvStrides || !uvPixStrides) {
        if (yStrides) env->ReleaseIntArrayElements(yRowStridesObj, yStrides, JNI_ABORT);
        if (uvStrides) env->ReleaseIntArrayElements(uvRowStridesObj, uvStrides, JNI_ABORT);
        if (uvPixStrides) env->ReleaseIntArrayElements(uvPixelStridesObj, uvPixStrides, JNI_ABORT);
        return nullptr;
    }

    struct PinnedFrame {
        jbyteArray yArr = nullptr;
        jbyteArray uArr = nullptr;
        jbyteArray vArr = nullptr;
        jbyte* yPtr = nullptr;
        jbyte* uPtr = nullptr;
        jbyte* vPtr = nullptr;
    };
    std::vector<PinnedFrame> pinned(static_cast<size_t>(n));
    std::vector<rotateyes::YuvFrameView> views(static_cast<size_t>(n));
    bool pinOk = true;

    for (jsize i = 0; i < n; ++i) {
        auto& p = pinned[static_cast<size_t>(i)];
        p.yArr = reinterpret_cast<jbyteArray>(env->GetObjectArrayElement(yPlanesObj, i));
        p.uArr = reinterpret_cast<jbyteArray>(env->GetObjectArrayElement(uPlanesObj, i));
        p.vArr = reinterpret_cast<jbyteArray>(env->GetObjectArrayElement(vPlanesObj, i));
        if (!p.yArr || !p.uArr || !p.vArr) {
            pinOk = false;
            break;
        }
        p.yPtr = env->GetByteArrayElements(p.yArr, nullptr);
        p.uPtr = env->GetByteArrayElements(p.uArr, nullptr);
        p.vPtr = env->GetByteArrayElements(p.vArr, nullptr);
        if (!p.yPtr || !p.uPtr || !p.vPtr) {
            pinOk = false;
            break;
        }
        auto& v = views[static_cast<size_t>(i)];
        v.yPlane = reinterpret_cast<const uint8_t*>(p.yPtr);
        v.ySize = static_cast<size_t>(env->GetArrayLength(p.yArr));
        v.uPlane = reinterpret_cast<const uint8_t*>(p.uPtr);
        v.uSize = static_cast<size_t>(env->GetArrayLength(p.uArr));
        v.vPlane = reinterpret_cast<const uint8_t*>(p.vPtr);
        v.vSize = static_cast<size_t>(env->GetArrayLength(p.vArr));
        v.yRowStride = static_cast<int>(yStrides[i]);
        v.uvRowStride = static_cast<int>(uvStrides[i]);
        v.uvPixelStride = static_cast<int>(uvPixStrides[i]);
    }

    rotateyes::FusedYuvFrame fused;
    if (pinOk) {
        fused = rotateyes::fuseAndRestoreDarkBurst(
            views.data(),
            static_cast<int>(n),
            static_cast<int>(width),
            static_cast<int>(height)
        );
    }

    for (auto& p : pinned) {
        if (p.yPtr) env->ReleaseByteArrayElements(p.yArr, p.yPtr, JNI_ABORT);
        if (p.uPtr) env->ReleaseByteArrayElements(p.uArr, p.uPtr, JNI_ABORT);
        if (p.vPtr) env->ReleaseByteArrayElements(p.vArr, p.vPtr, JNI_ABORT);
        if (p.yArr) env->DeleteLocalRef(p.yArr);
        if (p.uArr) env->DeleteLocalRef(p.uArr);
        if (p.vArr) env->DeleteLocalRef(p.vArr);
    }
    env->ReleaseIntArrayElements(yRowStridesObj, yStrides, JNI_ABORT);
    env->ReleaseIntArrayElements(uvRowStridesObj, uvStrides, JNI_ABORT);
    env->ReleaseIntArrayElements(uvPixelStridesObj, uvPixStrides, JNI_ABORT);

    BgrScrubGuard yScrub{fused.yPlane};
    BgrScrubGuard uScrub{fused.uPlane};
    BgrScrubGuard vScrub{fused.vPlane};

    if (!pinOk || fused.width <= 0 || fused.height <= 0 ||
        fused.yPlane.empty() || fused.uPlane.empty() || fused.vPlane.empty()) {
        return nullptr;
    }

    jbyteArray outY = env->NewByteArray(static_cast<jsize>(fused.yPlane.size()));
    jbyteArray outU = env->NewByteArray(static_cast<jsize>(fused.uPlane.size()));
    jbyteArray outV = env->NewByteArray(static_cast<jsize>(fused.vPlane.size()));
    if (!outY || !outU || !outV) return nullptr;
    env->SetByteArrayRegion(outY, 0, static_cast<jsize>(fused.yPlane.size()),
                            reinterpret_cast<const jbyte*>(fused.yPlane.data()));
    env->SetByteArrayRegion(outU, 0, static_cast<jsize>(fused.uPlane.size()),
                            reinterpret_cast<const jbyte*>(fused.uPlane.data()));
    env->SetByteArrayRegion(outV, 0, static_cast<jsize>(fused.vPlane.size()),
                            reinterpret_cast<const jbyte*>(fused.vPlane.data()));
    if (env->ExceptionCheck()) return nullptr;

    jclass outputCls = gFusedOutputClass;
    jmethodID ctor = gFusedOutputCtor;
    jclass fallbackLocalCls = nullptr;
    if (!outputCls || !ctor) {
        fallbackLocalCls = env->FindClass("dev/rotateyes/vision/impl/NativeFusedYuvOutput");
        if (!fallbackLocalCls) return nullptr;
        ctor = env->GetMethodID(fallbackLocalCls, "<init>", "([B[B[BIIFII)V");
        if (!ctor) {
            env->DeleteLocalRef(fallbackLocalCls);
            return nullptr;
        }
        outputCls = fallbackLocalCls;
    }

    jobject result = env->NewObject(
        outputCls,
        ctor,
        outY,
        outU,
        outV,
        static_cast<jint>(fused.width),
        static_cast<jint>(fused.height),
        static_cast<jfloat>(fused.rawMeanLuma),
        static_cast<jint>(fused.alignedFrames),
        static_cast<jint>(fused.droppedFrames)
    );
    if (fallbackLocalCls) {
        env->DeleteLocalRef(fallbackLocalCls);
    }
    return result;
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
