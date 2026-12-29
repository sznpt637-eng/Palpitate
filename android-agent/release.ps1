param(
    [string]$Sdk = $env:ANDROID_HOME,
    [string]$KeyHome = (Join-Path $env:LOCALAPPDATA 'SeventAgent\signing'),
    [switch]$WithEmulatorTests,
    [switch]$Offline,
    [switch]$Rebuild,
    [string]$Output = (Join-Path $PSScriptRoot 'dist')
)
$ErrorActionPreference = 'Stop'
if (!$Sdk) { $Sdk = Join-Path (Split-Path $PSScriptRoot) '.android-sdk' }
$tools = Join-Path $Sdk 'build-tools\35.0.0'
if (!(Test-Path -LiteralPath "$tools\apksigner.bat")) { throw 'Set -Sdk to an Android SDK with build-tools 35.0.0.' }
Push-Location $PSScriptRoot
try {
    $buildArgs = @('--console=plain','--max-workers=2','-Pkotlin.incremental=false',':app:testReleaseUnitTest',':app:assembleRelease')
    # Freeze release candidates from a full compilation, independent of prior incremental edits.
    if ($Rebuild) { $buildArgs += @('--no-build-cache','--rerun-tasks') }
    if ($Offline) { $buildArgs += '--offline' }
    if ($WithEmulatorTests) { $buildArgs += @('-PcandidateTest',':app:assembleReleaseAndroidTest') }
    & .\gradlew.bat @buildArgs
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }
    New-Item -ItemType Directory -Path $Output,$KeyHome -Force | Out-Null
    $cert = Join-Path $KeyHome 'personal.p12'
    $secretFile = Join-Path $KeyHome 'password.dpapi'
    if (!(Test-Path -LiteralPath $secretFile) -and !(Test-Path -LiteralPath $cert)) {
        $bytes = New-Object byte[] 36
        $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
        $rng.GetBytes($bytes)
        $rng.Dispose()
        $secret = ConvertTo-SecureString ([Convert]::ToBase64String($bytes)) -AsPlainText -Force
        ConvertFrom-SecureString $secret | Set-Content -LiteralPath $secretFile -Encoding ASCII
        $env:SEVENT_SIGN_PASS = [Net.NetworkCredential]::new('',$secret).Password
        & keytool.exe -genkeypair -storetype PKCS12 -keystore $cert -alias personal -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=Sevent Personal Android' -storepass:env SEVENT_SIGN_PASS
        if ($LASTEXITCODE -ne 0) { throw 'Key generation failed' }
    } else {
        if (!(Test-Path -LiteralPath $cert)) { throw 'Restore the existing signing key before updating.' }
        $secret = Get-Content -LiteralPath $secretFile | ConvertTo-SecureString
        $env:SEVENT_SIGN_PASS = [Net.NetworkCredential]::new('',$secret).Password
    }
    $release = 'app\build\outputs\apk\release'
    $apk = Join-Path $Output 'SeventAgent-v0.6.0.apk'
    & "$tools\zipalign.exe" -f -P 16 4 "$release\app-release-unsigned.apk" "$release\aligned.apk"
    if ($LASTEXITCODE -ne 0) { throw 'APK alignment failed' }
    & "$tools\apksigner.bat" sign --ks $cert --ks-key-alias personal --ks-pass env:SEVENT_SIGN_PASS --v4-signing-enabled false --out $apk "$release\aligned.apk"
    if ($LASTEXITCODE -ne 0) { throw 'Signing failed' }
    & "$tools\apksigner.bat" verify --verbose $apk
    if ($LASTEXITCODE -ne 0) { throw 'Signature check failed' }
    Get-Item -LiteralPath $apk | Select-Object FullName,Length
    if ($WithEmulatorTests) {
        # Test harness is for a disposable AVD and is never distributed with the app.
        $testFolder = 'app\build\outputs\apk\androidTest\release'
        $inputs = @(Get-ChildItem -LiteralPath $testFolder -Filter 'app-release-androidTest*.apk' -File)
        if ($inputs.Count -ne 1) { throw 'Expected exactly one instrumentation package' }
        $pilotHome = 'app\build\offline-pilot'
        New-Item -ItemType Directory -Path $pilotHome -Force | Out-Null
        & "$tools\zipalign.exe" -f -P 16 4 $inputs[0].FullName "$pilotHome\aligned.apk"
        if ($LASTEXITCODE -ne 0) { throw 'Test alignment failed' }
        & "$tools\apksigner.bat" sign --ks $cert --ks-key-alias personal --ks-pass env:SEVENT_SIGN_PASS --v4-signing-enabled false --out "$pilotHome\pilot.apk" "$pilotHome\aligned.apk"
        if ($LASTEXITCODE -ne 0) { throw 'Test signing failed' }
    }
} finally {
    Remove-Item Env:SEVENT_SIGN_PASS -ErrorAction SilentlyContinue
    Pop-Location
}
