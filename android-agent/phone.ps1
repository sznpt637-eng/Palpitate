param([ValidateSet('Check','Install','Pair')] [string]$Action = 'Check', [switch]$Candidate)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$adb = Join-Path $root '.android-sdk\platform-tools\adb.exe'
$version = if ($Candidate) { '0.6.0' } else { '0.4.0' }
$apk = Join-Path $root "apk\SeventAgent-v$version.apk"

function Read-PhoneEndpoint([string]$prompt) {
    $endpoint = (Read-Host $prompt).Trim()
    if ($endpoint -notmatch '^([0-9]{1,3}(?:\.[0-9]{1,3}){3}):([0-9]{1,5})$' -or
        !($Matches[1] -as [ipaddress]) -or [int]$Matches[2] -lt 1 -or [int]$Matches[2] -gt 65535) {
        throw '请填写手机显示的 IPv4 地址和端口，例如 192.168.1.20:39145。'
    }
    return $endpoint
}

if ($Action -eq 'Pair') {
    Write-Host '电脑和手机连接同一可信网络。打开开发者选项 → 无线调试 → 使用配对码配对设备。'
    $pair = Read-PhoneEndpoint '输入配对弹窗内的 IP:端口，下一步在此终端输入手机显示的配对码'
    & $adb pair $pair
    if ($LASTEXITCODE -ne 0) { throw '配对失败，请检查配对地址及配对码。' }
    $connect = Read-PhoneEndpoint '返回无线调试主页面，输入该页面上的 IP:端口（通常与配对端口不同）'
    $result = & $adb connect $connect
    if ($LASTEXITCODE -ne 0 -or $result -notmatch '^(already )?connected to ') { throw "连接失败 $result" }
}

$rows = & $adb devices -l
if ($LASTEXITCODE -ne 0) { throw 'ADB 未能启动。' }
$phones = @()
foreach ($row in $rows) {
    if ($row -notmatch '^(\S+)\s+(device|unauthorized|offline)\b') { continue }
    $serial, $state = $Matches[1], $Matches[2]
    if ($serial -like 'emulator-*') { Write-Host "模拟器 $serial ($state)，真机任务会跳过它。"; continue }
    if ($state -eq 'unauthorized') { Write-Host '设备未授权，请解锁手机并核对 USB 调试授权弹窗。'; continue }
    if ($state -eq 'offline') { Write-Host '设备离线，请重新连接。'; continue }
    if ($row -notmatch 'transport_id:(\d+)') { continue }
    $id = $Matches[1]
    $qemu = & $adb -t $id shell getprop ro.kernel.qemu
    if ($LASTEXITCODE -ne 0 -or $qemu -eq '1') { continue }
    $model = & $adb -t $id shell getprop ro.product.model
    if ($LASTEXITCODE -ne 0 -or !$model) { continue }
    $phones += [pscustomobject]@{ Id=$id; Model=$model }
    Write-Host "已连接 [$($phones.Count)] $model (transport $id)"
}
if (!$phones.Count) {
    Write-Host '没有已授权的真机。请用数据线连接手机并开启 USB 调试，或运行无线调试配对任务。'
    if ($Action -ne 'Check') { throw '未找到真机，未执行安装。' }
    return
}
if ($Action -ne 'Install') { return }
if (!(Test-Path -LiteralPath $apk -PathType Leaf)) { throw "找不到 $apk" }
$choice = Read-Host "输入方括号内的设备编号，确认安装个人助手 v$version 并启动，直接回车取消"
if (!$choice) { return }
if ($choice -notmatch '^[1-9][0-9]{0,3}$' -or [int]$choice -gt $phones.Count) { throw '编号无效。' }
$id = $phones[([int]$choice-1)].Id
& $adb -t $id install -r $apk
if ($LASTEXITCODE -ne 0) { throw '安装失败，请检查手机提示或现有应用签名。未尝试卸载。' }
$launch = & $adb -t $id shell am start -W -n cn.seventzs.agent/.MainActivity
$launch
if ($LASTEXITCODE -ne 0 -or !($launch -match '^Status: ok')) { throw '应用启动未确认。' }
