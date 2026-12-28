#Requires -Version 7
<#
  停容器。默认保留 volume（数据还在）；-Purge 连数据一起删。
#>
param(
  [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path,
  [switch]$Purge
)
$docker = if ($env:DOCKER_BIN) { $env:DOCKER_BIN } else { 'docker' }
$compose = Join-Path $Root 'deploy\docker-compose.yml'
if ($Purge) {
  & $docker compose -f $compose down -v
  Write-Host '已停止并删除数据卷'
} else {
  & $docker compose -f $compose stop
  Write-Host '已停止，数据卷保留'
}
