#Requires -Version 7
<#
  闸门：自检 SQL → 后端 mvnw verify（存在时）→ 前端 lint+build（存在时）
  R1/R2/R3/R5/R6 出现任何一行即失败；R0/R7/R8/R9 的 val 与 expected 不等即失败。
#>
param(
  [string]$Root = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
)
$ErrorActionPreference = 'Stop'
$docker = if ($env:DOCKER_BIN) { $env:DOCKER_BIN } else { 'docker' }
$dbPass = if ($env:MYSQL_ROOT_PASSWORD) { $env:MYSQL_ROOT_PASSWORD } else { 'root' }
# 默认库名必须跟后端 application.yml 的 jdbc url 一致（kangyang_poc）；
# 容器里还留着一份历史副本库 `kangyang`（V12 之前 45 表），连错就会 R0 假红。
$dbName = if ($env:MYSQL_DATABASE)     { $env:MYSQL_DATABASE }     else { 'kangyang_poc' }
$fail = $false

# 1) 数据库自检
$sc = Join-Path $Root 'db\selfcheck\selfcheck_l0_l1a.sql'
& $docker cp $sc kangyang-mysql:/tmp/sc.sql | Out-Null
$out = & $docker exec -e MYSQL_PWD=$dbPass kangyang-mysql sh -c "mysql -uroot --default-character-set=utf8mb4 -t $dbName < /tmp/sc.sql" 2>&1
$out | Where-Object { $_ -notmatch 'Warning' } | ForEach-Object { Write-Host $_ }
if ($out | Select-String -Pattern 'R(1|2|3|5|6)_') {
  Write-Host '自检失败：R1/R2/R3/R5/R6 有违规行' -ForegroundColor Red
  $fail = $true
} else {
  Write-Host 'R1/R2/R3/R5/R6 零违规' -ForegroundColor Green
}

# R0/R7/R8/R9 是断言类：同一行里的数字必须成对相等（val 与 expected）
foreach ($rule in @('R0_table_count', 'R7_sub_active', 'R8_ptg_revoke', 'R9_l1b_bare_keys')) {
  $line = $out | Where-Object { $_ -match [regex]::Escape($rule) } | Select-Object -First 1
  if (-not $line) {
    Write-Host "断言缺失：$rule" -ForegroundColor Red
    $fail = $true
    continue
  }
  $cells = @(($line -split '\|') | ForEach-Object { $_.Trim() } | Where-Object { $_ -ne '' })
  $nums = @()
  for ($i = 1; $i -lt $cells.Count; $i++) {
    if ($cells[$i] -match '^\d+$') { $nums += [int]$cells[$i] } else { break }
  }
  $ok = ($nums.Count -gt 0) -and ($nums.Count % 2 -eq 0)
  if ($ok) {
    for ($i = 0; $i -lt $nums.Count; $i += 2) { if ($nums[$i] -ne $nums[$i + 1]) { $ok = $false } }
  }
  if (-not $ok) {
    Write-Host "断言失败：$rule（$line）" -ForegroundColor Red
    $fail = $true
  } else {
    Write-Host "断言通过：$rule（$($nums -join '/')）" -ForegroundColor Green
  }
}

# 2) 后端（多模块：server/pom.xml 聚合 kk-core + kk-start）
$pom = Join-Path $Root 'server\pom.xml'
if (Test-Path $pom) {
  & pwsh -NoProfile -File (Join-Path $PSScriptRoot 'build.ps1')
  if ($LASTEXITCODE -ne 0) { $fail = $true }
} else {
  Write-Host '跳过后端：server/pom.xml 不存在'
}

# 3) 前端：静态闸门 = typecheck（vue-tsc）+ build；ESLint 规则定稿前不硬塞
$web = Join-Path $Root 'frontend-web\package.json'
if (Test-Path $web) {
  Push-Location (Join-Path $Root 'frontend-web')
  try {
    npm run typecheck; if ($LASTEXITCODE -ne 0) { $fail = $true }
    npm run build; if ($LASTEXITCODE -ne 0) { $fail = $true }
  } finally { Pop-Location }
} else {
  Write-Host '跳过前端：frontend-web/package.json 不存在'
}

if ($fail) { Write-Host '闸门未通过' -ForegroundColor Red; exit 1 }
Write-Host '闸门全部通过' -ForegroundColor Green
