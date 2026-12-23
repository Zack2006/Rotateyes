# Preserve JNI entry points in NcnnYuNetNative
-keep class dev.rotateyes.vision.impl.NcnnYuNetNative {
    native <methods>;
}
-keep class dev.rotateyes.vision.impl.NativeProbeOutput { *; }

# Preserve LiteRT (TFLite) JNI bindings
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
