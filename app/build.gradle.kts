import java.net.URI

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
val fetchSherpaOnnx by tasks.registering {
    description = "Downloads the sherpa-onnx Android AAR if it is not present."
    outputs.file(sherpaAar)
    onlyIf { !sherpaAar.exists() }
    doLast {
        sherpaAar.parentFile.mkdirs()
        val url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" +
            "v$sherpaVersion/sherpa-onnx-$sherpaVersion.aar"
        URI(url).toURL().openStream().use { input ->
            sherpaAar.outputStream().use { output -> input.copyTo(output) }
        }
    }
}
tasks.named("preBuild") { dependsOn(fetchSherpaOnnx) }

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
        }
        resources {
            // sherpa-onnx and onnxruntime-android each ship a
            // libonnxruntime.so. They are the same library (sherpa-onnx
            // 1.13.x builds against the onnxruntime 1.24.x C API that the
            // Maven artifact below provides); keep one copy.
            pickFirsts += listOf("lib/arm64-v8a/libonnxruntime.so", "lib/armeabi-v7a/libonnxruntime.so")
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
