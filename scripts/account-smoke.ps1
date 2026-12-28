#!/usr/bin/env pwsh
# 账号组 + 角色组端到端冒烟。前置：dev-up 跑过、seed_dev_auth + seed_core_perms 已导入、应用在 $BaseUrl。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Password = 'Kangyang@123'
)
$ErrorActionPreference = 'Stop'
$script:rows = @()

function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:rows += [pscustomobject]@{ 用例 = $name; 结果 = if ($ok) { 'PASS' } else { 'FAIL' }; 详情 = $detail }
}

function Req {
    param([string]$Method = 'GET', [string]$Path, [string]$Token, $Body, [hashtable]$Extra)
    $p = @{ Method = $Method; Uri = "$BaseUrl$Path"; SkipHttpErrorCheck = $true }
    $h = @{}
    if ($Token) { $h['Authorization'] = "Bearer $Token" }
    if ($Extra) { foreach ($k in $Extra.Keys) { $h[$k] = $Extra[$k] } }
    if ($null -ne $Body) {
        $json = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Compress -Depth 5 }
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
        $h['Content-Type'] = 'application/json; charset=utf-8'
    }
    if ($h.Count -gt 0) { $p.Headers = $h }
    Invoke-WebRequest @p
}

function J($resp) { $resp.Content | ConvertFrom-Json }

function Login([string]$tenantCode, [string]$user, [string]$pwd = $Password) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $tenantCode; username = $user; password = $pwd }
    J $r
}

# --- 登录 ---
$admin = Login 'DEMO' 'admin'
$tok = $admin.data.token
$permsOk = (@($admin.data.perms) -contains 'core.user.manage') -and (@($admin.data.perms) -contains 'core.role.manage')
Check 'admin 登录且含两个权限点' ($permsOk) "perms=$(@($admin.data.perms) -join ',')"

$staff = Login 'DEMO' 't1staff'
$tokStaff = $staff.data.token
Check 't1staff 登录（空权限点）' (@($staff.data.perms).Count -eq 0) "perms=0"

$t2 = Login 'T2' 't2admin'
$tokT2 = $t2.data.token
Check 't2admin 登录' ($null -ne $tokT2) 'ok'

# --- 列表与隔离 ---
$r = Req -Path '/api/v1/users?page=1&size=10' -Token $tok
$j = J $r
Check 'GET /users 分页' ($r.StatusCode -eq 200 -and $j.data.total -ge 2) "total=$($j.data.total) records=$(@($j.data.records).Count)"

$r = Req -Path '/api/v1/users' -Token $tokStaff
Check 't1staff 访问 /users → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 建号（幂等）---
$newUser = 'smoke' + (Get-Random -Maximum 99999)
$idemKey = [guid]::NewGuid().ToString()
$createBody = @{ username = $newUser; password = 'Smoke@12345'; realName = '冒烟账号'; userType = 'STAFF'; status = 1 }
$r = Req -Method POST -Path '/api/v1/users' -Token $tok -Body $createBody -Extra @{ 'X-Idempotency-Key' = $idemKey }
$j = J $r
$newId = $j.data.id
$noHash = ($r.Content -notmatch 'passwordHash') -and ($r.Content -notmatch 'password_hash')
Check "POST /users 建号 $newUser" ($r.StatusCode -eq 200 -and $newId) "id=$newId 响应无密码字段=$noHash"

$r = Req -Method POST -Path '/api/v1/users' -Token $tok -Body $createBody -Extra @{ 'X-Idempotency-Key' = $idemKey }
Check '同幂等 key 二次提交 → 409' ($r.StatusCode -eq 409) "HTTP $($r.StatusCode)"

# --- 新号可登录（BCrypt 生效）---
$nu = Login 'DEMO' $newUser 'Smoke@12345'
Check '新建账号用密码登录 → 200，且初始无权限点' ($null -ne $nu.data.token -and @($nu.data.perms).Count -eq 0) "token=$($null -ne $nu.data.token) perms=0"

# --- 授予角色后权限点生效 ---
$r = Req -Method PUT -Path "/api/v1/users/$newId/roles" -Token $tok -Body @{ roleIds = @(1); orgId = 0 }
Check 'PUT /users/{id}/roles' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$nu2 = Login 'DEMO' $newUser 'Smoke@12345'
Check '再登录后 token 带上 core.user.manage' (@($nu2.data.perms) -contains 'core.user.manage') "perms=$(@($nu2.data.perms) -join ',')"

$r = Req -Path "/api/v1/users/$newId/roles" -Token $tok
$j = J $r
Check 'GET /users/{id}/roles 含角色' ($r.StatusCode -eq 200 -and @($j.data).Count -eq 1) "角色=$(@($j.data | ForEach-Object { $_.code }) -join ',')"

# --- 班组（v5.32）：账号页可维护 users.team_name，交接班按班组摊开读的就是这一列 ---
$r = Req -Method PATCH -Path "/api/v1/users/$newId" -Token $tok -Body @{ teamName = '冒烟班组A' }
$j = J $r
Check 'PATCH /users/{id} 设班组 → 响应回显 teamName' ($r.StatusCode -eq 200 -and $j.data.teamName -eq '冒烟班组A') "HTTP $($r.StatusCode) teamName=$($j.data.teamName)"

$r = Req -Path "/api/v1/users/$newId" -Token $tok
$j = J $r
Check 'GET /users/{id} 回显班组（真落库，不是只回响应）' ($j.data.teamName -eq '冒烟班组A') "teamName=$($j.data.teamName)"

$r = Req -Method PATCH -Path "/api/v1/users/$newId" -Token $tok -Body @{ teamName = '  冒烟班组B  ' }
$j = J $r
Check '班组名首尾空格被去掉（不把空白当班组名一部分）' ($r.StatusCode -eq 200 -and $j.data.teamName -eq '冒烟班组B') "teamName=[$($j.data.teamName)]"

$r = Req -Method PATCH -Path "/api/v1/users/$newId" -Token $tok -Body @{ teamName = ('班' * 33) }
Check '班组名超过 32 字 → 400 且文案点出 teamName' ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('teamName')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method PATCH -Path "/api/v1/users/$newId" -Token $tok -Body @{ teamName = '' }
$j = J $r
Check '班组名传空串 → 清空为 null（未编班组，不落空字符串）' ($r.StatusCode -eq 200 -and $null -eq $j.data.teamName) "teamName=[$($j.data.teamName)]"

# --- 改资料 + 禁号 ---
$r = Req -Method PATCH -Path "/api/v1/users/$newId" -Token $tok -Body @{ realName = '冒烟账号改名'; status = 0 }
Check 'PATCH /users/{id} 改名并禁用' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $newUser; password = 'Smoke@12345' }
Check '禁用账号登录 → 403 账号已被禁用' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode) $($r.Content)"

# --- 跨租户不可见 ---
$r = Req -Path "/api/v1/users/$newId" -Token $tokT2
Check 't2admin 查租户1 用户 id → 404（行级隔离）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# --- 角色组 ---
# 坑 48：角色 code 是唯一键，而每轮都建一个 AUDITOR_<1..998> 随机数——库里已积累 50+ 个，随机撞车
# 会让「建角色」以及后面两条依赖 roleId 的用例一起假红。改用「时刻到毫秒」，既不重复也不依赖库内残留。
$r = Req -Method POST -Path '/api/v1/roles' -Token $tok -Body @{ code = 'AUDITOR_' + (Get-Date).ToString('HHmmssfff'); name = '审核员'; dataScopeType = 'ORG' }
$jr = J $r
$roleId = $jr.data.id
Check 'POST /roles 建角色' ($r.StatusCode -eq 200 -and $roleId) "id=$roleId code=$($jr.data.code)"

$r = Req -Method PUT -Path "/api/v1/roles/$roleId/permissions" -Token $tok -Body @{ permissionIds = @(1) }
Check 'PUT /roles/{id}/permissions' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/roles/$roleId/permissions" -Token $tok
$j = J $r
Check 'GET /roles/{id}/permissions 已生效' ($r.StatusCode -eq 200 -and @($j.data).Count -eq 1) "权限点=$(@($j.data | ForEach-Object { $_.code }) -join ',')"

$r = Req -Path '/api/v1/permissions' -Token $tok
$j = J $r
Check 'GET /permissions 目录可读' ($r.StatusCode -eq 200 -and @($j.data).Count -ge 2) "条数=$(@($j.data).Count)"

$r = Req -Path "/api/v1/roles" -Token $tokStaff
Check 't1staff 访问 /roles → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 参数校验 ---
$r = Req -Method POST -Path '/api/v1/users' -Token $tok -Body @{ username = 'x'; password = 'short'; realName = 'a' }
Check '建号参数不合法 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 删号（逻辑删除）---
$r = Req -Method DELETE -Path "/api/v1/users/$newId" -Token $tok
Check 'DELETE /users/{id}' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/users/$newId" -Token $tok
Check '删后 GET → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

$r = Req -Path '/api/v1/users?page=1&size=50' -Token $tok
$j = J $r
$stillThere = @($j.data.records | Where-Object { $_.id -eq $newId }).Count -gt 0
Check '删后列表里不出现（逻辑删除生效）' (-not $stillThere) "total=$($j.data.total)"

$script:rows | Format-Table -AutoSize
if ($script:rows.Where({ $_.结果 -eq 'FAIL' }).Count -gt 0) {
    Write-Host '有 FAIL 用例。' -ForegroundColor Red
    exit 1
}
Write-Host '全部通过。' -ForegroundColor Green
