# Run from PowerShell with JAVA_HOME and ANDROID_HOME set.
param([switch]$KeepStage)
$ErrorActionPreference = 'Stop'
if (-not $env:ANDROID_HOME) { throw 'Set ANDROID_HOME to your Android SDK directory.' }
$stage = Join-Path $env:TEMP ('GeoBaro-' + [guid]::NewGuid().ToString('N'))
if ($stage -match '[^\x00-\x7F]') { throw 'Set TEMP to an ASCII path for the NDK.' }
$project = Join-Path $stage 'android'
New-Item -ItemType Directory -Path $project | Out-Null
Write-Output "Build directory: $stage"
Copy-Item -LiteralPath (Join-Path $PSScriptRoot '../src') -Destination $stage -Recurse
foreach ($name in 'app','gradle','gradlew.bat','gradle.properties','settings.gradle') {
    Copy-Item (Join-Path $PSScriptRoot $name) $project -Recurse -Exclude '.cxx','build','.gradle'
}
$succeeded = $false
Push-Location $project
try {
    & .\gradlew.bat assembleDebug testDebugUnitTest lintDebug
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed ($LASTEXITCODE)" }
    $out = Join-Path $PSScriptRoot 'build'
    New-Item -ItemType Directory -Force $out | Out-Null
    $apkDir = 'app/build/outputs/apk/debug'
    $metadata = Get-Content "$apkDir/output-metadata.json" -Raw | ConvertFrom-Json
    $version = $metadata.elements[0].versionName -replace '-dev$', ''
    if ($version -notmatch '^\d+\.\d+(\.\d+)?$') { throw "Unexpected version: $version" }
    $versioned = Join-Path $out "GeoBaro-$version-debug.apk"
    Copy-Item "$apkDir/app-debug.apk" $versioned
    Copy-Item $versioned (Join-Path $out 'GeoBaro-debug.apk')
    Write-Output "APK: $versioned"
    Write-Output "APK: $out\GeoBaro-debug.apk"
    $succeeded = $true
} finally {
    Pop-Location
    if ($succeeded -and -not $KeepStage) {
        Remove-Item -LiteralPath $stage -Recurse -Force -ErrorAction SilentlyContinue
    } elseif (-not $succeeded) {
        Write-Output "Build stage kept for inspection: $stage"
    }
}
