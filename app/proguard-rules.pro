# Compose, Media3 and Coil supply their own consumer rules.
# The Cast framework loads this exact class name from AndroidManifest metadata.
# Keep only this reflective entry point and its contract; avoid broad package keeps.
-keep class app.grandvisor.cast.CastOptionsProvider {
    public <init>();
    public com.google.android.gms.cast.framework.CastOptions getCastOptions(android.content.Context);
    public java.util.List getAdditionalSessionProviders(android.content.Context);
}
# Keep the actual JNI descriptors only. The proof test invokes the ABI
# without requiring unrelated obfuscated production wrapper classes.
-keepclasseswithmembers,includedescriptorclasses class app.grandvisor.tiled.NativeStitchingEngine {
    native <methods>;
}
# NativeHotPath and HudSwappy carry @Keep in source.

-keepclasseswithmembers,includedescriptorclasses class app.grandvisor.tiled.NativeProgressiveDownload {
    native <methods>;
}
-keepclasseswithmembers,includedescriptorclasses class app.grandvisor.NativePlanRHttp {
    native <methods>;
}
# A2 shadow diagnostic, used by the independently qualified native parity test.
-keepclasseswithmembers,includedescriptorclasses class app.grandvisor.NativeSessionShadow {
    native <methods>;
}
