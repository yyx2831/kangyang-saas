#!/usr/bin/env pwsh
# v5.3 双实例一致性冒烟：A = 38080、B = 38081（同一个 jar、同一个库）。
# 目的：证明「权限点 / 权益 / token 吊销」三处缓存在**另一个实例**上也是立刻生效的，
# 靠的是库里的 cache_epochs 代际号，不是进程内失效、也不是等 TTL。
#
# 每个 ★ 用例都满足同一个苛刻条件：动作在 A 上发生，读取用 B 上**早就拿到的同一个 token**，
# 中间不重登、不重启、不等待（B 进程没有收到任何通知，只能靠读库里的代际号发现变化）。
#
# 前置：dev-up 跑过（含 V9）、两个实例都在跑（38080 与 38081）。
# 用法：pwsh scripts/multi-instance-smoke.ps1
#       pwsh scripts/multi-instance-smoke.ps1 -SkipSecondInstanceCheck（B 端口已知在跑时省掉探测）
param(
    [string]$BaseA = 'http://127.0.0.1:38080',
    [string]$BaseB = 'http://127.0.0.1:38081',
    [string]$Password = 'Kangyang@123',
    [string]$Db = 'kangyang_poc'
)
$ErrorActionPreference = 'Stop'
$script:rows = @()

function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:rows += [pscustomobject]@{ 用例 = $name; 结果 = if ($ok) { 'PASS' } else { 'FAIL' }; 详情 = $detail }
}

function Req {
    param([string]$Base, [string]$Method = 'GET', [string]$Path, [string]$Token, $Body)
    $req = @{ Method = $Method; Uri = "$Base$Path"; SkipHttpErrorCheck = $true }
    $h = @{}
    if ($Token) { $h['Authorization'] = "Bearer $Token" }
    if ($null -ne $Body) {
        $json = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Compress -Depth 6 }
        $req['Body'] = [Text.Encoding]::UTF8.GetBytes($json)
        $h['Content-Type'] = 'application/json; charset=utf-8'
    }
    if ($h.Count -gt 0) { $req['Headers'] = $h }
    Invoke-WebRequest @req
}

function J($resp) { $resp.Content | ConvertFrom-Json }

function Login([string]$Base, [string]$tenantCode, [string]$user, [string]$pwd = $Password) {
    $r = Req -Base $Base -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $tenantCode; username = $user; password = $pwd }
    J $r
}

function Sql([string]$q) {
    $out = docker exec kangyang-mysql mysql -uroot -proot --default-character-set=utf8mb4 $Db -N -B -e $q 2>$null
    return (@($out) -join "`n").Trim()
}

# --- 前置：B 必须在跑 ---
$listenB = @(Get-NetTCPConnection -LocalPort ([int]([uri]$BaseB).Port) -State Listen -ErrorAction SilentlyContinue)
if ($listenB.Count -eq 0) {
    Write-Host "第二个实例没有在 $BaseB 上监听：先起它（同一 jar 加 --server.port=38081）再跑本脚本。" -ForegroundColor Yellow
    exit 2
}
$r = Req -Base $BaseB -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = 'platform'; password = $Password }
Check 'M1 第二个实例就绪：B 上平台登录 200（同 jar 同库，独立进程）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) base=$BaseB"

# --- 基线：staff1 在 B 上登着，只有护理员权限 ---
$admin = (Login $BaseA 'DEMO' 'admin').data
$tokA = $admin.token
$staff = (Login $BaseB 'DEMO' 'staff1').data
$tokB = $staff.token
$sid = [int]$staff.userId
$m2care = (Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokB).StatusCode
$m2users = (Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokB).StatusCode
Check 'M2 基线：B 上护理员能办工、打不开账号管理' ($m2care -eq 200 -and $m2users -eq 403) "care=$m2care users=$m2users"
$m3a = (Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokB).StatusCode
$m3b = (Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokB).StatusCode
Check 'M3 把 B 的权限点缓存焐热（连打两次都是 403，说明 B 记住了这个人的权限）' ($m3a -eq 403 -and $m3b -eq 403) "两次=$m3a/$m3b"

# --- 一、授权：A 加、B 立刻能用；A 收回、B 立刻不能用 ---
$roleList = @((J (Req -Base $BaseA -Path '/api/v1/roles' -Token $tokA)).data)
$careId = [int](@($roleList | Where-Object { $_.code -eq 'CARE_STAFF' })[0].id)
$orgAdminId = [int](@($roleList | Where-Object { $_.code -eq 'ORG_ADMIN' })[0].id)
$r = Req -Base $BaseA -Method PUT -Path "/api/v1/users/$sid/roles" -Token $tokA -Body @{ roleIds = @($careId, $orgAdminId); orgId = 1 }
Check 'M4 A 上给护理员在 org 1 加机构管理员' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokB
Check 'M5 ★B 上同一个 token 立刻能开账号管理（B 没收到任何通知，靠库里代际号发现）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)（若 403 说明 B 还在用旧缓存）"

$r = Req -Base $BaseA -Method PUT -Path "/api/v1/users/$sid/roles" -Token $tokA -Body @{ roleIds = @($careId); orgId = 1 }
Check 'M6 A 上撤掉机构管理员' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokB
Check 'M7 ★B 上同一个 token 立刻被拒（40300：跨实例收回也即时）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"

# --- 二、改期：A 把授权改到未来，B 立刻办不了工；A 清回，B 立刻恢复 ---
$m8a = (Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokB).StatusCode
$m8b = (Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokB).StatusCode
Check 'M8 把 B 的办工缓存焐热（两次都是 200）' ($m8a -eq 200 -and $m8b -eq 200) "两次=$m8a/$m8b"
$grants = @((J (Req -Base $BaseA -Path "/api/v1/users/$sid/role-grants" -Token $tokA)).data)
$grantId = [int](@($grants | Where-Object { $_.roleCode -eq 'CARE_STAFF' })[0].grantId)
$r = Req -Base $BaseA -Method PATCH -Path "/api/v1/users/$sid/role-grants/$grantId" -Token $tokA -Body @{ effectiveFrom = '2027-01-01 09:00'; effectiveTo = '' }
Check 'M9 A 上把这条授权改成 2027 年才生效（state=FUTURE）' (($r.StatusCode -eq 200) -and ((J $r).data.state -eq 'FUTURE')) "HTTP $($r.StatusCode) state=$((J $r).data.state) grantId=$grantId"
$r = Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokB
Check 'M10 ★B 上同一个 token 立刻办不了工（生效期一改、跨实例立刻收走）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"
$r = Req -Base $BaseA -Method PATCH -Path "/api/v1/users/$sid/role-grants/$grantId" -Token $tokA -Body @{ effectiveFrom = ''; effectiveTo = '' }
Check 'M11 A 上清回「立即生效·长期有效」' (($r.StatusCode -eq 200) -and ((J $r).data.state -eq 'ACTIVE')) "HTTP $($r.StatusCode) state=$((J $r).data.state)"
$r = Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokB
Check 'M12 ★B 上同一个 token 立刻恢复办工（改回来也跨实例即时）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 三、权益：A 平台侧换档 BASIC，B 上立刻按新套餐判（40301 而不是 40300） ---
$m13a = (Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokA).StatusCode
$m13b = (Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokA).StatusCode
Check 'M13 用 admin 的 token 在 B 上把 PRO 权益缓存焐热（两次都是 200）' ($m13a -eq 200 -and $m13b -eq 200) "两次=$m13a/$m13b"
$ptok = (Req -Base $BaseA -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = 'platform'; password = $Password } | ForEach-Object { J $_ }).data.token
$r = Req -Base $BaseA -Method PUT -Path '/api/v1/platform/tenants/1/subscription' -Token $ptok -Body @{ planCode = 'BASIC' }
Check 'M14 A 平台侧把租户 1 换成 BASIC（previousPlanCode=PRO）' (($r.StatusCode -eq 200) -and ((J $r).data.previousPlanCode -eq 'PRO')) "HTTP $($r.StatusCode) prev=$((J $r).data.previousPlanCode)"
$r = Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokA
Check 'M15 ★B 上 admin 的 token 立刻回 40301（套餐未包含该功能：权益跨实例即时，不等 60 秒）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40301)) "HTTP $($r.StatusCode) code=$((J $r).code)"
$r = Req -Base $BaseA -Method PUT -Path '/api/v1/platform/tenants/1/subscription' -Token $ptok -Body @{ planCode = 'PRO' }
Check 'M16 A 平台侧换回 PRO' ($r.StatusCode -eq 200 -and (J $r).data.subscription.planCode -eq 'PRO') "HTTP $($r.StatusCode)"
$r = Req -Base $BaseB -Path '/api/v1/users?page=1&size=5' -Token $tokA
Check 'M17 ★B 上立刻恢复 200（升回来也跨实例即时）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 四、强踢：A 踢 nurse2，B 上她手里的 token 立刻 401 ---
$nurse = (Login $BaseB 'DEMO' 'nurse2').data
$tokN = $nurse.token
$nid = [int]$nurse.userId
$m18a = (Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokN).StatusCode
$m18b = (Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokN).StatusCode
Check 'M18 B 上 nurse2 登着并焐热（两次都是 200）' ($m18a -eq 200 -and $m18b -eq 200) "两次=$m18a/$m18b"
$r = Req -Base $BaseA -Method POST -Path "/api/v1/users/$nid/revoke-tokens" -Token $tokA
Check 'M19 A 上强踢 nurse2（token 版本 +1，授权不动）' (($r.StatusCode -eq 200) -and ([int](J $r).data.tokenVersion -ge 1)) "HTTP $($r.StatusCode) version=$((J $r).data.tokenVersion)"
$r = Req -Base $BaseB -Path '/api/v1/care-tasks?page=1&size=5' -Token $tokN
Check 'M20 ★B 上她手里那个 token 立刻 401「已被吊销」（版本缓存跨实例即时）' (($r.StatusCode -eq 401) -and ((J $r).message -like '*吊销*')) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Login $BaseB 'DEMO' 'nurse2'
Check 'M21 B 上重新登录立刻可用（踢动作没动它的授权）' ($r.data.token.Length -gt 0 -and (@($r.data.perms) -contains 'data.care.execute')) "perms=$($r.data.perms -join ',')"

# --- 收尾断言：库里的代际号真的被写过，且两边状态回到基线 ---
$epochRows = Sql "select group_concat(concat(scope, '=', epoch) order by scope) from cache_epochs where tenant_id = 1"
$permRows = Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $sid"
$permTo = Sql "select ifnull(group_concat(ifnull(effective_to, 'NULL')), '-') from user_roles where tenant_id = 1 and user_id = $sid"
$sub = Sql "select concat(p.code, '/', s.status) from tenant_subscriptions s join plans p on p.id = s.plan_id where s.tenant_id = 1 and s.status in ('ACTIVE','GRACE')"
Check 'M22 收尾：cache_epochs 里 perm / entitlement / version 三个代际号都被写过（epoch>0）' ($epochRows -match 'perm=[1-9]' -and $epochRows -match 'entitlement=[1-9]' -and $epochRows -match 'version=[1-9]') "rows=$epochRows"
Check 'M23 收尾：staff1 回到 1 行授权且无生效期；租户 1 回到 PRO/ACTIVE' (([int]$permRows -eq 1) -and ($permTo -notlike '*2*') -and ($sub -like 'PRO/ACTIVE')) "rows=$permRows to=$permTo sub=$sub"

$script:rows | Format-Table -AutoSize
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
"PASS=$pass FAIL=$fail TOTAL=$($script:rows.Count)"
if ($fail -gt 0) {
    Write-Host '有 FAIL 用例。' -ForegroundColor Red
    exit 1
}
Write-Host '全部通过。' -ForegroundColor Green
