plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nouman.dubvault"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nouman.dubvault"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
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
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Deliberately empty: the app uses only the Android framework
    // (HttpURLConnection, system video picker, MediaStore for saving
    // finished dubs into Downloads/DubVault where players can open them).
}
