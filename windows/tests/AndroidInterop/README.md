# Android interop harness

`src/AndroidPeer.java` is a small Java program that loads the **real, compiled classes of the Android app** (pairing, secure channel, file provider, Common Storage handler and sync) and talks to the C# code over real loopback TCP, in both directions. It is how the tests prove that Windows and Android understand each other byte for byte, without a phone.

It needs nothing from Android itself: those classes are plain Kotlin that runs on any JVM.

## Run it

1. Build the Android project once so its Kotlin classes exist (Android Studio: *Build → Make Project*, or `gradlew :app:compileDebugKotlin`). The classes end up in  
   `app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes`.
2. Find a `kotlin-stdlib-*.jar` (the Gradle cache has one: `~/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlin/kotlin-stdlib/<version>/<hash>/`).
3. Windows: `scripts\android-interop.ps1 -AndroidClasses <classes dir> -KotlinStdlib <jar>`  
   Linux/macOS: `ANDROID_CLASSES=... KOTLIN_STDLIB=... tests/AndroidInterop/build.sh`, then run the tests with `PS_ANDROID_CLASSES`, `PS_KOTLIN_STDLIB` set.

Without those two variables the Android tests **skip** (they do not fail) and the rest of the suite runs normally. The skip message names what is missing.

## Re-run it after every change to the Android protocol code

If you change the pairing, secure-channel, file-provider or Common Storage code on the Android side, rebuild and re-run these tests. A failure here means the two apps no longer understand each other.
