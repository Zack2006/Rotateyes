# Preserve JNI entry points in NcnnYuNetNative
-keep class dev.rotateyes.vision.impl.NcnnYuNetNative {
    native <methods>;
}
-keep class dev.rotateyes.vision.impl.NativeProbeOutput { *; }
