# Builds both versions of SyncCamPhone and (with -Install) installs one on every phone connected via adb.
#   full        app\build\outputs\apk\full\debug\app-full-debug.apk   (SyncCamPhone)
#   restricted  app\build\outputs\apk\re\debug\app-re-debug.apk       (RE_SyncCamPhone: no remote trigger,
#               no photo / video read permission)
# Usage:  .\build.ps1                        build both
#         .\build.ps1 -Install               build and install the full version on all connected phones
#         .\build.ps1 -Install -Restricted   build and install the restricted version
param([switch]$Install, [switch]$Restricted)

$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

if (-not $env:JAVA_HOME) {
    $jdk = Get-ChildItem "$env:USERPROFILE\.jdks" -Directory -Filter 'jdk-17*' -ErrorAction SilentlyContinue |
           Select-Object -First 1
    if (-not $jdk) { throw 'JDK 17 not found - set JAVA_HOME.' }
    $env:JAVA_HOME = $jdk.FullName
}
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
if (-not (Test-Path 'local.properties')) {
    'sdk.dir=' + ($sdk -replace '\\', '\\' -replace ':', '\:') | Out-File -Encoding ascii 'local.properties'
}

# javac notes (e.g. "uses a deprecated API") go to stderr: do not treat them as errors
$ErrorActionPreference = 'Continue'
.\gradlew.bat assembleFullDebug assembleReDebug 2>&1 | ForEach-Object { "$_" }
$ErrorActionPreference = 'Stop'
if ($LASTEXITCODE -ne 0) { throw 'Build failed.' }
$full = 'app\build\outputs\apk\full\debug\app-full-debug.apk'
$re = 'app\build\outputs\apk\re\debug\app-re-debug.apk'
Write-Host "APK (full):       $full"
Write-Host "APK (restricted): $re"
$apk = if ($Restricted) { $re } else { $full }

if ($Install) {
    $adb = "$sdk\platform-tools\adb.exe"
    $devices = & $adb devices | Select-String '\tdevice$' | ForEach-Object { ($_ -split '\t')[0] }
    if (-not $devices) { throw 'No phone connected (enable USB debugging).' }
    foreach ($d in $devices) {
        Write-Host "Installing on $d ..."
        & $adb -s $d install -r $apk
    }
}
