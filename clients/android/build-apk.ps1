param(
    [string]$AndroidSdk = "",
    [switch]$InstallSdkPackages
)

$ErrorActionPreference = "Stop"
$projectRoot = Split-Path -Parent $MyInvocation.MyCommand.Path

if ([string]::IsNullOrWhiteSpace($AndroidSdk)) {
    $AndroidSdk = $env:ANDROID_HOME
    if ([string]::IsNullOrWhiteSpace($AndroidSdk)) { $AndroidSdk = $env:ANDROID_SDK_ROOT }
}
if ([string]::IsNullOrWhiteSpace($AndroidSdk)) {
    $AndroidSdk = Join-Path $env:LOCALAPPDATA "Android\Sdk"
}

if (-not (Test-Path $AndroidSdk)) {
    throw "Android SDK not found at '$AndroidSdk'. Install Android Studio, open SDK Manager, and install Android SDK Platform 35, Build-Tools 35.0.0, and Command-line Tools."
}

$sdkManager = Join-Path $AndroidSdk "cmdline-tools\latest\bin\sdkmanager.bat"
if (-not (Test-Path $sdkManager)) {
    $sdkManager = Join-Path $AndroidSdk "cmdline-tools\bin\sdkmanager.bat"
}
if (-not (Test-Path $sdkManager)) {
    throw "sdkmanager not found under '$AndroidSdk'. Install Android SDK Command-line Tools from Android Studio SDK Manager."
}

$env:ANDROID_HOME = $AndroidSdk
$env:ANDROID_SDK_ROOT = $AndroidSdk
$env:Path = "$AndroidSdk\platform-tools;$AndroidSdk\emulator;$env:Path"

if ($InstallSdkPackages) {
    & $sdkManager --licenses | Out-Host
    & $sdkManager "platforms;android-35" "build-tools;35.0.0"
    if ($LASTEXITCODE -ne 0) { throw "Android SDK package installation failed." }
}

$gradle = Get-Command gradle -ErrorAction SilentlyContinue
if (-not $gradle) {
    $gradleVersion = "8.11.1"
    $toolsRoot = Join-Path (Resolve-Path (Join-Path $projectRoot "..\..")).Path ".tools"
    $gradleHome = Join-Path $toolsRoot "gradle-$gradleVersion"
    $gradleBinary = Join-Path $gradleHome "bin\gradle.bat"
    if (-not (Test-Path $gradleBinary)) {
        New-Item -ItemType Directory -Force -Path $toolsRoot | Out-Null
        $archive = Join-Path $toolsRoot "gradle-$gradleVersion-bin.zip"
        Write-Host "Downloading Gradle $gradleVersion..."
        Invoke-WebRequest "https://services.gradle.org/distributions/gradle-$gradleVersion-bin.zip" -OutFile $archive
        Expand-Archive -Path $archive -DestinationPath $toolsRoot -Force
        Remove-Item -LiteralPath $archive -Force
    }
    $gradlePath = $gradleBinary
} else {
    $gradlePath = $gradle.Source
}

Push-Location $projectRoot
try {
    & $gradlePath --no-daemon assembleDebug
    if ($LASTEXITCODE -ne 0) { throw "Android APK build failed." }
    $apk = Join-Path $projectRoot "app\build\outputs\apk\debug\app-debug.apk"
    Write-Host "APK created: $apk" -ForegroundColor Green
} finally {
    Pop-Location
}
