#!/usr/bin/env bash
# Compiles the interop harness against the REAL Android protocol classes.
#   ANDROID_CLASSES  directory of compiled Kotlin classes, e.g.
#                    <android project>/app/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes
#                    (run ./gradlew :app:compileDebugKotlin first)
#   KOTLIN_STDLIB    path of a kotlin-stdlib-*.jar (the Gradle cache has one)
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
: "${ANDROID_CLASSES:?set ANDROID_CLASSES}"; : "${KOTLIN_STDLIB:?set KOTLIN_STDLIB}"
export JAVA_TOOL_OPTIONS=
mkdir -p "$here/build"
javac -encoding UTF-8 -cp "$ANDROID_CLASSES:$KOTLIN_STDLIB" -d "$here/build" "$here"/src/*.java
echo "built $here/build"
