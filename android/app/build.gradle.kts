plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.personalserver.app"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.personalserver.app"
        minSdk = 28
        targetSdk = 37
        versionCode = 24
        versionName = "4.2"

        // LibVLC ships native libraries for every ABI; keep the ones real devices use to hold the APK size down.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            // Signed with the debug key, so a release build installs over a debug one and Google sign-in keeps working (its OAuth client
            // is registered for that key's fingerprint). The release build is the fast one: it is not debuggable and it carries the baseline
            // profile (src/main/baseline-prof.txt). Use your own key here to publish the app.
            signingConfig = signingConfigs.getByName("debug")
            optimization {
                enable = false
            }
        }
        // The debug build is what Android Studio's Run button installs, and Android runs a debuggable app with most of its optimisations
        // off and without the baseline profile, so it felt slower than it is. It is not debuggable here, so Run gives the same speed as
        // release (same key, so the two install over each other). To attach a debugger, set this to true.
        debug {
            isDebuggable = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

// Files that older versions of this project had and newer ones removed. A new zip unpacked over an old folder cannot delete them, and some do
// harm: the app always runs in night mode, so an old res/values-night/colors.xml silently repaints every screen (a purple accent and grey
// surfaces instead of the current colours) and an old res/values-night/themes.xml restyles every dialog. They are removed before
// resources are merged, and the build says so.
val obsoleteFiles = listOf(
    "src/main/res/values-night/colors.xml",
    "src/main/res/values-night/themes.xml",
    "src/main/java/com/personalserver/app/ViewerDock.kt",
    // The Drive sign-in help was removed; an old copy would no longer compile (its helpers moved to SigningInfo.kt).
    "src/main/java/com/personalserver/app/fm/DriveHelp.kt"
)
// The package was renamed twice (com.example.universalviewer, then com.filemanager.app, now com.personalserver.app). Unpacking this zip over an older folder leaves the old
// source folders behind, and their files would be compiled against a package and resources that no longer exist.
val obsoleteSourceFolders = listOf(
    "src/main/java/com/example/universalviewer",
    "src/test/java/com/example/universalviewer",
    "src/androidTest/java/com/example/universalviewer",
    // The app is now Personal Server: the folders of the File Manager package must not be left beside the new ones.
    "src/main/java/com/filemanager",
    "src/test/java/com/filemanager",
    "src/androidTest/java/com/filemanager"
)
val removeObsoleteFiles by tasks.registering {
    val projectDir = layout.projectDirectory
    val names = obsoleteFiles
    val folders = obsoleteSourceFolders
    outputs.upToDateWhen { false }
    doLast {
        for (name in folders) {
            val dir = projectDir.dir(name).asFile
            if (dir.isDirectory && dir.deleteRecursively()) logger.lifecycle("Removed $name (the package was renamed)")
            val parent = dir.parentFile
            if (parent != null && parent.isDirectory && parent.list().isNullOrEmpty()) parent.delete()
        }
        for (name in names) {
            val file = projectDir.file(name).asFile
            if (file.isFile && file.delete()) logger.lifecycle("Removed $name (left over from an older version of this project)")
        }
        val night = projectDir.dir("src/main/res/values-night").asFile
        if (night.isDirectory && night.list().isNullOrEmpty()) night.delete()
    }
}
tasks.configureEach {
    if (name == "preBuild" || (name.startsWith("merge") && name.endsWith("Resources")) || name.startsWith("lintAnalyze")) dependsOn(removeObsoleteFiles)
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

    // Pairing: a QR code is drawn with ZXing core (Apache-2.0, no Android parts) and read with Google's code scanner, which runs in
    // Google Play services and needs no camera permission. Typing the code works without it.
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    // Google Drive sign-in (Identity AuthorizationClient). Needs Google Play services on the phone and an OAuth client set up by whoever
    // builds the app; see README.
    implementation("com.google.android.gms:play-services-auth:22.0.0")

    // Periodic Common Storage sync.
    implementation("androidx.work:work-runtime-ktx:2.12.0")

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
}
