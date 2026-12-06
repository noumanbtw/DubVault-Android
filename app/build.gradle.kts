plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---------------------------------------------------------------------------
// sherpa-onnx Android AAR: k2-fsa publishes no Maven artifact, only a GitHub
// release AAR. It is fetched (not committed) so the repo stays light — the
// same pattern other sherpa-onnx Android apps use. Pinned version.
// ---------------------------------------------------------------------------
val sherpaVersion = "1.13.5"
val sherpaAar = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaVersion.aar").asFile
// The AAR must exist BEFORE AGP configures the module: AGP inspects local
// .aar dependencies during configuration, so a preBuild task is too late.
// Download it during script evaluation when missing (pinned version).
if (!sherpaAar.exists()) {
    sherpaAar.parentFile.mkdirs()
    val sherpaUrl = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
        "v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"
    // curl is present on every CI runner and on the dev box; the JVM's own
    // HTTPS stack proved unreliable behind some proxies.
    val proc = ProcessBuilder(
        "curl", "-fL", "--retry", "3", "-o", sherpaAar.absolutePath, sherpaUrl
    ).redirectErrorStream(true).start()
    val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
    val code = proc.waitFor()
    println("fetchSherpaOnnx: curl exit=$code size=${sherpaAar.length()}")
    if (code != 0 || sherpaAar.length() < 1_000_000L) {
        throw GradleException("sherpa-onnx AAR download failed (curl exit $code): $out")
    }
}

// ---------------------------------------------------------------------------
// Brand fonts (Phase 11): v0.3.0 fetched the TTFs at RUNTIME and the
// owner never saw a change. Now they are fetched at BUILD TIME into
// src/main/assets/fonts/, so the TTFs are inside the APK and apply on
// first launch. (assets/fonts/*.ttf is gitignored: binaries never
// travel through the repo.)
//
// Phase 11b: earlier versions of this block failed every CI run in
// ~30 s. One proven bug: redeclaring the sherpa block's top-level
// val proc / out / code names is a Kotlin script compile error, so
// every name below is unique. Downloads try several font hosts and
// only fail the build if ALL of them fail.
// ---------------------------------------------------------------------------
val fontAssetsDir = layout.projectDirectory.dir("src/main/assets/fonts").asFile

val sgFile = java.io.File(fontAssetsDir, "space_grotesk.ttf")
if (!sgFile.exists() || sgFile.length() < 10_000L) {
    fontAssetsDir.mkdirs()
    val sgUrls = listOf(
        "https://fonts.gstatic.com/s/spacegrotesk/v22/V8mQoQDjQSkFtoMM3T6r8E7mF71Q-gOoraIAEj4PVksj.ttf",
        "https://raw.githubusercontent.com/google/fonts/main/ofl/spacegrotesk/SpaceGrotesk%5Bwght%5D.ttf",
        "https://cdn.jsdelivr.net/gh/google/fonts@main/ofl/spacegrotesk/SpaceGrotesk%5Bwght%5D.ttf"
    )
    var sgOk = false
    for (sgUrl in sgUrls) {
        val sgProc = ProcessBuilder(
            "curl", "-sfL", "--retry", "2", "-o", sgFile.absolutePath, sgUrl
        ).redirectErrorStream(true).start()
        sgProc.inputStream.readBytes()
        val sgCode = sgProc.waitFor()
        println("fetchSpaceGrotesk $sgUrl: curl exit=$sgCode size=${sgFile.length()}")
        if (sgCode == 0 && sgFile.length() >= 10_000L) { sgOk = true; break }
    }
    if (!sgOk) throw GradleException("Space Grotesk download failed on all hosts")
}

val inFile = java.io.File(fontAssetsDir, "inter.ttf")
if (!inFile.exists() || inFile.length() < 10_000L) {
    fontAssetsDir.mkdirs()
    val inUrls = listOf(
        "https://fonts.gstatic.com/s/inter/v20/UcCO3FwrK3iLTeHuS_nVMrMxCp50SjIw2boKoduKmMEVuLyfMZg.ttf",
        "https://raw.githubusercontent.com/google/fonts/main/ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf",
        "https://cdn.jsdelivr.net/gh/google/fonts@main/ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf"
    )
    var inOk = false
    for (inUrl in inUrls) {
        val inProc = ProcessBuilder(
            "curl", "-sfL", "--retry", "2", "-o", inFile.absolutePath, inUrl
        ).redirectErrorStream(true).start()
        inProc.inputStream.readBytes()
        val inCode = inProc.waitFor()
        println("fetchInter $inUrl: curl exit=$inCode size=${inFile.length()}")
        if (inCode == 0 && inFile.length() >= 10_000L) { inOk = true; break }
    }
    if (!inOk) throw GradleException("Inter download failed on all hosts")
}

android {
    namespace = "com.nouman.dubvault"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nouman.dubvault"
        minSdk = 26
        targetSdk = 35
        versionCode = 4
        versionName = "0.4.0"

        // Phones only: drop the x86/x86_64 native libs from the sherpa-onnx
        // and onnxruntime AARs so the APK stays as small as possible.
        // NOTE (Phase 11): the FFmpegKit AAR ships arm64-v8a + x86_64
        // only, so arm64-v8a is where FFmpeg extraction works; the
        // armeabi-v7a slice keeps the legacy MediaCodec fallback.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // No signing config in the repo: CI builds an unsigned release
            // APK and it is signed locally with the one stable DubVault
            // keystore (kept outside the repo). Same key every build, so
            // updates install over the top — no uninstall needed.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // Native libs are extracted at install time; sherpa-onnx expects
            // its .so files in the extracted native lib dir.
            useLegacyPackaging = true
            // sherpa-onnx and onnxruntime-android each ship a
            // libonnxruntime.so. They are the same library (sherpa-onnx
            // 1.13.x builds against the onnxruntime 1.24.x C API that the
            // Maven artifact below provides); keep one copy.
            pickFirsts += listOf("lib/arm64-v8a/libonnxruntime.so", "lib/armeabi-v7a/libonnxruntime.so", "lib/x86/libonnxruntime.so", "lib/x86_64/libonnxruntime.so")
            // Phase 11: FFmpegKit also ships a libc++_shared.so (and so
            // does sherpa-onnx) — keep one copy per ABI.
            pickFirsts += listOf("lib/arm64-v8a/libc++_shared.so", "lib/armeabi-v7a/libc++_shared.so", "lib/x86_64/libc++_shared.so")
            // All native libs here are prebuilt release libraries from the
            // sherpa-onnx / onnxruntime AARs. Keeping their debug symbols
            // means AGP never needs an NDK just to strip them.
            keepDebugSymbols += listOf("**/*.so")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Quick Mode on-device engines. Everything is open-source and runs
    // fully offline after the one-time model download. No cloud, no API
    // keys, no Gemini, no analytics.
    implementation(files("libs/sherpa-onnx-$sherpaVersion.aar")) // ASR (Whisper) + VAD + Piper TTS
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.24.3") // Opus-MT translation
    implementation("org.apache.commons:commons-compress:1.27.1") // tar.bz2 model packs (Piper voices)
    // Phase 11: FFmpeg for probe/extract/mux — arthenica retired
    // FFmpegKit in 2025; this is the maintained drop-in fork (same
    // com.arthenica.ffmpegkit API), published on Maven Central, LGPL.
    // Full build = every codec social apps use (HEVC, AV1, Opus…).
    implementation("dev.ffmpegkit-maintained:ffmpeg-kit-full:8.1.7")
    implementation("com.arthenica:smart-exception-java:0.2.1") // FFmpegKit runtime dep (fork POM omits it)
}
