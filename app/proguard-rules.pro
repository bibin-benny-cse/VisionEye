# VisionEye R8 / ProGuard keep rules (loaded when release optimization is enabled)

# Preserve JNI methods and callback classes for AndroidUSBCamera / libuvc / libnative
-keep class com.jiangdg.** { *; }
-keepclassmembers class com.jiangdg.** {
    native <methods>;
}
-keep class com.serenegiant.** { *; }
-keepclassmembers class com.serenegiant.** {
    native <methods>;
}
-dontwarn com.jiangdg.**
-dontwarn com.serenegiant.**

# Preserve TensorFlow Lite GPU delegate JNI & reflection classes when R8 is enabled
-keep class org.tensorflow.lite.gpu.** { *; }
-keepclassmembers class org.tensorflow.lite.gpu.** {
    native <methods>;
}
