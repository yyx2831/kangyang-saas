#!/usr/bin/env pwsh
# 鉴权冒烟：登录(BCrypt) + JWT + @RequiresPerm + 租户隔离/越权拒绝。
# v5.5 追加「登录失败限流」13 条（429 / Retry-After / 判锁先于校验 / 账号维度与通道隔离 / 成功清零）。
# 共 24 条。
# 前置：dev-up 已起库、应用已在 $BaseUrl 运行、users 密码哈希已设为 $Password、admin 已挂 ORG_ADMIN 角色。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Password = 'Kangyang@123'
)
$ErrorActionPreference = 'Stop'
$script:rows = @()

function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:rows += [pscustomobject]@{
        用例 = $name
        结果 = if ($ok) { 'PASS' } else { 'FAIL' }
        详情 = $detail
    }
}

function Req {
    param(
        [string]$Method = 'GET',
        [string]$Path,
        [hashtable]$Headers,
        [string]$Body
    )
    $p = @{ Method = $Method; Uri = "$BaseUrl$Path"; SkipHttpErrorCheck = $true }
    $h = @{}
    if ($Headers) { foreach ($k in $Headers.Keys) { $h[$k] = $Headers[$k] } }
    if ($Body) {
        $h['Content-Type'] = 'application/json; charset=utf-8'
        $p.Body = [Text.Encoding]::UTF8.GetBytes($Body)
    }
    if ($h.Count -gt 0) { $p.Headers = $h }
    Invoke-WebRequest @p
}

function LoginBody([string]$tenantCode, [string]$username) {
    @{ tenantCode = $tenantCode; username = $username; password = $Password } | ConvertTo-Json -Compress
}

function Bearer([string]$token) { @{ Authorization = "Bearer $token" } }

# --- 1. 登录：成功 / 密码错 / 无角色账号 / 另一租户 ---
$r = Req -Method POST -Path '/api/v1/auth/login' -Body (LoginBody 'DEMO' 'admin')
$j = $r.Content | ConvertFrom-Json
$tokAdmin = $j.data.token
$permsAdmin = @($j.data.perms)
Check '登录 DEMO/admin（正确密码）' ($r.StatusCode -eq 200 -and $tokAdmin) "HTTP $($r.StatusCode) perms=$($permsAdmin -join ',')"

$rBad = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = 'admin'; password = 'Wrong@123' } | ConvertTo-Json -Compress)
Check '密码错误 → 401' ($rBad.StatusCode -eq 401) "HTTP $($rBad.StatusCode) $($rBad.Content)"

$rNoTenant = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'NOPE'; username = 'admin'; password = $Password } | ConvertTo-Json -Compress)
Check '租户不存在 → 401（不泄露租户是否存在）' ($rNoTenant.StatusCode -eq 401) "HTTP $($rNoTenant.StatusCode)"

$r = Req -Method POST -Path '/api/v1/auth/login' -Body (LoginBody 'DEMO' 't1staff')
$jStaff = $r.Content | ConvertFrom-Json
$tokStaff = $jStaff.data.token
Check '登录 t1staff（无角色→空权限点）' ($r.StatusCode -eq 200 -and @($jStaff.data.perms).Count -eq 0) "perms=$(@($jStaff.data.perms).Count)"

$r = Req -Method POST -Path '/api/v1/auth/login' -Body (LoginBody 'T2' 't2admin')
$jT2 = $r.Content | ConvertFrom-Json
$tokT2 = $jT2.data.token
Check '登录 T2/t2admin' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 2. 无 token / 坏 token ---
$r = Req -Path '/api/v1/demo/users'
Check '无 token 访问 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

# 不能改签名段最后一位：HS256 是 32 字节 = 43 个 base64url 字符，末字符只有 4 bit 有效，
# A/B/C/D 之间互换解码出的字节完全相同，验签照样通过（会变成一条「假红」）。
# 改 payload 段中间一个字符：JSON 变了、签名对不上，才是稳定的 401。
$mid = [Math]::Floor($tokAdmin.Length / 2)
$bad = $tokAdmin.Substring(0, $mid) + $(if ($tokAdmin[$mid] -eq 'x') { 'y' } else { 'x' }) + $tokAdmin.Substring($mid + 1)
$r = Req -Path '/api/v1/demo/users' -Headers (Bearer $bad)
Check '签名被篡改的 token → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

# --- 3. 有权限点 → 放行；无权限点 → 403 ---
$r = Req -Path '/api/v1/demo/users' -Headers (Bearer $tokAdmin)
$jU = $r.Content | ConvertFrom-Json
Check 'admin（有 core.user.manage）→ 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) 行数=$(@($jU.data).Count)"

$r = Req -Path '/api/v1/demo/users' -Headers (Bearer $tokStaff)
Check 't1staff（无权限点）→ 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode) $($r.Content)"

# --- 4. token 租户 vs 请求头租户 ---
$r = Req -Path '/api/v1/demo/users' -Headers ((Bearer $tokAdmin) + @{ 'X-Tenant-Id' = '2' })
Check 'admin token 配 X-Tenant-Id=2 → 403（跨租户试探）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Path '/api/v1/demo/users' -Headers (Bearer $tokT2)
$jT2U = $r.Content | ConvertFrom-Json
$allT2 = @($jT2U.data | Where-Object { $_.tenantId -ne 2 }).Count -eq 0
Check 't2admin 只见 tenant2 数据' ($r.StatusCode -eq 200 -and $allT2) "HTTP $($r.StatusCode) 行数=$(@($jT2U.data).Count) usernames=$(@($jT2U.data | ForEach-Object { $_.username }) -join ',')"

# --- 5. 登录失败限流（v5.5，防爆破）---
# 探针一律用「随机的不存在账号」：每次跑都是新键，不会撞上上一轮留下的锁；
# 也绝不拿 admin / t1staff 去撞阈值（真实账号被锁 5 分钟会污染后续组）。
$probe = 'lg_probe_' + (Get-Random -Maximum 999999)
$fails = @()
1..5 | ForEach-Object {
    $fails += Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = $probe; password = 'Wrong@123' } | ConvertTo-Json -Compress)
}
Check '同一账号连错 5 次 → 全部 401（阈值内不放锁）' (@($fails | Where-Object { $_.StatusCode -eq 401 }).Count -eq 5) "HTTP=$(($fails | ForEach-Object { $_.StatusCode } | Sort-Object -Unique) -join ',')"

$l6 = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = $probe; password = 'Wrong@123' } | ConvertTo-Json -Compress)
$j6 = $l6.Content | ConvertFrom-Json
Check '第 6 次 → 429 / 42900（临时锁定）' ($l6.StatusCode -eq 429 -and $j6.code -eq 42900) "HTTP $($l6.StatusCode) code=$($j6.code) msg=$($j6.message)"

$ra = ($l6.Headers['Retry-After'] | Select-Object -First 1)
$raNum = if ($ra) { [int]$ra } else { 0 }
Check '429 带 Retry-After 头（1..300 秒）' ($raNum -ge 1 -and $raNum -le 300) "Retry-After=$ra"

$ras = [int]$j6.data.retryAfterSeconds
Check '429 body 带 data.retryAfterSeconds（与头同口径）' ($ras -ge 1 -and $ras -le 300) "retryAfterSeconds=$ras"

$lockPwd = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = $probe; password = $Password } | ConvertTo-Json -Compress)
Check '锁定期间用「正确密码」也 429（判锁在校验密码之前）' ($lockPwd.StatusCode -eq 429) "HTTP $($lockPwd.StatusCode)"

Check '429 话术统一，不含「还剩 N 次」（不给爆破者进度条）' ($j6.message -match '^登录尝试次数过多' -and $j6.message -notmatch '还剩|还差') "msg=$($j6.message)"

$probeB = 'lg_probe_b_' + (Get-Random -Maximum 999999)
$other = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = $probeB; password = 'Wrong@123' } | ConvertTo-Json -Compress)
Check '同租户另一个账号不受影响（锁是账号维度，不是租户维度）' ($other.StatusCode -eq 401) "HTTP $($other.StatusCode)"

$adminOk = Req -Method POST -Path '/api/v1/auth/login' -Body (LoginBody 'DEMO' 'admin')
Check '真实账号 admin 仍能正常登录（锁定不外溢）' ($adminOk.StatusCode -eq 200) "HTTP $($adminOk.StatusCode)"

$pprobe = 'lg_pprobe_' + (Get-Random -Maximum 999999)
$pfails = @()
1..5 | ForEach-Object {
    $pfails += Req -Method POST -Path '/api/v1/platform/auth/login' -Body (@{ username = $pprobe; password = 'Wrong@123' } | ConvertTo-Json -Compress)
}
Check '平台通道连错 5 次 → 全部 401' (@($pfails | Where-Object { $_.StatusCode -eq 401 }).Count -eq 5) "HTTP=$(($pfails | ForEach-Object { $_.StatusCode } | Sort-Object -Unique) -join ',')"

$pl6 = Req -Method POST -Path '/api/v1/platform/auth/login' -Body (@{ username = $pprobe; password = 'Wrong@123' } | ConvertTo-Json -Compress)
$pj6 = $pl6.Content | ConvertFrom-Json
Check '平台通道第 6 次 → 429 / 42900' ($pl6.StatusCode -eq 429 -and $pj6.code -eq 42900) "HTTP $($pl6.StatusCode) code=$($pj6.code)"

$pOk = Req -Method POST -Path '/api/v1/platform/auth/login' -Body (@{ username = 'platform'; password = $Password } | ConvertTo-Json -Compress)
Check '平台通道锁定不影响平台正常登录（键前缀隔离）' ($pOk.StatusCode -eq 200) "HTTP $($pOk.StatusCode)"

1..3 | ForEach-Object {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = 't1staff'; password = 'Wrong@123' } | ConvertTo-Json -Compress)
    $null = $r
}
$r = Req -Method POST -Path '/api/v1/auth/login' -Body (LoginBody 'DEMO' 't1staff')
$okClear = $r.StatusCode -eq 200
$still401 = $true
1..4 | ForEach-Object {
    $x = Req -Method POST -Path '/api/v1/auth/login' -Body (@{ tenantCode = 'DEMO'; username = 't1staff'; password = 'Wrong@123' } | ConvertTo-Json -Compress)
    if ($x.StatusCode -ne 401) { $still401 = $false }
}
Check '登录成功即清零（清零后再错 4 次仍 401，不锁）' ($okClear -and $still401) "成功=$okClear 再错仍401=$still401"

$rBack = Req -Method POST -Path '/api/v1/auth/login' -Body (LoginBody 'DEMO' 't1staff')
Check '清零后正常登录恢复 200' ($rBack.StatusCode -eq 200) "HTTP $($rBack.StatusCode)"

$script:rows | Format-Table -AutoSize
if ($script:rows.Where({ $_.结果 -eq 'FAIL' }).Count -gt 0) {
    Write-Host '有 FAIL 用例，鉴权闸门未通过。' -ForegroundColor Red
    exit 1
}
Write-Host '全部通过。' -ForegroundColor Green
