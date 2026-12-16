plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.kdecbridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.kdecbridge"
        minSdk = 26
        targetSdk = 35
        versionCode = 5
        versionName = "0.5"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Phones only: the release library is built for arm64.
            ndk { abiFilters += "arm64-v8a" }
        }
        debug {
            // Also x86_64, so that debug builds run on an emulator.
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // tools/build-aar.sh builds both: arm64 for release, arm64 + x86_64 for debug.
    releaseImplementation(files("libs/tsbridge.aar"))
    debugImplementation(files("libs/tsbridge-dev.aar"))
    testImplementation("junit:junit:4.13.2")
}
