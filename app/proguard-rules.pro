# Keep JNI native methods and signatures for NativeNeuralLm
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.novaime.android.engine.NativeNeuralLm {
    native <methods>;
    *;
}
-keep class com.novaime.android.engine.NeuralBeamHypothesis { *; }

# Keep Android entrypoints & custom views
-keep public class com.novaime.android.MainActivity
-keep public class com.novaime.android.service.NovaInputMethodService
-keep public class com.novaime.android.ui.sandbox.RestrictedHostEditText {
    public <init>(android.content.Context);
    public <init>(android.content.Context, android.util.AttributeSet);
    public <init>(android.content.Context, android.util.AttributeSet, int);
}

# Keep enum valueOf/values used in SharedPreferences persistence
-keepclassmembers enum com.novaime.android.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Coroutines & Kotlin metadata
-keepattributes Signature, InnerClasses, EnclosingMethod
-dontwarn kotlinx.coroutines.**
