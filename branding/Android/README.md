# GrandVisor Android assets

Merge the res folder into the application module's src/main/res. Set these attributes on the existing application element in AndroidManifest.xml.

    android:icon="@mipmap/gv_launcher"
    android:roundIcon="@mipmap/gv_launcher"
    android:banner="@drawable/gv_banner"

The shared adaptive artwork uses the system mask for round and square launchers. API 26+ uses the two-layer icon. API 33+ includes a monochrome helmet for themed icons. Legacy launchers use the square icon at 48, 72, 96, 144 or 192 px. The TV banner is 320 × 180 at xhdpi.

For an Android 12+ system splash, use @mipmap/gv_foreground on @color/gv_navy. The complete horizontal logo fits a landscape in-app screen. Verify launcher and splash appearance on your target devices.

The resources compiled and linked with AAPT2 against Android SDK 36 in an isolated test manifest. No app files have been changed.
