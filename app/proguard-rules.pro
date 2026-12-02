# Keep ComponentRegistrar no-arg constructors for ML Kit reflection instantiation under R8 Full Mode (AGP 9+)
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
    *;
}

# Google ML Kit Text Recognition & GMS (rely on bundled consumer-rules.pro + ComponentRegistrar above)
-dontwarn com.google.mlkit.**
-dontwarn com.google.android.gms.**

# NetPass Models
-keep class com.abdulaziz.netpass.model.** { *; }

# OkHttp & Coroutines (CameraX and Coroutines ship their own consumer rules)
-keepattributes *Annotation*
-dontwarn okio.**
-dontwarn okhttp3.**
