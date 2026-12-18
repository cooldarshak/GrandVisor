# Debug-built instrumentation runs against the separately R8-minified benchmark APK.
# Preserve the external Kotlin ABI used by the runner, not the application classes.
# Enabled only for the CI minified-native proof; normal release is unaffected.
-keep class kotlin.** { *; }
-keep interface com.google.android.gms.cast.framework.OptionsProvider { *; }
-keep class com.google.android.gms.cast.framework.CastOptions {
    public java.lang.String getReceiverApplicationId();
}

-keep class app.grandvisor.R4UpgradeProof { *; }
-keep class androidx.tracing.Trace { *; }
-keep class app.grandvisor.BuildConfig { *; }
-keep class app.grandvisor.scene.SingleDecoderSceneTestActivity { *; }
