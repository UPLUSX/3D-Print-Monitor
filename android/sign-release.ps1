# Build a signed Android release APK.
#
# Requirements:
#   - JDK 17+          (set JAVA_HOME, or let this script find one via PATH)
#   - Android SDK      (set ANDROID_HOME / ANDROID_SDK_ROOT, or create android/local.properties with sdk.dir=...)
#   - Gradle 8.x       (set GRADLE_EXE to gradle.bat/gradle, or have `gradle` on PATH)
#   - A release keystore you own (KEEP IT SAFE: losing it means installed copies can no longer be upgraded)
#
# Usage (PowerShell):
#   $env:PM_KEYSTORE_PATH     = "C:\secure\your-release.jks"
#   $env:PM_KEYSTORE_PASSWORD = "<password>"      # do NOT commit it
#   .\sign-release.ps1
#
# Keystore alias must be "printmonitor" (or change keyAlias in app/build.gradle.kts).
# The password is read from the environment only and is never written to any file.
$ErrorActionPreference = "Stop"

$here = Split-Path -Parent $MyInvocation.MyCommand.Path

if (-not $env:JAVA_HOME) {
    $java = Get-Command java -ErrorAction SilentlyContinue
    if (-not $java) { throw "JAVA_HOME is not set and 'java' was not found on PATH (JDK 17+ required)." }
} else {
    $env:Path = "$env:JAVA_HOME\bin;$env:Path"
}

if (-not $env:GRADLE_EXE) {
    $gradleCmd = Get-Command gradle -ErrorAction SilentlyContinue
    if (-not $gradleCmd) { throw "Gradle not found. Set GRADLE_EXE or add gradle to PATH." }
    $env:GRADLE_EXE = $gradleCmd.Source
}

if (-not $env:PM_KEYSTORE_PATH -or -not (Test-Path $env:PM_KEYSTORE_PATH)) {
    throw "PM_KEYSTORE_PATH is not set or the file does not exist."
}
if (-not $env:PM_KEYSTORE_PASSWORD) {
    throw "PM_KEYSTORE_PASSWORD is not set."
}

Push-Location $here
try {
    # Known issue: AGP 8.7.3's lintVital* tasks can fail on newer Gradle/JDK combos
    # (Lint/UAST initialization error). Skip them so the signed APK can still be built.
    # Remove these -x arguments once you upgrade AGP and want release lint enforced.
    $gradleArgs = @(
        ":app:assembleRelease", "--console=plain",
        "-x", "lintVitalAnalyzeRelease",
        "-x", "lintVitalRelease",
        "-x", "lintVitalReportRelease",
        "-x", "lintRelease"
    )
    & $env:GRADLE_EXE @gradleArgs
    if ($LASTEXITCODE -ne 0) { throw "release build failed (exit $LASTEXITCODE)" }
}
finally {
    Pop-Location
}

$apk = Join-Path $here "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $apk)) { throw "Signed APK not produced: $apk" }
Write-Output "SIGNED APK: $apk"
