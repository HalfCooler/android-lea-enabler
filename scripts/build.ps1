param(
    [string]$AndroidSdk = $(if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { "$env:LOCALAPPDATA\Android\Sdk" }),
    [switch]$NoPush
)

$ErrorActionPreference = "Stop"
$Root = Split-Path -Parent $PSScriptRoot
$BuildDir = Join-Path $Root "build"
New-Item -ItemType Directory -Force -Path $BuildDir | Out-Null

$PlatformJar = Get-ChildItem (Join-Path $AndroidSdk "platforms") -Directory | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "android.jar" }
$D8Bat = Get-ChildItem (Join-Path $AndroidSdk "build-tools") -Directory | Sort-Object Name -Descending | Select-Object -First 1 | ForEach-Object { Join-Path $_.FullName "d8.bat" }

if (-not (Test-Path $PlatformJar)) { throw "android.jar not found under $AndroidSdk\platforms" }
if (-not (Test-Path $D8Bat)) { throw "d8.bat not found under $AndroidSdk\build-tools" }

Write-Host "Using android.jar: $PlatformJar"
Write-Host "Using d8.bat     : $D8Bat"

Remove-Item "$BuildDir\*.class", "$BuildDir\lea_enabler.jar" -ErrorAction SilentlyContinue
javac --release 17 -cp $PlatformJar -d $BuildDir (Join-Path $Root "src\LeaEnabler.java")
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$Classes = Get-ChildItem $BuildDir -Filter "*.class" | ForEach-Object { $_.FullName }
& $D8Bat --min-api 31 --output (Join-Path $BuildDir "lea_enabler.jar") @Classes
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

Write-Host "Built: $BuildDir\lea_enabler.jar"

if (-not $NoPush) {
    adb shell "rm -f /data/local/tmp/lea_enabler.jar"
    adb push (Join-Path $BuildDir "lea_enabler.jar") /data/local/tmp/lea_enabler.jar
    adb shell "chmod 444 /data/local/tmp/lea_enabler.jar"
    Write-Host "Pushed to /data/local/tmp/lea_enabler.jar"
}
