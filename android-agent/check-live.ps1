# Windows only. Optional full model + weather integration from the project directory.
$ErrorActionPreference = 'Stop'
$credential = Read-Host 'BUPT API Key for https://myai.bupt.edu.cn/llm-gw/v1 (hidden, Enter cancels)' -AsSecureString
if (!$credential.Length) { return }
Push-Location $PSScriptRoot
try {
    $env:SEVENT_BUPT_TEST_KEY = [Net.NetworkCredential]::new('', $credential).Password
    & .\gradlew.bat --no-daemon --no-build-cache --console=plain :app:testDebugUnitTest -PliveCheck=agent
    if ($LASTEXITCODE -ne 0) { throw 'Live test failed. Check network, API quota and connection settings.' }
} finally {
    Remove-Item Env:SEVENT_BUPT_TEST_KEY -ErrorAction SilentlyContinue
    $credential.Dispose()
    Pop-Location
}
