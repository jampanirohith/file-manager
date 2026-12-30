<#
 Runs the tests that talk to the REAL Android classes (pairing, secure channel, file requests, Common Storage handler and sync).
 Needs: a JDK 17+ on PATH (java, javac), the Android project built once so its compiled Kotlin classes exist
        (in Android Studio: Build > Make Project, or  gradlew :app:compileDebugKotlin ),
        and a kotlin-stdlib jar (the Gradle cache has one under %USERPROFILE%\.gradle\caches\modules-2\files-2.1\org.jetbrains.kotlin\kotlin-stdlib).
 Example:
   .\scripts\android-interop.ps1 -AndroidClasses C:\src\file-manager-main\app\build\intermediates\built_in_kotlinc\debug\compileDebugKotlin\classes `
                                  -KotlinStdlib $env:USERPROFILE\.gradle\caches\modules-2\files-2.1\org.jetbrains.kotlin\kotlin-stdlib\2.3.21\<hash>\kotlin-stdlib-2.3.21.jar
#>
param(
    [Parameter(Mandatory)] [string] $AndroidClasses,
    [Parameter(Mandatory)] [string] $KotlinStdlib
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$harness = Join-Path $root 'tests\AndroidInterop'
$build = Join-Path $harness 'build'
New-Item -ItemType Directory -Force $build | Out-Null
$env:JAVA_TOOL_OPTIONS = ''
$sources = Get-ChildItem (Join-Path $harness 'src') -Filter *.java | ForEach-Object { $_.FullName }
javac -encoding UTF-8 -cp "$AndroidClasses;$KotlinStdlib" -d $build $sources
if ($LASTEXITCODE -ne 0) { throw 'The harness did not compile.' }
$env:PS_ANDROID_CLASSES = $AndroidClasses; $env:PS_KOTLIN_STDLIB = $KotlinStdlib; $env:PS_HARNESS_DIR = $build
Push-Location $root
try { dotnet test tests/PersonalServer.Tests --nologo --filter "FullyQualifiedName~Android"; if ($LASTEXITCODE -ne 0) { throw 'An interop test failed.' } }
finally { Pop-Location }
