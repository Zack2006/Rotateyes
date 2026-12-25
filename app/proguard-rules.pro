# Preserve JNI entry points in NcnnYuNetNative
-keep class dev.rotateyes.vision.impl.NcnnYuNetNative {
    native <methods>;
}
-keep class dev.rotateyes.vision.impl.NativeProbeOutput { *; }
-keep class dev.rotateyes.vision.impl.NativeFusedYuvOutput { *; }

# Preserve LiteRT (TFLite) JNI bindings
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**

# Keep Rotateyes overlay view name readable for accessibility diagnostics and filtering
-keepnames class dev.rotateyes.rotation.OverlayRotationController$OrientationOverlayView
