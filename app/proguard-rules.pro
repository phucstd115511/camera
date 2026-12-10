# ZoomForge Cam — ProGuard rules
#
# Keep the JNI bridge so reflection from native code keeps working.
# Keep data classes used as JNI/Parcelables across the process boundary.

-keep public class com.example.zoomforge.native.NativeBridge {
    public protected *;
}
-keep class com.example.zoomforge.domain.** { *; }
-keep class com.example.zoomforge.review.ReviewActivity { *; }
-keep class com.example.zoomforge.MainActivity { *; }

# Compose: keep composables referenced by lambdas in previews.
-keepnames class com.example.zoomforge.ui.** { *; }

# Gson: keep serialized fields.
-keepattributes Signature
-keepattributes *Annotation*
-keepclassmembers class * {
    @com.google.gson.annotations.SerializedName <fields>;
}

# Do not obfuscate native method names (they are looked up by name).
-keepnames class com.example.zoomforge.native.NativeBridge {
    native <methods>;
}