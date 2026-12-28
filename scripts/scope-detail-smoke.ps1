#!/usr/bin/env pwsh
# v3.7 自定义数据范围（data_scope_details）端到端冒烟。前置：dev-up 跑过（含 seed_l1f_scope_detail）、应用在 $BaseUrl。
# 覆盖：角色 scope 读写、CUSTOM 明细驱动抢单池（跨院区可见可抢）、改范围实时生效、参数校验、
#       CUSTOM 空明细 = 空范围（不许退化成租户级）、公共池仍可见、非 CUSTOM 清明细、收尾还原。
# 注意：会在二院区/一院区各造若干「未指派」任务，跑完删掉；中途异常时把 FLOAT_NURSE 明细还原成 [一院区, 二院区]。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Password = 'Kangyang@123',
    [string]$Container = 'kangyang-mysql',
    [string]$Db = 'kangyang_poc',
    [string]$DbPass = 'root'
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
        $json = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Compress -Depth 6 }
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
        $h['Content-Type'] = 'application/json; charset=utf-8'
    }
    if ($h.Count -gt 0) { $p.Headers = $h }
    Invoke-WebRequest @p
}

function J($resp) {
    if ($null -eq $resp -or [string]::IsNullOrWhiteSpace([string]$resp.Content)) {
        throw "响应体为空（第 $($MyInvocation.ScriptLineNumber) 行调用点）"
    }
    $resp.Content | ConvertFrom-Json
}

# 坑 38：`J (Req ...).data` 会被解析成 `J ((Req ...).data)`，必须走 D 封装
function D($resp) { (J $resp).data }

function Login([string]$tenantCode, [string]$user, [string]$pwd = $Password) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $tenantCode; username = $user; password = $pwd }
    J $r
}

function NewTask([string]$token, [string]$bodyJson) {
    Req -Method POST -Path '/api/v1/care-tasks' -Token $token -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body $bodyJson
}

function Sql([string]$q) {
    $o = & docker exec $Container mysql -uroot "-p$DbPass" --default-character-set=utf8mb4 -N -e $q 2>&1
    @($o | Where-Object { "$_" -notmatch 'Warning' } | ForEach-Object { "$_".Trim() })
}

function PoolIds($token) {
    # 坑 41（v5.13）：任务列表升序分页、单页上限 200，库内累积超 200 后第一页不含新任务 → 必须翻页取全量 id
    $ids = @()
    $pageNo = 1
    while ($pageNo -le 12) {
        $d = D (Req -Path ('/api/v1/care-tasks?page={0}&size=200' -f $pageNo) -Token $token)
        $recs = @($d.records)
        $ids += ($recs | ForEach-Object { $_.id })
        if ($recs.Count -lt 200) { break }
        if ($ids.Count -ge [int]$d.total) { break }
        $pageNo++
    }
    return $ids
}

$today = Get-Date -Format 'yyyy-MM-dd'
$rand = Get-Random -Maximum 99999
$created = New-Object System.Collections.Generic.List[long]

# --- 账号 ---
$adminJ = Login 'DEMO' 'admin'
$tokA = $adminJ.data.token
Check 'admin（ORG_ADMIN / ALL）登录' ($tokA.Length -gt 10) "userId=$($adminJ.data.userId)"

$n2 = Login 'DEMO' 'nurse2'
$tokN = $n2.data.token
$idN = $n2.data.userId
$permsN = @($n2.data.perms)
Check 'nurse2（FLOAT_NURSE / CUSTOM）登录' ($tokN.Length -gt 10) "userId=$idN"
Check 'nurse2 只持有 data.care.execute（没有角色/档案/床位权限点）' (($permsN.Count -eq 1) -and ($permsN -contains 'data.care.execute')) "perms=$($permsN -join ',')"

$s1 = Login 'DEMO' 'staff1'
$tokS = $s1.data.token
$idS = $s1.data.userId
Check 'staff1（ORG，绑一院区）登录' ($tokS.Length -gt 10) "userId=$idS"

$ca = Login 'DEMO' 'campus2'
$tokC = $ca.data.token
Check 'campus2（CAMPUS_ADMIN / ORG）登录（对照组）' ($tokC.Length -gt 10) "userId=$($ca.data.userId)"

# --- 角色 scope 读取 ---
$roles = @((D (Req -Path '/api/v1/roles' -Token $tokA)))
$roleN = $roles | Where-Object { $_.code -eq 'FLOAT_NURSE' } | Select-Object -First 1
Check '角色列表含 FLOAT_NURSE' ($null -ne $roleN) "ids=$($roles.id -join ',')"
Check 'FLOAT_NURSE 的 dataScopeType 是 CUSTOM' ($roleN.dataScopeType -eq 'CUSTOM') "type=$($roleN.dataScopeType)"
$rid = $roleN.id

$sc0 = D (Req -Path "/api/v1/roles/$rid/scope" -Token $tokA)
$cands = @($sc0.candidates)
$o1 = ($cands | Where-Object { $_.name -eq '示范养老机构' } | Select-Object -First 1).id
$o2 = ($cands | Where-Object { $_.name -like '*二院区*' } | Select-Object -First 1).id
$initOrgs = @($sc0.orgIds | Sort-Object)

Check 'GET /roles/{id}/scope → 200 且回显 CUSTOM' ($sc0.dataScopeType -eq 'CUSTOM') "type=$($sc0.dataScopeType)"
Check '明细组织含一院区与二院区（两库 id 自适应）' (($initOrgs -contains $o1) -and ($initOrgs -contains $o2)) "orgIds=$($initOrgs -join ',') o1=$o1 o2=$o2"
Check 'scope 响应自带组织目录，类型只有 ORG/CAMPUS' (($cands.Count -ge 2) -and (@($cands | Where-Object { $_.type -notin @('ORG','CAMPUS') }).Count -eq 0)) "candidates=$($cands.Count) types=$(@($cands.type | Sort-Object -Unique) -join ',')"
Check '候选目录含两个院区名称' ((@($cands | Where-Object { $_.name -like '*二院区*' }).Count -eq 1) -and ($o1 -gt 0)) "names=$(@($cands.name) -join ',')"

$r = Req -Path "/api/v1/roles/$rid/scope" -Token $tokN
Check 'nurse2 读角色范围 → 403（没有 core.role.manage）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokN -Body '{"dataScopeType":"ALL","orgIds":[]}'
Check 'nurse2 改角色范围 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/roles/$rid/scope"
Check '无 token 读角色范围 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/roles/999999/scope' -Token $tokA
Check '不存在的角色 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# --- 造任务：一院区 A、二院区 B、公共池 D（org_id 置空）---
$r = NewTask $tokA ('{"elderId":16,"shiftDate":"' + $today + '","timeSlot":"早","content":"v37 一院区抢单池-' + $rand + '"}')
$tA = J $r
$tA = $tA.data
$created.Add([long]$tA.id)
Check 'admin 建一院区未指派任务（自动落 org1）' ($tA.orgId -eq $o1 -and $null -eq $tA.executorId) "id=$($tA.id) orgId=$($tA.orgId) executor=$($tA.executorId)"

$r = NewTask $tokA ('{"elderId":16,"shiftDate":"' + $today + '","timeSlot":"中","content":"v37 二院区抢单池-' + $rand + '","orgId":' + $o2 + '}')
$tB = J $r
$tB = $tB.data
$created.Add([long]$tB.id)
Check 'admin 显式 orgId 建二院区未指派任务' ($tB.orgId -eq $o2 -and $null -eq $tB.executorId) "id=$($tB.id) orgId=$($tB.orgId)"

$r = NewTask $tokA ('{"elderId":16,"shiftDate":"' + $today + '","timeSlot":"晚","content":"v37 公共池-' + $rand + '"}')
$tD = J $r
$tD = $tD.data
$created.Add([long]$tD.id)
Check 'admin 建公共池候选任务' ($r.StatusCode -eq 200) "id=$($tD.id) orgId=$($tD.orgId)"
$null = Sql "update $Db.care_tasks set org_id = null where id = $($tD.id)"
$publicOrg = Sql "select ifnull(org_id,'NULL') from $Db.care_tasks where id = $($tD.id)"
Check '把该任务 org_id 置空（造租户公共池样本）' ("$($publicOrg -join '')" -eq 'NULL') "org_id=$($publicOrg -join '')"

# --- CUSTOM 明细驱动抢单池（[一院区, 二院区]）---
$poolN = PoolIds $tokN
$poolS = PoolIds $tokS
Check 'nurse2 抢单池含一院区任务 A' ($poolN -contains $tA.id) "total=$($poolN.Count)"
Check 'nurse2 抢单池含二院区任务 B（CUSTOM 明细放大到两院区）' ($poolN -contains $tB.id) "total=$($poolN.Count)"
Check 'nurse2 抢单池也含公共池任务 D（org_id 为空恒放行）' ($poolN -contains $tD.id) "total=$($poolN.Count)"
Check 'staff1 抢单池含本院区任务 A' ($poolS -contains $tA.id) "total=$($poolS.Count)"
Check 'staff1 抢单池看不到二院区任务 B（ORG 只认绑定院区）' (-not ($poolS -contains $tB.id)) "total=$($poolS.Count)"
$r = Req -Method POST -Path "/api/v1/care-tasks/$($tB.id)/claim" -Token $tokS
Check 'staff1 抢二院区任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 改范围实时生效（同一 token，无需重新登录）---
$null = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body ('{"dataScopeType":"CUSTOM","orgIds":[' + $o2 + ']}')
$sc2 = D (Req -Path "/api/v1/roles/$rid/scope" -Token $tokA)
Check 'PUT CUSTOM 明细只有二院区 → 200 且回显 1 个' (@($sc2.orgIds).Count -eq 1 -and @($sc2.orgIds)[0] -eq $o2) "orgIds=$(@($sc2.orgIds) -join ',')"
$poolN2 = PoolIds $tokN
Check '改完后 nurse2 立刻只看到二院区任务 B（实时生效）' (($poolN2 -contains $tB.id) -and (-not ($poolN2 -contains $tA.id))) "total=$($poolN2.Count)"
$poolS2 = PoolIds $tokS
Check '改 FLOAT_NURSE 不影响 staff1 的 ORG 范围（仍看得到 A）' ($poolS2 -contains $tA.id) "total=$($poolS2.Count)"

$null = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body ('{"dataScopeType":"CUSTOM","orgIds":[' + $o1 + ']}')
$poolN3 = PoolIds $tokN
Check '改成只有一院区后：可见 A、不可见 B' (($poolN3 -contains $tA.id) -and (-not ($poolN3 -contains $tB.id))) "total=$($poolN3.Count)"
Check '任一状态下公共池任务 D 始终可见（空/窄范围都不误伤公共池）' ($poolN3 -contains $tD.id) "total=$($poolN3.Count)"

# --- 参数校验 ---
$r = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body '{"dataScopeType":"CUSTOM","orgIds":[]}'
Check 'CUSTOM 不带明细 → 400 且话术含「至少要选一个组织」' ($r.StatusCode -eq 400 -and (J $r).message -like '*至少要选一个组织*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body ('{"dataScopeType":"ORG","orgIds":[' + $o1 + ']}')
Check '非 CUSTOM 带明细 → 400 且话术含「只有 CUSTOM」' ($r.StatusCode -eq 400 -and (J $r).message -like '*只有 CUSTOM*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body '{"dataScopeType":"CUSTOM","orgIds":[999999]}'
Check '明细组织不存在 → 400 且话术含「不存在」' ($r.StatusCode -eq 400 -and (J $r).message -like '*不存在*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body '{"dataScopeType":"BAD","orgIds":[]}'
Check '非法 dataScopeType → 400 且话术含 dataScopeType' ($r.StatusCode -eq 400 -and (J $r).message -like '*dataScopeType*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method PATCH -Path "/api/v1/roles/$rid" -Token $tokA -Body '{"dataScopeType":"ORG"}'
$cntAfterOrg = Sql "select count(*) from $Db.data_scope_details where role_id = $rid"
Check 'PATCH 改成 ORG → 200 且明细被清空（不留旧组织）' ($r.StatusCode -eq 200 -and [int]("$($cntAfterOrg -join '')") -eq 0) "HTTP $($r.StatusCode) details=$($cntAfterOrg -join '')"
$r = Req -Method PATCH -Path "/api/v1/roles/$rid" -Token $tokA -Body '{"dataScopeType":"CUSTOM"}'
Check 'PATCH 直接改成 CUSTOM（明细为空）→ 400 且话术含「先」' ($r.StatusCode -eq 400 -and (J $r).message -like '*先*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$null = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body ('{"dataScopeType":"CUSTOM","orgIds":[' + $o1 + ',' + $o2 + ']}')
$sc3 = D (Req -Path "/api/v1/roles/$rid/scope" -Token $tokA)
Check '恢复 CUSTOM 明细为两个院区' ((@($sc3.orgIds).Count -eq 2) -and ($sc3.dataScopeType -eq 'CUSTOM')) "orgIds=$(@($sc3.orgIds) -join ',')"

# --- 负向核心：CUSTOM 明细被清空（历史脏数据）→ 空范围，不许退化成租户级 ---
$null = Sql "delete from $Db.data_scope_details where role_id = $rid"
$cntZero = Sql "select count(*) from $Db.data_scope_details where role_id = $rid"
Check '模拟脏数据：直接把明细删空（角色仍是 CUSTOM）' ([int]("$($cntZero -join '')") -eq 0) "details=$($cntZero -join '')"
$poolEmpty = PoolIds $tokN
Check 'CUSTOM 空明细 → 一院区任务 A 不可见（不退化成全量）' (-not ($poolEmpty -contains $tA.id)) "total=$($poolEmpty.Count)"
Check 'CUSTOM 空明细 → 二院区任务 B 也不可见' (-not ($poolEmpty -contains $tB.id)) "total=$($poolEmpty.Count)"
Check 'CUSTOM 空明细 → 公共池任务 D 仍可见' ($poolEmpty -contains $tD.id) "total=$($poolEmpty.Count)"
$poolS3 = PoolIds $tokS
Check '别人的范围不受影响（staff1 仍看得到 A）' ($poolS3 -contains $tA.id) "total=$($poolS3.Count)"
$r = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body '{"dataScopeType":"CUSTOM","orgIds":[]}'
Check '空明细状态下再用接口设范围仍被挡住（400）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$null = Req -Method PUT -Path "/api/v1/roles/$rid/scope" -Token $tokA -Body ('{"dataScopeType":"CUSTOM","orgIds":[' + $o1 + ',' + $o2 + ']}')
$poolBack = PoolIds $tokN
Check '还原明细后 A、B、D 全部重新可见' ((($poolBack -contains $tA.id) -and ($poolBack -contains $tB.id)) -and ($poolBack -contains $tD.id)) "total=$($poolBack.Count)"

# --- CUSTOM 真能跨院区抢单 ---
$r = Req -Method POST -Path "/api/v1/care-tasks/$($tB.id)/claim" -Token $tokN
Check 'nurse2 抢二院区任务 B → 200 且执行人是他' ($r.StatusCode -eq 200 -and (D $r).executorId -eq $idN) "HTTP $($r.StatusCode) executor=$((D $r).executorId)"

# --- 收尾：删任务、还原范围 ---
foreach ($tid in $created) {
    $null = Req -Method DELETE -Path "/api/v1/care-tasks/$tid" -Token $tokA
}
$left = Sql "select count(*) from $Db.care_tasks where id in ($($created -join ',')) and deleted_at is null"
$soft = Sql "select count(*) from $Db.care_tasks where id in ($($created -join ',')) and deleted_at is not null"
Check '收尾删掉三条冒烟任务（保留软删痕迹、活跃行 0 条）' ([int]("$($left -join '')") -eq 0 -and [int]("$($soft -join '')") -eq $created.Count) "活跃=$($left -join '') 软删=$($soft -join '')"
$fin = D (Req -Path "/api/v1/roles/$rid/scope" -Token $tokA)
Check '收尾：FLOAT_NURSE 仍是 CUSTOM + 两个院区明细' ((@($fin.orgIds).Count -eq 2) -and ($fin.dataScopeType -eq 'CUSTOM')) "type=$($fin.dataScopeType) orgIds=$(@($fin.orgIds) -join ',')"

# --- 汇总 ---
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
$script:rows | ForEach-Object { "$($_.结果)  $($_.用例)  ($($_.详情))" }
"PASS=$pass FAIL=$fail"
if ($fail -gt 0) { exit 1 }
