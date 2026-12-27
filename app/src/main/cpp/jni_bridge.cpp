// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Zack2006 (https://github.com/Zack2006/Rotateyes)

#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/log.h>

#include "yuv_preprocess.h"
#include "yunet_ncnn.h"

#include <array>
#include <new>
#include <vector>

namespace {
constexpr const char* kTag = "RotateyesNative";
jclass gOutputClass = nullptr;
jmethodID gOutputCtor = nullptr;
jclass gFusedOutputClass = nullptr;
jmethodID gFusedOutputCtor = nullptr;

// Stop at the first failed JNI operation. The VM owns the array reference
// until native return. Release all acquired planes even on an allocation failure.
struct Plane {
    JNIEnv* env = nullptr;
    jbyteArray array = nullptr;
    jbyte* bytes = nullptr;
    jboolean copied = JNI_FALSE;
    size_t byteCount = 0;

    Plane() = default;
    Plane(const Plane&) = delete;
    Plane& operator=(const Plane&) = delete;
    ~Plane() {
        if (!bytes) return;
        // A direct pin aliases the caller's image, reused by other rotations.
        // Wipe only a VM-created copy before discarding it.
        if (copied == JNI_TRUE) rotateyes::secureZero(bytes, byteCount);
        env->ReleaseByteArrayElements(array, bytes, JNI_ABORT);
    }

    bool pin(JNIEnv* e, jbyteArray a, const uint8_t*& data, size_t& size) {
        if (!a) return false;
        env = e;
        array = a;
        size = static_cast<size_t>(env->GetArrayLength(a));
        if (!size) return false;
        byteCount = size;
        bytes = env->GetByteArrayElements(a, &copied);
        data = reinterpret_cast<const uint8_t*>(bytes);
        return bytes != nullptr;
    }
};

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
    const auto cache = [env](const char* name, const char* signature,
                             jclass& global, jmethodID& ctor) {
        jclass local = env->FindClass(name);
        if (!local) return false;
        ctor = env->GetMethodID(local, "<init>", signature);
        if (ctor) global = reinterpret_cast<jclass>(env->NewGlobalRef(local));
        env->DeleteLocalRef(local);
        return global != nullptr;
    };
    if (!cache("dev/rotateyes/vision/impl/NativeProbeOutput", "([FIIF[B)V",
               gOutputClass, gOutputCtor)) return JNI_ERR;
    if (!cache("dev/rotateyes/vision/impl/NativeFusedYuvOutput", "([B[B[BIIFII)V",
               gFusedOutputClass, gFusedOutputCtor)) {
        env->DeleteGlobalRef(gOutputClass);
        gOutputClass = nullptr;
        gOutputCtor = nullptr;
        return JNI_ERR;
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

    rotateyes::YuNetNcnnEngine* engine = nullptr;
    bool ok = false;
    try {
        engine = new (std::nothrow) rotateyes::YuNetNcnnEngine();
        ok = engine && engine->loadFromAssets(mgr, paramStr, binStr, static_cast<int>(numThreads));
    } catch (...) {
        // Native failures must never unwind through ART.
    }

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
    jint canvasExpandMode
) try {
    if (handle == 0 || !yPlaneArr || !uPlaneArr || !vPlaneArr) {
        return nullptr;
    }

    auto* engine = reinterpret_cast<rotateyes::YuNetNcnnEngine*>(handle);
    if (!engine->isLoaded()) return nullptr;

    const auto expandMode = [&]() {
        switch (canvasExpandMode) {
            case 1: return rotateyes::CanvasExpandMode::NeutralBorder;
            case 2: return rotateyes::CanvasExpandMode::MirrorSides;
            default: return rotateyes::CanvasExpandMode::None;
        }
    }();

    rotateyes::PreprocessedFrame pre;
    BgrScrubGuard bgrScrub{pre.bgr};
    {
        Plane y, u, v;
        rotateyes::YuvFrameView src;
        if (!y.pin(env, yPlaneArr, src.yPlane, src.ySize) ||
            !u.pin(env, uPlaneArr, src.uPlane, src.uSize) ||
            !v.pin(env, vPlaneArr, src.vPlane, src.vSize)) return nullptr;
        pre = rotateyes::preprocessYuvToRotatedBgr(
            src.yPlane, src.ySize, src.uPlane, src.uSize, src.vPlane, src.vSize,
            srcWidth, srcHeight, yRowStride, uvRowStride, uvPixelStride,
            cwRotateDeg, maxLongEdge, enhanceLowLight == JNI_TRUE,
            expandMode
        );
    }

    if (pre.dstWidth <= 0 || pre.dstHeight <= 0) {
        return nullptr;
    }

    auto faces = engine->detectBgr(
        pre.bgr.data(),
        pre.dstWidth,
        pre.dstHeight,
        static_cast<float>(scoreThreshold),
        static_cast<float>(nmsThreshold)
    );

    if (!faces) return nullptr;
    struct FaceVecScrubGuard {
        std::vector<rotateyes::YuNetFace>& vec;
        ~FaceVecScrubGuard() {
            if (!vec.empty()) rotateyes::secureZero(vec.data(), vec.size() * sizeof(rotateyes::YuNetFace));
        }
    } facesGuard{*faces};
    std::vector<float> flat;
    struct FloatVecScrubGuard {
        std::vector<float>& vec;
        ~FloatVecScrubGuard() {
            if (!vec.empty()) rotateyes::secureZero(vec.data(), vec.size() * sizeof(float));
        }
    } flatGuard{flat};
    flat.reserve(faces->size() * 15);
    for (const auto& f : *faces) {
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

    jbyteArray bgrArr = nullptr;
    if (returnBgr == JNI_TRUE && !pre.bgr.empty()) {
        bgrArr = env->NewByteArray(static_cast<jsize>(pre.bgr.size()));
        if (!bgrArr) return nullptr;
    }

    // Allocate every Java object before populating face coordinates or image buffers.
    // A failed allocation or constructor must never leave an unowned copy on the Java heap.
    jobject output = env->NewObject(
        gOutputClass,
        gOutputCtor,
        flatArr,
        static_cast<jint>(pre.dstWidth),
        static_cast<jint>(pre.dstHeight),
        static_cast<jfloat>(pre.meanLuma),
        bgrArr
    );
    if (!output || env->ExceptionCheck()) return nullptr;
    if (!flat.empty()) {
        env->SetFloatArrayRegion(flatArr, 0, static_cast<jsize>(flat.size()), flat.data());
        if (env->ExceptionCheck()) return nullptr;
    }
    if (bgrArr) {
        env->SetByteArrayRegion(
            bgrArr,
            0,
            static_cast<jsize>(pre.bgr.size()),
            reinterpret_cast<const jbyte*>(pre.bgr.data())
        );
        if (env->ExceptionCheck()) return nullptr;
    }

    return output;
} catch (...) {
    return nullptr;
}

JNIEXPORT jfloatArray JNICALL
Java_dev_rotateyes_vision_impl_NcnnYuNetNative_nativeDetectBgrRotated(
    JNIEnv* env,
    jobject /* thiz */,
    jlong handle,
    jbyteArray bgrArr,
    jint srcWidth,
    jint srcHeight,
    jint relCwRotateDeg,
    jfloat scoreThreshold,
    jfloat nmsThreshold
) try {
    if (handle == 0 || !bgrArr || srcWidth <= 0 || srcHeight <= 0 ||
        srcWidth > 4096 || srcHeight > 4096) {
        return nullptr;
    }
    auto* engine = reinterpret_cast<rotateyes::YuNetNcnnEngine*>(handle);
    if (!engine->isLoaded()) return nullptr;

    const uint64_t requiredBytes = static_cast<uint64_t>(srcWidth) * srcHeight * 3u;
    std::optional<std::vector<rotateyes::YuNetFace>> faces;
    {
        Plane bgrPin;
        const uint8_t* bgrPtr = nullptr;
        size_t bgrSize = 0;
        if (!bgrPin.pin(env, bgrArr, bgrPtr, bgrSize) || bgrSize < requiredBytes) return nullptr;
        faces = engine->detectBgrRotated(
            bgrPtr,
            static_cast<int>(srcWidth),
            static_cast<int>(srcHeight),
            static_cast<int>(relCwRotateDeg),
            static_cast<float>(scoreThreshold),
            static_cast<float>(nmsThreshold)
        );
    }

    if (!faces) return nullptr;
    struct FaceVecScrubGuard {
        std::vector<rotateyes::YuNetFace>& vec;
        ~FaceVecScrubGuard() {
            if (!vec.empty()) rotateyes::secureZero(vec.data(), vec.size() * sizeof(rotateyes::YuNetFace));
        }
    } facesGuard{*faces};
    std::vector<float> flat;
    struct FloatVecScrubGuard {
        std::vector<float>& vec;
        ~FloatVecScrubGuard() {
            if (!vec.empty()) rotateyes::secureZero(vec.data(), vec.size() * sizeof(float));
        }
    } flatGuard{flat};
    flat.reserve(faces->size() * 15);
    for (const auto& f : *faces) {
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
    return flatArr;
} catch (...) {
    return nullptr;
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
) try {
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

    std::array<jint, 8> ys, uvs, pixels;
    env->GetIntArrayRegion(yRowStridesObj, 0, n, ys.data());
    if (env->ExceptionCheck()) return nullptr;
    env->GetIntArrayRegion(uvRowStridesObj, 0, n, uvs.data());
    if (env->ExceptionCheck()) return nullptr;
    env->GetIntArrayRegion(uvPixelStridesObj, 0, n, pixels.data());
    if (env->ExceptionCheck() || env->EnsureLocalCapacity(3 * n + 4) < 0) return nullptr;

    rotateyes::FusedYuvFrame fused;
    BgrScrubGuard yScrub{fused.yPlane};
    BgrScrubGuard uScrub{fused.uPlane};
    BgrScrubGuard vScrub{fused.vPlane};
    {
        std::array<Plane, 24> pins;
        std::array<rotateyes::YuvFrameView, 8> views;
        for (jsize i = 0; i < n; ++i) {
            auto& view = views[i];
            const auto get = [env, i](jobjectArray planes) {
                return static_cast<jbyteArray>(env->GetObjectArrayElement(planes, i));
            };
            if (!pins[3*i].pin(env, get(yPlanesObj), view.yPlane, view.ySize) ||
                !pins[3*i+1].pin(env, get(uPlanesObj), view.uPlane, view.uSize) ||
                !pins[3*i+2].pin(env, get(vPlanesObj), view.vPlane, view.vSize)) return nullptr;
            view.yRowStride = ys[i];
            view.uvRowStride = uvs[i];
            view.uvPixelStride = pixels[i];
        }
        fused = rotateyes::fuseAndRestoreDarkBurst(views.data(), n, width, height);
    }

    if (fused.width <= 0 || fused.height <= 0 ||
        fused.yPlane.empty() || fused.uPlane.empty() || fused.vPlane.empty()) {
        return nullptr;
    }

    jbyteArray outY = env->NewByteArray(static_cast<jsize>(fused.yPlane.size()));
    if (!outY) return nullptr;
    jbyteArray outU = env->NewByteArray(static_cast<jsize>(fused.uPlane.size()));
    if (!outU) return nullptr;
    jbyteArray outV = env->NewByteArray(static_cast<jsize>(fused.vPlane.size()));
    if (!outV) return nullptr;
    jobject output = env->NewObject(
        gFusedOutputClass,
        gFusedOutputCtor,
        outY,
        outU,
        outV,
        static_cast<jint>(fused.width),
        static_cast<jint>(fused.height),
        static_cast<jfloat>(fused.rawMeanLuma),
        static_cast<jint>(fused.alignedFrames),
        static_cast<jint>(fused.droppedFrames)
    );
    if (!output || env->ExceptionCheck()) return nullptr;
    env->SetByteArrayRegion(outY, 0, static_cast<jsize>(fused.yPlane.size()),
                            reinterpret_cast<const jbyte*>(fused.yPlane.data()));
    if (env->ExceptionCheck()) return nullptr;
    env->SetByteArrayRegion(outU, 0, static_cast<jsize>(fused.uPlane.size()),
                            reinterpret_cast<const jbyte*>(fused.uPlane.data()));
    if (env->ExceptionCheck()) return nullptr;
    env->SetByteArrayRegion(outV, 0, static_cast<jsize>(fused.vPlane.size()),
                            reinterpret_cast<const jbyte*>(fused.vPlane.data()));
    if (env->ExceptionCheck()) return nullptr;

    return output;
} catch (...) {
    return nullptr;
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
