plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nouman.musedesk"
    compileSdk = 35

    // Route B (2026-12-22): this repo formerly built DubVault Android. Its
    // sources are stubbed out in-tree (snapshot pushes cannot delete files);
    // exclude the retired package from compilation as a safety net.
    sourceSets {
        getByName("main") { java.exclude("**/com/nouman/dubvault/**") }
        getByName("test") { java.exclude("**/com/nouman/dubvault/**") }
    }

    defaultConfig {
        applicationId = "com.nouman.musedesk"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            // No signing config lives in this repo on purpose: CI builds an
            // unsigned APK which is signed afterwards with the owner's
            // stable keystore (same route as DubVault).
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.kotlin_module"
            )
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // AndroidX WebKit: multi-profile WebView (ProfileStore) — the Android
    // equivalent of muse-desk's isolated Electron session partitions.
    implementation("androidx.webkit:webkit:1.12.1")

    testImplementation("junit:junit:4.13.2")
}
