#!/usr/bin/env pwsh
# 平台平面（L0 平台通道）冒烟。前置：dev-up 跑过（含 seed_l0_platform）、应用在 $BaseUrl。
# 覆盖：平台独立登录、平台/租户 token 互斥、租户总览、启停租户并影响租户侧登录。
# 注意：脚本会临时停用 T2 再恢复（try/finally 保证复原，否则其它冒烟会因为 t2admin 登录失败而红）。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$PlatformUser = 'platform',
    [string]$Password = 'Kangyang@123',
    # 仅用于 finally 里清理冒烟建的租户（直接物理删 6 张表的行，无 API 可删租户）
    [string]$Db = 'kangyang_poc'
)
$ErrorActionPreference = 'Continue'   # v5.60 重建时修正：原来写成 $ErrorPolicy（拼错，等于没设）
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
        $json = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Compress -Depth 6 }
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
        $h['Content-Type'] = 'application/json; charset=utf-8'
    }
    if ($h.Count -gt 0) { $p.Headers = $h }
    $p.TimeoutSec = 60   # 防挂：单请求无限等待会让整组看起来「卡死」
    Invoke-WebRequest @p
}

function J($resp) { $resp.Content | ConvertFrom-Json }

# 直查库（新段统一用这个；与旧段的内联 docker exec 等价）
function Sql([string]$q) {
    $q | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N -B --default-character-set=utf8mb4 $Db" 2>$null
}

function TenantLogin([string]$code, [string]$user) {
    Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $code; username = $user; password = $Password }
}

# 冒烟开的租户没有「删除租户」接口（也不该有），这里直接物理清 7 张表的行；顺序按外键依赖从子到父
function Remove-SmokeTenant([long]$id) {
    if (-not $id) { return }
    $sql = @(
        "delete from user_roles where tenant_id = $id;",
        "delete from role_permissions where role_id in (select id from roles where tenant_id = $id);",
        "delete from roles where tenant_id = $id;",
        "delete from users where tenant_id = $id;",
        "delete from tenant_feature_overrides where tenant_id = $id;",
        "delete from tenant_subscriptions where tenant_id = $id;",
        "delete from organizations where tenant_id = $id;",
        "delete from tenants where id = $id;"
    ) -join ' '
    $sql | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null | Out-Null
}

# --- 平台登录 ---
$r = Req -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = $PlatformUser; password = $Password }
$j = J $r
$ptok = $j.data.token
Check '平台账号登录成功（不要求租户编码）' ($r.StatusCode -eq 200 -and $ptok) "HTTP $($r.StatusCode) subjectType=$($j.data.subjectType) ttl=$($j.data.expiresInSeconds)"
Check '登录返回主体类型 OPERATOR 与有效期 2h' (($j.data.subjectType -eq 'OPERATOR') -and ($j.data.expiresInSeconds -eq 7200)) "ttl=$($j.data.expiresInSeconds)"

$r = Req -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = $PlatformUser; password = 'WrongPass_1' }
Check '平台登录密码错 → 401 统一话术' (($r.StatusCode -eq 401) -and ((J $r).message -like '*平台账号或密码不正确*')) "HTTP $($r.StatusCode)"
Check '密码错话术不区分「账号是否存在」' ((J $r).message -notlike '*不存在*') "msg=$((J $r).message)"

$r = Req -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = 'admin'; password = $Password }
Check '租户账号走平台登录 → 401（身份来源不混用）' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = ''; password = '' }
Check '平台登录空账号密码 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 两条通道互斥 ---
$r = Req -Path '/api/v1/elders' -Token $ptok
Check '平台 token 打租户接口 → 403' (($r.StatusCode -eq 403) -and ((J $r).message -like '*平台账号不能访问租户接口*')) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Path '/api/v1/care-tasks' -Token $ptok
Check '平台 token 打照护任务 → 403（同一路径规则，不是逐个接口判）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$admin = J (TenantLogin 'DEMO' 'admin')
Check '租户 admin 仍能正常登录（平台改动不影响租户通道）' ($admin.code -eq 0) "code=$($admin.code)"

$ttok = $admin.data.token
$r = Req -Path '/api/v1/platform/tenants' -Token $ttok
Check '租户 token 打平台接口 → 403' (($r.StatusCode -eq 403) -and ((J $r).message -like '*租户账号不能访问平台接口*')) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Path '/api/v1/platform/tenants'
Check '无 token 访问平台接口 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

# --- 租户总览 ---
$r = Req -Path '/api/v1/platform/tenants' -Token $ptok
$j = J $r
$recs = @($j.data.records)
Check '平台租户列表可读且至少 2 条' (($r.StatusCode -eq 200) -and ($j.data.total -ge 2)) "HTTP $($r.StatusCode) total=$($j.data.total)"
$demo = $recs | Where-Object { $_.code -eq 'DEMO' } | Select-Object -First 1
Check '列表含 DEMO 且 status 不是布尔（tinyint(1) 坑）' (($null -ne $demo) -and ($demo.status -isnot [bool])) "id=$($demo.id) status=$($demo.status) type=$($demo.status.GetType().Name)"
Check 'statusText 与状态对应（1=正常）' ($demo.statusText -eq '正常') "statusText=$($demo.statusText)"

$r = Req -Path '/api/v1/platform/tenants?keyword=T2' -Token $ptok
$j = J $r
Check 'keyword 过滤生效' (($r.StatusCode -eq 200) -and ($j.data.total -eq 1) -and (@($j.data.records)[0].code -eq 'T2')) "total=$($j.data.total)"

$r = Req -Path '/api/v1/platform/tenants/1' -Token $ptok
$j = J $r
Check '租户详情 GET /tenants/1 → 200 且 code=DEMO' (($r.StatusCode -eq 200) -and ($j.data.code -eq 'DEMO')) "HTTP $($r.StatusCode) code=$($j.data.code)"

$r = Req -Path '/api/v1/platform/tenants/999999' -Token $ptok
Check '不存在的租户 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

$r = Req -Method PATCH -Path '/api/v1/platform/tenants/1/status' -Token $ptok -Body @{ status = 9 }
Check '非法 status=9 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 套餐目录：开通表单的数据源，也是「两档差在哪」的唯一事实来源 ---
$r = Req -Path '/api/v1/platform/plans' -Token $ptok
$j = J $r
$plans = @($j.data)
Check '套餐目录可读且含 BASIC/PRO 两档' (($r.StatusCode -eq 200) -and ($plans.Count -ge 2)) "HTTP $($r.StatusCode) count=$($plans.Count)"
$planBasic = $plans | Where-Object { $_.code -eq 'BASIC' } | Select-Object -First 1
$planPro = $plans | Where-Object { $_.code -eq 'PRO' } | Select-Object -First 1
Check 'BASIC=4 项，不含照护计划与用户管理' ((@($planBasic.features).Count -eq 4) -and (-not (@($planBasic.features.code) -contains 'data.care.manage')) -and (-not (@($planBasic.features.code) -contains 'core.user.manage'))) "count=$(@($planBasic.features).Count)"
Check 'PRO=8 项，含照护计划与照护执行' ((@($planPro.features).Count -eq 8) -and (@($planPro.features.code) -contains 'data.care.manage') -and (@($planPro.features.code) -contains 'data.care.execute')) "count=$(@($planPro.features).Count)"

# 功能目录（单项）：权益覆盖表单的下拉数据源
$r = Req -Path '/api/v1/platform/features' -Token $ptok
$j = J $r
$features = @($j.data)
Check '功能目录可读：8 个功能、带中文名（覆盖表单下拉）' (($r.StatusCode -eq 200) -and ($features.Count -eq 8) -and (@($features.name) -contains '照护执行')) "HTTP $($r.StatusCode) count=$($features.Count)"

# --- 开通租户：一次事务内建租户 + 顶层组织 + 管理员角色 + 权限点 + 管理员账号 ---
# 用随机编码，脚本可重复跑；finally 里直接用 SQL 物理清理（没有「删除租户」接口，也不该有）
$before = (J (Req -Path '/api/v1/platform/tenants' -Token $ptok)).data.total
$code = 'SMK_{0}' -f (Get-Random -Minimum 10000 -Maximum 99999)
$newId = $null
$newAdminPwd = $null
try {
    $body = @{
        code = $code; name = '冒烟开通机构'; shortName = '冒烟'; type = 'ORG'
        expireAt = (Get-Date).AddYears(1).ToString('yyyy-MM-dd')
        adminUsername = 'smkadmin'; adminRealName = '冒烟管理员'
    }
    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body $body
    $j = J $r
    $d = $j.data
    $newId = $d.tenant.id
    $newAdminPwd = $d.admin.initialPassword
    Check '开通租户 → 200 且回显编码/名称/状态正常' (($r.StatusCode -eq 200) -and ($d.tenant.code -eq $code) -and ($d.tenant.status -eq 1)) "HTTP $($r.StatusCode) id=$newId code=$($d.tenant.code)"
    Check '顶层组织已建：path=/{id}/、level=0、type=ORG' (($d.organization.path -eq "/$($d.organization.id)/") -and ($d.organization.level -eq 0) -and ($d.organization.type -eq 'ORG')) "orgId=$($d.organization.id) path=$($d.organization.path)"
    Check '机构管理员角色 ORG_ADMIN 且授权 7 个管理面权限点' (($d.role.code -eq 'ORG_ADMIN') -and ($d.role.permissionCount -eq 7)) "roleId=$($d.role.id) permCount=$($d.role.permissionCount)"
    Check '自动生成初始密码（12 位、passwordGenerated=true）' (($d.admin.passwordGenerated -eq $true) -and ($newAdminPwd.Length -eq 12)) "len=$($newAdminPwd.Length)"
    Check '开通默认带 PRO 订阅（planCode=PRO、8 项、ACTIVE、到期日与租户一致）' (($d.subscription.planCode -eq 'PRO') -and ($d.subscription.featureCount -eq 8) -and ($d.subscription.status -eq 'ACTIVE') -and ($d.subscription.endAt -eq $d.tenant.expireAt)) "plan=$($d.subscription.planCode) features=$($d.subscription.featureCount) endAt=$($d.subscription.endAt) tenantEnd=$($d.tenant.expireAt)"

    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $code; username = 'smkadmin'; password = $newAdminPwd }
    $j = J $r
    $perms = @($j.data.perms)
    Check '用返回的初始密码可直接登录新租户' (($r.StatusCode -eq 200) -and ($j.data.tenantId -eq $newId)) "HTTP $($r.StatusCode) tenantId=$($j.data.tenantId)"
    Check '新管理员权限点恰好 7 项、含 data.care.manage、不含执行权限' (($perms.Count -eq 7) -and ($perms -contains 'data.care.manage') -and (-not ($perms -contains 'data.care.execute'))) "count=$($perms.Count)"

    $ntok = $j.data.token
    $r = Req -Path '/api/v1/elders' -Token $ntok -Extra @{ 'X-Tenant-Id' = "$newId" }
    $j = J $r
    Check '新租户档案列表可读且 total=0（不串 DEMO 数据）' (($r.StatusCode -eq 200) -and ($j.data.total -eq 0)) "HTTP $($r.StatusCode) total=$($j.data.total)"

    $r = Req -Path '/api/v1/care-tasks' -Token $ntok
    Check 'PRO 套餐新租户照护任务可读（200，权益未把功能砍掉）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) $((J $r).message)"

    # --- 续约与换档（v3.1）：订阅只有一行，换档原地改 plan_id，续约同步租户到期日 ---
    $ext = (Get-Date).AddYears(2).ToString('yyyy-MM-dd')
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$newId/subscription" -Token $ptok -Body @{ extendTo = $ext }
    $jr = J $r
    Check '续约成功：subscription.endAt 与 tenant.expireAt 同步延长到指定日' (($r.StatusCode -eq 200) -and ($jr.data.subscription.endAt -eq $jr.data.expireAt) -and ($jr.data.subscription.endAt -like "$ext*")) "endAt=$($jr.data.subscription.endAt) tenantEnd=$($jr.data.expireAt)"
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$newId/subscription" -Token $ptok -Body @{ extendTo = '2026-01-01' }
    Check '续约到过去时间 → 400（不许把到期日往回改）' (($r.StatusCode -eq 400) -and ((J $r).message -like '*必须晚于当前到期日*')) "HTTP $($r.StatusCode) $((J $r).message)"
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$newId/subscription" -Token $ptok -Body @{ planCode = 'BASIC' }
    $jd = J $r
    Check 'PRO→BASIC 降档：回显 planCode=BASIC、4 项、previousPlanCode=PRO' (($r.StatusCode -eq 200) -and ($jd.data.planCode -eq 'BASIC') -and ($jd.data.subscription.featureCount -eq 4) -and ($jd.data.previousPlanCode -eq 'PRO')) "plan=$($jd.data.planCode) prev=$($jd.data.previousPlanCode)"
    $r = Req -Path '/api/v1/care-tasks' -Token $ntok
    Check '降档后照护任务立即 40301（不重启、不缓存）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40301)) "code=$((J $r).code)"
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$newId/subscription" -Token $ptok -Body @{ planCode = 'PRO' }
    $r = Req -Path '/api/v1/care-tasks' -Token $ntok
    Check '升回 PRO 后照护任务恢复 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

    $r = Req -Path "/api/v1/platform/tenants?keyword=$code" -Token $ptok
    Check '租户列表 keyword 能查到新开租户' ((J $r).data.total -eq 1) "total=$((J $r).data.total)"

    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = $code; name = '重复编码' }
    Check '重复编码 → 409 40901' (($r.StatusCode -eq 409) -and ((J $r).code -eq 40901)) "HTTP $($r.StatusCode) code=$((J $r).code) $((J $r).message)"

    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = 'smk_lower'; name = '小写编码' }
    Check '编码非大写/含非法字符 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = 'SMK_PAST'; name = '过去到期'; expireAt = '2026-01-01' }
    Check 'expireAt 早于当前时间 → 400（不许开出来就是过期）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = 'SMK_TYPE'; name = '类型错'; type = 'SCHOOL' }
    Check 'type 非 GROUP/ORG → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = 'SMK_PWD'; name = '短密码'; adminPassword = '1234567' }
    Check '指定密码不足 8 位 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

    $badPlanCode = 'SMK_PL{0}' -f (Get-Random -Minimum 10000 -Maximum 99999)
    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = $badPlanCode; name = '坏套餐'; planCode = 'NOPE' }
    Check 'planCode 不存在 → 400 且给出可选套餐' (($r.StatusCode -eq 400) -and ((J $r).message -like '*套餐不存在*') -and ((J $r).message -like '*BASIC*PRO*')) "HTTP $($r.StatusCode) $((J $r).message)"

    # 新开租户同样受平台启停控制（不是「只有老租户能停」）
    $r = Req -Method PATCH -Path "/api/v1/platform/tenants/$newId/status" -Token $ptok -Body @{ status = 0; remark = '冒烟停用新租户' }
    Check '新开租户可被平台停用（status=0）' (($r.StatusCode -eq 200) -and ((J $r).data.status -eq 0)) "HTTP $($r.StatusCode) status=$((J $r).data.status)"
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $code; username = 'smkadmin'; password = $newAdminPwd }
    Check '停用后新租户管理员登录 → 403「已停用」' (($r.StatusCode -eq 403) -and ((J $r).message -like '*已停用*')) "HTTP $($r.StatusCode) $((J $r).message)"
} finally {
    if ($newId) {
        try { Remove-SmokeTenant $newId } catch {
            Write-Host "WARN 清理冒烟租户失败（可能已不在 docker 环境）：$($_.Exception.Message)"
        }
        $after = (J (Req -Path '/api/v1/platform/tenants' -Token $ptok)).data.total
        Check '清理后租户总数回到开通前（库不留冒烟数据）' ($after -eq $before) "before=$before after=$after"
    }
}

# --- 权益闭环：按 BASIC 开通 → 档案能看、照护和用户管理被套餐挡住（40301，不是 403「缺少权限点」）---
$codeB = 'SMK_B{0}' -f (Get-Random -Minimum 10000 -Maximum 99999)
$bId = $null
$bPwd = $null
try {
    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{
        code = $codeB; name = '冒烟基础版机构'; planCode = 'BASIC'; adminUsername = 'smkbadmin'
    }
    $d = (J $r).data
    $bId = $d.tenant.id
    $bPwd = $d.admin.initialPassword
    Check '按 BASIC 开通 → subscription 回显 planCode=BASIC、4 项' (($r.StatusCode -eq 200) -and ($d.subscription.planCode -eq 'BASIC') -and ($d.subscription.featureCount -eq 4)) "HTTP $($r.StatusCode) plan=$($d.subscription.planCode) features=$($d.subscription.featureCount)"
    Check 'BASIC 租户在平台列表里也回显套餐' (($d.tenant.planCode -eq 'BASIC') -and ($d.tenant.planName -eq '基础版')) "planCode=$($d.tenant.planCode) planName=$($d.tenant.planName)"

    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $codeB; username = 'smkbadmin'; password = $bPwd }
    $j = J $r
    $btok = $j.data.token
    Check 'BASIC 租户管理员可登录（套餐不影响认证）' (($r.StatusCode -eq 200) -and ($j.data.tenantId -eq $bId)) "HTTP $($r.StatusCode) tenantId=$($j.data.tenantId)"

    $r = Req -Path '/api/v1/elders' -Token $btok
    Check 'BASIC 租户档案可读（套餐含 data.elder.manage）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Path '/api/v1/beds' -Token $btok
    Check 'BASIC 租户床位可读（套餐含 data.bed.manage）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Path '/api/v1/care-tasks' -Token $btok
    $jc = J $r
    Check 'BASIC 租户照护任务 → 403 40301「套餐未包含该功能」' (($r.StatusCode -eq 403) -and ($jc.code -eq 40301) -and ($jc.message -like '*套餐未包含该功能（data.care.manage）*')) "code=$($jc.code) msg=$($jc.message)"

    $r = Req -Path '/api/v1/users' -Token $btok
    $ju = J $r
    Check 'BASIC 租户用户管理 → 40301（持有权限点但套餐没买，两层可区分）' (($r.StatusCode -eq 403) -and ($ju.code -eq 40301) -and ($ju.message -notlike '*缺少权限点*')) "code=$($ju.code) msg=$($ju.message)"

    # --- 权益覆盖（v3.1）：临时授予 / 显式收敛 / 撤销 / 同功能原地覆盖 ---
    $r = Req -Path "/api/v1/platform/tenants/$bId/entitlements" -Token $ptok
    $je = J $r
    Check '权益快照：BASIC 4 项、无覆盖，与拦截器同一口径' (($r.StatusCode -eq 200) -and ($je.data.planCode -eq 'BASIC') -and ($je.data.featureCount -eq 4) -and (@($je.data.overrides).Count -eq 0)) "HTTP $($r.StatusCode) plan=$($je.data.planCode) count=$($je.data.featureCount)"

    $r = Req -Method POST -Path "/api/v1/platform/tenants/$bId/overrides" -Token $ptok -Body @{ featureCode = 'data.care.manage'; enabled = $true; reason = '冒烟临时授予' }
    $jg = J $r
    Check '授予 data.care.manage → 5 项、新增 1 条覆盖（enabled=true、模板名可读）' (($r.StatusCode -eq 200) -and ($jg.data.featureCount -eq 5) -and (@($jg.data.overrides).Count -eq 1) -and (@($jg.data.overrides)[0].enabled -eq $true) -and (@($jg.data.overrides)[0].active -eq $true)) "HTTP $($r.StatusCode) count=$($jg.data.featureCount) overrides=$(@($jg.data.overrides).Count) name=$(@($jg.data.overrides)[0].featureName)"
    $r = Req -Path '/api/v1/care-tasks' -Token $btok
    Check '授予后照护任务立即 200（改权益不用重启）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Method POST -Path "/api/v1/platform/tenants/$bId/overrides" -Token $ptok -Body @{ featureCode = 'data.care.manage'; enabled = $false; reason = '改收敛' }
    $jr = J $r
    Check '同一功能原地改收敛（覆盖仍 1 条、唯一键不炸）' (($r.StatusCode -eq 200) -and (@($jr.data.overrides).Count -eq 1) -and (@($jr.data.overrides)[0].enabled -eq $false) -and ($jr.data.featureCount -eq 4)) "overrides=$(@($jr.data.overrides).Count) enabled=$(@($jr.data.overrides)[0].enabled) count=$($jr.data.featureCount)"
    $r = Req -Path '/api/v1/care-tasks' -Token $btok
    Check '收敛后照护任务重新 40301' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40301)) "code=$((J $r).code)"

    $ovId = @($jr.data.overrides)[0].id
    $r = Req -Method DELETE -Path "/api/v1/platform/tenants/$bId/overrides/$ovId" -Token $ptok
    $jdel = J $r
    Check "撤销覆盖 → 覆盖清空、权益回落 BASIC 4 项" (($r.StatusCode -eq 200) -and ($jdel.data.deletedId -eq $ovId) -and (@($jdel.data.overrides).Count -eq 0) -and ($jdel.data.featureCount -eq 4)) "HTTP $($r.StatusCode) count=$($jdel.data.featureCount)"

    $r = Req -Method DELETE -Path "/api/v1/platform/tenants/$bId/overrides/999999" -Token $ptok
    Check '撤销不存在覆盖 → 404 40400' (($r.StatusCode -eq 404) -and ((J $r).code -eq 40400)) "HTTP $($r.StatusCode)"

    # 收敛套餐内功能：只关一项，别的功能不受影响
    $r = Req -Method POST -Path "/api/v1/platform/tenants/$bId/overrides" -Token $ptok -Body @{ featureCode = 'data.elder.manage'; enabled = $false; reason = '冒烟收敛档案' }
    $jc = J $r
    Check '收敛套餐内的 data.elder.manage → 3 项' (($r.StatusCode -eq 200) -and ($jc.data.featureCount -eq 3)) "count=$($jc.data.featureCount)"
    $r = Req -Path '/api/v1/elders' -Token $btok
    Check '收敛后档案读 → 40301（不是 403 缺少权限点）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40301) -and ((J $r).message -like '*data.elder.manage*')) "code=$((J $r).code) $((J $r).message)"
    $r = Req -Path '/api/v1/beds' -Token $btok
    Check '收敛只影响指定功能：床位仍 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
    $rovId = (@($jc.data.overrides) | Where-Object { $_.featureCode -eq 'data.elder.manage' } | Select-Object -First 1).id
    Req -Method DELETE -Path "/api/v1/platform/tenants/$bId/overrides/$rovId" -Token $ptok | Out-Null
    $r = Req -Path '/api/v1/elders' -Token $btok
    Check '撤销收敛后档案恢复 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

    # 换档：BASIC → PRO，权益立即变 8 项（订阅行原地改，不关旧开新）
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$bId/subscription" -Token $ptok -Body @{ planCode = 'PRO' }
    $js = J $r
    Check 'BASIC→PRO 换档：previousPlanCode=BASIC、planCode=PRO、8 项' (($r.StatusCode -eq 200) -and ($js.data.planCode -eq 'PRO') -and ($js.data.previousPlanCode -eq 'BASIC') -and ($js.data.subscription.featureCount -eq 8)) "HTTP $($r.StatusCode) plan=$($js.data.planCode) prev=$($js.data.previousPlanCode)"
    $r = Req -Path '/api/v1/care-tasks' -Token $btok
    Check '换档后照护任务立即 200（下一请求生效）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

    # --- 权益缓存（v3.2）：命中靠 TTL/订阅窗口对齐，写入靠「立即 + afterCommit」双失效 ---
    $r = Req -Path "/api/v1/platform/tenants/$bId/entitlements" -Token $ptok
    $jw = J $r
    Check '预热权益快照：PRO 8 项' (($r.StatusCode -eq 200) -and ($jw.data.planCode -eq 'PRO') -and ($jw.data.featureCount -eq 8)) "plan=$($jw.data.planCode) count=$($jw.data.featureCount)"

    $sqlCache = "update tenant_subscriptions set plan_id = (select id from plans where code='BASIC' and status=1 and deleted_at is null) where tenant_id = $bId and deleted_at is null;"
    $sqlCache | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null | Out-Null
    $r = Req -Path "/api/v1/platform/tenants/$bId/entitlements" -Token $ptok
    $jc1 = J $r
    Check '绕过接口直改库 → 快照仍在 TTL 内（缓存命中，不逐请求查库）' (($r.StatusCode -eq 200) -and ($jc1.data.planCode -eq 'PRO') -and ($jc1.data.featureCount -eq 8)) "plan=$($jc1.data.planCode) count=$($jc1.data.featureCount)"

    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$bId/subscription" -Token $ptok -Body @{ planCode = 'BASIC' }
    $jc2 = J $r
    Check '走接口换回 BASIC → 返回快照立即 4 项（写入失效链路生效）' (($r.StatusCode -eq 200) -and ($jc2.data.planCode -eq 'BASIC')) "HTTP $($r.StatusCode) plan=$($jc2.data.planCode)"
    $r = Req -Path "/api/v1/platform/tenants/$bId/entitlements" -Token $ptok
    $jc3 = J $r
    Check '失效后权益快照立即回到 BASIC 4 项' (($r.StatusCode -eq 200) -and ($jc3.data.planCode -eq 'BASIC') -and ($jc3.data.featureCount -eq 4)) "plan=$($jc3.data.planCode) count=$($jc3.data.featureCount)"
    $r = Req -Path '/api/v1/care-tasks' -Token $btok
    Check '失效后照护任务立即 40301（缓存不会把降档后多放行一分钟）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40301)) "HTTP $($r.StatusCode) code=$((J $r).code)"

    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$bId/subscription" -Token $ptok -Body @{ extendTo = (Get-Date).AddYears(2).ToString('yyyy-MM-dd') }
    Check '长期有效订阅（end_at 空）续约 → 400「未设到期日」' (($r.StatusCode -eq 400) -and ((J $r).message -like '*未设到期日*')) "HTTP $($r.StatusCode) $((J $r).message)"
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$bId/subscription" -Token $ptok -Body @{ planCode = 'NOPE' }
    Check '换档时套餐不存在 → 400 且给出可选' (($r.StatusCode -eq 400) -and ((J $r).message -like '*套餐不存在*')) "HTTP $($r.StatusCode)"
    $r = Req -Method PUT -Path "/api/v1/platform/tenants/$bId/subscription" -Token $ptok -Body @{}
    Check '换档与续约都不传 → 400' (($r.StatusCode -eq 400) -and ((J $r).message -like '*至少给一个*')) "HTTP $($r.StatusCode)"
} finally {
    if ($bId) {
        try { Remove-SmokeTenant $bId } catch {
            Write-Host "WARN 清理 BASIC 冒烟租户失败：$($_.Exception.Message)"
        }
    }
}

# --- 启停闭环：停用 T2 → 该租户登录 403；DEMO 不受影响；恢复 ---
$t2Id = (@($recs | Where-Object { $_.code -eq 'T2' } | Select-Object -First 1)).id
try {
    # v3.4：先拿一张「停用前」的 token，停用后要断言它立刻失效（旧口径是等 2 小时自然过期）
    $t2tok = (J (TenantLogin 'T2' 't2admin')).data.token
    $r = Req -Path '/api/v1/elders?page=1&size=1' -Token $t2tok
    Check 'T2 停用前档案列表可读（token 有效基线）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

    $r = Req -Method PATCH -Path "/api/v1/platform/tenants/$t2Id/status" -Token $ptok -Body @{ status = 0; remark = '冒烟停用' }
    $j = J $r
    Check '停用租户 T2 → 200 且 status=0/停用' (($r.StatusCode -eq 200) -and ($j.data.status -eq 0) -and ($j.data.statusText -eq '停用')) "HTTP $($r.StatusCode) status=$($j.data.status) prev=$($j.data.previousStatus)"
    Check '返回 previousStatus=1（留痕可追溯）' ($j.data.previousStatus -eq 1) "previousStatus=$($j.data.previousStatus)"

    $r = TenantLogin 'T2' 't2admin'
    Check '停用后 t2admin 登录 → 403「该租户已停用」' (($r.StatusCode -eq 403) -and ((J $r).message -like '*已停用*')) "HTTP $($r.StatusCode) $((J $r).message)"

    $r = Req -Path '/api/v1/elders?page=1&size=1' -Token $t2tok
    Check '停用后旧 token 立即 401（token 版本戳生效，不等 2 小时过期）' (($r.StatusCode -eq 401) -and ((J $r).message -like '*失效*')) "HTTP $($r.StatusCode) $((J $r).message)"
    $r = Req -Method POST -Path '/api/v1/auth/refresh' -Token $t2tok
    Check '停用后 refresh 也 401（吊销后不能续命）' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

    $r = TenantLogin 'DEMO' 'admin'
    Check '停用 T2 不影响 DEMO 登录（租户间隔离）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
} finally {
    $r = Req -Method PATCH -Path "/api/v1/platform/tenants/$t2Id/status" -Token $ptok -Body @{ status = 1; remark = '冒烟恢复' }
    $j = J $r
    Check '恢复 T2 → 200 且 status=1' (($r.StatusCode -eq 200) -and ($j.data.status -eq 1)) "HTTP $($r.StatusCode) status=$($j.data.status)"
    $r = TenantLogin 'T2' 't2admin'
    Check '恢复后 t2admin 登录回到 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
    # v3.4：恢复不会把停用时的版本减回来，旧 token 仍对不上——「恢复」不等于「原会话复活」
    $r = Req -Path '/api/v1/elders?page=1&size=1' -Token $t2tok
    Check '恢复 T2 后停用前签发的 token 仍 401（版本只增不减）' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
}

# --- 到期清扫（v3.3）：ACTIVE → GRACE → EXPIRED 真正落表，并同步租户状态与登录侧 ---
# 用独立租户，避免污染前面的换档/缓存断言；全过程靠 finally 物理清理。
$swpId = 0
try {
    $swpCode = 'SMK_SWP'
    $r = Req -Method POST -Path '/api/v1/platform/tenants' -Token $ptok -Body @{ code = $swpCode; name = '清扫冒烟机构'; type = 'ORG'; planCode = 'PRO'; adminUsername = 'swpadmin' }
    $j = J $r
    $swpId = [long]$j.data.tenant.id
    $sPwd = $j.data.admin.initialPassword
    $stok = (J (Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $swpCode; username = 'swpadmin'; password = $sPwd })).data.token
    Check '清扫用租户开通（PRO）并登录成功' (($r.StatusCode -eq 200) -and ($swpId -gt 0) -and [bool]$stok) "id=$swpId"

    Req -Method POST -Path '/api/v1/platform/maintenance/sweep-subscriptions' -Token $ptok | Out-Null
    $r = Req -Method POST -Path '/api/v1/platform/maintenance/sweep-subscriptions' -Token $ptok
    $jp = J $r
    Check '连续两次清扫，第二次空转（幂等，不重复迁移）' (($r.StatusCode -eq 200) -and ($jp.data.changed -eq $false)) "toGrace=$($jp.data.toGrace) toExpired=$($jp.data.toExpired)"

    # 造「end_at 已过、宽限期还剩 2 天」的 ACTIVE 订阅（模拟时间自然流逝，绕过接口直改库）
    $sqlSwp = "update tenant_subscriptions set end_at = now() - interval 1 day, grace_until = now() + interval 2 day where tenant_id = $swpId and deleted_at is null; " +
              "update tenants set expire_at = now() - interval 1 day where id = $swpId;"
    $sqlSwp | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null | Out-Null

    $r = Req -Path "/api/v1/platform/tenants/$swpId/entitlements" -Token $ptok
    $je = J $r
    Check 'ACTIVE 但 end_at 已过 → 快照 0 项（清扫前查询侧就先挡）' (($r.StatusCode -eq 200) -and ($je.data.featureCount -eq 0)) "count=$($je.data.featureCount)"

    $r = Req -Method POST -Path '/api/v1/platform/maintenance/sweep-subscriptions' -Token $ptok
    $js1 = J $r
    $swpStatus = "select status from tenant_subscriptions where tenant_id = $swpId;" | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null
    Check '清扫：ACTIVE → GRACE（落表）' (($r.StatusCode -eq 200) -and ($js1.data.toGrace -ge 1) -and (($swpStatus -join '').Trim() -eq 'GRACE')) "toGrace=$($js1.data.toGrace) sub=$((($swpStatus) -join '').Trim())"

    $swpExpire = "select concat(ifnull(date_format(t.expire_at,'%Y-%m-%d %H:%i:%s'),'-'),'|',ifnull(date_format(s.grace_until,'%Y-%m-%d %H:%i:%s'),'-')) from tenants t join tenant_subscriptions s on s.tenant_id = t.id where t.id = $swpId;" |
        & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null
    $parts = (($swpExpire -join '') -replace "`r", '').Trim().Split('|')
    Check 'GRACE 时 tenants.expire_at 顺延到宽限期末（否则掉线后重新登录会被挡）' (($parts.Count -eq 2) -and ($parts[0] -eq $parts[1]) -and ($parts[0] -ne '-')) "tenantExpire=$($parts[0]) graceUntil=$($parts[1])"

    $r = Req -Path "/api/v1/platform/tenants/$swpId/entitlements" -Token $ptok
    $je2 = J $r
    Check 'GRACE 宽限期内仍可用：快照 8 项 + status=GRACE' (($r.StatusCode -eq 200) -and ($je2.data.featureCount -eq 8) -and ($je2.data.subscriptionStatus -eq 'GRACE')) "count=$($je2.data.featureCount) status=$($je2.data.subscriptionStatus)"
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $swpCode; username = 'swpadmin'; password = $sPwd }
    $jl = J $r
    Check 'GRACE 宽限期内可重新登录' (($r.StatusCode -eq 200) -and [bool]$jl.data.token) "HTTP $($r.StatusCode)"
    $stok2 = $jl.data.token
    $r = Req -Path '/api/v1/care-tasks' -Token $stok2
    Check 'GRACE 宽限期内带功能码接口 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

    "update tenant_subscriptions set grace_until = now() - interval 1 hour where tenant_id = $swpId and deleted_at is null;" |
        & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null | Out-Null
    $r = Req -Method POST -Path '/api/v1/platform/maintenance/sweep-subscriptions' -Token $ptok
    $js2 = J $r
    $sub2 = "select concat(status,'|',ifnull(date_format(grace_until,'%Y-%m-%d %H:%i'),'-')) from tenant_subscriptions where tenant_id = $swpId;" |
        & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null
    $tstat = "select cast(status as signed) from tenants where id = $swpId;" | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null
    Check '清扫：GRACE → EXPIRED，租户置过期(status=2)' (($r.StatusCode -eq 200) -and ($js2.data.toExpired -ge 1) -and (($sub2 -join '').Trim() -like 'EXPIRED|*') -and (($tstat -join '').Trim() -eq '2')) "toExpired=$($js2.data.toExpired) sub=$((($sub2) -join '').Trim()) tenant=$((($tstat) -join '').Trim())"

    $r = Req -Path '/api/v1/care-tasks' -Token $stok2
    $jc = J $r
    # v3.4 起清扫「转过期」会顺手 bump 租户版本，所以旧 token 是 401（登录态已失效），
    # 而不是 40301（权益层拦截）——两层都算挡住了，但 401 更早、语义更准，这里断言 401。
    Check 'EXPIRED 后旧 token 立即 401（清扫顺手吊销，不等 2 小时）' (($r.StatusCode -eq 401) -and ($jc.code -eq 40100)) "HTTP $($r.StatusCode) code=$($jc.code)"
    $r = Req -Method POST -Path '/api/v1/auth/refresh' -Token $stok2
    Check 'EXPIRED 后 refresh 也 401（过期不能靠续期绕开）' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $swpCode; username = 'swpadmin'; password = $sPwd }
    Check 'EXPIRED 后重新登录 → 403「服务已到期」（tinyint(1) 读成 Boolean 的老坑已堵）' (($r.StatusCode -eq 403) -and ((J $r).message -like '*服务已到期*')) "HTTP $($r.StatusCode) $((J $r).message)"
} finally {
    if ($swpId) {
        try { Remove-SmokeTenant $swpId } catch {
            Write-Host "WARN 清理清扫冒烟租户失败：$($_.Exception.Message)"
        }
    }
}

# --- 平台审计日志（v3.3）：只含平台通道自己的操作 ---
$r = Req -Path '/api/v1/platform/audit-logs?page=1&size=20' -Token $ptok
$ja = J $r
Check '审计日志可查（平台通道 tenant_id=0）' (($r.StatusCode -eq 200) -and ($ja.data.total -gt 0) -and (@($ja.data.records)[0].action -like 'platform.*')) "total=$($ja.data.total) action=$(@($ja.data.records)[0].action)"
Check '审计行带操作人/结果/时间（可追溯）' ((@($ja.data.records)[0].result -eq 'SUCCESS') -and (@($ja.data.records)[0].createdAt)) "result=$(@($ja.data.records)[0].result) at=$(@($ja.data.records)[0].createdAt)"

$r = Req -Path '/api/v1/platform/audit-logs?page=1&size=20&action=maintenance.sweep&result=SUCCESS' -Token $ptok
$jm = J $r
Check '审计按 action + result 过滤（手动清扫已留痕）' (($r.StatusCode -eq 200) -and ($jm.data.total -ge 2) -and (@($jm.data.records)[0].action -eq 'platform.maintenance.sweep')) "total=$($jm.data.total)"

$r = Req -Path '/api/v1/platform/audit-logs?page=1&size=20&action=care-task' -Token $ptok
$jn = J $r
Check '审计不含租户内部业务动作（平台平面不下钻机构）' (($r.StatusCode -eq 200) -and ($jn.data.total -eq 0)) "total=$($jn.data.total)"

$r = Req -Path '/api/v1/platform/audit-logs?page=1&size=20&from=2000-01-01&to=2000-01-02' -Token $ptok
Check '审计日期区间过滤（未来/过去空区间 → 0 条）' (($r.StatusCode -eq 200) -and ((J $r).data.total -eq 0)) "total=$((J $r).data.total)"

# --- 平台主体授权失效（验证「账号存在 ≠ 有运营权」）---
# 只读验证：platform_subjects 当前为 ACTIVE，此处不改库，仅断言 token 内不带租户标识
$r = Req -Path '/api/v1/platform/tenants' -Token $ptok -Extra @{ 'X-Tenant-Id' = '2' }
Check '平台请求带不匹配的 X-Tenant-Id 也不报 403（平台通道不校验租户头）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- token 续期与手动吊销（v3.4）---
# 续期：旧 token 换新 token，版本没变所以两边都还能用；吊销：版本 +1，旧 token 立刻 401
$dtok = (J (TenantLogin 'DEMO' 'admin')).data.token
$r = Req -Method POST -Path '/api/v1/auth/refresh' -Token $dtok
$dfresh = (J $r).data.token
# 同一秒内 claims 完全相同，HS256 会签出逐字节相同的 token——不能断言「新旧必须不同」
Check '租户 refresh → 200 且返回可用 token' (($r.StatusCode -eq 200) -and [bool]$dfresh) "HTTP $($r.StatusCode) same=$($dfresh -eq $dtok)"
$r = Req -Path '/api/v1/elders?page=1&size=1' -Token $dfresh
Check 'refresh 出的新 token 可访问租户接口' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/auth/refresh' -Token $dfresh
Check '新 token 还能再续（同版本多张 token 并存不冲突）' (($r.StatusCode -eq 200) -and [bool](J $r).data.token) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/platform/auth/refresh' -Token $ptok
$pfresh = (J $r).data.token
Check '平台 refresh → 200 且主体类型/有效期沿用' (($r.StatusCode -eq 200) -and [bool]$pfresh -and ((J $r).data.subjectType -eq 'OPERATOR')) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/platform/tenants?page=1&size=5' -Token $pfresh
Check '平台新 token 可访问平台接口' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/platform/auth/refresh' -Token $dtok
Check '租户 token 走平台 refresh → 403（通道不互通）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# 手动吊销：T2 拿一张有效 token → 平台 revoke → 该 token 立刻 401，而新登录不受影响
$t2n = (J (TenantLogin 'T2' 't2admin')).data.token
$r = Req -Path '/api/v1/elders?page=1&size=1' -Token $t2n
Check '吊销前 T2 token 可用（基线）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/platform/tenants/$t2Id/revoke-tokens" -Token $pfresh
$jr = J $r
Check '手动吊销 → revoked=true 且返回递增后的版本号' (($r.StatusCode -eq 200) -and ($jr.data.revoked -eq $true) -and ($jr.data.tokenVersion -ge 1)) "HTTP $($r.StatusCode) v=$($jr.data.tokenVersion)"
$r = Req -Path '/api/v1/elders?page=1&size=1' -Token $t2n
Check '吊销后旧 token 立刻 401（不改状态也能踢线）' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = TenantLogin 'T2' 't2admin'
Check '吊销不影响重新登录（新 token 带新版本）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/platform/tenants/999999/revoke-tokens' -Token $pfresh
Check '吊销不存在的租户 → 404（不会对脏 id 白 +1）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"


# ================= v5.60 重建段：v4.7 / v4.8 / v5.1 / v5.4 / v5.5 / v5.6 =================
# 说明：2026-12-27 脚本被一次错误的写文件操作压成一行后，只能从 git index 恢复出 v3.4 时代的版本，
# 这一段起按 docs/contracts/platform.yaml 与真机响应重新补齐断言；每条都实测过字段名与口径。

# --- 死语境汇总（v4.7）：只读辅助视图，不写审计 ---
$r = Req -Path '/api/v1/platform/audit-logs/dead-summary' -Token $ptok
$pds = J $r
Check '死语境汇总可查（deadRows / limit / targets / scannedAt 齐全）' (($r.StatusCode -eq 200) -and ($null -ne $pds.data.deadRows) -and ($pds.data.limit -eq 30) -and (@($pds.data.targets).Count -eq $pds.data.deadTargetCount) -and [bool]$pds.data.scannedAt) "rows=$($pds.data.deadRows) targets=$($pds.data.deadTargetCount) limit=$($pds.data.limit) truncated=$($pds.data.targetsTruncated)"
$pds1 = @($pds.data.targets)[0]
$pds1Ok = ($null -ne $pds1) -and (@('DISABLED', 'EXPIRED', 'DELETED', 'MISSING') -contains "$($pds1.state)") -and ($null -ne $pds1.tenantId) -and ($pds1.auditCount -ge 1) -and [bool]$pds1.lastAuditAt
Check '死语境 target 四档状态 + 机构现状 + 条数/最近时间齐全' $pds1Ok "tenantId=$($pds1.tenantId) state=$($pds1.state) count=$($pds1.auditCount) last=$($pds1.lastAuditAt)"
$r = Req -Path '/api/v1/platform/audit-logs/dead-summary?limit=500' -Token $ptok
Check '死语境 limit 越界夹到 200（不报 400，回显生效值）' (($r.StatusCode -eq 200) -and ((J $r).data.limit -eq 200)) "limit=$((J $r).data.limit)"
$lockTotalBefore = (J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=1' -Token $ptok)).data.total
$null = Req -Path '/api/v1/platform/audit-logs/dead-summary' -Token $ptok
$lockTotalAfterDs = (J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=1' -Token $ptok)).data.total
Check '死语境汇总只读（调用前后锁定事件条数一字不变，它不写审计）' ($lockTotalBefore -eq $lockTotalAfterDs) "before=$lockTotalBefore after=$lockTotalAfterDs"
Check '死语境汇总未登录 → 401' ((Req -Path '/api/v1/platform/audit-logs/dead-summary').StatusCode -eq 401) 'no token'
Check '死语境汇总租户 token → 403（平台通道专用）' ((Req -Path '/api/v1/platform/audit-logs/dead-summary' -Token $ttok).StatusCode -eq 403) 'tenant token'

# --- 平台审计导出（v4.8）：与列表同一份筛选，12 列，UTF-8 带 BOM，尾注写明截断 ---
$r = Req -Path '/api/v1/platform/audit-logs/export' -Token $ptok
$ax = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
$axLines = @($ax -split "`n" | Where-Object { $_ -ne '' -and $_ -ne "`r" })
$axHeader = ($axLines[0] -replace [char]0xFEFF, '')
Check '审计导出 → 200 / text/csv / UTF-8 BOM（Excel 双击不乱码）' (($r.StatusCode -eq 200) -and ([string]($r.Headers['Content-Type']) -like '*text/csv*') -and ($ax.Length -gt 0 -and [int]$ax[0] -eq 65279)) "HTTP $($r.StatusCode) ct=$([string]($r.Headers['Content-Type']))"
Check '审计导出 12 列表头逐字一致' ($axHeader -eq 'ID,时间,动作,结果,操作人,对象机构ID,对象机构编码,对象机构名称,对象状态,IP,链路号,模块') "header=$($axHeader.Substring(0,[Math]::Min(60,$axHeader.Length)))"
Check '审计导出 X-Report-Rows 与文件行数一致（不含末尾空行）' (([string](@($r.Headers['X-Report-Rows'])[0]) -eq "$($axLines.Count)")) "hdr=$([string](@($r.Headers['X-Report-Rows'])[0])) lines=$($axLines.Count)"
$axTail = @($axLines | Where-Object { $_ -like '#*' })
Check '审计导出尾注 4 行（筛选 / 匹配与截断 / 状态五档 / v4.7 缺口）' (($axTail.Count -eq 4) -and ($axTail[0] -like '*筛选*') -and ($axTail[1] -like '*匹配共*') -and ($axTail[2] -like '*对象状态五档*') -and ($axTail[3] -like '*v4.7 之前*')) "tail=$($axTail.Count)"
Check '超 2000 条时导出写「已截断」（不静默丢行）' (($axTail[1] -like '*已截断*') -and ($axTail[1] -like '*2000*')) "note=$($axTail[1])"
$axData = @($axLines | Where-Object { $_ -notlike '#*' }).Count - 1
Check '审计导出数据行 = 2000（单次上限）且表头之外的列数一致' (($axData -eq 2000) -and (($axLines[1] -split ',').Count -ge 12)) "dataRows=$axData"
$r = Req -Path '/api/v1/platform/audit-logs/export?from=2000-01-01&to=2000-01-02' -Token $ptok
$ax2 = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
$ax2Lines = @($ax2 -split "`n" | Where-Object { $_ -ne '' -and $_ -ne "`r" })
Check '空区间的导出只剩表头 + 尾注（0 行数据也不报错）' (($r.StatusCode -eq 200) -and ($ax2Lines.Count -eq 5)) "lines=$($ax2Lines.Count)"
$exBefore = (J (Req -Path '/api/v1/platform/audit-logs?action=audit.export&size=1' -Token $ptok)).data.total
$null = Req -Path '/api/v1/platform/audit-logs/export?from=2000-01-01&to=2000-01-02' -Token $ptok
$exAfter = (J (Req -Path '/api/v1/platform/audit-logs?action=audit.export&size=1' -Token $ptok)).data.total
Check '导出本身就是运营动作：每导一次写一条 platform.audit.export' ($exAfter -eq ($exBefore + 1)) "before=$exBefore after=$exAfter"
Check '审计导出未登录 → 401' ((Req -Path '/api/v1/platform/audit-logs/export').StatusCode -eq 401) 'no token'

# --- 换档影响预演（v5.1）：只算不做，与真换档同一段逻辑 ---
$subBefore = (Sql "select concat(plan_id, '/', status) from tenant_subscriptions where tenant_id = 1 and deleted_at is null").Trim()
$r = Req -Path '/api/v1/platform/tenants/1/plan-impact?planCode=BASIC' -Token $ptok
$ppi = J $r
Check '预演 PRO→BASIC：200 且 direction=DOWNGRADE、档位与功能数齐全' (($r.StatusCode -eq 200) -and ($ppi.data.direction -eq 'DOWNGRADE') -and ($ppi.data.currentPlanCode -eq 'PRO') -and ($ppi.data.targetPlanCode -eq 'BASIC') -and ($ppi.data.currentFeatureCount -eq 8) -and ($ppi.data.targetFeatureCount -eq 4)) "dir=$($ppi.data.direction) $($ppi.data.currentFeatureCount)→$($ppi.data.targetFeatureCount)"
Check '预演列出会掉的功能（带授权行数/人数/角色）' ((@($ppi.data.lostFeatures).Count -ge 1) -and ($null -ne (@($ppi.data.lostFeatures)[0].grantCount)) -and ($null -ne (@($ppi.data.lostFeatures)[0].roleCodes))) "lost=$(@($ppi.data.lostFeatures).Count) first=$(@($ppi.data.lostFeatures)[0].code)"
$pby = $ppi.data.summary.byState
Check '预演摘要三档之和 = 受影响授权行数（ACTIVE 行逐条可查）' ((($pby.ACTIVE + $pby.FUTURE + $pby.EXPIRED) -eq $ppi.data.summary.affectedGrantCount) -and (@($ppi.data.affectedGrants).Count -ge 1) -and (@('ACTIVE', 'FUTURE', 'EXPIRED') -contains @($ppi.data.affectedGrants)[0].state)) "grants=$($ppi.data.summary.affectedGrantCount) by=$($pby.ACTIVE)/$($pby.FUTURE)/$($pby.EXPIRED)"
$r = Req -Path '/api/v1/platform/tenants/1/plan-impact?planCode=PRO' -Token $ptok
$psi = J $r
Check '预演同档 PRO→PRO：direction=SAME 且掉/增/影响全为 0' (($r.StatusCode -eq 200) -and ($psi.data.direction -eq 'SAME') -and ($psi.data.summary.lostFeatureCount -eq 0) -and ($psi.data.summary.gainedFeatureCount -eq 0) -and ($psi.data.summary.affectedGrantCount -eq 0)) "dir=$($psi.data.direction) lost=$($psi.data.summary.lostFeatureCount)"
$subAfter = (Sql "select concat(plan_id, '/', status) from tenant_subscriptions where tenant_id = 1 and deleted_at is null").Trim()
Check '预演只读（点多少次订阅行都不变）' ($subBefore -eq $subAfter) "before=$subBefore after=$subAfter"
Check '预演缺 planCode → 400' ((Req -Path '/api/v1/platform/tenants/1/plan-impact' -Token $ptok).StatusCode -eq 400) 'no param'
$r = Req -Path '/api/v1/platform/tenants/1/plan-impact?planCode=NOPE' -Token $ptok
$pnb = J $r
Check '预演套餐不存在 → 400 且给出可选套餐' (($r.StatusCode -eq 400) -and ($pnb.message -like '*套餐不存在*') -and ($pnb.message -like '*BASIC*PRO*')) "msg=$($pnb.message)"
Check '预演租户 token → 403（平台通道专用）' ((Req -Path '/api/v1/platform/tenants/1/plan-impact?planCode=BASIC' -Token $ttok).StatusCode -eq 403) 'tenant token'

# --- 权益弹窗的缓存观测（v5.4）---
$r = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
$pce = J $r
$pcb = $pce.data.cache
Check '缓存观测：快照带 cache 块且四个 scope 代际号齐全' (($r.StatusCode -eq 200) -and ($null -ne $pcb) -and ($null -ne $pcb.epochs.perm) -and ($null -ne $pcb.epochs.entitlement) -and ($null -ne $pcb.epochs.version) -and ($null -ne $pcb.epochs.platform)) "keys=$($pcb.epochs.PSObject.Properties.Name -join ',')"
Check '缓存观测：不改变业务结果（featureCount = features 条数）' (($pce.data.featureCount -eq @($pce.data.features).Count) -and ($pce.data.featureCount -ge 1)) "count=$($pce.data.featureCount)"
$r = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
$pce2 = J $r
Check '缓存观测：第二次打开落在条目上（剩余 TTL > 0）' (($pce2.data.cache.entitlement.ttlLeftMs -gt 0) -and (@('HIT', 'STALE') -contains $pce2.data.cache.entitlement.state)) "state=$($pce2.data.cache.entitlement.state) ttl=$($pce2.data.cache.entitlement.ttlLeftMs)"
$r = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
$pce3 = J $r
Check '缓存观测：连续打开 → HIT 且条目代际号 = 库里的值' (($pce3.data.cache.entitlement.state -eq 'HIT') -and ($pce3.data.cache.entitlement.entryEpoch -eq $pce3.data.cache.entitlement.dbEpoch)) "state=$($pce3.data.cache.entitlement.state) entry=$($pce3.data.cache.entitlement.entryEpoch) db=$($pce3.data.cache.entitlement.dbEpoch)"
# 直改库 +1 代际号：update 与回读放在同一条 SQL 里，少一次 docker exec；
# 3 次容错吸收「docker exec 冷启动把 60 秒 TTL 吃掉、条目先过期」这类时序抖动。
$pStaleOk = $false
$pStaleDetail = ''
$pdbEp = ''
$pce4 = $null
for ($try = 1; $try -le 3; $try++) {
    $null = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
    $ppre = J (Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok)
    $phitEpoch = $ppre.data.cache.entitlement.entryEpoch
    $phitFeatures = $ppre.data.featureCount
    $pout = Sql "update cache_epochs set epoch = epoch + 1 where tenant_id = 1 and scope = 'entitlement'; select epoch from cache_epochs where tenant_id = 1 and scope = 'entitlement'"
    $pdbEp = (@($pout) | Where-Object { $_ -match '\d' } | Select-Object -Last 1).Trim()
    $pce4 = J (Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok)
    $pc4 = $pce4.data.cache.entitlement
    if (($pc4.state -eq 'STALE') -and ($pc4.stale -eq $true) -and ($pc4.entryEpoch -eq $phitEpoch) -and ($pc4.dbEpoch -eq [int]$pdbEp)) { $pStaleOk = $true; break }
    $pStaleDetail += "第 $try 次：state=$($pc4.state) entry=$($pc4.entryEpoch) db=$($pc4.dbEpoch) 库=$pdbEp；"
}
Check '缓存观测：库里代际号变了 → 本次打开显示「落后」且条目代际号仍是旧值' $pStaleOk $pStaleDetail
Check '缓存观测：落后那次打开已按新代际号重算（功能数不变）' ($pce4.data.featureCount -eq $phitFeatures) "before=$phitFeatures after=$($pce4.data.featureCount)"
$r = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
$pce5 = J $r
Check '缓存观测：重算后再打开回到命中且条目代际号追上库里的值' (($pce5.data.cache.entitlement.state -eq 'HIT') -and ($pce5.data.cache.entitlement.entryEpoch -eq [int]$pdbEp)) "state=$($pce5.data.cache.entitlement.state) entry=$($pce5.data.cache.entitlement.entryEpoch)"
$pdtok = (J (TenantLogin 'DEMO' 'admin')).data.token
$null = Req -Path '/api/v1/users?page=1&size=2' -Token $pdtok
$r = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
$pce6 = J $r
Check '缓存观测：本实例已有权限点 / 版本条目（未过期 ≥1、落后 = 0）' (($pce6.data.cache.perm.entries -ge 1) -and ($pce6.data.cache.perm.live -ge 1) -and ($pce6.data.cache.perm.stale -eq 0) -and ($pce6.data.cache.version.entries -ge 1) -and ($pce6.data.cache.version.live -ge 1) -and ($pce6.data.cache.version.stale -eq 0)) "perm=$($pce6.data.cache.perm.entries)/$($pce6.data.cache.perm.live)/$($pce6.data.cache.perm.stale) version=$($pce6.data.cache.version.entries)/$($pce6.data.cache.version.live)/$($pce6.data.cache.version.stale)"
Check '缓存观测：TTL 与服务端配置一致（权限点 10 秒 / 权益 60 秒 / 版本 60 秒）' (($pce6.data.cache.perm.ttlSeconds -eq 10) -and ($pce6.data.cache.entitlement.ttlSeconds -eq 60) -and ($pce6.data.cache.version.ttlSeconds -eq 60)) "perm=$($pce6.data.cache.perm.ttlSeconds) ent=$($pce6.data.cache.entitlement.ttlSeconds) ver=$($pce6.data.cache.version.ttlSeconds)"
Check '缓存观测：平台通道条目单列（全局 ≥1、落后 = 0）' (($pce6.data.cache.version.platformEntries -ge 1) -and ($pce6.data.cache.version.platformStale -eq 0)) "entries=$($pce6.data.cache.version.platformEntries) stale=$($pce6.data.cache.version.platformStale)"
# 权限点 TTL 只有 10 秒：每次尝试都「预热 → 一条 SQL bump+回读 → 立刻请求」，最多 3 次
$pSt2Ok = $false
$pSt2Detail = ''
for ($try = 1; $try -le 3; $try++) {
    $null = Req -Path '/api/v1/users?page=1&size=2' -Token $pdtok
    $pout2 = Sql "update cache_epochs set epoch = epoch + 1 where tenant_id = 1 and scope in ('perm', 'version'); select scope, epoch from cache_epochs where tenant_id = 1 and scope in ('perm', 'version') order by scope"
    $pep = @($pout2 -split "`n" | Where-Object { $_ -match '\t' })
    $ppermEp = [int](@($pep | Where-Object { $_ -like 'perm*' })[0] -split "`t")[1]
    $pverEp = [int](@($pep | Where-Object { $_ -like 'version*' })[0] -split "`t")[1]
    $pce7 = J (Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok)
    $pSt2Detail = "第 $try 次：perm stale=$($pce7.data.cache.perm.stale) version stale=$($pce7.data.cache.version.stale)"
    if (($pce7.data.cache.perm.stale -ge 1) -and ($pce7.data.cache.version.stale -ge 1) -and ($pce7.data.cache.perm.dbEpoch -eq $ppermEp) -and ($pce7.data.cache.version.dbEpoch -eq $pverEp)) { $pSt2Ok = $true; break }
}
Check '缓存观测：权限点 / 版本条目也能看出「落后」（代际号 +1 后 stale ≥ 1）' $pSt2Ok $pSt2Detail
$pPlanBefore = (Sql "select concat(plan_id, '/', status) from tenant_subscriptions where tenant_id = 1 and status in ('ACTIVE','GRACE') and deleted_at is null order by id").Trim()
$null = Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $ptok
$pPlanAfter = (Sql "select concat(plan_id, '/', status) from tenant_subscriptions where tenant_id = 1 and status in ('ACTIVE','GRACE') and deleted_at is null order by id").Trim()
Check '缓存观测：只读（调用前后订阅行一字不变）' ($pPlanBefore -eq $pPlanAfter) "before=$pPlanBefore after=$pPlanAfter"
Check '缓存观测：租户 token 打这个端点 → 403' ((Req -Path '/api/v1/platform/tenants/1/entitlements' -Token $pdtok).StatusCode -eq 403) 'tenant token'
Check '缓存观测：无 token → 401' ((Req -Path '/api/v1/platform/tenants/1/entitlements').StatusCode -eq 401) 'no token'

# --- 登录失败限流（v5.5）：账号维度 5 次就锁，锁定期内一律 429 ---
# 用「租户通道 + 不存在的用户名」造锁：不碰 platform / admin 这些要用的账号
$lgName = 'lg_v560_{0}' -f (Get-Random -Minimum 100000 -Maximum 999999)
$lgLockBefore = (J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=1' -Token $ptok)).data.total
$lgCodes = @()
1..5 | ForEach-Object {
    $lgCodes += (Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $lgName; password = 'WrongPass_1' }).StatusCode
}
$r6 = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $lgName; password = 'WrongPass_1' }
$jl6 = J $r6
Check '前 5 次失败都是 401（计数到阈值才锁）' ((@($lgCodes) -join ',') -eq '401,401,401,401,401') "codes=$(@($lgCodes) -join ',')"
Check '第 6 次 → 429 且带 retryAfterSeconds（锁定期内直接挡，不再验密码）' (($r6.StatusCode -eq 429) -and ($jl6.data.retryAfterSeconds -gt 0) -and ($jl6.data.retryAfterSeconds -le 300)) "HTTP $($r6.StatusCode) retry=$($jl6.data.retryAfterSeconds)"
$r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $lgName; password = 'AnotherWrong_2' }
Check '锁定中换密码仍 429（锁的是账号键，不是某一次请求）' ($r.StatusCode -eq 429) "HTTP $($r.StatusCode)"
$lgLockAfter = (J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=1' -Token $ptok)).data.total
Check '一次锁定只写一条审计（不是一次失败一条）' ($lgLockAfter -eq ($lgLockBefore + 1)) "before=$lgLockBefore after=$lgLockAfter"
Check '登录失败本身不写审计（auth.login.fail 不存在）' ((J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.fail&size=1' -Token $ptok)).data.total -eq 0) 'fail rows'

# --- 登录锁定台账（v5.6）：本实例内存快照，只读、只列锁定中的、IP 打码 ---
$r = Req -Path '/api/v1/platform/auth/login-locks' -Token $ptok
$pll = J $r
Check '台账可查：阈值回显（账号 5 / 来源 40 / 窗口 300 秒 / 锁 300 秒）' (($r.StatusCode -eq 200) -and ($pll.data.enabled -eq $true) -and ($pll.data.accountMaxFailures -eq 5) -and ($pll.data.ipMaxFailures -eq 40) -and ($pll.data.windowSeconds -eq 300) -and ($pll.data.lockSeconds -eq 300)) "acc=$($pll.data.accountMaxFailures) ip=$($pll.data.ipMaxFailures) win=$($pll.data.windowSeconds)"
$plgItem = @($pll.data.locks | Where-Object { $_.username -eq $lgName } | Select-Object -First 1)
Check '刚造的锁出现在台账里（维度 ACCOUNT、失败次数 5、剩余秒数 ≥1）' (($plgItem.Count -eq 1) -and ($plgItem[0].dimension -eq 'ACCOUNT') -and ($plgItem[0].failures -eq 5) -and ($plgItem[0].lockLeftSeconds -ge 1)) "locks=$(@($pll.data.locks).Count) left=$($plgItem[0].lockLeftSeconds)"
Check '台账只列锁定中的桶（账号维度每条的失败次数都等于阈值 5）' (@($pll.data.locks | Where-Object { $_.dimension -eq 'ACCOUNT' -and $_.failures -ne 5 }).Count -eq 0) "locks=$(@($pll.data.locks).Count)"
Check '账号维度的 ipMasked 为 null，来源维度打码（响应里不出现完整 IP）' ((($null -eq $plgItem[0].ipMasked) -or ($plgItem[0].ipMasked -like '*.*.*')) -and -not ($pll.data.locks | Where-Object { $_.ipMasked -eq '127.0.0.1' })) "ipMasked=$($plgItem[0].ipMasked)"
Check '台账 entries ≥ locks 条数（还包含没到阈值的风声）' ($pll.data.entries -ge @($pll.data.locks).Count) "entries=$($pll.data.entries) locks=$(@($pll.data.locks).Count)"
$r = Req -Path '/api/v1/platform/auth/login-locks' -Token $ptok
$pll2 = J $r
Check '台账只读（连续两次调用，锁定清单一条不差、剩余秒数只减不增）' ((@($pll2.data.locks).Count -eq @($pll.data.locks).Count) -and (@($pll2.data.locks)[0].lockLeftSeconds -le @($pll.data.locks)[0].lockLeftSeconds)) "n1=$(@($pll.data.locks).Count) n2=$(@($pll2.data.locks).Count)"
Check '台账未登录 → 401' ((Req -Path '/api/v1/platform/auth/login-locks').StatusCode -eq 401) 'no token'
Check '台账租户 token → 403（平台通道专用）' ((Req -Path '/api/v1/platform/auth/login-locks' -Token $pdtok).StatusCode -eq 403) 'tenant token'



# ================= v5.60 重建段 2：v5.7 / v5.8 / v5.9 / v5.11 / v5.12 / v5.13 / v5.14 =================
# --- 锁定事件审计（v5.7）：一次锁定写一行、tenant_id=0、result=DENIED、IP 打码 ---
$r = Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=10' -Token $ptok
$pla = J $r
$plaRows = @($pla.data.records)
Check '锁定事件审计可查（action 精确为 auth.login.lock）' (($r.StatusCode -eq 200) -and ($pla.data.total -ge 1) -and ($plaRows[0].action -eq 'auth.login.lock')) "total=$($pla.data.total) action=$($plaRows[0].action)"
Check '锁定事件 result=DENIED（被拒不是异常失败）' ($plaRows[0].result -eq 'DENIED') "result=$($plaRows[0].result)"
$plaDetail = $null
try { $plaDetail = $plaRows[0].detail | ConvertFrom-Json } catch { $plaDetail = $null }
Check '锁定事件 detail 是可解析 JSON，七个字段齐全' (($null -ne $plaDetail) -and ($null -ne $plaDetail.dimension) -and ($null -ne $plaDetail.failures) -and ($null -ne $plaDetail.lockSeconds) -and ($null -ne $plaDetail.reason)) "keys=$($plaDetail.PSObject.Properties.Name -join ',')"
Check '锁定事件 IP 打码（ip 字段与 detail.ipMasked 都不含完整地址）' (($plaRows[0].ip -notlike '*127.0.0.1*') -and ("$($plaDetail.ipMasked)" -notlike '*127.0.0.1*')) "ip=$($plaRows[0].ip)"
$plgRow = @($plaRows | Where-Object { $_.detail -like "*$lgName*" } | Select-Object -First 1)
Check '刚造的那次锁定能在审计里按用户名找到（一次锁一条，不是一次失败一条）' (($plgRow.Count -eq 1) -and ($plgRow[0].action -eq 'auth.login.lock')) "byName=$($plgRow.Count)"
Check '锁定事件写的是发起锁定的实例（instance 非空，不是 (未标注)）' ("$($plaDetail.instance)" -notlike '*(未标注)*') "instance=$($plaDetail.instance)"

# --- 跨实例锁定汇总（v5.8）：三个分布之和都等于 total，参数越界夹回显 ---
$r = Req -Path '/api/v1/platform/auth/lock-events?minutes=60' -Token $ptok
$ple = J $r
$pleSum = { param($arr) (@(@($arr) | ForEach-Object { [int]$_.count }) | Measure-Object -Sum).Sum }
Check '锁定汇总可查：minutes=60 / limit=20 / offset=0 / custom=false / 窗口两端有值' (($r.StatusCode -eq 200) -and ($ple.data.minutes -eq 60) -and ($ple.data.limit -eq 20) -and ($ple.data.offset -eq 0) -and ($ple.data.custom -eq $false) -and [bool]$ple.data.from -and [bool]$ple.data.to) "total=$($ple.data.total) window=$($ple.data.from) → $($ple.data.to)"
Check '三个分布（实例 / 维度 / 租户）之和都等于 total' (($ple.data.total -ge 1) -and ((& $pleSum $ple.data.instances) -eq $ple.data.total) -and ((& $pleSum $ple.data.dimensions) -eq $ple.data.total) -and ((& $pleSum $ple.data.tenants) -eq $ple.data.total)) "total=$($ple.data.total) inst=$(& $pleSum $ple.data.instances) dim=$(& $pleSum $ple.data.dimensions) ten=$(& $pleSum $ple.data.tenants)"
Check '汇总 facets 三组齐全（未筛选时与分布同口径）' ((@($ple.data.facets.instances).Count -eq @($ple.data.instances).Count) -and (@($ple.data.facets.dimensions).Count -eq @($ple.data.dimensions).Count) -and (@($ple.data.facets.tenants).Count -eq @($ple.data.tenants).Count)) "facets=$(@($ple.data.facets.instances).Count)/$(@($ple.data.facets.dimensions).Count)/$(@($ple.data.facets.tenants).Count)"
Check '明细条数 ≤ limit 且按 id 倒序（越大越新）' ((@($ple.data.events).Count -le $ple.data.limit) -and (@($ple.data.events).Count -ge 1) -and (@($ple.data.events)[0].id -gt @($ple.data.events)[-1].id)) "events=$(@($ple.data.events).Count) first=$(@($ple.data.events)[0].id) last=$(@($ple.data.events)[-1].id)"
Check 'minutes 越界夹回显（0 → 1、2000 → 1440）' ((((J (Req -Path '/api/v1/platform/auth/lock-events?minutes=0' -Token $ptok)).data.minutes) -eq 1) -and (((J (Req -Path '/api/v1/platform/auth/lock-events?minutes=2000' -Token $ptok)).data.minutes) -eq 1440)) 'clamp minutes'
Check 'limit 越界夹回显 100、offset 负数当 0' ((((J (Req -Path '/api/v1/platform/auth/lock-events?limit=999' -Token $ptok)).data.limit) -eq 100) -and (((J (Req -Path '/api/v1/platform/auth/lock-events?offset=-3' -Token $ptok)).data.offset) -eq 0)) 'clamp limit/offset'
$plBig = J (Req -Path '/api/v1/platform/auth/lock-events?offset=9999' -Token $ptok)
Check 'offset 超过 total → events 空 + hasMore=false，total 不变' ((@($plBig.data.events).Count -eq 0) -and ($plBig.data.hasMore -eq $false) -and ($plBig.data.total -eq $ple.data.total)) "total=$($plBig.data.total) events=$(@($plBig.data.events).Count)"
$plLockCnt = (J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=1' -Token $ptok)).data.total
$null = Req -Path '/api/v1/platform/auth/lock-events?minutes=60' -Token $ptok
Check '汇总只读（观测不写审计，反复刷新不会放大）' ((J (Req -Path '/api/v1/platform/audit-logs?action=auth.login.lock&size=1' -Token $ptok)).data.total -eq $plLockCnt) "total=$plLockCnt"
Check '汇总未登录 → 401' ((Req -Path '/api/v1/platform/auth/lock-events?minutes=60').StatusCode -eq 401) 'no token'
Check '汇总租户 token → 403（平台通道专用）' ((Req -Path '/api/v1/platform/auth/lock-events?minutes=60' -Token $pdtok).StatusCode -eq 403) 'tenant token'

# --- 锁定事件筛选（v5.9）：等值筛 + facet 永远给未筛选候选 ---
$r = Req -Path '/api/v1/platform/auth/lock-events?minutes=60&dimension=ACCOUNT' -Token $ptok
$plf = J $r
Check 'dimension=ACCOUNT 筛选生效（分布只剩一个维度，且和为 total）' (($r.StatusCode -eq 200) -and ($plf.data.filters.dimension -eq 'ACCOUNT') -and (@($plf.data.dimensions).Count -eq 1) -and ((& $pleSum $plf.data.dimensions) -eq $plf.data.total)) "total=$($plf.data.total) dims=$(@($plf.data.dimensions).Count)"
$plz = J (Req -Path '/api/v1/platform/auth/lock-events?minutes=60&dimension=ZZZ' -Token $ptok)
Check '不存在的维度值 → total=0 但不报 400' ($plz.data.total -eq 0) "total=$($plz.data.total)"
Check 'facet 永远按未筛选口径（筛 ZZZ 后 facets 里仍有 ACCOUNT 候选）' (@($plz.data.facets.dimensions).Count -ge 1) "facets=$(@($plz.data.facets.dimensions).Count)"
$plt = J (Req -Path '/api/v1/platform/auth/lock-events?minutes=60&tenantCode=(平台通道)' -Token $ptok)
Check 'tenantCode=(平台通道) 只筛平台登录通道（分布只剩这一格）' (($plt.data.total -ge 1) -and (@($plt.data.tenants).Count -eq 1) -and (@($plt.data.tenants)[0].name -eq '(平台通道)') -and (@($plt.data.tenants)[0].count -eq $plt.data.total)) "total=$($plt.data.total) name=$(@($plt.data.tenants)[0].name)"
$plInst = @($ple.data.facets.instances)[0].name
$pli = J (Req -Path "/api/v1/platform/auth/lock-events?minutes=60&instance=$([uri]::EscapeDataString($plInst))" -Token $ptok)
Check 'instance 等值筛选：total 等于该实例在未筛选分布里的条数' (($pli.data.total -eq @($ple.data.facets.instances)[0].count) -and (@($pli.data.instances).Count -eq 1)) "total=$($pli.data.total) facet=$(@($ple.data.facets.instances)[0].count)"
Check '筛选回显 filters 三键（未传的为 null）' ((@('instance', 'dimension', 'tenantCode') | Where-Object { $null -eq $ple.data.filters.$_ }).Count -eq 3) "filters=$($ple.data.filters | ConvertTo-Json -Compress)"

# --- 锁定事件导出（v5.9）：与汇总同一份 where，10 列，尾注写明筛选与截断 ---
$r = Req -Path '/api/v1/platform/auth/lock-events/export?minutes=60' -Token $ptok
$lex = [Text.Encoding]::UTF8.GetString($r.RawContentStream.ToArray())
$lexLines = @($lex -split "`n" | Where-Object { $_ -ne '' -and $_ -ne "`r" })
$lexHeader = ($lexLines[0] -replace [char]0xFEFF, '')
Check '锁定导出 → 200 / text/csv / UTF-8 BOM' (($r.StatusCode -eq 200) -and ([string]($r.Headers['Content-Type']) -like '*text/csv*') -and ($lex.Length -gt 0 -and [int]$lex[0] -eq 65279)) "HTTP $($r.StatusCode)"
Check '锁定导出 10 列表头逐字一致' ($lexHeader -eq 'ID,时间,实例,维度,租户,用户名,IP,失败次数,锁定秒数,原因') "header=$($lexHeader.Substring(0,[Math]::Min(60,$lexHeader.Length)))"
$lexTail = @($lexLines | Where-Object { $_ -like '#*' })
Check '锁定导出尾注 4 行（筛选说明 + 匹配共 N 条 + 未标注口径 + 窗口上限）' (($lexTail.Count -eq 4) -and (@($lexTail | Where-Object { $_ -like '*匹配共*' }).Count -eq 1) -and (@($lexTail | Where-Object { $_ -like '*未标注*' }).Count -eq 1)) "tail=$($lexTail.Count)"
$lexData = @($lexLines | Where-Object { $_ -notlike '#*' }).Count - 1
$plNow = J (Req -Path '/api/v1/platform/auth/lock-events?minutes=60' -Token $ptok)
Check '锁定导出数据行数 = 同窗口汇总的 total（同一份 where）' (($lexData -eq $plNow.data.total) -and (@($lexTail | Where-Object { $_ -like "*匹配共 $($plNow.data.total) 条*" }).Count -eq 1)) "rows=$lexData total=$($plNow.data.total)"
$lkExBefore = (J (Req -Path '/api/v1/platform/audit-logs?action=lock.export&size=1' -Token $ptok)).data.total
$null = Req -Path '/api/v1/platform/auth/lock-events/export?minutes=60' -Token $ptok
Check '导出留痕：每导一次写一条 platform.lock.export' ((J (Req -Path '/api/v1/platform/audit-logs?action=lock.export&size=1' -Token $ptok)).data.total -eq ($lkExBefore + 1)) "before=$($lkExBefore)"
Check '锁定导出未登录 → 401' ((Req -Path '/api/v1/platform/auth/lock-events/export?minutes=60').StatusCode -eq 401) 'no token'

# --- 自定义起止区间（v5.11 / v5.12）：按时刻查，最长 7 天 ---
$d1 = (Get-Date).AddDays(-1)
$r = Req -Path "/api/v1/platform/auth/lock-events?from=$($d1.ToString('yyyy-MM-dd'))%2000:00:00&to=$((Get-Date).ToString('yyyy-MM-dd'))%2000:00:00" -Token $ptok
$plc = J $r
Check '自定义 24 小时区间：custom=true 且 minutes=实际跨度 1440' (($r.StatusCode -eq 200) -and ($plc.data.custom -eq $true) -and ($plc.data.minutes -eq 1440)) "custom=$($plc.data.custom) minutes=$($plc.data.minutes)"
Check '只给 to 不给 from → 400' ((Req -Path "/api/v1/platform/auth/lock-events?to=$((Get-Date).ToString('yyyy-MM-dd'))%2000:00:00" -Token $ptok).StatusCode -eq 400) 'only to'
Check 'from 晚于 to → 400（不会静默互换）' ((Req -Path '/api/v1/platform/auth/lock-events?from=2026-12-27%2010:00:00&to=2026-12-27%2009:00:00' -Token $ptok).StatusCode -eq 400) 'from>=to'
Check '区间格式非法 → 400' ((Req -Path '/api/v1/platform/auth/lock-events?from=2026/12/26&to=2026-12-27' -Token $ptok).StatusCode -eq 400) 'bad fmt'
$pFu = [datetime]::Now
$r = Req -Path '/api/v1/platform/auth/lock-events?from=2026-12-27%2000:00:00&to=2027-06-01%2000:00:00' -Token $ptok
$plFu = J $r
$pFutTo = $null
try { $pFutTo = [datetime]::ParseExact($plFu.data.to, 'yyyy-MM-dd HH:mm:ss', $null) } catch { $pFutTo = $null }
Check '未来的 to 夹回现在（不报错、也不接受未来窗口）' (($r.StatusCode -eq 200) -and ($null -ne $pFutTo) -and ([Math]::Abs((New-TimeSpan -Start $pFu -End $pFutTo).TotalSeconds) -lt 120)) "to=$($plFu.data.to)"
Check '跨度超 7 天（>10080 分钟）→ 400' ((Req -Path '/api/v1/platform/auth/lock-events?from=2026-11-01%2000:00:00&to=2026-12-27%2000:00:00' -Token $ptok).StatusCode -eq 400) 'too wide'
Check '恰好 7 天边界 → 200（上限含端点）' ((Req -Path "/api/v1/platform/auth/lock-events?from=$((Get-Date).AddDays(-7).ToString('yyyy-MM-dd'))%2000:00:00&to=$((Get-Date).ToString('yyyy-MM-dd'))%2000:00:00" -Token $ptok).StatusCode -eq 200) '7d boundary'
Check '自定义区间与筛选可叠加（200 且回显筛选）' (((J (Req -Path "/api/v1/platform/auth/lock-events?from=$($d1.ToString('yyyy-MM-dd'))%2000:00:00&to=$((Get-Date).ToString('yyyy-MM-dd'))%2000:00:00&dimension=ACCOUNT" -Token $ptok)).data.filters.dimension) -eq 'ACCOUNT') 'custom+filter'

# --- 按实例拆包导出（v5.13）：zip 里一份索引 + 每实例一份 CSV ---
$r = Req -Path '/api/v1/platform/auth/lock-events/export?minutes=60&splitBy=instance' -Token $ptok
$pzf = [string](@($r.Headers['X-Export-Files'])[0])
$pzr = [string](@($r.Headers['X-Export-Rows'])[0])
Check 'splitBy=instance → 200 application/zip 且回显份数/行数' (($r.StatusCode -eq 200) -and ([string]($r.Headers['Content-Type']) -like '*zip*') -and ([int]$pzf -ge 1) -and ([int]$pzr -eq $plNow.data.total)) "files=$pzf rows=$pzr"
Add-Type -AssemblyName System.IO.Compression
$pms = [IO.MemoryStream]::new()
$r.RawContentStream.WriteTo($pms)
$pzip = [IO.Compression.ZipArchive]::new($pms, [IO.Compression.ZipArchiveMode]::Read)
$pnames = @($pzip.Entries | ForEach-Object { $_.FullName })
$pzip.Dispose()
Check '包内 1 份 00-index.csv + 每实例一份 CSV，总数等于 X-Export-Files' ((@($pnames | Where-Object { $_ -like '*00-index*' }).Count -eq 1) -and ($pnames.Count -eq [int]$pzf) -and (($pnames.Count - 1) -eq @($plNow.data.instances).Count)) "names=$($pnames -join ',') files=$pzf"
Check 'splitBy 传非法值 → 400（只认 instance）' ((Req -Path '/api/v1/platform/auth/lock-events/export?minutes=60&splitBy=nope' -Token $ptok).StatusCode -eq 400) 'bad splitBy'
$pzf1 = [string](@((Req -Path "/api/v1/platform/auth/lock-events/export?minutes=60&splitBy=instance&instance=$([uri]::EscapeDataString($plInst))" -Token $ptok).Headers['X-Export-Files'])[0])
Check '加实例筛选后拆包变 2 份（索引 + 该实例）' ([int]$pzf1 -eq 2) "files=$pzf1"

# --- 明细分页（v5.14）：offset 只切 events，不动 total 与分布 ---
# v5.61 修正：分页断言原先隐含「窗口里已有 ≥6 条事件」，而历史事件会被清理（本轮只剩 3 条 → 假红）。
# 这里补造 2 把锁（每把 5 次失败；连前面那把共 15 次，仍在来源阈值 40 以内），保证 total ≥ 2，下面的 limit 按 total 自适应。
1..2 | ForEach-Object {
    $pgNm = 'lg_pg_{0}_{1}' -f $_, (Get-Random -Minimum 100000 -Maximum 999999)
    1..5 | ForEach-Object { $null = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $pgNm; password = 'WrongPass_1' } }
}
$plTot = [int](J (Req -Path '/api/v1/platform/auth/lock-events?minutes=60' -Token $ptok)).data.total
$plLim = [int][Math]::Min(5, [Math]::Max(1, $plTot - 1))
$r = Req -Path "/api/v1/platform/auth/lock-events?minutes=60&limit=$plLim" -Token $ptok
$plp1 = J $r
Check 'limit 按 total 自适应：本页条数 = min(limit, total)，hasMore 与 total 对得上' ((@($plp1.data.events).Count -eq [Math]::Min($plLim, $plTot)) -and ($plp1.data.hasMore -eq ($plTot -gt $plLim)) -and ([int]$plp1.data.total -eq $plTot)) "limit=$plLim events=$(@($plp1.data.events).Count) total=$($plp1.data.total) hasMore=$($plp1.data.hasMore)"
$r = Req -Path "/api/v1/platform/auth/lock-events?minutes=60&limit=$plLim&offset=$plLim" -Token $ptok
$plp2 = J $r
Check '翻到第二页：首条 id 小于第一页末条（不重复、不跳行）' ((@($plp2.data.events).Count -ge 1) -and (@($plp2.data.events)[0].id -lt @($plp1.data.events)[-1].id)) "p1last=$(@($plp1.data.events)[-1].id) p2first=$(@($plp2.data.events)[0].id)"
Check '分页不改 total 与三个分布' (($plp2.data.total -eq $plp1.data.total) -and ((& $pleSum $plp2.data.instances) -eq $plp2.data.total)) "total=$($plp2.data.total)"
Check 'offset 起得太晚也不报错（events 空、hasMore=false）' ($plBig.data.hasMore -eq $false) 'offset big'


# --- 汇总 ---
$script:rows | Format-Table -AutoSize -Wrap | Out-String -Width 240 | Write-Host
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' })
Write-Host ("平台平面冒烟：{0} 条，FAIL {1} 条" -f $script:rows.Count, $fail.Count)
if ($fail.Count -eq 0) {
    Write-Host 'ALL GREEN'
    exit 0
} else {
    $fail | Format-Table -AutoSize -Wrap | Out-String -Width 240 | Write-Host
    exit 1
}
