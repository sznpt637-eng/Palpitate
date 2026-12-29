param([string]$Stdlib, [string]$Output)
$ErrorActionPreference='Stop'
$project=Split-Path $PSScriptRoot
$work=Join-Path $project 'app\build\semantic-js'
New-Item -ItemType Directory -Path $work -Force | Out-Null
if (!$Stdlib) {
    $Stdlib=Join-Path $work 'kotlin-stdlib-js-2.1.0.klib'
    if (!(Test-Path -LiteralPath $Stdlib)) {
        Invoke-WebRequest -UseBasicParsing 'https://repo.maven.apache.org/maven2/org/jetbrains/kotlin/kotlin-stdlib-js/2.1.0/kotlin-stdlib-js-2.1.0.klib' -OutFile $Stdlib
    }
}
if ((Get-FileHash -LiteralPath $Stdlib).Hash -ne '7F124ACED47ABF14EA10AA9D85D9937FA8005F232F46E608E6048FF5E9B4E055') { throw 'Unexpected Kotlin JS stdlib' }
if (!$Output) { $Output=Join-Path $work 'index.html' }
$gradleHome=if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else {Join-Path $env:USERPROFILE '.gradle'}
$cache=Join-Path $gradleHome 'caches\modules-2\files-2.1'
$libs=@('org.jetbrains.kotlin\kotlin-compiler-embeddable\2.1.0','org.jetbrains.kotlin\kotlin-stdlib\2.1.0',
'org.jetbrains.kotlin\kotlin-reflect\1.6.10','org.jetbrains.kotlin\kotlin-script-runtime\2.1.0',
'org.jetbrains.kotlin\kotlin-daemon-embeddable\2.1.0','org.jetbrains.intellij.deps\trove4j\1.0.20200330',
'org.jetbrains.kotlinx\kotlinx-coroutines-core-jvm\1.6.4')
$cp=($libs|ForEach-Object { (Get-ChildItem (Join-Path $cache $_) -Filter '*.jar' -Recurse |Where-Object { $_.Name -notmatch 'sources|javadoc' }|Select-Object -First 1).FullName }) -join ';'
$files=@((Get-ChildItem (Join-Path $project 'app\src\main\kotlin\cn\seventzs\agent\semantic') -Filter '*.kt').FullName)+(Join-Path $PSScriptRoot 'Bridge.kt')
$compiler='org.jetbrains.kotlin.cli.js.K2JSCompiler'
& java.exe -cp $cp $compiler -libraries $Stdlib -ir-output-dir "$work\lib" -ir-output-name semantic -Xir-produce-klib-file @files
if ($LASTEXITCODE) { throw 'Kotlin compilation failed' }
& java.exe -cp $cp $compiler -libraries $Stdlib -ir-output-dir "$work\out" -ir-output-name lab "-Xinclude=$work\lib\semantic.klib" -Xir-produce-js -Xir-dce -main call
if ($LASTEXITCODE) { throw 'JS compilation failed' }
$js=[IO.File]::ReadAllText("$work\out\lab.js")
$template=[IO.File]::ReadAllText("$PSScriptRoot\semantic.html")
[IO.File]::WriteAllText($Output,$template.Replace('__SEMANTIC_JS__',$js.Replace('</script','<\/script')),[Text.UTF8Encoding]::new($false))
Get-Item -LiteralPath $Output|Select-Object Name,Length
