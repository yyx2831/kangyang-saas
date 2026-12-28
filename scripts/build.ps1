#Requires -Version 7
<#
  后端构建。本机全局 JAVA_HOME 指向 JDK 8，mvn 会跟着用 8 —— 这里必须按版本挑 JDK 17，
  不能"有 JAVA_HOME 就用"。
  用法：pwsh scripts/build.ps1 [-SkipTests]
#>
param(
  [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path,
  [switch]$SkipTests
)
$ErrorActionPreference = 'Stop'

function Test-Jdk17([string]$path) {
  if (-not $path) { return $false }
  if (-not (Test-Path (Join-Path $path 'bin\javac.exe'))) { return $false }
  $rel = Join-Path $path 'release'
  if (Test-Path $rel) { return ((Get-Content $rel -Raw) -match 'JAVA_VERSION="17') }
  return $false
}

$candidates = @(
  $env:JAVA_HOME,
  (Get-ChildItem 'C:\Program Files\Microsoft' -Filter 'jdk-17*' -Directory -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName),
  (Get-ChildItem 'C:\Program Files\Java' -Filter 'jdk-17*' -Directory -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName),
  'C:\Program Files\Microsoft\jdk-17.0.21.103-hotspot'
) | Where-Object { $_ }

$jdk = $candidates | Where-Object { Test-Jdk17 $_ } | Select-Object -First 1
if (-not $jdk) {
  throw "找不到 JDK 17。当前 JAVA_HOME=$env:JAVA_HOME，请装 JDK 17 或设 JAVA_HOME 指向它"
}
$env:JAVA_HOME = $jdk
Write-Host "JAVA_HOME=$jdk"

$mvnCmd = (Get-Command mvn.cmd -ErrorAction SilentlyContinue).Source
if (-not $mvnCmd) { $mvnCmd = 'C:\Program Files\Apache\maven\bin\mvn.cmd' }
if (-not (Test-Path $mvnCmd)) { throw '找不到 mvn.cmd（Maven 未安装）' }

& $mvnCmd -v | Select-String -Pattern 'Java version' | ForEach-Object { Write-Host $_.Line.Trim() }

$pom = Join-Path $Root 'server\pom.xml'
$mvnArgs = @('-f', $pom, '-B', 'package')
if ($SkipTests) { $mvnArgs += '-DskipTests' }
& $mvnCmd @mvnArgs
if ($LASTEXITCODE -ne 0) { throw "构建失败（exit $LASTEXITCODE）" }
Write-Host '构建完成：server/kk-start/target/kk-start-*.jar'
