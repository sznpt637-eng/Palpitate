# Run the local release APK on a dedicated Android 14 AVD from Windows PowerShell.
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$env:ANDROID_HOME = Join-Path $root '.android-sdk'
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:ANDROID_AVD_HOME = Join-Path $env:ANDROID_HOME 'avd'
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$emulator = Join-Path $env:ANDROID_HOME 'emulator\emulator.exe'
$image = 'system-images\android-34\default\x86_64\'
$apk = Join-Path $root 'apk\SeventAgent-v0.5.9.apk'
$name = 'SeventAgent_API_34'
$port = 5562
$serial = "emulator-$port"
$device = Join-Path $env:ANDROID_AVD_HOME "$name.avd"
foreach ($file in @($adb, $emulator, $apk, (Join-Path $env:ANDROID_HOME "${image}system.img"))) {
    if (!(Test-Path -LiteralPath $file -PathType Leaf)) { throw "Missing file: $file" }
}
if (!(Test-Path "$device\config.ini")) {
    New-Item -ItemType Directory -Path $device -Force | Out-Null
    @"
avd.ini.encoding=UTF-8
path=$device
target=android-34
"@ | Set-Content -Encoding ascii "$env:ANDROID_AVD_HOME\$name.ini"
    @"
AvdId=$name
avd.ini.displayname=SeventAgent Android 14
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=4
hw.ramSize=3072
hw.gpu.enabled=yes
hw.gpu.mode=auto
hw.keyboard=yes
hw.mainKeys=no
hw.lcd.width=1220
hw.lcd.height=2712
hw.lcd.density=460
hw.camera.back=none
hw.camera.front=none
hw.audioInput=no
disk.dataPartition.size=4G
vm.heapSize=256
image.sysdir.1=$image
tag.id=default
tag.display=Default Android System Image
"@ | Set-Content -Encoding ascii "$device\config.ini"
}
$devices = & $adb devices
if ($LASTEXITCODE -ne 0) { throw 'ADB is unavailable.' }
if (!($devices -match "^$serial\s")) {
    Write-Host "Starting $name. First boot can take a few minutes..."
    $options = @('-avd', $name, '-port', $port, '-timezone', 'Asia/Shanghai', '-no-boot-anim', '-no-snapshot')
    $process = Start-Process -FilePath $emulator -ArgumentList $options -PassThru `
        -RedirectStandardOutput "$device\startup.log" -RedirectStandardError "$device\startup.err"
}
$deadline = (Get-Date).AddMinutes(4)
do {
    Start-Sleep -Seconds 2
    if ($process -and $process.HasExited -and $process.ExitCode -ne 0) {
        throw "Emulator stopped. See $device\startup.log and startup.err"
    }
    if ((Get-Date) -gt $deadline) { throw "Boot timed out. See $device\startup.log and startup.err" }
    if (!((& $adb devices) -match "^$serial\s+device$")) { continue }
    $avdName = & $adb -s $serial emu avd name
    if ($avdName -notcontains $name) { throw "Port $port belongs to another device. No APK installed." }
    $booted = & $adb -s $serial shell getprop sys.boot_completed
} until ($booted -eq '1')
& $adb -s $serial shell wm dismiss-keyguard
& $adb -s $serial install -r $apk
if ($LASTEXITCODE -ne 0) { throw 'APK installation failed.' }
& $adb -s $serial shell am start -W -n cn.seventzs.agent/.MainActivity
if ($LASTEXITCODE -ne 0) { throw 'Activity launch failed.' }
