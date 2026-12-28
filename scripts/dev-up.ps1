#Requires -Version 7
<#
  一键起本地环境：compose 起库 → V1 → V2 → seed → 提示自检
  换机后第一个跑的就是这个脚本。
#>
param(
  [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
)
$ErrorActionPreference = 'Stop'
$docker = if ($env:DOCKER_BIN) { $env:DOCKER_BIN } else { 'docker' }
$compose = Join-Path $Root 'deploy\docker-compose.yml'
$dbPass  = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }
$dbName  = if ($env:MYSQL_DATABASE)     { $env:MYSQL_DATABASE }     else { 'kangyang' }

& $docker compose -f $compose up -d

$status = ''
for ($i = 0; $i -lt 60; $i++) {
  $status = (& $docker inspect --format '{{.State.Health.Status}}' kangyang-mysql 2>$null)
  if ($status -eq 'healthy') { break }
  Start-Sleep -Seconds 3
}
if ($status -ne 'healthy') { throw "MySQL 未就绪（status=$status）。看日志：$docker compose -f $compose logs mysql" }
Write-Host "mysql healthy"

# 已有库重复跑 dev-up 时，V1/V2/V3 的 CREATE TABLE 会因表已存在而报错（表结构不可改，不加 IF NOT EXISTS）。
# 因此先按文件里的 CREATE TABLE 表名探测：全部已存在就跳过该文件，避免"起环境必须 Purge 重建"。
function Get-TablesOf([string]$path) {
  $txt = Get-Content -LiteralPath $path -Raw
  return @([regex]::Matches($txt, '(?im)^create table (?:if not exists )?`?([a-z0-9_]+)`?') |
    ForEach-Object { $_.Groups[1].Value })
}

function Get-DbTables {
  $sql = "select table_name from information_schema.tables where table_schema='$dbName'"
  $rows = & $docker exec -e MYSQL_PWD=$dbPass kangyang-mysql mysql -uroot -N -e $sql 2>$null
  return @($rows | Where-Object { $_ -and $_.Trim() } | ForEach-Object { $_.Trim() })
}

foreach ($rel in @('db\migration\V1__l0_core.sql', 'db\migration\V2__l1a_profile.sql', 'db\migration\V3__l1b_care.sql', 'db\migration\V4__l1e_token_version.sql', 'db\migration\V5__l1d_elder_org.sql', 'db\migration\V6__l1d_grant_period.sql', 'db\migration\V7__l1e_occupancy_snapshot.sql', 'db\migration\V8__l1d_grant_source_backfill.sql', 'db\migration\V9__core_cache_epochs.sql', 'db\seed\seed_l0.sql', 'db\seed\seed_dev_auth.sql', 'db\seed\seed_core_perms.sql', 'db\seed\seed_l1a_perms.sql', 'db\seed\seed_l1b_perms.sql', 'db\seed\seed_l1c_care_staff.sql', 'db\seed\seed_l1d_org_scope.sql', 'db\seed\seed_l1e_campus_admin.sql', 'db\seed\seed_l1f_scope_detail.sql', 'db\seed\seed_l0_platform.sql', 'db\seed\seed_l0_plans.sql')) {
  $p = Join-Path $Root $rel
  if (-not (Test-Path $p)) { throw "缺少脚本：$rel" }

  if ($rel -like 'db\migration\*') {
    $want = Get-TablesOf $p
    $have = Get-DbTables
    $missing = @($want | Where-Object { $have -notcontains $_ })
    if ($want.Count -gt 0 -and $missing.Count -eq 0) {
      Write-Host "skip $rel（$($want.Count) 张表都已存在）"
      continue
    }
  }

  # seed_l0 自身声明"只用于空库首次初始化"（固定 id 插入，重复跑撞主键），按 DEMO 租户是否已存在判断
  if ($rel -eq 'db\seed\seed_l0.sql') {
    $have2 = Get-DbTables
    if ($have2 -contains 'tenants') {
      $cnt = (& $docker exec -e MYSQL_PWD=$dbPass kangyang-mysql mysql -uroot -N -e "select count(*) from $dbName.tenants where code='DEMO'" 2>&1 | Out-String).Trim()
      if ($cnt -match '^\d+$' -and [int]$cnt -ge 1) {
        Write-Host "skip $rel（DEMO 租户已存在）"
        continue
      }
    }
  }

  & $docker cp $p kangyang-mysql:/tmp/run.sql | Out-Null
  & $docker exec -e MYSQL_PWD=$dbPass kangyang-mysql sh -c "mysql -uroot --default-character-set=utf8mb4 $dbName < /tmp/run.sql"
  if ($LASTEXITCODE -ne 0) { throw "执行失败：$rel" }
  Write-Host "ok  $rel"
}

Write-Host '数据库就绪。下一步：pwsh scripts/verify.ps1；起应用后跑 pwsh scripts/auth-smoke.ps1 验鉴权'
