plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.universalviewer"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.universalviewer"
        minSdk = 28
        targetSdk = 37
        versionCode = 9
        versionName = "1.8"

        // LibVLC ships native libraries for every ABI; keep the ones real devices use to hold the APK size down.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.core.ktx)
    implementation(libs.material)

    // Media3: music playback and the MediaSession / notification. Video no longer uses Media3 (no media3-ui is needed).
    implementation("androidx.media3:media3-exoplayer:1.7.1")
    implementation("androidx.media3:media3-session:1.7.1")

    // LibVLC (LGPL-2.1+): the video engine. See NOTICES in the project root. Version must be confirmed at Gradle sync.
    implementation("org.videolan.android:libvlc-all:3.7.6")

    // 7z reading (Apache-2.0) and the LZMA/LZMA2 codec it needs (0BSD). Commons Compress pulls commons-io / commons-lang3 / commons-codec
    // in by itself; XZ for Java is an optional dependency of it, so it is listed here. Nothing else of Commons Compress is used.
    implementation(libs.commons.compress)
    implementation(libs.xz)

    // SAF helpers for safe ZIP extraction to user-selected folders.
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.recyclerview:recyclerview:1.4.0")

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
