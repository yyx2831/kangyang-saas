#Requires -Version 7
<#
  一键起本地环境：compose 起库 → V1…V17 迁移 → seed → 提示自检
  换机后第一个跑的就是这个脚本。

  v5.68：迁移清单补齐 V10–V13，并为每份迁移加「探针」——探针说明这份迁移已生效的判据，
  命中就跳过。于是本脚本既能「空库从零建到 V17」，也能对已有库重复跑而不撞重复列／重复索引。
#>
param(
  [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path,
  # 已有数据的库重复跑时，seed 会因固定 id 撞主键；只想补迁移时加这个开关
  [switch]$SkipSeeds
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

# ---------------- 探针 ----------------
# 迁移的探针是「这份迁移已经生效」的判据：
#   auto                 → 文件里的 CREATE TABLE 表名全部已存在（V1–V3 这种纯建表）
#   col:表.列            → 该列已存在（ALTER ADD COLUMN 类）
#   tab:表               → 该表已存在（CREATE TABLE IF NOT EXISTS 类）
#   data:<SQL>           → 该 SQL 返回 >0（回填类：判「已经改过」）
# MySQL 8 没有 ADD COLUMN IF NOT EXISTS，所以只能由脚本侧判断，不能塞进 SQL。
function Query-Scalar([string]$sql) {
  $out = (& $docker exec -e "MYSQL_PWD=$dbPass" kangyang-mysql mysql -uroot -N -B -D $dbName -e $sql 2>&1 | Out-String).Trim()
  if ($out -match '^\d+$') { return [int]$out }
  throw "查询失败：$sql`n$out"
}

function Get-TablesOf([string]$path) {
  $txt = Get-Content -LiteralPath $path -Raw
  return @([regex]::Matches($txt, '(?im)^create table (?:if not exists )?`?([a-z0-9_]+)`?') |
    ForEach-Object { $_.Groups[1].Value })
}

function Get-DbTables {
  return @((& $docker exec -e "MYSQL_PWD=$dbPass" kangyang-mysql mysql -uroot -N -B -e "select table_name from information_schema.tables where table_schema='$dbName'" 2>$null) |
    Where-Object { $_ -and $_.Trim() } | ForEach-Object { $_.Trim() })
}

function Test-Probe([string]$probe, [string]$path) {
  if ($probe -eq 'auto') {
    $want = Get-TablesOf $path
    if ($want.Count -eq 0) { return $false }
    $have = Get-DbTables
    return @($want | Where-Object { $have -notcontains $_ }).Count -eq 0
  }
  if ($probe -like 'col:*') {
    $p = $probe.Substring(4)
    $t, $c = $p.Split('.')
    return (Query-Scalar "select count(*) from information_schema.columns where table_schema='$dbName' and table_name='$t' and column_name='$c'") -gt 0
  }
  if ($probe -like 'tab:*') {
    $t = $probe.Substring(4)
    return (Query-Scalar "select count(*) from information_schema.tables where table_schema='$dbName' and table_name='$t'") -gt 0
  }
  if ($probe -like 'idx:*') {
    # v7.17 新增：索引探针（V17 只加索引，没有新表也不加列，col/tab 两种探针都判不出来）
    $p = $probe.Substring(4)
    $t, $i = $p.Split('.')
    return (Query-Scalar "select count(*) from information_schema.statistics where table_schema='$dbName' and table_name='$t' and index_name='$i'") -gt 0
  }
  if ($probe -like 'data:*') {
    return (Query-Scalar $probe.Substring(5)) -gt 0
  }
  throw "未知探针：$probe"
}

function Invoke-SqlFile([string]$path) {
  & $docker cp $path kangyang-mysql:/tmp/run.sql | Out-Null
  & $docker exec -e "MYSQL_PWD=$dbPass" kangyang-mysql sh -c "mysql -uroot --default-character-set=utf8mb4 $dbName < /tmp/run.sql"
  return $LASTEXITCODE
}

# ---------------- 迁移（V1 … V17） ----------------
$MIGRATIONS = @(
  @{ f = 'db\migration\V1__l0_core.sql';                     probe = 'auto' },
  @{ f = 'db\migration\V2__l1a_profile.sql';                 probe = 'auto' },
  @{ f = 'db\migration\V3__l1b_care.sql';                    probe = 'auto' },
  @{ f = 'db\migration\V4__l1e_token_version.sql';           probe = 'col:tenants.token_version' },
  @{ f = 'db\migration\V5__l1d_elder_org.sql';               probe = 'col:elderly_profiles.org_id' },
  @{ f = 'db\migration\V6__l1d_grant_period.sql';            probe = 'col:user_roles.effective_from' },
  @{ f = 'db\migration\V7__l1e_occupancy_snapshot.sql';      probe = 'tab:occupancy_snapshots' },
  @{ f = 'db\migration\V8__l1d_grant_source_backfill.sql';   probe = "data:select count(*) from user_roles where grant_source='PROVISION'" },
  @{ f = 'db\migration\V9__core_cache_epochs.sql';           probe = 'tab:cache_epochs' },
  @{ f = 'db\migration\V10__l1b_user_team.sql';              probe = 'col:users.team_name' },
  @{ f = 'db\migration\V11__l1a_assessment_level_source.sql'; probe = 'col:assessments.level_source' },
  @{ f = 'db\migration\V12__l2_fee_bill.sql';                probe = 'tab:fee_bills' },
  @{ f = 'db\migration\V13__l2_bill_reverse.sql';            probe = 'col:fee_bills.version' },
  @{ f = 'db\migration\V14__l2_bill_issue.sql';              probe = 'col:fee_bills.issued_at' },
  @{ f = 'db\migration\V15__l2_payment.sql';                  probe = 'tab:payments' },
  @{ f = 'db\migration\V16__audit_read_day.sql';              probe = 'tab:audit_read_day' },
  @{ f = 'db\migration\V17__audit_logs_retain_index.sql';     probe = 'idx:audit_logs.idx_audit_retain_until' }
)

foreach ($m in $MIGRATIONS) {
  $p = Join-Path $Root $m.f
  if (-not (Test-Path $p)) { throw "缺少脚本：$($m.f)" }
  if (Test-Probe $m.probe $p) {
    Write-Host "skip $($m.f)（探针命中：$($m.probe)）"
    continue
  }
  if ((Invoke-SqlFile $p) -ne 0) { throw "执行失败：$($m.f)" }
  Write-Host "ok  $($m.f)"
}

# ---------------- seed ----------------
if ($SkipSeeds) {
  Write-Host 'skip seed（-SkipSeeds）'
} else {
  $SEEDS = @(
    'db\seed\seed_l0.sql',
    'db\seed\seed_dev_auth.sql',
    'db\seed\seed_core_perms.sql',
    'db\seed\seed_l1a_perms.sql',
    'db\seed\seed_l1b_perms.sql',
    'db\seed\seed_l1c_care_staff.sql',
    'db\seed\seed_l1d_org_scope.sql',
    'db\seed\seed_l1e_campus_admin.sql',
    'db\seed\seed_l1f_scope_detail.sql',
    'db\seed\seed_l0_platform.sql',
    'db\seed\seed_l0_plans.sql'
  )

  foreach ($rel in $SEEDS) {
    $p = Join-Path $Root $rel
    if (-not (Test-Path $p)) { throw "缺少脚本：$rel" }

    # seed_l0 自身声明「只用于空库首次初始化」（固定 id 插入），按 DEMO 租户是否已存在判断
    if ($rel -eq 'db\seed\seed_l0.sql') {
      $have = Get-DbTables
      if ($have -contains 'tenants') {
        $cnt = Query-Scalar "select count(*) from tenants where code='DEMO'"
        if ($cnt -ge 1) {
          Write-Host "skip $rel（DEMO 租户已存在）"
          continue
        }
      }
    }

    & $docker cp $p kangyang-mysql:/tmp/run.sql | Out-Null
    # seed 全是「固定 id / 固定 code」插入，对已有数据的库重复跑必然撞主键（Duplicate entry）。
    # 这种失败是预期的：跳过并继续，不让「补一次迁移」被一堆 seed 冲突拦住。
    $out = (& $docker exec -e "MYSQL_PWD=$dbPass" kangyang-mysql sh -c "mysql -uroot --default-character-set=utf8mb4 $dbName < /tmp/run.sql" 2>&1 | Out-String)
    if ($LASTEXITCODE -ne 0) {
      if ($out -match 'Duplicate entry|already exists') {
        Write-Host "skip $rel（重复跑撞主键，已存在，可忽略）"
        continue
      }
      throw "执行失败：$rel`n$out"
    }
    Write-Host "ok  $rel"
  }
}

# ---------------- 自检 ----------------
$tableCount = Query-Scalar "select count(*) from information_schema.tables where table_schema='$dbName' and table_type='BASE TABLE' and table_name<>'flyway_schema_history'"
$hasReverse = Query-Scalar "select count(*) from information_schema.columns where table_schema='$dbName' and table_name='fee_bills' and column_name='version'"
$hasIssuedAt = Query-Scalar "select count(*) from information_schema.columns where table_schema='$dbName' and table_name='fee_bills' and column_name='issued_at'"
$hasPayments = Query-Scalar "select count(*) from information_schema.tables where table_schema='$dbName' and table_name='payments'"
Write-Host ''
Write-Host "库 $dbName 就绪：业务表 $tableCount 张（v5.66 起 47 张 + seed 无新表），fee_bills.version 列=$hasReverse，issued_at 列=$hasIssuedAt，payments 表=$hasPayments"
Write-Host "下一步：pwsh scripts/verify.ps1；起应用后跑 pwsh scripts/auth-smoke.ps1 验鉴权"
if ($hasReverse -eq 0) { throw "迁移不完整：fee_bills.version 列不存在（V13 未生效）" }
if ($hasIssuedAt -eq 0) { throw "迁移不完整：fee_bills.issued_at 列不存在（V14 未生效）" }
if ($hasPayments -eq 0) { throw "迁移不完整：payments 表不存在（V15 未生效）" }
