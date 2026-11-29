<#
  ContinuousAgent Android toolchain setup (Windows PowerShell 5.1+)

  Downloads and unpacks the minimum toolchain needed to build an APK without
  Gradle / Android Studio:
    - JDK 17                     (javac, keytool)
    - Android build-tools 34     (aapt2, d8, zipalign, apksigner)
    - Android platform 34        (android.jar)

  NOTE: this script deletes nothing. Existing folders are reused; use -Force to
  re-download the zip files (extraction still goes into the same folder).

  Usage:  powershell -ExecutionPolicy Bypass -File setup-toolchain.ps1
          powershell -ExecutionPolicy Bypass -File setup-toolchain.ps1 -Force
#>
param([switch]$Force)

$ErrorActionPreference = 'Stop'
$Root = $PSScriptRoot
$TC = Join-Path $Root 'toolchain'
if (-not (Test-Path $TC)) { New-Item -ItemType Directory -Force $TC | Out-Null }

$items = @(
    @{ Zip = 'jdk17.zip';        Dir = 'jdk'; Probe = 'javac.exe';
       Url = 'https://aka.ms/download-jdk/microsoft-jdk-17-windows-x64.zip' },
    @{ Zip = 'buildtools34.zip'; Dir = 'bt';  Probe = 'aapt2.exe';
       Url = 'https://dl.google.com/android/repository/build-tools_r34-windows.zip' },
    @{ Zip = 'platform34.zip';   Dir = 'pf';  Probe = 'android.jar';
       Url = 'https://dl.google.com/android/repository/platform-34_r02.zip' }
)

Add-Type -AssemblyName System.IO.Compression.FileSystem

foreach ($it in $items) {
    $zipPath = Join-Path $TC $it.Zip
    $dest = Join-Path $TC $it.Dir

    $already = $false
    if (Test-Path $dest) {
        $found = Get-ChildItem -Path $dest -Recurse -Filter $it.Probe -ErrorAction SilentlyContinue | Select-Object -First 1
        if ($found) { $already = $true }
    }
    if ($already -and -not $Force) {
        Write-Host ("[skip ] " + $it.Dir + " already provides " + $it.Probe)
        continue
    }

    if ((-not (Test-Path $zipPath)) -or $Force) {
        Write-Host ("[down ] " + $it.Url)
        & curl.exe -L --retry 3 --retry-delay 2 -o $zipPath $it.Url
        if ($LASTEXITCODE -ne 0) { throw ("download failed: " + $it.Url) }
        if (-not (Test-Path $zipPath)) { throw ("download produced no file: " + $zipPath) }
    }

    $size = [math]::Round((Get-Item $zipPath).Length / 1MB, 1)
    Write-Host ("[unzip] " + $it.Zip + " (" + $size + " MB) -> " + $dest)
    if (-not (Test-Path $dest)) { New-Item -ItemType Directory -Force $dest | Out-Null }
    [System.IO.Compression.ZipFile]::ExtractToDirectory($zipPath, $dest)
}

Write-Host ''
Write-Host '=== toolchain summary ==='
foreach ($probe in @('javac.exe', 'aapt2.exe', 'd8.bat', 'zipalign.exe', 'apksigner.bat', 'android.jar')) {
    $f = Get-ChildItem -Path $TC -Recurse -Filter $probe -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($f) { Write-Host ("  OK   " + $probe.PadRight(14) + " -> " + $f.FullName) }
    else { Write-Host ("  MISS " + $probe) }
}
Write-Host ''
Write-Host 'Next step: node build.mjs'
