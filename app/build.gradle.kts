import java.security.MessageDigest
import java.time.LocalDateTime
import java.util.Properties
import java.time.format.DateTimeFormatter

// Release signing lives outside the project (see keystore.properties); without it, release
// builds stay unsigned and only debug builds work.
val keystoreProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}


tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    // Conscrypt on JDK 21 reads InetAddress.holder during the real loopback
    // certificate handshake. Open java.net only in the forked test JVM.
    jvmArgs("--add-opens=java.base/java.net=ALL-UNNAMED")
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = true
    }
}

val hudSwappyProof = System.getenv("PITWALL_ENABLE_HUD_SWAPPY") == "1"
// Only the exact-source proof workflow supplies this directory, after one
// successful native build. Both APKs consume the same already-stripped ELF.
val hudSwappyJniDir = System.getenv("PITWALL_HUD_SWAPPY_JNI_DIR")?.takeIf { it.isNotBlank() }
require(hudSwappyJniDir == null || (hudSwappyProof && rootProject.file(hudSwappyJniDir).isDirectory)) {
    "Staged HUD JNI directory requires proof mode and an existing directory"
}
val hudSwappyAar = if (hudSwappyProof) configurations.detachedConfiguration(
    dependencies.create("androidx.games:games-frame-pacing:2.1.3@aar")
).apply { isTransitive = false } else null

// AGP 9 rejects a Provider passed to the legacy Android SourceSet API.
// A typed output property lets the Variant API wire both the generated
// directory and its producer into asset merging, lint and packaging.
abstract class PrepareHudSwappyAttribution : Exec() {
    @get:org.gradle.api.tasks.OutputDirectory
    abstract val generatedAssets: org.gradle.api.file.DirectoryProperty
}

androidComponents {
    onVariants { variant ->
        if (hudSwappyProof) {
            val script = rootProject.file("scripts/prepare_hud_swappy_attribution.py")
            val aar = checkNotNull(hudSwappyAar)
            val suffix = variant.name.replaceFirstChar { it.uppercaseChar() }
            val producer = tasks.register<PrepareHudSwappyAttribution>("prepare${suffix}HudSwappyAttribution") {
                inputs.file(script)
                inputs.files(aar)
                // Each variant has a distinct output: debug and benchmark may
                // be assembled concurrently without writing the same files.
                generatedAssets.set(layout.buildDirectory.dir("generated/hudSwappyAssets/${variant.name}"))
                doFirst {
                    commandLine("python3", script.absolutePath, aar.singleFile.absolutePath,
                        generatedAssets.get().asFile.absolutePath)
                }
            }
            checkNotNull(variant.sources.assets).addGeneratedSourceDirectory(
                producer, PrepareHudSwappyAttribution::generatedAssets
            )
        }
    }
}

// Source compatibility is distinct from exact APK provenance. Exclude only
// diagnostic orchestration; native, renderer, playback and dependency changes
// remain conservative invalidators. Measurement contract revisions below must
// be bumped for any change to the corresponding collection semantics.
val planJWorkloadKey = run {
    val excluded = setOf("PlanJAutoBenchmark.kt", "PlanJBenchmarkSafety.kt", "PlanJDiagnosticCompression.kt", "PlanJCompressedLogs.kt",
        "PitwallShellDiagnosticsService.kt", "ShizukuDiagnostics.kt", "PlanJTraceCoverage.kt",
        "DiagnosticLogs.kt", "PlanJBatteryCapture.kt", "PlanJBatteryEvidence.kt",
        "grandvisor-director-qualified-routes.json")
    val digest = MessageDigest.getInstance("SHA-256")
    val root = rootProject.projectDir
    val sources = listOf("app/src/main", "app/src/debug", "native/architecture-g/src")
        .flatMap { dir -> rootProject.file(dir).walkTopDown().filter { it.isFile && it.name !in excluded }.toList() }
    val buildInputs = listOf("app/build.gradle.kts", "build.gradle.kts", "settings.gradle.kts",
        "gradle.properties", "native/architecture-g/Cargo.toml", "native/architecture-g/Cargo.lock")
        .map { rootProject.file(it) }.filter { it.isFile }
    (sources + buildInputs).distinct().sortedBy { it.relativeTo(root).invariantSeparatorsPath }.forEach { file ->
        digest.update(file.relativeTo(root).invariantSeparatorsPath.toByteArray(Charsets.UTF_8))
        digest.update(0.toByte())
        file.inputStream().use { stream ->
            val buffer = ByteArray(65536)
            while (true) { val n = stream.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        digest.update(0.toByte())
    }
    digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
}

android {
    namespace = "app.grandvisor"
    // Compose 1.13 and Material3 1.5 AAR metadata require Android API 37.
    // Android 12 (API 31) is the approved minimum for phones and TVs; preserve targetSdk 36.
    compileSdk = 37

    defaultConfig {
        applicationId = "app.grandvisor"
        minSdk = 31
        targetSdk = 36
        // CI builds get a monotonically increasing version code so a same-signature APK installs
        // over the previous one instead of being rejected as a downgrade.
        val ciRun = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0
        // Manual official releases MUST reuse the verified green debug build
        // number. GitHub workflow run numbers are independent between workflows;
        // using the new release workflow's counter would downgrade the APK.
        val verifiedRun = System.getenv("PITWALL_VERIFIED_DEBUG_RUN_NUMBER")
            ?.takeIf { it.isNotBlank() }?.toIntOrNull()
        require(verifiedRun == null || verifiedRun in 1..1_000_000) {
            "Invalid accepted debug build number for a Pitwall release"
        }
        // The first run in this repository must upgrade the previous installation.
        // Accepted runs from this repository use the same offset as candidate runs.
        val appRun = (verifiedRun ?: ciRun).let { if (it == 0) 0 else Math.addExact(it, 1236) }
        require(appRun in 0..1_000_000) { "Pitwall build number exceeds the supported release range" }
        // Debug numbers are even; the signed official APK for the accepted
        // same-code build is odd and therefore installs over that debug APK.
        // The NEXT debug run is even again and still upgrades in place.
        // Keeping versionName in the same numerical sequence also makes the
        // existing GitHub updater offer a same-source accepted release.
        val isOfficial = System.getenv("PITWALL_OFFICIAL_RELEASE") == "true"
        require(!isOfficial || verifiedRun != null) { "Official releases require an accepted green debug run" }
        val versionSerial = appRun * 2 + if (isOfficial) 1 else 0
        versionCode = 100_000 + versionSerial
        versionName = "1.0.$versionSerial"
        testInstrumentationRunner = "app.grandvisor.tiled.MinifiedNativeProofRunner"
        val builtAt = System.getenv("PITWALL_BUILT_AT")?.takeIf { it.matches(Regex("[A-Za-z]{3} [0-9]{1,2}, [0-9]{2}:[0-9]{2}")) }
            ?: LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMM d, HH:mm"))
        val castReceiverId = System.getenv("PITWALL_CAST_RECEIVER_ID").orEmpty().trim().uppercase()
        require(castReceiverId.isEmpty() || castReceiverId.matches(Regex("[0-9A-F]{8}"))) {
            "PITWALL_CAST_RECEIVER_ID must be the eight-character app ID from the Google Cast Console"
        }
        buildConfigField("String", "CAST_RECEIVER_APP_ID", "\"$castReceiverId\"")
        buildConfigField("String", "BUILT_AT", "\"$builtAt\"")
        val sourceSha = System.getenv("GITHUB_SHA")?.takeIf { it.matches(Regex("[0-9a-f]{40}")) } ?: "UNKNOWN"
        buildConfigField("String", "SOURCE_SHA", "\"$sourceSha\"")
        buildConfigField("String", "PLAN_J_WORKLOAD_KEY", "\"$planJWorkloadKey\"")
        buildConfigField("String", "PLAN_J_NATIVE_KEY", "\"native-90s-128k-1g-v2\"")
        buildConfigField("String", "PLAN_J_JAVA_KEY", "\"java-single-25s-1g-v3\"")
        buildConfigField("String", "PLAN_J_SYSTEM_KEY", "\"system-60s-1g-v3\"")
        buildConfigField("String", "PLAN_J_WINDOW_KEY", "\"sealed-windows-v2\"")
        buildConfigField("boolean", "HUD_SWAPPY_PROOF", hudSwappyProof.toString())
        // Where updates come from (owner/repo on GitHub). A fork points this at its own releases.
        buildConfigField("String", "UPDATE_REPO", "\"cooldarshak/GrandVisor\"")
    }

    signingConfigs {
        create("release") {
            if (keystoreProps.isNotEmpty()) {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        // CI debug APKs use the same persistent key as release builds when keystore.properties
        // is supplied. This is essential: hosted runners' default debug keys change every run.
        debug {
            if (keystoreProps.isNotEmpty()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        // The build to share: signed with its own key and shrunk by R8 (the icon set alone is ~40 MB
        // unshrunk), so it installs like a normal app instead of a debug build.
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
        // Release-equivalent, non-debuggable app for physical FrameTimingMetric runs.
        // Keep the same signing identity when a persistent CI key is configured.
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = if (keystoreProps.isNotEmpty()) signingConfigs.getByName("release")
                else signingConfigs.getByName("debug")
            matchingFallbacks += "release"
            isDebuggable = false
            // Rule generation must retain source names so the release R8 run can rewrite the profile.
            if (System.getenv("GRANDVISOR_GENERATE_BASELINE_PROFILE") == "1") {
                isMinifyEnabled = false
                isShrinkResources = false
            }
            if (System.getenv("PITWALL_MINIFIED_NATIVE_PROOF") == "1") {
                proguardFile("proguard-instrumentation-proof.pro")
            }
        }
        // The release build under its own app ID, to smoke-test shrinking on a phone without
        // replacing the installed app.
        create("smoke") {
            initWith(getByName("release"))
            applicationIdSuffix = ".smoke"
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            // Robolectric fetches android-all-instrumented outside Gradle's resolver. CI
            // runners can receive HTTP 429 from both Maven Central endpoints. Use Google's
            // documented mirror of Maven Central for these runtime-only test SDK jars.
            it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
            it.systemProperty("robolectric.dependency.repo.id", "googleMavenCentralMirror")
            // Default is API 36 (robolectric.properties). Explicit API
            // 33/34 device coverage must also execute: filtering to 36
            // alone produces misleading zero-duration class placeholders
            // rather than actually running those annotated tests.
            it.systemProperty("robolectric.enabledSdks", "33,34,36")
        }
    }

    // CI generates this disposable MP4 from the complementary synthetic tile slices.
    // It is included only in the instrumentation APK and never shipped in the app.
    val hevcTileFixtureDirectory = System.getenv("GRANDVISOR_HEVC_TILE_FIXTURE_DIR")
    if (!hevcTileFixtureDirectory.isNullOrBlank()) {
        sourceSets.getByName("androidTest").assets.srcDir(hevcTileFixtureDirectory)
    }

    // Preserve the normal debug-only JNI packaging. A proof-only workflow
    // may additionally assemble the minified benchmark with identical JNI
    // libraries; never enable this for the published release/benchmark.
    val g0JniDir = System.getenv("PITWALL_G0_JNI_LIB_DIR")
    if (!g0JniDir.isNullOrBlank()) {
        sourceSets.getByName("debug").jniLibs.srcDir(g0JniDir)
        if (System.getenv("PITWALL_MINIFIED_NATIVE_PROOF") == "1") {
            sourceSets.getByName("benchmark").jniLibs.srcDir(g0JniDir)
        }
    }

    // Nonshipping benchmark host; the release source set remains unchanged.
    sourceSets.named("benchmark") { kotlin.directories += "src/debug/java" }
    if (hudSwappyProof) {
        sourceSets.getByName("main").assets.srcDir("src/hudSwappyProof/assets")
        ndkVersion = "28.2.13676358"
        if (hudSwappyJniDir == null) {
            externalNativeBuild { cmake { path = file("src/main/cpp/hud/CMakeLists.txt"); version = "3.22.1" } }
        } else {
            // Do not invoke CMake again or let variant-specific strip tasks
            // rewrite the canonical bytes. The staged inputs are stripped
            // once by the debug native build and audited against both APKs.
            sourceSets.getByName("main").jniLibs.srcDir(hudSwappyJniDir)
            packaging { jniLibs { keepDebugSymbols += setOf("**/libpitwall_hud_swappy.so", "**/libc++_shared.so") } }
        }
        defaultConfig {
            ndk { abiFilters += setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64") }
            // Prefab resolves all modules in the pinned AAR, including the
            // shared swappy module, even when our bridge links swappy_static.
            // Match the upstream libc++ ABI for all four proof ABIs.
            if (hudSwappyJniDir == null) {
                externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
            }
        }
    }
    buildFeatures {
        if (hudSwappyProof && hudSwappyJniDir == null) prefab = true
        compose = true
        buildConfig = true
    }
}

dependencies {
    val media3 = "1.11.1"
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    if (System.getenv("PITWALL_MINIFIED_NATIVE_PROOF") == "1") {
        add("benchmarkImplementation", "androidx.tracing:tracing:1.2.0")
    }
    if (hudSwappyProof) implementation("androidx.games:games-frame-pacing") { version { strictly("2.1.3") } }

    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    // The app uses the Android Cast sender UI and Default Media Receiver for the composed
    // archive HEVC stream. Scene/layout customization remains receiver-side.
    implementation("androidx.appcompat:appcompat:1.7.0")
    // Cast transitive ranges can otherwise resolve prerelease libraries that require
    // a newer Android Gradle plugin and SDK than this project supports.
    implementation("androidx.mediarouter:mediarouter") { version { strictly("1.7.0") } }
    implementation("androidx.core:core:1.17.0")
    implementation("androidx.core:core-ktx:1.17.0")
    implementation("com.google.android.gms:play-services-cast-framework:22.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.media3:media3-datasource-cronet:$media3")
    implementation("com.google.android.gms:play-services-cronet:18.1.1")
    // WebSocket for F1's live timing feed (SignalR Core).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // Fold posture (half-open like a laptop) for laptop mode.
    implementation("androidx.window:window:1.3.0")
    // Chrome sheet for the Driver of the Day vote, so the race stays on screen.
    implementation("androidx.browser:browser:1.8.0")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")

    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM tests; android.jar only has stubs.
    testImplementation("org.json:json:20240303")
    // Compose on the JVM, for what a remote's arrow keys reach.
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
