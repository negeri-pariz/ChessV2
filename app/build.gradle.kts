plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.chessoverlay"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.chessoverlay"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"

        // Stockfish binary is shipped for 64-bit ARM phones only.
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // Makes Android extract libstockfish.so into applicationInfo.nativeLibraryDir
            // so it exists as a real, executable file on disk.
            useLegacyPackaging = true
            // Don't let the strip step touch the engine executable.
            keepDebugSymbols += "**/libstockfish.so"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
