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

android {
    namespace = "com.nouman.dubvault"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nouman.dubvault"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.2.0"

        // Phones only: drop the x86/x86_64 native libs from the sherpa-onnx
        // and onnxruntime AARs so the APK stays as small as possible.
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
            pickFirsts += listOf("lib/arm64-v8a/libonnxruntime.so", "lib/armeabi-v7a/libonnxruntime.so")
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
}

// TEMP-DIAG (removed before delivery): job logs need auth this environment
// does not have, so print the failure as workflow-command annotations,
// which are readable through the public checks API.
gradle.buildFinished {
    val f = failure
    if (f != null) {
        var t: Throwable? = f
        var depth = 0
        while (t != null && depth < 8) {
            val msg = (t.message ?: t.toString()).replace('\n', ' ').take(700)
            println("::error ::DIAG[$depth] ${t.javaClass.name}: $msg")
            t = t.cause
            depth++
        }
    }
}
