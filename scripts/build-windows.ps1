# Builds through a temporary ASCII drive so Glasmio's CMake works when the checkout path has non-ASCII characters.
param(
    [string[]]$Tasks = @(':app:assembleDeviceTest'),
    [string]$Sdk = 'C:\Android\Sdk',
    [string]$Device,
    [string]$GlasmioSource
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot

$prepare = Join-Path $root 'scripts\prepare-ui.py'
$sourceArgs = @()
if ($GlasmioSource) { $sourceArgs = @('--source-dir', $GlasmioSource) }
python $prepare @sourceArgs --fonts
if ($LASTEXITCODE) { exit $LASTEXITCODE }
$encoding = [Console]::OutputEncoding
try {
    [Console]::OutputEncoding = [System.Text.UTF8Encoding]::new($false)
    $library = python -X utf8 $prepare @sourceArgs --print-source-dir
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
} finally {
    [Console]::OutputEncoding = $encoding
}

$used = (Get-PSDrive -PSProvider FileSystem).Name
$drives = @([char[]]'PQRSTUVWXYZ' | Where-Object { $used -notcontains "$_" } | Select-Object -First 2)
if ($drives.Count -lt 2) { throw 'Two free drive letters are required for HyperPods-X and Glasmio' }
$drive, $libraryDrive = $drives
subst "${drive}:" $root
if ($LASTEXITCODE) { exit $LASTEXITCODE }
try {
    subst "${libraryDrive}:" $library
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
    try {
        $env:ANDROID_HOME = $Sdk
        $env:ANDROID_SDK_ROOT = $Sdk
        Push-Location "${drive}:\"
        try {
            # The daemon may still hold the non-ASCII project path from an earlier run.
            & .\gradlew.bat --stop | Out-Null
            & .\gradlew.bat @Tasks '-Pandroid.overridePathCheck=true' "-Pglasmio.sourceDir=${libraryDrive}:/"
            if ($LASTEXITCODE) { exit $LASTEXITCODE }
        } finally {
            & .\gradlew.bat --stop | Out-Null
            Pop-Location
        }
    } finally {
        subst "${libraryDrive}:" /D
    }
} finally {
    subst "${drive}:" /D
}

if ($Device) {
    $apk = Join-Path $root 'app\build\outputs\apk\deviceTest\app-deviceTest.apk'
    if ($Device -match ':') { adb connect $Device | Out-Null }
    adb -s $Device install -r $apk
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
}
