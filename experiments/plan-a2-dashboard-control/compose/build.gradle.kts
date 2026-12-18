plugins { id("com.android.application"); id("org.jetbrains.kotlin.plugin.compose") }
android {
    namespace="app.grandvisor.a2.compose"
    compileSdk=37
    sourceSets.getByName("main").res.srcDir("../common-res")
    defaultConfig { applicationId="app.grandvisor.a2.compose"; minSdk=31; targetSdk=36; versionCode=1; versionName="1"; ndk { abiFilters += setOf("arm64-v8a","x86_64") } }
    buildFeatures { compose=true }
}
dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.activity:activity-compose:1.11.0")
}
