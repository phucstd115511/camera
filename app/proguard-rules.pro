# JNI symbols in native_bridge.cpp use the fully qualified NativeBridge class
# and native method names directly; keep both stable for release builds.
-keep class com.magiccam.native.NativeBridge { *; }

# CaptureResult crosses the Intent boundary as a Parcelable; keep its fields
# and generated parceling support from being renamed or removed.
-keep class com.magiccam.domain.** { *; }
-keep class com.magiccam.review.ReviewActivity { *; }
-keep class com.magiccam.MainActivity { *; }

# Preserve native declarations if the broader app rules are tightened later.
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
