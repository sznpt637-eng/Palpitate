param(
    [Parameter(Mandatory=$true)] [string]$Apk,
    [string]$Sdk = (Join-Path (Split-Path $PSScriptRoot) '.android-sdk'),
    [string]$Evidence = (Join-Path $PSScriptRoot 'app\build\pilot-results')
)

# A deliberately isolated target. Never install the instrumentation package on a personal phone.
$ErrorActionPreference = 'Stop'
$adb=Join-Path $Sdk 'platform-tools\adb.exe'
$runner=Join-Path $PSScriptRoot 'app\build\offline-pilot\pilot.apk'
$serial='emulator-5582'
$package='cn.seventzs.agent'
if (!(Test-Path -LiteralPath $runner)) { throw 'Run release.ps1 -WithEmulatorTests first' }
if ((& $adb -s $serial emu avd name) -notcontains 'Sevent05QA') { throw 'Expected the dedicated Sevent05QA AVD' }
if ((& $adb -s $serial shell getprop ro.hardware) -notin @('ranchu','goldfish')) { throw 'Emulator required' }
$before = (Get-FileHash -LiteralPath $Apk -Algorithm SHA256).Hash
$suffix=[guid]::NewGuid().ToString('N').Substring(0,8)
$folder=Join-Path $Evidence $suffix
New-Item -Path $folder -ItemType Directory -Force | Out-Null
$log=Join-Path $folder 'instrumentation.txt'
"APK SHA-256 $before" | Tee-Object -FilePath $log
"Fixture suffix $suffix" | Tee-Object -FilePath $log -Append
& $adb -s $serial install -r $Apk
if ($LASTEXITCODE) { throw 'App install failed' }
& $adb -s $serial install -r -t $runner
if ($LASTEXITCODE) { throw 'Test package install failed' }
try {
    # The emulator may write renderer diagnostics to stderr on Windows.
    # Preserve them in the log and check both adb's status and the test result.
    $previousPreference=$ErrorActionPreference
    try {
        $ErrorActionPreference='Continue'
        $result=@(& $adb -s $serial shell am instrument -w -r -e suffix $suffix cn.seventzs.agent.test/cn.seventzs.agent.qa.OfflinePilot 2>&1 | ForEach-Object { $_.ToString() })
        $instrumentExit=$LASTEXITCODE
    } finally { $ErrorActionPreference=$previousPreference }
    $result | Tee-Object -FilePath $log -Append
    $remote="/sdcard/Android/data/$package/files/pilot-$suffix"
    if ((& $adb -s $serial shell ls $remote) -match '\.png$') {
        & $adb -s $serial pull "$remote/." $folder
        if ($LASTEXITCODE) { throw 'Evidence retrieval failed' }
    }
    if ($instrumentExit -ne 0 -or !($result -match 'result=PASS offline pilot') -or !($result -match 'INSTRUMENTATION_CODE: -1')) {
        throw "Emulator checks failed. See $log"
    }
    $trace=Get-Content -LiteralPath "$folder\trace.json" -Encoding UTF8 -Raw | ConvertFrom-Json
    if (!$trace.offline -or $trace.suffix -cne $suffix -or
        @($trace.events | Where-Object event -eq 'tools/call').Count -ne 13 -or
        @($trace.events | Where-Object event -eq 'interruptedRead').Count -ne 1 -or
        @($trace.events | Where-Object event -eq 'scriptedModel').Count -ne 21 -or
        @($trace.events | Where-Object previousToolResultChecked -eq $true).Count -ne 9 -or
        $trace.ridePlannerCalls -ne 2 -or $trace.rideToolLists -ne 1 -or
        @(Get-ChildItem -LiteralPath $folder -Filter '*.png' -File).Count -ne 34) {
        throw "Missing or inconsistent fixture evidence. See $folder"
    }
    $onDevice = (& $adb -s $serial shell pm path $package | Select-Object -First 1).Trim() -replace '^package:',''
    if ($onDevice -notmatch '^/data/app/[\w~=\/+.-]+/base\.apk$') { throw 'Unexpected APK location' }
    $after = ((& $adb -s $serial shell sha256sum $onDevice) -split '\s+')[0]
    "Installed APK SHA-256 $after" | Tee-Object -FilePath $log -Append
    if ($after -ne $before -or (Get-FileHash -LiteralPath $Apk).Hash -ne $before) { throw 'Candidate changed' }
    Write-Output "Verified $folder"
} finally {
    # Remove the dedicated test harness. Keep the candidate app on this isolated AVD.
    & $adb -s $serial uninstall cn.seventzs.agent.test
    if ($LASTEXITCODE) { throw 'Test package cleanup failed' }
}
