# A separate, disposable Android 14 profile. Does not read or copy a personal AVD.
$env:ANDROID_HOME = (Join-Path (Split-Path $PSScriptRoot) '.android-sdk')
$env:ANDROID_SDK_ROOT=$env:ANDROID_HOME
$env:ANDROID_AVD_HOME=(Join-Path (Split-Path $PSScriptRoot) 'tmp\agent05\avd')
$adb=Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$emu=Join-Path $env:ANDROID_HOME 'emulator\emulator.exe'
$toolhome=Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
$name='Sevent05QA'
$serial='emulator-5582'
$root=Join-Path $env:ANDROID_AVD_HOME "$name.avd"
$ErrorActionPreference='Stop'

if ((& $adb devices) -match "^$serial\s") {
    if ((& $adb -s $serial emu avd name) -notcontains $name) { throw 'Port 5582 is in use.' }
    Write-Output 'Sevent05QA is already running.'
    return
}
if (!(Test-Path -LiteralPath "$root\config.ini")) {
New-Item -Path $root -ItemType Directory -Force|Out-Null
@"
avd.ini.encoding=UTF-8
path=$root
target=android-34
"@ | Set-Content -Encoding ascii "$env:ANDROID_AVD_HOME\$name.ini"
@"
AvdId=$name
avd.ini.displayname=Offline QA
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=2
hw.ramSize=1840
hw.gpu.enabled=yes
hw.gpu.mode=swiftshader_indirect
hw.keyboard=yes
hw.mainKeys=no
hw.lcd.width=854
hw.lcd.height=1898
hw.lcd.density=322
hw.camera.back=none
hw.camera.front=none
hw.audioInput=no
disk.dataPartition.size=2G
vm.heapSize=256
image.sysdir.1=system-images\android-34\default\x86_64\
tag.id=default
tag.display=Default Android System Image
"@|Set-Content -Encoding ascii "$root\config.ini"
}
$ep = Start-Process -FilePath $emu -WindowStyle Hidden -ArgumentList @('-avd',$name,'-port',5582,'-no-window','-timezone','Asia/Shanghai','-no-audio','-no-snapshot','-no-boot-anim','-gpu','swiftshader_indirect','-no-metrics') -RedirectStandardOutput "$root\startup.log" -RedirectStandardError "$root\startup.err" -PassThru
$end=(Get-Date).AddMinutes(4)
do {
 if($ep.HasExited -and $ep.ExitCode -ne 0){Get-Content "$root\startup.err" -Tail 8;Get-Content "$root\startup.log" -Tail 8;throw 'emulator failed'}
 if((Get-Date) -gt $end){throw 'boot timeout'}
 Start-Sleep -Seconds 3
 if((& $adb devices) -match "^$serial\s+device$"){if((& $adb -s $serial emu avd name) -notcontains $name){throw 'wrong avd'}; $booted= & $adb -s $serial shell getprop sys.boot_completed}
} until($booted -eq '1')
& $adb -s $serial shell wm dismiss-keyguard
& $adb -s $serial shell getprop ro.build.version.release
& $adb -s $serial shell getprop ro.hardware
& $adb -s $serial shell wm size
