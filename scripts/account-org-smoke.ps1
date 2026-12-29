#!/usr/bin/env pwsh
# v4.0 账号「组织语境」绑定端到端冒烟。前置：dev-up 跑过、seed 全导、应用在 $BaseUrl。
# 覆盖：候选目录、列表绑定展示、绑定后范围真生效（单语境/双语境/清空/org0 退化/无角色 403）、
# 四种写入校验（负数/不存在/楼层节点/停用组织/角色不存在）、跨租户隔离、ORG 账号越界绑 403、收尾复原。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Password = 'Kangyang@123',
    [string]$Db = 'kangyang_poc'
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

# 分页拉全床位：冒烟数据随轮次增长，单页 200 条装不下时「只数第一页」会把期望值算小
# （v5.3 踩过一次：床位 203 张，B7/B11/C37/C40 的期望值少算 3 张而误判 FAIL）。
function AllBeds([string]$token) {
    $all = @()
    for ($pg = 1; $pg -le 20; $pg++) {
        $j = J (Req -Path "/api/v1/beds?page=$pg&size=200" -Token $token)
        $recs = @($j.data.records)
        if ($recs.Count -eq 0) { break }
        $all += $recs
        if ($all.Count -ge [int]$j.data.total) { break }
    }
    return ,$all
}

function Sql([string]$q) {
    $out = docker exec kangyang-mysql mysql -uroot -proot --default-character-set=utf8mb4 $Db -N -B -e $q 2>$null
    return (@($out) -join "`n").Trim()
}

# --- 登录 ---
$admin = Login 'DEMO' 'admin'
$tok = $admin.data.token
Check 'admin 登录且含 core.user.manage' (@($admin.data.perms) -contains 'core.user.manage') "perms=$(@($admin.data.perms).Count)"

# ———————— Part A 候选目录与绑定展示 ————————
$r = Req -Path '/api/v1/users/org-candidates' -Token $tok
$j = J $r
$cands = @($j.data)
$allNodeOk = ($cands.Count -gt 0) -and (@($cands | Where-Object { $_.type -notin @('ORG', 'CAMPUS') }).Count -eq 0)
Check 'A1 GET /users/org-candidates 200 且只含 ORG/CAMPUS' ($r.StatusCode -eq 200 -and $allNodeOk) "status=$($r.StatusCode) 条数=$($cands.Count) 类型=$((@($cands | ForEach-Object { "$($_.type)#$($_.id)" }) -join ','))"

$pathOk = @($cands | Where-Object { [string]$_.path -notlike '/*' }).Count -eq 0
Check 'A2 候选每项带物化路径 /…/' ($pathOk) "paths=$((@($cands | ForEach-Object { $_.path }) -join ','))"

$r = Req -Path '/api/v1/users/org-candidates'
Check 'A3 无 token → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$staff = Login 'DEMO' 'staff1'
$tokStaff = $staff.data.token
$r = Req -Path '/api/v1/users/org-candidates' -Token $tokStaff
Check 'A4 staff1（无 core.user.manage）→ 403/40300' ($r.StatusCode -eq 403 -and (J $r).code -eq 40300) "HTTP $($r.StatusCode) code=$((J $r).code)"

$orgId = ($cands | Where-Object { $_.type -eq 'ORG' } | Select-Object -First 1).id
$campusId = ($cands | Where-Object { $_.type -eq 'CAMPUS' } | Select-Object -First 1).id
$orgName = ($cands | Where-Object { $_.type -eq 'ORG' } | Select-Object -First 1).name
$campusName = ($cands | Where-Object { $_.type -eq 'CAMPUS' } | Select-Object -First 1).name
Check 'A5 候选里同时有机构与院区节点' (($null -ne $orgId) -and ($null -ne $campusId)) "ORG=#$orgId $orgName / CAMPUS=#$campusId $campusName"

$r = Req -Path '/api/v1/users?page=1&size=200' -Token $tok
$j = J $r
$recCount = @($j.data.records).Count
$fieldOk = $recCount -gt 0 -and @($j.data.records | Where-Object { $null -eq $_.orgBindings }).Count -eq 0
Check 'A6 列表每行都带 orgBindings 字段（可为空数组）' ($r.StatusCode -eq 200 -and $fieldOk) "records=$recCount"

$campus2Row = @($j.data.records | Where-Object { $_.username -eq 'campus2' })
$campus2Ok = $campus2Row.Count -eq 1 -and (@($campus2Row[0].orgBindings | Where-Object { $_.orgId -eq $campusId }).Count -eq 1)
$campus2Detail = if ($campus2Row.Count -eq 1) {
    'bindings=' + ((@($campus2Row[0].orgBindings | ForEach-Object { "$($_.orgId):$($_.orgName)" }) -join ','))
} else { 'campus2 不在列表首页' }
Check 'A7 seed 的 campus2 展示为「绑二院区」' ($campus2Ok) $campus2Detail

# 管理员基线：床位按院区计数
$beds = AllBeds $tok
$adminTotal = @($beds).Count
$orgBeds = @($beds | Where-Object { $_.orgName -eq $orgName }).Count
$campusBeds = @($beds | Where-Object { $_.orgName -eq $campusName }).Count
Check 'A8 基线：两院区床位数可分辨' ($orgBeds -gt 0 -and $campusBeds -gt 0) "admin total=$adminTotal / $orgName=$orgBeds / $campusName=$campusBeds"

# ———————— Part B 绑定后范围真生效 ————————
$perms = @((J (Req -Path '/api/v1/permissions' -Token $tok)).data)
$pBed = ($perms | Where-Object { $_.code -eq 'data.bed.manage' } | Select-Object -First 1).id
$pUser = ($perms | Where-Object { $_.code -eq 'core.user.manage' } | Select-Object -First 1).id
$pRole = ($perms | Where-Object { $_.code -eq 'core.role.manage' } | Select-Object -First 1).id

$roleCode = 'SMK_BIND_' + (Get-Random -Maximum 99999)
$r = Req -Method POST -Path '/api/v1/roles' -Token $tok -Body @{ code = $roleCode; name = '冒烟院区床位角色'; dataScopeType = 'ORG' }
$roleId = (J $r).data.id
Check 'B1 建临时角色（ORG 范围）' ($r.StatusCode -eq 200 -and $roleId) "id=$roleId code=$roleCode"

$r = Req -Method PUT -Path "/api/v1/roles/$roleId/permissions" -Token $tok -Body @{ permissionIds = @($pBed) }
Check 'B2 该角色只授 data.bed.manage' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$uname = 'smkbind' + (Get-Random -Maximum 99999)
$r = Req -Method POST -Path '/api/v1/users' -Token $tok -Body @{ username = $uname; password = 'Smoke@12345'; realName = '冒烟绑定账号'; userType = 'STAFF'; status = 1 } -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() }
$uid = (J $r).data.id
Check 'B3 建临时账号' ($r.StatusCode -eq 200 -and $uid) "id=$uid username=$uname"

$r = Req -Path "/api/v1/users/$uid" -Token $tok
$binds = @((J $r).data.orgBindings)
Check 'B4 新账号初始未绑定任何语境' ($binds.Count -eq 0) "orgBindings=$($binds.Count)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $campusId }
$j = J $r
Check 'B5 绑院区语境：PUT roles orgId=院区 → 200 且回显' ($r.StatusCode -eq 200 -and $j.data.orgId -eq $campusId) "HTTP $($r.StatusCode) orgId=$($j.data.orgId) roleIds=$($j.data.roleIds -join ',')"

$r = Req -Path "/api/v1/users/$uid" -Token $tok
$binds = @((J $r).data.orgBindings)
$bindOk = @($binds | Where-Object { $_.orgId -eq $campusId -and $_.orgName -eq $campusName }).Count -eq 1
Check 'B6 单条查询也回带绑定（orgId + 院区名）' ($bindOk) "bindings=$((@($binds | ForEach-Object { "$($_.orgId):$($_.orgName)" }) -join ','))"

$u1 = Login 'DEMO' $uname 'Smoke@12345'
$tok1 = $u1.data.token
$r = Req -Path '/api/v1/beds?page=1&size=200' -Token $tok1
$j = J $r
$rows1 = @($j.data.records)
$onlyCampus = $rows1.Count -gt 0 -and @($rows1 | Where-Object { $_.orgName -ne $campusName }).Count -eq 0
Check 'B7 绑院区后登录：床位只见本院区' ($r.StatusCode -eq 200 -and $onlyCampus -and $j.data.total -eq $campusBeds) "total=$($j.data.total) 期望=$campusBeds 异院区行=$(@($rows1 | Where-Object { $_.orgName -ne $campusName }).Count)"

$r0 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $campusId }
$r1 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId }
Check 'B8 「改绑」＝先清旧语境再授新语境 → 两次 200' ($r0.StatusCode -eq 200 -and $r1.StatusCode -eq 200) "清院区=$($r0.StatusCode) 授机构=$($r1.StatusCode)"
$u2 = Login 'DEMO' $uname 'Smoke@12345'
$r = Req -Path '/api/v1/beds?page=1&size=200' -Token $u2.data.token
$j = J $r
Check 'B9 改绑机构后床位只见该机构' ($r.StatusCode -eq 200 -and $j.data.total -eq $orgBeds) "total=$($j.data.total) 期望=$orgBeds"

$r1 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId }
$r2 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $campusId }
Check 'B10 同一角色可同时绑两个语境（不互相覆盖）' ($r1.StatusCode -eq 200 -and $r2.StatusCode -eq 200) "org=$($r1.StatusCode) campus=$($r2.StatusCode)"
$u3 = Login 'DEMO' $uname 'Smoke@12345'
$j = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $u3.data.token)
Check 'B11 双语境＝两院区并集' ($j.data.total -eq ($orgBeds + $campusBeds)) "total=$($j.data.total) 期望=$($orgBeds + $campusBeds)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $campusId }
Check 'B12 清空院区语境（roleIds=[]）→ 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$u4 = Login 'DEMO' $uname 'Smoke@12345'
$j = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $u4.data.token)
$bindsNow = @((J (Req -Path "/api/v1/users/$uid" -Token $tok)).data.orgBindings)
Check 'B13 清空后只剩机构语境，床位回落' ($j.data.total -eq $orgBeds -and @($bindsNow | Where-Object { $_.orgId -eq $campusId }).Count -eq 0) "total=$($j.data.total) 期望=$orgBeds bindings=$(($bindsNow | ForEach-Object { $_.orgId }) -join ',')"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $orgId }
Check 'B13.5 清空机构语境 → 200（此时一个语境都不剩）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = 0 }
Check 'B14 授租户全局语境（org 0）→ 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$u5 = Login 'DEMO' $uname 'Smoke@12345'
$j = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $u5.data.token)
Check 'B15 只有 org 0 语境（无组织绑定）→ 兼容口径退化为租户级' ($j.data.total -eq $adminTotal) "total=$($j.data.total) 期望=$adminTotal"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = 0 }
Check 'B16 清空全部语境 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$u6 = Login 'DEMO' $uname 'Smoke@12345'
$r = Req -Path '/api/v1/beds?page=1&size=10' -Token $u6.data.token
Check 'B17 无角色登录后读床位 → 40300' ($r.StatusCode -eq 403 -and (J $r).code -eq 40300) "HTTP $($r.StatusCode) code=$((J $r).code)"

# ———————— Part C 写入校验与越界 ————————
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = -1 }
Check 'C1 orgId=-1 → 400' ($r.StatusCode -eq 400 -and (J $r).code -eq 40001) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = 999999 }
Check 'C2 orgId 不存在 → 400「组织不存在」' ($r.StatusCode -eq 400 -and (J $r).message -match '组织不存在') "HTTP $($r.StatusCode) $((J $r).message)"

$floorName = 'SMK_TEST_FLOOR'
Sql "insert into organizations (tenant_id, parent_id, path, name, type, level, status) values (1, $campusId, '/1/$campusId/smkf/', '$floorName', 'FLOOR', 3, 1)" | Out-Null
$floorId = [long](Sql "select id from organizations where tenant_id = 1 and name = '$floorName' and deleted_at is null order by id desc limit 1")
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $floorId }
Check 'C3 绑楼层节点 → 400「只能绑机构或院区」' ($r.StatusCode -eq 400 -and (J $r).message -match '机构（ORG）或院区（CAMPUS）') "HTTP $($r.StatusCode) $((J $r).message)"

$disName = 'SMK_DISABLED_ORG'
Sql "insert into organizations (tenant_id, parent_id, path, name, type, level, status) values (1, null, '/smkdis/', '$disName', 'ORG', 1, 1)" | Out-Null
$disId = [long](Sql "select id from organizations where tenant_id = 1 and name = '$disName' order by id desc limit 1")
Sql "update organizations set status = 0 where id = $disId" | Out-Null
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $disId }
Check 'C4 绑已停用组织 → 400「已停用」' ($r.StatusCode -eq 400 -and (J $r).message -match '已停用') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(999999); orgId = $campusId }
Check 'C5 角色不存在 → 400「角色不属于当前租户或不存在」' ($r.StatusCode -eq 400 -and (J $r).message -match '角色不属于当前租户') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $roleId, $null); orgId = $campusId }
Check 'C6 roleIds 重复 + null → 200（去重）' ($r.StatusCode -eq 200 -and @((J $r).data.roleIds).Count -eq 1) "HTTP $($r.StatusCode) roleIds=$((J $r).data.roleIds -join ',')"
$dupRows = @((J (Req -Path "/api/v1/users/$uid/roles" -Token $tok)).data | Where-Object { $_.org_id -eq $campusId -and $_.id -eq $roleId })
Check 'C7 落库只有一行（同语境同角色不重复）' ($dupRows.Count -eq 1) "行数=$($dupRows.Count)"

$t2 = Login 'T2' 't2admin'
$tokT2 = $t2.data.token
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tokT2 -Body @{ roleIds = @(); orgId = 0 }
Check 'C8 跨租户给别家用户绑 → 404（行级隔离）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# ORG 范围的管理员账号只能绑自己院区
$mgrCode = 'SMK_ORG_MGR_' + (Get-Random -Maximum 99999)
$r = Req -Method POST -Path '/api/v1/roles' -Token $tok -Body @{ code = $mgrCode; name = '冒烟院区账号管理员'; dataScopeType = 'ORG' }
$mgrRoleId = (J $r).data.id
$r = Req -Method PUT -Path "/api/v1/roles/$mgrRoleId/permissions" -Token $tok -Body @{ permissionIds = @($pUser, $pRole, $pBed) }
Check 'C9 建 ORG 范围管理角色（core.user/role + bed）' ($r.StatusCode -eq 200 -and $mgrRoleId) "roleId=$mgrRoleId"

$mgrName = 'smkmgr' + (Get-Random -Maximum 99999)
$r = Req -Method POST -Path '/api/v1/users' -Token $tok -Body @{ username = $mgrName; password = 'Smoke@12345'; realName = '冒烟院区管理员'; userType = 'STAFF'; status = 1 } -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() }
$mgrId = (J $r).data.id
$r = Req -Method PUT -Path "/api/v1/users/$mgrId/roles" -Token $tok -Body @{ roleIds = @($mgrRoleId); orgId = $campusId }
Check 'C10 院区管理员账号绑院区（admin 代绑）→ 200' ($r.StatusCode -eq 200 -and $mgrId) "userId=$mgrId"

$mgr = Login 'DEMO' $mgrName 'Smoke@12345'
$tokMgr = $mgr.data.token
Check 'C11 院区管理员登录带上 core.user.manage' (@($mgr.data.perms) -contains 'core.user.manage') "perms=$(@($mgr.data.perms) -join ',')"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tokMgr -Body @{ roleIds = @($roleId); orgId = $orgId }
Check 'C12 院区管理员给别人绑「范围外的机构」→ 403' ($r.StatusCode -eq 403 -and (J $r).message -match '不在你的数据范围') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tokMgr -Body @{ roleIds = @($roleId); orgId = $campusId }
Check 'C13 院区管理员给自己院区绑 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path '/api/v1/users/org-candidates' -Token $tokMgr
$j = J $r
Check 'C14 院区管理员候选目录只含自己院区（v4.4 起按调用者范围过滤）' ($r.StatusCode -eq 200 -and @($j.data).Count -ge 1 -and @($j.data | Where-Object { $_.id -ne $campusId }).Count -eq 0) "条数=$(@($j.data).Count) ids=$((@($j.data | ForEach-Object { $_.id })) -join ',')"

# ———————— Part C2 跨语境一键改绑（v4.1 POST /users/{id}/roles/move） ————————
# 取舍：目标语境走四道校验（含类型/停用/越界），源语境只校验存在+在自己范围内（它就是要被清掉的，
# 可能已停用或是历史脏数据）；目标语境已有角色不覆盖，取并集。
$binds = @((J (Req -Path "/api/v1/users/$uid" -Token $tok)).data.orgBindings)
Check 'C15 前置：账号当前只在院区语境' ($binds.Count -eq 1 -and $binds[0].orgId -eq $campusId) "bindings=$(($binds | ForEach-Object { $_.orgId }) -join ',')"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $campusId; toOrgId = $orgId; roleIds = @() }
$j = J $r
$movedOk = $r.StatusCode -eq 200 -and $j.data.fromOrgId -eq $campusId -and $j.data.toOrgId -eq $orgId -and @($j.data.movedRoleIds).Count -eq 1 -and $j.data.remainingFromRoles -eq 0
Check 'C16 改绑院区→机构（roleIds 空＝搬全部）→ 200 且回显源/目标/搬走角色' $movedOk "HTTP $($r.StatusCode) moved=$($j.data.movedRoleIds -join ',') 留在源=$($j.data.remainingFromRoles)"

$binds = @((J (Req -Path "/api/v1/users/$uid" -Token $tok)).data.orgBindings)
$dbRows = @((J (Req -Path "/api/v1/users/$uid/roles" -Token $tok)).data | Where-Object { $_.org_id -eq $orgId -and $_.id -eq $roleId })
$srcLeft = @((J (Req -Path "/api/v1/users/$uid/roles" -Token $tok)).data | Where-Object { $_.org_id -eq $campusId })
Check 'C17 改绑后：源语境为空、目标语境有绑定（库内一致）' ($binds.Count -eq 1 -and $binds[0].orgId -eq $orgId -and $srcLeft.Count -eq 0 -and $dbRows.Count -eq 1) "bindings=$(($binds | ForEach-Object { $_.orgId }) -join ',') 源残留=$($srcLeft.Count) 目标行=$($dbRows.Count)"

$u7 = Login 'DEMO' $uname 'Smoke@12345'
$j = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $u7.data.token)
Check 'C18 改绑后登录：床位只见该机构（范围真跟着改了）' ($j.data.total -eq $orgBeds) "total=$($j.data.total) 期望=$orgBeds"

# 铺两个语境：院区只有 roleId，机构有 roleId + mgrRoleId
Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $campusId } | Out-Null
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId }
Check 'C19 铺前置：机构 2 个角色、院区 1 个角色' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = $campusId; roleIds = @($mgrRoleId) }
$j = J $r
$mergeOk = $r.StatusCode -eq 200 -and @($j.data.movedRoleIds).Count -eq 1 -and @($j.data.toOrgRoleIds).Count -eq 2 -and $j.data.remainingFromRoles -eq 1
Check 'C20 只搬子集：目标语境取并集（2 个），源语境留 1 个' $mergeOk "HTTP $($r.StatusCode) toOrgRoleIds=$($j.data.toOrgRoleIds -join ',') 留在源=$($j.data.remainingFromRoles)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $campusId; toOrgId = $orgId; roleIds = @() }
$j = J $r
$allRows = @((J (Req -Path "/api/v1/users/$uid/roles" -Token $tok)).data)
$campusLeft = @($allRows | Where-Object { $_.org_id -eq $campusId })
Check 'C21 全部搬回：院区清空、机构 2 个角色' ($r.StatusCode -eq 200 -and $campusLeft.Count -eq 0 -and @($allRows | Where-Object { $_.org_id -eq $orgId }).Count -eq 2) "HTTP $($r.StatusCode) 院区残留=$($campusLeft.Count)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = $orgId; roleIds = @() }
Check 'C22 源＝目标 → 400「不需要改绑」' ($r.StatusCode -eq 400 -and (J $r).message -match '不需要改绑') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = 0; roleIds = @() }
Check 'C23 目标＝org 0 → 400「改绑只做组织归属迁移」' ($r.StatusCode -eq 400 -and (J $r).message -match '不能是租户全局') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = 0; toOrgId = $campusId; roleIds = @() }
Check 'C24 源＝org 0 → 400「org 0 没有需要搬走的组织归属」' ($r.StatusCode -eq 400 -and (J $r).message -match '不能是 0') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = 999999; toOrgId = $campusId; roleIds = @() }
Check 'C25 源语境不存在 → 400（v4.4 起孤儿源放行，由「无行可搬」兜底）' ($r.StatusCode -eq 400 -and (J $r).message -match '没有任何角色') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $disId; toOrgId = $campusId; roleIds = @() }
Check 'C26 源语境没有任何角色 → 400' ($r.StatusCode -eq 400 -and (J $r).message -match '没有任何角色') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = $campusId; roleIds = @(999999) }
Check 'C27 roleIds 含不在源语境的角色 → 400（提示改用 PUT）' ($r.StatusCode -eq 400 -and (J $r).message -match '不在源语境') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = $floorId; roleIds = @() }
Check 'C28 目标＝楼层节点 → 400「只能绑机构或院区」' ($r.StatusCode -eq 400 -and (J $r).message -match '机构（ORG）或院区（CAMPUS）') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = $disId; roleIds = @() }
Check 'C29 目标＝已停用组织 → 400「已停用」' ($r.StatusCode -eq 400 -and (J $r).message -match '已停用') "HTTP $($r.StatusCode) $((J $r).message)"

$allRows = @((J (Req -Path "/api/v1/users/$uid/roles" -Token $tok)).data)
$srcKeep = @($allRows | Where-Object { $_.org_id -eq $orgId })
Check 'C30 连续 400 后库未动（事务回滚，源语境 2 个角色仍在）' ($srcKeep.Count -eq 2) "源语境行数=$($srcKeep.Count)"

$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tokMgr -Body @{ fromOrgId = $orgId; toOrgId = $campusId; roleIds = @() }
Check 'C31 院区管理员把账号从「范围外机构」搬进来 → 403「源语境不在你的数据范围」' ($r.StatusCode -eq 403 -and (J $r).message -match '源语境不在你的数据范围') "HTTP $($r.StatusCode) $((J $r).message)"

# ———————— Part C3 授权来源与生效期（v4.2 GET /users/{id}/role-grants + PUT 带期） ————————
# 取舍：生效期左闭右开、NULL=该端不限；过期/未来授权既不进权限点，也不扩大数据范围；
# 改绑保留原授权期与来源——换语境不是重新授权。
$nowLocal = Get-Date
$tomorrow9 = $nowLocal.AddDays(1).ToString('yyyy-MM-dd') + ' 09:00'
$tomorrow10 = $nowLocal.AddDays(1).ToString('yyyy-MM-dd') + ' 10:00'
$yesterday17 = $nowLocal.AddDays(-1).ToString('yyyy-MM-dd') + ' 17:00'
$todayStart = $nowLocal.ToString('yyyy-MM-dd') + ' 00:00'

$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$flatOk = $grants.Count -eq 2 -and @($grants | Where-Object {
        $_.state -eq 'ACTIVE' -and $_.grantSource -eq 'MANUAL' -and $null -eq $_.effectiveFrom -and $null -eq $_.effectiveTo -and
        "$($_.grantedAt)" -match '^\d{4}-\d{2}-\d{2} '
    }).Count -eq 2
Check 'C32 明细：org 语境 2 行，来源 MANUAL、无生效期、授予时间有值、状态 ACTIVE' $flatOk "rows=$($grants.Count) state=$(($grants | ForEach-Object { $_.state }) -join ',')"

$dbCreated = Sql "select created_at from user_roles where tenant_id = 1 and user_id = $uid and org_id = $orgId and role_id = $roleId"
$apiCreated = "$(($grants | Where-Object { $_.roleId -eq $roleId -and $_.orgId -eq $orgId }).grantedAt)"
Check 'C33 授予时间直接取库内 created_at（不额外造列）' ($dbCreated.Length -ge 19 -and $dbCreated.Substring(0, 19) -eq $apiCreated) "db=$($dbCreated.Substring(0,19)) api=$apiCreated"

# 铺「一个有效语境 + 一个过期语境」：院区 active、机构 expired，范围应当只算院区
$r1 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $campusId }
$r2 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId; effectiveTo = $yesterday17 }
Check 'C34 PUT 带生效期（机构语境设成昨天结束）→ 200 并回显 effectiveTo（归一成 HH:mm:ss）' ($r1.StatusCode -eq 200 -and $r2.StatusCode -eq 200 -and "$((J $r2).data.effectiveTo)".StartsWith($yesterday17)) "HTTP $($r2.StatusCode) 回显=$((J $r2).data.effectiveTo)"

$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$campusGrant = @($grants | Where-Object { $_.orgId -eq $campusId })
$orgGrant = @($grants | Where-Object { $_.orgId -eq $orgId })
$orgTo = "$($orgGrant[0].effectiveTo)"
Check 'C35 明细区分 ACTIVE 与 EXPIRED，过期行带 effectiveTo' ($campusGrant.Count -eq 1 -and $campusGrant[0].state -eq 'ACTIVE' -and $orgGrant.Count -eq 1 -and $orgGrant[0].state -eq 'EXPIRED' -and $orgTo.Length -ge 16 -and $orgTo.Substring(0, 16) -eq $yesterday17) "campus=$($campusGrant[0].state) org=$($orgGrant[0].state) to=$orgTo"

$uE = Login 'DEMO' $uname 'Smoke@12345'
Check 'C36 过期授权不进权限点：账号仍有院区有效授权，登录后 perms 含 data.bed.manage' (@($uE.data.perms) -contains 'data.bed.manage') "perms=$(@($uE.data.perms) -join ',')"

$j = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $uE.data.token)
Check 'C37 过期授权不扩大数据范围（床位仍是院区数，不是院区+机构）' ($j.data.total -eq $campusBeds) "total=$($j.data.total) 期望=$campusBeds"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId; effectiveFrom = $tomorrow9 }
Check 'C38 PUT 带未来生效期（机构语境明天 09:00 起）→ 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$orgGrant = @($grants | Where-Object { $_.orgId -eq $orgId })
$orgFrom = "$($orgGrant[0].effectiveFrom)"
Check 'C39 未来生效的授权状态是 FUTURE（不是 ACTIVE）' ($orgGrant.Count -eq 1 -and $orgGrant[0].state -eq 'FUTURE' -and $orgFrom.Length -ge 16 -and $orgFrom.Substring(0, 16) -eq $tomorrow9) "state=$($orgGrant[0].state) from=$orgFrom"

$uF = Login 'DEMO' $uname 'Smoke@12345'
$j = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $uF.data.token)
Check 'C40 未来授权同样不扩大范围（床位仍是院区数）' ($j.data.total -eq $campusBeds) "total=$($j.data.total) 期望=$campusBeds"

# 两条都过期：permission 侧与范围侧同时为零，登录本身仍成功
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $campusId; effectiveTo = $yesterday17 }
$r2 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId; effectiveTo = $yesterday17 }
Check 'C41 把两个语境都设成过期 → 两次 200' ($r.StatusCode -eq 200 -and $r2.StatusCode -eq 200) "campus=$($r.StatusCode) org=$($r2.StatusCode)"
$uG = Login 'DEMO' $uname 'Smoke@12345'
Check 'C42 授权全部过期：登录成功但 perms 为空（停了权限而不是放大范围）' ($uG.data.perms.Count -eq 0) "perms=$(@($uG.data.perms).Count)"
$r = Req -Path '/api/v1/beds?page=1&size=10' -Token $uG.data.token
Check 'C43 全过期后读床位 → 40300（无权限点，拦截在读之前）' ($r.StatusCode -eq 403 -and (J $r).code -eq 40300) "HTTP $($r.StatusCode) code=$((J $r).code)"
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'C44 明细里两行都是 EXPIRED（授权行仍在，只是不在生效期）' (@($grants | Where-Object { $_.state -eq 'EXPIRED' }).Count -eq 2) "state=$(($grants | ForEach-Object { $_.state }) -join ',')"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId; effectiveFrom = '2026-99-99 99:99' }
Check 'C45 effectiveFrom 格式非法 → 400（提示可接受的格式）' ($r.StatusCode -eq 400 -and (J $r).message -match 'yyyy-MM-dd HH:mm') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId; effectiveFrom = $tomorrow10; effectiveTo = $tomorrow9 }
Check 'C46 生效期开始晚于结束 → 400「必须早于结束」' ($r.StatusCode -eq 400 -and (J $r).message -match '必须早于结束') "HTTP $($r.StatusCode) $((J $r).message)"

# 改绑要保留授权期与来源：换语境不是重新授权
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $orgId; effectiveFrom = $todayStart }
Check 'C47 铺设：机构语境带「今天 00:00 起」→ ACTIVE' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $campusId } | Out-Null
$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $orgId; toOrgId = $campusId; roleIds = @() }
$moved = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data | Where-Object { $_.orgId -eq $campusId })
$movedFrom = "$($moved[0].effectiveFrom)"
Check 'C48 改绑保留生效期（搬过去仍是「今天 00:00 起」，没被重置成长期）' ($r.StatusCode -eq 200 -and $moved.Count -eq 1 -and $movedFrom.Length -ge 16 -and $movedFrom.Substring(0, 16) -eq $todayStart) "HTTP $($r.StatusCode) from=$movedFrom"

Sql "update user_roles set grant_source = 'SYNC' where tenant_id = 1 and user_id = $uid and org_id = $campusId and role_id = $roleId" | Out-Null
$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $campusId; toOrgId = $orgId; roleIds = @() }
$moved = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data | Where-Object { $_.orgId -eq $orgId })
Check 'C49 改绑保留授权来源（SYNC 跟着搬，不被打回 MANUAL）' ($r.StatusCode -eq 200 -and $moved.Count -eq 1 -and $moved[0].grantSource -eq 'SYNC') "HTTP $($r.StatusCode) source=$($moved[0].grantSource)"

# 收尾：恢复 org = roleId + mgrRoleId、无生效期（Part D 删账号前的前提）
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId }
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'C50 收尾：org 语境恢复 2 行、无生效期、状态 ACTIVE' ($r.StatusCode -eq 200 -and $grants.Count -eq 2 -and @($grants | Where-Object { $_.state -eq 'ACTIVE' -and $null -eq $_.effectiveFrom -and $null -eq $_.effectiveTo }).Count -eq 2) "HTTP $($r.StatusCode) rows=$($grants.Count)"

# ———— C51–C54：生效期写法边界（v4.3 弹窗可编辑后，输入框会送 ISO 与带秒两种写法） ————
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId; effectiveFrom = '2026-12-28T09:00:00' }
$j = J $r
Check 'C51 ISO 写法（带 T）可解析，回显归一为 yyyy-MM-dd HH:mm:ss' ($r.StatusCode -eq 200 -and "$($j.data.effectiveFrom)" -like '2026-12-28 09:00:00*') "HTTP $($r.StatusCode) from=$($j.data.effectiveFrom)"

# v5.61 修正：区间改用「昨天 00:00:00 → 明天 00:00:00」相对值。原来写死 12-27/12-28，
# 跑到 12-28 之后 effectiveTo 已经过去，两条授权行变 EXPIRED → 断言必红（功能其实正常）。
$c52From = $nowLocal.AddDays(-1).ToString('yyyy-MM-dd') + ' 00:00:00'
$c52To = $nowLocal.AddDays(1).ToString('yyyy-MM-dd') + ' 00:00:00'
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId; effectiveFrom = $c52From; effectiveTo = $c52To }
$j = J $r
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'C52 带秒的完整区间可解析，明细为 ACTIVE 且两端回显带秒' ($r.StatusCode -eq 200 -and "$($j.data.effectiveFrom)" -like "$c52From*" -and "$($j.data.effectiveTo)" -like "$c52To*" -and @($grants | Where-Object { $_.state -eq 'ACTIVE' }).Count -eq 2) "HTTP $($r.StatusCode) from=$($j.data.effectiveFrom) to=$($j.data.effectiveTo) rows=$($grants.Count)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId; effectiveFrom = '2026-12-27 00:00' }
$j = J $r
Check 'C53 只给开始、不带结束：结束回显为空（该端不限）' ($r.StatusCode -eq 200 -and $null -eq $j.data.effectiveTo -and "$($j.data.effectiveFrom)" -like '2026-12-27 00:00*') "HTTP $($r.StatusCode) to=$($j.data.effectiveTo)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId }
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'C54 收尾：恢复无生效期（2 行 ACTIVE 且两端空）' ($r.StatusCode -eq 200 -and $grants.Count -eq 2 -and @($grants | Where-Object { $null -eq $_.effectiveFrom -and $null -eq $_.effectiveTo }).Count -eq 2) "HTTP $($r.StatusCode) rows=$($grants.Count)"

# ———— C55–C66：语境按范围过滤 + 死语境可清可搬（v4.4） ————
# 取舍：目录按调用者范围过滤（写入仍 403 兜底）；组织被删/停用后，账号上的授权行会被永久钉住——
# 清空走「可清」（允许死语境，但必须确实绑过、活语境仍校验范围），改绑的源语境允许孤儿。
$r = Req -Path '/api/v1/users/org-candidates' -Token $tokMgr
$j = J $r
Check 'C55 院区管理员目录只剩本院区（范围过滤，不是全租户可见）' ($r.StatusCode -eq 200 -and @($j.data).Count -ge 1 -and @($j.data | Where-Object { $_.id -ne $campusId }).Count -eq 0) "ids=$((@($j.data | ForEach-Object { $_.id })) -join ',') 期望=#$campusId"

$r = Req -Path "/api/v1/users/org-candidates?userId=$uid" -Token $tok
$j = J $r
$boundHit = @($j.data | Where-Object { $_.id -eq $orgId })
Check 'C56 带 userId 的目录给已绑语境打 bound=true' ($r.StatusCode -eq 200 -and $boundHit.Count -eq 1 -and $boundHit[0].bound -eq $true -and $boundHit[0].state -eq 'ACTIVE') "status=$($r.StatusCode) bound=$($boundHit[0].bound) state=$($boundHit[0].state)"

$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'C57 基线明细两行 orgState=ACTIVE（活语境不产生状态噪声）' (@($grants | Where-Object { $_.orgState -eq 'ACTIVE' }).Count -eq 2) "orgState=$(($grants | ForEach-Object { "$($_.orgId):$($_.orgState)" }) -join ',')"

# 死语境 1：先授（此时组织活着），再把组织逻辑删除
$deadName = 'SMK_DEAD_CAMPUS'
Sql "insert into organizations (tenant_id, parent_id, path, name, type, level, status) values (1, $campusId, '/1/$campusId/smkdead/', '$deadName', 'CAMPUS', 2, 1)" | Out-Null
$deadId = [long](Sql "select id from organizations where tenant_id = 1 and name = '$deadName' and deleted_at is null order by id desc limit 1")
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $deadId }
Check 'C58 铺设：往临时院区授 1 个角色 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) orgId=#$deadId"
Sql "update organizations set deleted_at = now(3) where id = $deadId" | Out-Null
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$deadGrant = @($grants | Where-Object { $_.orgId -eq $deadId })
Check 'C59 组织被删后明细仍显示该行，orgState=DELETED 且名字留着（运营才认得出）' ($deadGrant.Count -eq 1 -and $deadGrant[0].orgState -eq 'DELETED' -and "$($deadGrant[0].orgName)" -eq $deadName) "rows=$($deadGrant.Count) state=$($deadGrant[0].orgState) name=$($deadGrant[0].orgName)"

$j = J (Req -Path "/api/v1/users/org-candidates?userId=$uid" -Token $tok)
$orphanHit = @($j.data | Where-Object { $_.id -eq $deadId })
Check 'C60 目录把孤儿语境塞回来（否则永远选不中也清不掉）' ($orphanHit.Count -eq 1 -and $orphanHit[0].orphan -eq $true -and $orphanHit[0].state -eq 'DELETED' -and $orphanHit[0].bound -eq $true) "hit=$($orphanHit.Count) orphan=$($orphanHit[0].orphan) state=$($orphanHit[0].state)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $deadId }
Check 'C61 往已删语境里**加角色**仍 400（豁免只覆盖清空）' ($r.StatusCode -eq 400 -and (J $r).message -match '组织不存在或已删除') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $deadId }
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'C62 清空已删语境 → 200（v4.3 时这里必 400，死语境被永久钉住）' ($r.StatusCode -eq 200 -and @($grants | Where-Object { $_.orgId -eq $deadId }).Count -eq 0) "HTTP $($r.StatusCode) 残留=$(@($grants | Where-Object { $_.orgId -eq $deadId }).Count)"

$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $deadId }
Check 'C63 再清一次空语境 → 400「没有任何授权行」' ($r.StatusCode -eq 400 -and (J $r).message -match '没有任何授权行') "HTTP $($r.StatusCode) $((J $r).message)"

# 停用语境：组织还在（status=0），名字/范围都正常，只是不能再往里授
$stopName = 'SMK_STOPPED_CAMPUS'
Sql "insert into organizations (tenant_id, parent_id, path, name, type, level, status) values (1, $campusId, '/1/$campusId/smkstop/', '$stopName', 'CAMPUS', 2, 1)" | Out-Null
$stopId = [long](Sql "select id from organizations where tenant_id = 1 and name = '$stopName' and deleted_at is null order by id desc limit 1")
Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $stopId } | Out-Null
Sql "update organizations set status = 0 where id = $stopId" | Out-Null
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$stopGrant = @($grants | Where-Object { $_.orgId -eq $stopId })
Check 'C64 组织停用后明细 orgState=STOPPED（与 DELETED 分开表达）' ($stopGrant.Count -eq 1 -and $stopGrant[0].orgState -eq 'STOPPED') "state=$($stopGrant[0].orgState)"
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $stopId }
Check 'C65 清空停用语境 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# 改绑搬走孤儿：组织删了也允许搬（目标仍走四道）
$dead2Name = 'SMK_DEAD_CAMPUS2'
Sql "insert into organizations (tenant_id, parent_id, path, name, type, level, status) values (1, $campusId, '/1/$campusId/smkdead2/', '$dead2Name', 'CAMPUS', 2, 1)" | Out-Null
$dead2Id = [long](Sql "select id from organizations where tenant_id = 1 and name = '$dead2Name' and deleted_at is null order by id desc limit 1")
Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId); orgId = $dead2Id } | Out-Null
Sql "update organizations set deleted_at = now(3) where id = $dead2Id" | Out-Null
$r = Req -Method POST -Path "/api/v1/users/$uid/roles/move" -Token $tok -Body @{ fromOrgId = $dead2Id; toOrgId = $campusId; roleIds = @() }
$j = J $r
$campusAfter = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data | Where-Object { $_.orgId -eq $campusId -and $_.roleId -eq $roleId })
Check 'C66 改绑从已删语境搬走 → 200（v4.1 时这里必 400，孤儿既搬不走也清不掉）' ($r.StatusCode -eq 200 -and @($j.data.movedRoleIds).Count -eq 1 -and $campusAfter.Count -eq 1) "HTTP $($r.StatusCode) moved=$($j.data.movedRoleIds -join ',') campusRows=$($campusAfter.Count)"

# 收尾：清掉院区语境的临时行、恢复 org 2 角色（Part D 的前提）
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $campusId }
$r2 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @($roleId, $mgrRoleId); orgId = $orgId }
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$tmpLeft = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data | Where-Object { $_.orgId -in @($deadId, $stopId, $dead2Id) })
Check 'C67 收尾：临时语境行清零、org 语境恢复 2 行' ($r.StatusCode -eq 200 -and $r2.StatusCode -eq 200 -and $grants.Count -eq 2 -and $tmpLeft.Count -eq 0) "HTTP $($r.StatusCode)/$($r2.StatusCode) rows=$($grants.Count) tmpLeft=$($tmpLeft.Count)"

# ———— C68–C80：单条授权改期（v5.0 PATCH /users/{id}/role-grants/{grantId}） ————
# 取舍：改期只动 user_roles.id 指的那一行，不重写整个语境；校验区间时「没给的那一端」取库里现值参与比较，
# 免得「开始 2027-01 + 现存结束 2026-12」被放行成一条一刻都不生效的授权；回显一律归一成 yyyy-MM-dd HH:mm:ss。
$staff1 = Login 'DEMO' 'staff1'
$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$grantIds = @($grants | ForEach-Object { $_.grantId })
$idOk = $grants.Count -eq 2 -and @($grantIds | Where-Object { $null -eq $_ -or [long]$_ -le 0 }).Count -eq 0 -and
    @($grantIds | Select-Object -Unique).Count -eq 2
Check 'C68 明细每行都带 grantId（两行互不相同，才能「只改这一条」）' $idOk "grantIds=$($grantIds -join ',')"

$gRole = @($grants | Where-Object { $_.roleId -eq $roleId })[0]
$gMgr = @($grants | Where-Object { $_.roleId -eq $mgrRoleId })[0]
$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tok -Body @{ effectiveTo = $yesterday17 }
$j = J $r
Check 'C69 单条改期（只设结束=昨天）→ 200，状态 EXPIRED，回显归一成 HH:mm:ss' ($r.StatusCode -eq 200 -and $j.data.state -eq 'EXPIRED' -and ("$($j.data.effectiveTo)" -like "$yesterday17*") -and $null -eq $j.data.effectiveFrom) "HTTP $($r.StatusCode) state=$($j.data.state) to=$($j.data.effectiveTo)"

$grants = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
$gMgrAfter = @($grants | Where-Object { $_.roleId -eq $mgrRoleId })[0]
Check 'C70 同语境的另一行完全没动（仍 ACTIVE、仍无生效期）' ($gMgrAfter.state -eq 'ACTIVE' -and $null -eq $gMgrAfter.effectiveFrom -and $null -eq $gMgrAfter.effectiveTo) "state=$($gMgrAfter.state) from=$($gMgrAfter.effectiveFrom) to=$($gMgrAfter.effectiveTo)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tok -Body @{ effectiveFrom = $tomorrow9; effectiveTo = '' }
$j = J $r
Check 'C71 再改同一条（开始=明天 09:00、结束清空）→ FUTURE，且结束回显为空' ($r.StatusCode -eq 200 -and $j.data.state -eq 'FUTURE' -and ("$($j.data.effectiveFrom)" -like "$tomorrow9*") -and $null -eq $j.data.effectiveTo) "HTTP $($r.StatusCode) state=$($j.data.state) from=$($j.data.effectiveFrom) to=$($j.data.effectiveTo)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tok -Body @{ effectiveTo = $tomorrow10 }
$j = J $r
Check 'C71b 只给结束（不传开始）→ 开始保留原值不被清掉，状态 FUTURE' ($r.StatusCode -eq 200 -and $j.data.state -eq 'FUTURE' -and ("$($j.data.effectiveFrom)" -like "$tomorrow9*") -and ("$($j.data.effectiveTo)" -like "$tomorrow10*")) "HTTP $($r.StatusCode) state=$($j.data.state) from=$($j.data.effectiveFrom) to=$($j.data.effectiveTo)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tok -Body @{ effectiveFrom = $tomorrow9; effectiveTo = $yesterday17 }
Check 'C72 一次给两端且自相矛盾（明天开始 + 昨天结束）→ 400「必须早于结束」' ($r.StatusCode -eq 400 -and (J $r).message -match '必须早于结束') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tok -Body @{ effectiveFrom = '2026-99-99 99:99' }
Check 'C73 格式非法 → 400（提示可接受格式）' ($r.StatusCode -eq 400 -and (J $r).message -match 'yyyy-MM-dd HH:mm') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/999999" -Token $tok -Body @{ effectiveFrom = '' }
Check 'C74 grantId 不存在 → 404 + 40400' ($r.StatusCode -eq 404 -and (J $r).code -eq 40400) "HTTP $($r.StatusCode) code=$((J $r).code) $((J $r).message)"

$mgrGrants = @((J (Req -Path "/api/v1/users/$mgrId/role-grants" -Token $tok)).data)
$mgrGrantId = @($mgrGrants | ForEach-Object { $_.grantId })[0]
$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$mgrGrantId" -Token $tok -Body @{ effectiveFrom = '' }
Check 'C75 拿别人的 grantId 打这个账号 → 404（不给出探测面）' ($r.StatusCode -eq 404 -and (J $r).code -eq 40400) "HTTP $($r.StatusCode) grantId=$mgrGrantId"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tokMgr -Body @{ effectiveFrom = '' }
Check 'C76 院区管理员改「机构语境」的授权期 → 403（跨范围）' ($r.StatusCode -eq 403 -and (J $r).message -match '不在你的数据范围') "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $staff1.data.token -Body @{ effectiveFrom = '' }
Check 'C77 护理员（无 core.user.manage）改期 → 40300' ($r.StatusCode -eq 403 -and (J $r).code -eq 40300) "HTTP $($r.StatusCode) code=$((J $r).code)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Body @{ effectiveFrom = '' }
Check 'C78 无 token 改期 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Method PATCH -Path "/api/v1/users/$uid/role-grants/$($gRole.grantId)" -Token $tok -Body @{ effectiveFrom = ''; effectiveTo = '' }
$j = J $r
Check 'C79 两端都清空 → ACTIVE，恢复到「立即生效 · 长期有效」' ($r.StatusCode -eq 200 -and $j.data.state -eq 'ACTIVE' -and $null -eq $j.data.effectiveFrom -and $null -eq $j.data.effectiveTo) "HTTP $($r.StatusCode) state=$($j.data.state)"

$auditRows = Sql "select count(*) from audit_logs where tenant_id = 1 and action = 'user.role.grant.period' and result = 'SUCCESS' and resource_id is not null"
$grantsAudit = Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $uid and (effective_from is not null or effective_to is not null)"
Check 'C80 每次改期都落审计（user.role.grant.period + 对象 id），库里无残留生效期' (([int]$auditRows -ge 3) -and ([int]$grantsAudit -eq 0)) "audit=$auditRows 残留期行=$grantsAudit"

# ———— C81–C84：grant_source 历史回填（v5.0 V8 迁移，幂等） ————
# 判据故意保守：MANUAL + org 0 + 角色 ORG_ADMIN + 本租户最早用户 + 授权与用户创建时间差 ≤ 2 秒。
$v8Path = Join-Path $PSScriptRoot '..\db\migration\V8__l1d_grant_source_backfill.sql'
$v8Raw = Get-Content -LiteralPath $v8Path -Encoding UTF8 -Raw
$v8Sql = (@($v8Raw -split "`n" | Where-Object { $_.Trim() -and -not $_.Trim().StartsWith('--') }) -join "`n").Trim()
$v8StmtCount = @(($v8Sql -split ';') | Where-Object { $_.Trim() }).Count
Check 'C81 迁移 V8 可读且只有一条 UPDATE（注释外单语句）' ($v8StmtCount -eq 1 -and $v8Sql -match '^UPDATE user_roles') "语句数=$v8StmtCount"

$tFillA = 999001
$tFillB = 999002
Sql "delete from user_roles where tenant_id in ($tFillA, $tFillB); delete from roles where tenant_id in ($tFillA, $tFillB); delete from users where tenant_id in ($tFillA, $tFillB)" | Out-Null
Sql ("insert into roles (tenant_id, code, name, data_scope_type, status) values " +
    "($tFillA, 'ORG_ADMIN', '填充用管理员', 'ALL', 1), ($tFillA, 'OTHER_ROLE', '填充用其它角色', 'SELF', 1), ($tFillB, 'ORG_ADMIN', '填充用管理员B', 'ALL', 1)") | Out-Null
$fillRoleA = [long](Sql "select id from roles where tenant_id = $tFillA and code = 'ORG_ADMIN'")
$fillRoleOther = [long](Sql "select id from roles where tenant_id = $tFillA and code = 'OTHER_ROLE'")
$fillRoleB = [long](Sql "select id from roles where tenant_id = $tFillB and code = 'ORG_ADMIN'")
Sql ("insert into users (tenant_id, username, password_hash, real_name, user_type, status, created_at) values " +
    "($tFillA, 'fill_first', 'x', '填充最早用户', 'STAFF', 1, '2026-01-01 10:00:00'), " +
    "($tFillA, 'fill_second', 'x', '填充后建用户', 'STAFF', 1, '2026-01-01 11:00:00'), " +
    "($tFillB, 'fill_late', 'x', '填充晚授权用户', 'STAFF', 1, '2026-01-02 10:00:00')") | Out-Null
$fillFirst = [long](Sql "select id from users where tenant_id = $tFillA and username = 'fill_first'")
$fillSecond = [long](Sql "select id from users where tenant_id = $tFillA and username = 'fill_second'")
$fillLate = [long](Sql "select id from users where tenant_id = $tFillB and username = 'fill_late'")
# a：最早用户 + ORG_ADMIN + 同秒 → 应回填；b：同秒但不是 ORG_ADMIN → 不回填；c：ORG_ADMIN 但非最早用户 → 不回填
Sql ("insert into user_roles (tenant_id, user_id, role_id, org_id, grant_source, created_at) values " +
    "($tFillA, $fillFirst, $fillRoleA, 0, 'MANUAL', '2026-01-01 10:00:00'), " +
    "($tFillA, $fillFirst, $fillRoleOther, 0, 'MANUAL', '2026-01-01 10:00:00'), " +
    "($tFillA, $fillSecond, $fillRoleA, 0, 'MANUAL', '2026-01-01 11:00:00'), " +
    "($tFillB, $fillLate, $fillRoleB, 0, 'MANUAL', '2026-01-02 10:05:00')") | Out-Null

$kyBefore = Sql "select group_concat(grant_source, ':', c order by grant_source) from (select grant_source, count(*) c from user_roles where tenant_id = 1 group by grant_source) x"
Sql $v8Sql | Out-Null
$fillA1 = Sql "select grant_source from user_roles where tenant_id = $tFillA and user_id = $fillFirst and role_id = $fillRoleA"
$fillB1 = Sql "select grant_source from user_roles where tenant_id = $tFillA and user_id = $fillFirst and role_id = $fillRoleOther"
$fillC1 = Sql "select grant_source from user_roles where tenant_id = $tFillA and user_id = $fillSecond and role_id = $fillRoleA"
$fillD1 = Sql "select grant_source from user_roles where tenant_id = $tFillB and user_id = $fillLate and role_id = $fillRoleB"
Check 'C82 回填只改「可证的开通产物」：同秒+最早+ORG_ADMIN 变 PROVISION，另三种保持 MANUAL' ($fillA1 -eq 'PROVISION' -and $fillB1 -eq 'MANUAL' -and $fillC1 -eq 'MANUAL' -and $fillD1 -eq 'MANUAL') "a=$fillA1 b=$fillB1 c=$fillC1 d=$fillD1"

Sql $v8Sql | Out-Null
$fillA2 = Sql "select grant_source from user_roles where tenant_id = $tFillA and user_id = $fillFirst and role_id = $fillRoleA"
$fillD2 = Sql "select grant_source from user_roles where tenant_id = $tFillB and user_id = $fillLate and role_id = $fillRoleB"
$kyAfter = Sql "select group_concat(grant_source, ':', c order by grant_source) from (select grant_source, count(*) c from user_roles where tenant_id = 1 group by grant_source) x"
Check 'C83 再跑一次完全不变（幂等），真实租户的分布也没被碰' ($fillA2 -eq 'PROVISION' -and $fillD2 -eq 'MANUAL' -and $kyBefore -eq $kyAfter) "a=$fillA2 d=$fillD2 ky=$kyBefore→$kyAfter"

Sql "delete from user_roles where tenant_id in ($tFillA, $tFillB); delete from roles where tenant_id in ($tFillA, $tFillB); delete from users where tenant_id in ($tFillA, $tFillB)" | Out-Null
$fillLeft = Sql "select (select count(*) from user_roles where tenant_id in ($tFillA, $tFillB)) + (select count(*) from roles where tenant_id in ($tFillA, $tFillB)) + (select count(*) from users where tenant_id in ($tFillA, $tFillB))"
Check 'C84 收尾：临时填充数据清零' ([int]$fillLeft -eq 0) "残留=$fillLeft"

# ———— C85–C93：授权到期台账（v5.1 GET /users/role-grants/expiring） ————
# 设计选择：到期不是「定时写库清扫」，而是状态派生 + 只读台账。所以这里的核心断言是
# 「看得见（已过期/即将到期分得清）」+「不动手（调用前后库里的到期值一个都没改）」。
$r = Req -Path '/api/v1/users/role-grants/expiring?days=7' -Token $tok
$j = J $r
$countOk = ($j.data.total -eq ($j.data.expiredCount + $j.data.expiringCount + $j.data.futureCount))
Check 'C85 台账可读：days=7、三档计数自洽（已过期+即将到期+未开始=total）' (($r.StatusCode -eq 200) -and ($j.data.days -eq 7) -and [bool]$j.data.now -and [bool]$j.data.windowEnd -and $countOk) "HTTP $($r.StatusCode) days=$($j.data.days) total=$($j.data.total) 明细=$($j.data.expiredCount)/$($j.data.expiringCount)/$($j.data.futureCount)"
Check 'C86 台账 note 明说「只读、一行都不替你清」' (($j.data.note -like '*只读*') -and ($j.data.note -like '*一行都不会替你清*')) "note=$($j.data.note)"

$r = Req -Path '/api/v1/users/role-grants/expiring' -Token $tok
Check 'C87 不传 days → 默认 7 天（前端不改参数也不会查成 0 天）' (($r.StatusCode -eq 200) -and ((J $r).data.days -eq 7)) "days=$((J $r).data.days)"
$r = Req -Path '/api/v1/users/role-grants/expiring?days=-5' -Token $tok
Check 'C88 days 负数夹到 0（不是 400，也不回退成 -5）' (($r.StatusCode -eq 200) -and ((J $r).data.days -eq 0)) "days=$((J $r).data.days)"
$r = Req -Path '/api/v1/users/role-grants/expiring?days=9999' -Token $tok
Check 'C89 days 过大夹到 365（防止一次扫十年）' (($r.StatusCode -eq 200) -and ((J $r).data.days -eq 365)) "days=$((J $r).data.days)"

$r = Req -Path '/api/v1/users/role-grants/expiring?days=7' -Token $staff1.data.token
Check 'C90 护理员（无 core.user.manage）查台账 → 40300' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"
$r = Req -Path '/api/v1/users/role-grants/expiring?days=7'
Check 'C91 无 token 查台账 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

# 造两条不同档的到期行（同一冒烟账号的 org 语境两行），跨「已过期」与「5 天后到期」
Sql "update user_roles set effective_to = date_sub(now(3), interval 2 day) where id = $($gRole.grantId)" | Out-Null
Sql "update user_roles set effective_to = date_add(now(3), interval 5 day) where id = $($gMgr.grantId)" | Out-Null
$peBefore = Sql "select group_concat(id, ':', ifnull(effective_to, 'NULL') order by id) from user_roles where tenant_id = 1 and user_id = $uid"
$r = Req -Path '/api/v1/users/role-grants/expiring?days=7' -Token $tok
$j = J $r
$expRow = @($j.data.grants | Where-Object { $_.grantId -eq $gRole.grantId })
$soonRow = @($j.data.grants | Where-Object { $_.grantId -eq $gMgr.grantId })
Check 'C92 已过期行出现在台账里，state=EXPIRED、daysLeft 为负' (($expRow.Count -eq 1) -and ($expRow[0].state -eq 'EXPIRED') -and ([int]$expRow[0].daysLeft -lt 0) -and ($j.data.expiredCount -ge 1)) "state=$($expRow[0].state) daysLeft=$($expRow[0].daysLeft) expired=$($j.data.expiredCount)"
Check 'C93 5 天后到期行标 ACTIVE、daysLeft 在 1–5 之间（未到期的和已过期的分得清）' (($soonRow.Count -eq 1) -and ($soonRow[0].state -eq 'ACTIVE') -and ([int]$soonRow[0].daysLeft -ge 0) -and ([int]$soonRow[0].daysLeft -le 5) -and ($j.data.expiringCount -ge 1)) "state=$($soonRow[0].state) daysLeft=$($soonRow[0].daysLeft) expiring=$($j.data.expiringCount)"
$peAfter = Sql "select group_concat(id, ':', ifnull(effective_to, 'NULL') order by id) from user_roles where tenant_id = 1 and user_id = $uid"
Check 'C94 台账只读：查一次库里的到期值一个都没变（不代运营清人）' ($peBefore -eq $peAfter) "before=$peBefore after=$peAfter"

# 收尾立刻清回：后面的 Part D 依赖「该账号无生效期」这一前提
Sql "update user_roles set effective_to = null where id in ($($gRole.grantId), $($gMgr.grantId))" | Out-Null
$peLeft = Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $uid and effective_to is not null"
Check 'C95 收尾：造的到期期已清回 NULL（不留残值给后续组）' ([int]$peLeft -eq 0) "残留=$peLeft"

# ———— C96–C109：权限点即时生效 + 强踢（v5.2：权限点请求时现算、token 版本链） ————
# 为什么这批必须存在：v5.0/v5.1 的 toast 里写着「（重新登录后生效）」——而「重新登录」运营既控制不了、
# 也无从判断到底生没生效。这里断言三件事：加了权立刻能用、撤了权立刻不能用、改成未来立刻没权限。
# 全部用**同一个 token**（不重登）来证明，否则「重新登录才生效」也能通过。
$staffPerm = Login 'DEMO' 'staff1'
$staffTok = $staffPerm.data.token
$staffId = [int]$staffPerm.data.userId
$roleList = @((J (Req -Path '/api/v1/roles' -Token $tok)).data)
$careStaffRoleId = [int](@($roleList | Where-Object { $_.code -eq 'CARE_STAFF' })[0].id)
$orgAdminRoleId = [int](@($roleList | Where-Object { $_.code -eq 'ORG_ADMIN' })[0].id)
$c96care = (Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffTok).StatusCode
$c96users = (Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok).StatusCode
Check 'C96 基线：护理员本人能看自己的任务（有 data.care.execute）、但打不开账号管理（无 core.user.manage）' ($c96care -eq 200 -and $c96users -eq 403) "care-tasks=$c96care / users=$c96users"

$r = Req -Method PUT -Path "/api/v1/users/$staffId/roles" -Token $tok -Body @{ roleIds = @($careStaffRoleId, $orgAdminRoleId); orgId = 1 }
Check 'C97 给护理员在 org 1 语境加机构管理员（覆盖式写入，保留原护理员角色）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok
Check 'C98 ★同一个 token 立刻能打开账号管理（授权即生效，不用重登）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)（若为 403 说明还在用 token 里的旧权限快照）"
$rows2 = @((J (Req -Path "/api/v1/users/$staffId/role-grants" -Token $tok)).data)
$org1Rows = @($rows2 | Where-Object { $_.orgId -eq 1 })
Check 'C99 明细里 org 1 语境有 2 行（护理员 + 机构管理员）' ($org1Rows.Count -eq 2) "org1 行数=$($org1Rows.Count)"

$r = Req -Method PUT -Path "/api/v1/users/$staffId/roles" -Token $tok -Body @{ roleIds = @($careStaffRoleId); orgId = 1 }
Check 'C100 撤掉机构管理员（还原成只有护理员）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok
Check 'C101 ★同一个 token 立刻失去账号管理权限（40300，不是等他重登）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"

$grantId = [int](@((J (Req -Path "/api/v1/users/$staffId/role-grants" -Token $tok)).data | Where-Object { $_.roleCode -eq 'CARE_STAFF' })[0].grantId)
$r = Req -Method PATCH -Path "/api/v1/users/$staffId/role-grants/$grantId" -Token $tok -Body @{ effectiveFrom = '2027-01-01 09:00'; effectiveTo = '' }
$j = J $r
Check 'C102 把这条授权改成「2027 年才生效」（state=FUTURE）' (($r.StatusCode -eq 200) -and ($j.data.state -eq 'FUTURE')) "HTTP $($r.StatusCode) state=$($j.data.state) grantId=$grantId"
$r = Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffTok
Check 'C103 ★同一个 token 立刻办不了工（40300：生效期一变、权限立刻收走）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"

$r = Req -Method PATCH -Path "/api/v1/users/$staffId/role-grants/$grantId" -Token $tok -Body @{ effectiveFrom = ''; effectiveTo = '' }
Check 'C104 清回「立即生效·长期有效」（state=ACTIVE）' (($r.StatusCode -eq 200) -and ((J $r).data.state -eq 'ACTIVE')) "HTTP $($r.StatusCode) state=$((J $r).data.state)"
$r = Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffTok
Check 'C105 ★同一个 token 立刻恢复办工（改回来也即时生效）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# 角色权限改动也要即时传给「持有这个角色的人」：临时把 ORG_ADMIN 的 core.user.manage 摘掉，
# 用 admin 自己的 token 打 /users 立刻 40300；再原样恢复。
$orgAdminPermIds = @((J (Req -Path "/api/v1/roles/$orgAdminRoleId/permissions" -Token $tok)).data | ForEach-Object { [int]$_.id })
$userManagePermId = [int](@((J (Req -Path '/api/v1/permissions' -Token $tok)).data | Where-Object { $_.code -eq 'core.user.manage' })[0].id)
$without = @($orgAdminPermIds | Where-Object { $_ -ne $userManagePermId })
$r = Req -Method PUT -Path "/api/v1/roles/$orgAdminRoleId/permissions" -Token $tok -Body @{ permissionIds = $without }
Check 'C106 摘掉 ORG_ADMIN 的 core.user.manage（角色权限改动）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) 原 $($orgAdminPermIds.Count) → $($without.Count) 个权限点"
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $tok
Check 'C107 ★admin 自己的 token 立刻被拒（40300：改角色权限也即时，不只是改个人授权）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"
$r = Req -Method PUT -Path "/api/v1/roles/$orgAdminRoleId/permissions" -Token $tok -Body @{ permissionIds = $orgAdminPermIds }
$backIds = @((J (Req -Path "/api/v1/roles/$orgAdminRoleId/permissions" -Token $tok)).data | ForEach-Object { [int]$_.id })
$backHasUM = @($backIds | Where-Object { $_ -eq $userManagePermId }).Count -eq 1
Check 'C108 原样恢复 ORG_ADMIN 权限点（回读个数与摘之前一致、core.user.manage 又在里面）' ($r.StatusCode -eq 200 -and $backIds.Count -eq $orgAdminPermIds.Count -and $backHasUM) "HTTP $($r.StatusCode) 回读 $($backIds.Count) 个（原 $($orgAdminPermIds.Count)），含 user.manage=$backHasUM"
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $tok
Check 'C109 恢复后 admin 的 token 立刻又能用（不留半死不活的会话）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# 强踢：与「改授权」是两件事——改授权是「权限变了、人还登着」，强踢是「这个会话不该留着」
$staffNew = Login 'DEMO' 'staff1'
$r = Req -Method POST -Path "/api/v1/users/$staffId/revoke-tokens" -Token $tok
$j = J $r
Check 'C110 强踢返回 tokenVersion 且 note 说清「下次请求 401、授权不动」' (($r.StatusCode -eq 200) -and ([int]$j.data.tokenVersion -ge 1) -and ($j.data.note -like '*下一次请求*') -and ($j.data.note -like '*改授权*')) "HTTP $($r.StatusCode) version=$($j.data.tokenVersion)"
$r = Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffNew.data.token
Check 'C111 被踢的 token 下一次请求就 401，话术是「已被吊销」' (($r.StatusCode -eq 401) -and ((J $r).message -like '*吊销*')) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Login 'DEMO' 'staff1'
Check 'C112 重新登录立刻可用（授权没被踢动作改动）' ($r.data.token.Length -gt 0 -and (@($r.data.perms) -contains 'data.care.execute')) "perms=$($r.data.perms -join ',')"
$peNow = Sql "select ifnull(group_concat(id, ':', ifnull(effective_to, 'NULL') order by id), '-') from user_roles where tenant_id = 1 and user_id = $staffId"
Check 'C113 收尾：护理员只剩 1 行授权、无生效期（后续组依赖 ACTIVE）' (($peNow -notlike '*,*') -and ([int](Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $staffId") -eq 1) -and ($peNow -notlike '*:20*')) "rows=$peNow"

# ———— C114–C126：跨实例等价证明（v5.3：靠库里的代际号，不是进程内失效） ————
# 这里不起第二个进程，而是**直接改库**：绕过所有 API，等于「另一个实例改完库、本实例没收到任何通知」。
# 三段各证明一件事：不 bump 代际号时本实例照旧吃缓存（缓存是真的在起作用），一 bump 就立刻重算（通道就是那一行）。
$staffTok = (Login 'DEMO' 'staff1').data.token
$uWarm1 = (Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok).StatusCode
$uWarm2 = (Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok).StatusCode
Check 'C114 预热：护理员打账号管理两次都是 403（这个人此刻确实没有这个权限）' ($uWarm1 -eq 403 -and $uWarm2 -eq 403) "两次=$uWarm1/$uWarm2"
Sql "insert into user_roles(tenant_id, user_id, role_id, org_id, grant_source) values(1, $staffId, $orgAdminRoleId, 1, 'smoke_v53')" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok
Check 'C115 直改库加了一行机构管理员、但代际号没动 → 仍 403（本实例还在吃旧缓存，说明缓存真在挡）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$epBefore = Sql "select epoch from cache_epochs where tenant_id = 1 and scope = 'perm'"
Sql "insert into cache_epochs(tenant_id, scope, epoch) values(1, 'perm', 1) on duplicate key update epoch = epoch + 1" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok
Check 'C116 ★只把库里 perm 代际号 +1 → 同一个 token 立刻 200（跨实例靠的就是这一行，不是广播）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) epoch=$epBefore→$(Sql "select epoch from cache_epochs where tenant_id = 1 and scope = 'perm'")"
Sql "delete from user_roles where tenant_id = 1 and user_id = $staffId and role_id = $orgAdminRoleId and grant_source = 'smoke_v53'" | Out-Null
Sql "insert into cache_epochs(tenant_id, scope, epoch) values(1, 'perm', 1) on duplicate key update epoch = epoch + 1" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $staffTok
Check 'C117 ★删掉那行 + 再 +1 代际号 → 立刻回到 403（加权限和减权限都只看库）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"

$basicPlanId = [int](Sql "select id from plans where code = 'BASIC'")
$proPlanId = [int](Sql "select id from plans where code = 'PRO'")
# v7.9 加固：先作废上一轮遗留的 entitlement 缓存条目，让下面的「60 秒」从这次预热请求开始算。
# 不这么做时，若遗留条目已接近 60 秒末尾，C119 紧接着就可能落空（v7.9 全链偶发红过一次，单组重跑复现不了）。
Sql "insert into cache_epochs(tenant_id, scope, epoch) values(1, 'entitlement', 1) on duplicate key update epoch = epoch + 1" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $tok
Check 'C118 预热：admin 打账号管理 200（PRO 权益已在缓存里）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Sql "update tenant_subscriptions set plan_id = $basicPlanId where tenant_id = 1 and status in ('ACTIVE','GRACE') and deleted_at is null" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $tok
Check 'C119 直改库把套餐换成 BASIC、但代际号没动 → 仍 200（权益缓存 60 秒内，降档暂时没进来）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Sql "insert into cache_epochs(tenant_id, scope, epoch) values(1, 'entitlement', 1) on duplicate key update epoch = epoch + 1" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $tok
Check 'C120 ★只把 entitlement 代际号 +1 → 立刻 40301（降套餐跨实例即时生效，不等 60 秒）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40301)) "HTTP $($r.StatusCode) code=$((J $r).code)"
Sql "update tenant_subscriptions set plan_id = $proPlanId where tenant_id = 1 and status in ('ACTIVE','GRACE') and deleted_at is null" | Out-Null
Sql "insert into cache_epochs(tenant_id, scope, epoch) values(1, 'entitlement', 1) on duplicate key update epoch = epoch + 1" | Out-Null
$r = Req -Path '/api/v1/users?page=1&size=5' -Token $tok
Check 'C121 ★换回 PRO + 再 +1 代际号 → 立刻 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffTok
Check 'C122 预热：护理员办工 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Sql "update users set token_version = token_version + 1 where id = $staffId" | Out-Null
$r = Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffTok
Check 'C123 直改库把 token 版本 +1、但版本代际号没动 → 仍 200（版本缓存 60 秒内，踢不进来）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Sql "insert into cache_epochs(tenant_id, scope, epoch) values(1, 'version', 1) on duplicate key update epoch = epoch + 1" | Out-Null
$r = Req -Path '/api/v1/care-tasks?page=1&size=5' -Token $staffTok
Check 'C124 ★只把 version 代际号 +1 → 立刻 401「已被吊销」（强踢跨实例即时）' (($r.StatusCode -eq 401) -and ((J $r).message -like '*吊销*')) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$staffBack = Login 'DEMO' 'staff1'
$staffTok = $staffBack.data.token
Check 'C125 重新登录立刻可用（直改库只动了版本，授权仍是一行护理员）' ($staffTok.Length -gt 0 -and (@($staffBack.data.perms) -contains 'data.care.execute')) "perms=$($staffBack.data.perms -join ',')"
$peEnd = Sql "select ifnull(group_concat(id, ':', ifnull(effective_to, 'NULL') order by id), '-') from user_roles where tenant_id = 1 and user_id = $staffId"
$scopeCount = Sql "select count(distinct scope) from cache_epochs where tenant_id = 1 and scope in ('perm','entitlement','version')"
Check 'C126 收尾：护理员仍是 1 行、无生效期；perm/entitlement/version 三个 scope 的代际号都已成行' (([int](Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $staffId") -eq 1) -and ($peEnd -notlike '*:20*') -and ([int]$scopeCount -eq 3)) "rows=$peEnd scopes=$(Sql "select group_concat(scope order by scope) from cache_epochs where tenant_id = 1")"

# ———————— Part D 收尾复原 ————————
$r = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $orgId }
$r2 = Req -Method PUT -Path "/api/v1/users/$uid/roles" -Token $tok -Body @{ roleIds = @(); orgId = $campusId }
$leftRoles = @((J (Req -Path "/api/v1/users/$uid/role-grants" -Token $tok)).data)
Check 'D1 收尾：清空冒烟账号全部语境（org 200；campus 已在 C67 清空，故二次清空返回 400）' ($r.StatusCode -eq 200 -and $leftRoles.Count -eq 0 -and $r2.StatusCode -eq 400) "org=$($r.StatusCode) campus=$($r2.StatusCode) 残留=$($leftRoles.Count)"
$r = Req -Method DELETE -Path "/api/v1/users/$uid" -Token $tok
Check 'D2 收尾：删冒烟账号' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method DELETE -Path "/api/v1/users/$mgrId" -Token $tok
Check 'D3 收尾：删院区管理员账号' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method DELETE -Path "/api/v1/roles/$roleId" -Token $tok
$r2 = Req -Method DELETE -Path "/api/v1/roles/$mgrRoleId" -Token $tok
Check 'D4 收尾：删两个临时角色' ($r.StatusCode -eq 200 -and $r2.StatusCode -eq 200) "bed=$($r.StatusCode) mgr=$($r2.StatusCode)"

Sql "delete from organizations where tenant_id = 1 and name in ('$floorName', '$disName', '$deadName', '$stopName', '$dead2Name')" | Out-Null
$leftOrgs = Sql "select count(*) from organizations where tenant_id = 1 and name in ('$floorName', '$disName', '$deadName', '$stopName', '$dead2Name')"
$leftUid = Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $uid"
$leftMgr = Sql "select count(*) from user_roles where tenant_id = 1 and user_id = $mgrId"
Check 'D5 收尾：临时组织已删、两账号 user_roles 残留 0' (([int]$leftOrgs -eq 0) -and ([int]$leftUid -eq 0) -and ([int]$leftMgr -eq 0)) "orgs=$leftOrgs uid=$leftUid mgr=$leftMgr"

$script:rows | Format-Table -AutoSize
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
"PASS=$pass FAIL=$fail TOTAL=$($script:rows.Count)"
if ($fail -gt 0) {
    Write-Host '有 FAIL 用例。' -ForegroundColor Red
    exit 1
}
Write-Host '全部通过。' -ForegroundColor Green
