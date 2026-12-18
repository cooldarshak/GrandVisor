plugins { id("com.android.application") }
android {
    namespace="app.grandvisor.a2.slint"
    compileSdk=37
    sourceSets.getByName("main").res.srcDir("../common-res")
    defaultConfig {
        applicationId="app.grandvisor.a2.slint"; minSdk=31; targetSdk=36; versionCode=1; versionName="1"
        ndk { abiFilters += setOf("arm64-v8a","x86_64") }
    }
    sourceSets.getByName("main").jniLibs.srcDir(requireNotNull(System.getenv("A2_SLINT_ABI_DIR")))
}
