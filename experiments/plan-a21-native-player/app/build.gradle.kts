plugins { id("com.android.application") }
val sourceSha = providers.environmentVariable("GITHUB_SHA").orElse(
    providers.exec { commandLine("git","rev-parse","HEAD") }.standardOutput.asText.map { it.trim() }
)
android {
    namespace = "app.grandvisor.playerpilot"
    compileSdk = 37
    buildFeatures { buildConfig = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url","https://maven-central.storage-download.googleapis.com/maven2")
            it.systemProperty("robolectric.dependency.repo.id","googleMavenCentralMirror")
        }
    }
    defaultConfig {
        applicationId = "app.grandvisor.playerpilot"
        minSdk = 31
        targetSdk = 36
        versionCode = 3
        versionName = "0.3"
        buildConfigField("String","SOURCE_SHA","\""+sourceSha.get()+"\"")
        ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
    }
    // Share only the pure Java deadline guard with the isolated replay worker.
    sourceSets.getByName("main").java.srcDir("../../../app/src/main/java/app/grandvisor/probe")
    sourceSets.getByName("main").assets.srcDir("../../../app/src/androidTest/assets")
    sourceSets.getByName("main").jniLibs.srcDir("../native/out")
}
dependencies { implementation("androidx.media3:media3-exoplayer:1.11.1") }
// Align with the existing GrandVisor platform-resolved AndroidX annotation versions.
dependencies {
    implementation("androidx.annotation:annotation:1.10.0")
    implementation("androidx.annotation:annotation-experimental:1.4.1")
}
dependencies { implementation("androidx.exifinterface:exifinterface:1.3.7") }
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("org.json:json:20240303")
}
