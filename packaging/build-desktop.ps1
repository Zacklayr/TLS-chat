[CmdletBinding()]
param([switch]$JarOnly, [string]$JdkHome = $env:JAVA_HOME)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$root = Split-Path $PSScriptRoot -Parent
if (-not $JdkHome) { $JdkHome = Split-Path (Split-Path (Get-Command javac.exe -ErrorAction Stop).Source -Parent) -Parent }
$javac = Join-Path $JdkHome 'bin/javac.exe'
$jar = Join-Path $JdkHome 'bin/jar.exe'
$jpackage = Join-Path $JdkHome 'bin/jpackage.exe'
if (-not (Test-Path $javac)) { throw "JDK compiler not found: $javac" }
# Each invocation owns a new directory; existing builds and user files are preserved.
$build = Join-Path $root ('target/desktop-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + [guid]::NewGuid().ToString('N').Substring(0,6))
$inputDir = Join-Path $build 'portable'
$classes = Join-Path $build 'classes'
$lib = Join-Path $inputDir 'lib'
New-Item -ItemType Directory -Force $classes,$lib | Out-Null
Push-Location $root
try {
    & mvn.cmd -B dependency:copy-dependencies '-DincludeArtifactIds=Java-WebSocket,slf4j-api' '-DincludeScope=runtime' "-DoutputDirectory=$lib"
    if ($LASTEXITCODE -ne 0) { throw 'Desktop dependency resolution failed' }
    & $javac --release 25 -encoding UTF-8 -cp "$lib/*" -d $classes (Join-Path $root 'src/main/java/kz/zacklayr/tlschat/DesktopClientApp.java')
    if ($LASTEXITCODE -ne 0) { throw 'Desktop compilation failed (JDK 25 or later is required)' }
    $dependencies = @(Get-ChildItem $lib -Filter '*.jar' | Sort-Object Name)
    if ($dependencies.Count -lt 2) { throw 'Desktop runtime dependencies are missing' }
    $classPath = ($dependencies | ForEach-Object { 'lib/' + $_.Name }) -join ' '
    $manifest = Join-Path $build 'MANIFEST.MF'
    "Manifest-Version: 1.0`r`nMain-Class: kz.zacklayr.tlschat.DesktopClientApp`r`nClass-Path: $classPath`r`n`r`n" | Set-Content -Encoding Ascii $manifest
    & $jar --create --file (Join-Path $inputDir 'TLS-Chat.jar') --manifest $manifest -C $classes .
    if ($LASTEXITCODE -ne 0) { throw 'Desktop JAR creation failed' }
    @'
@echo off
setlocal
cd /d "%~dp0"
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" (
  "%JAVA_HOME%\bin\java.exe" -jar "%~dp0TLS-Chat.jar" %*
  goto result
)
where java.exe >nul 2>&1
if errorlevel 1 (
  echo Java 25 or later is required. Install Java or use the package with bundled runtime.
  pause
  exit /b 1
)
java.exe -jar "%~dp0TLS-Chat.jar" %*
:result
if errorlevel 1 (
  echo TLS Chat could not start. Java 25 or later is required. See the error above.
  pause
  exit /b 1
)
'@ | Set-Content -Encoding Ascii (Join-Path $inputDir 'Launch-TLS-Chat.cmd')
    if (-not $JarOnly -and (Test-Path $jpackage)) {
        $dest = Join-Path $build 'app-image'
        & $jpackage --type app-image --input $inputDir --main-jar TLS-Chat.jar --main-class kz.zacklayr.tlschat.DesktopClientApp --name TLS-Chat --dest $dest --app-version 1.0.0 --vendor 'TLS Chat' --description 'Standalone employee chat; audio and video use the system browser' --add-modules java.desktop,java.net.http,java.logging,java.prefs,jdk.crypto.ec
        if ($LASTEXITCODE -ne 0) { throw "jpackage failed. Runnable JAR fallback is available at $inputDir" }
        $deliverable = Join-Path $dest 'TLS-Chat'
        if (-not (Test-Path (Join-Path $deliverable 'TLS-Chat.exe')) -or -not (Test-Path (Join-Path $deliverable 'runtime'))) { throw 'Incomplete app-image' }
        $zip = Join-Path $build 'TLS-Chat-Windows.zip'
        Compress-Archive -LiteralPath $deliverable -DestinationPath $zip
    } else {
        Write-Warning 'Runnable JAR package only: requires installed Java 25 or later; keep lib beside the JAR.'
        $deliverable = $inputDir
        $zip = Join-Path $build 'TLS-Chat-Java25.zip'
        Compress-Archive -LiteralPath $inputDir -DestinationPath $zip
    }
    Get-FileHash -Algorithm SHA256 $zip | Format-List
    Write-Host "Application: $deliverable"
    Write-Host "Distribution: $zip"
} finally { Pop-Location }
