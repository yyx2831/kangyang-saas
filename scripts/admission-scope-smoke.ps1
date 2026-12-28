#!/usr/bin/env pwsh
# v3.6 入住/转床/暂离/退院的院区范围冒烟。前置：dev-up 跑过（含 seed_l1e_campus_admin）、应用在 $BaseUrl。
# 覆盖：院区管理员（campus2 / ORG）不能看、不能搬、不能退别院区的老人；转床目标床位跨院区 403；
#       本院区内转床成功且报表占用数不变、转回后数据复原；无床位老人按公共池可被本院区办理入住/退院；
#       ALL（admin）全量；无 data.bed.manage（staff1）403。
# 本脚本会建 1 个临时档案并在结尾删除；会新增几条入住流水（流水只增不删，属正常业务留痕）。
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
        $json = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Compress -Depth 6 }
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
        $h['Content-Type'] = 'application/json; charset=utf-8'
    }
    if ($h.Count -gt 0) { $p.Headers = $h }
    Invoke-WebRequest @p
}

function J($resp) {
    if ($null -eq $resp -or $null -eq $resp.Content) {
        throw "空响应体（调用行 $($MyInvocation.ScriptLineNumber)）：resp=$($null -ne $resp) HTTP $($resp.StatusCode)"
    }
    $resp.Content | ConvertFrom-Json
}
# 取 data 段。必须封装：写 `J (Req ...)` 再点 .data，会被解析成 `J ((Req ...).data)`，把 $null 传进 J
function D($resp) { (J $resp).data }

function Login([string]$tenantCode, [string]$user, [string]$pwd = $Password) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $tenantCode; username = $user; password = $pwd }
    J $r
}

function BedStatus([string]$token, [long]$bedId) {
    $r = Req -Path "/api/v1/beds/$bedId" -Token $token
    if ($r.StatusCode -ne 200) { return "HTTP$($r.StatusCode)" }
    (J $r).data.status
}

$rand = Get-Random -Maximum 99999

# --- 登录 ---
$admin = Login 'DEMO' 'admin'
$tokA = $admin.data.token
$ca = Login 'DEMO' 'campus2'
$tokC = $ca.data.token
$s1 = Login 'DEMO' 'staff1'
$tokS = $s1.data.token
Check '三个账号登录（admin / campus2 / staff1）' (($tokA.Length -gt 10) -and ($tokC.Length -gt 10) -and ($tokS.Length -gt 10)) "admin=$($admin.data.userId) campus2=$($ca.data.userId) staff1=$($s1.data.userId)"
Check 'campus2 有 data.bed.manage 且没有 data.elder.manage' ((@($ca.data.perms) -contains 'data.bed.manage') -and -not (@($ca.data.perms) -contains 'data.elder.manage')) "perms=$(@($ca.data.perms) -join ',')"

# --- 找靶子：一院区 / 二院区的在住老人与空闲床位 ---
$le = J (Req -Path '/api/v1/elders?page=1&size=200' -Token $tokA)
$elders = @($le.data.records)
$elderC = @($elders | Where-Object { $_.currentBedId -and $_.orgName -like '*二院区*' }) | Select-Object -First 1
$elderA = @($elders | Where-Object { $_.currentBedId -and $_.orgName -like '*示范养老机构*' -and $_.orgName -notlike '*二院区*' }) | Select-Object -First 1
Check '取到二院区在住老人（campus2 可见）' ($null -ne $elderC) "elderId=$($elderC.id) bedId=$($elderC.currentBedId) orgName=$($elderC.orgName)"
Check '取到一院区在住老人（campus2 不可见）' ($null -ne $elderA) "elderId=$($elderA.id) bedId=$($elderA.currentBedId) orgName=$($elderA.orgName)"

# 坑 41 同款：床位总数已过 200（现 390 张），第一页装不下二院区的空床 → 翻页拉全
$beds = @()
for ($pg = 1; $pg -le 5; $pg++) {
    $lb = J (Req -Path "/api/v1/beds?page=$pg&size=200" -Token $tokA)
    $recs = @($lb.data.records)
    $beds += $recs
    if ($recs.Count -lt 200) { break }
}
$bedAIdle = @($beds | Where-Object { $_.status -eq 'IDLE' -and $_.orgName -like '*示范养老机构*' -and $_.orgName -notlike '*二院区*' }) | Select-Object -First 1
$bedCIdle = @($beds | Where-Object { $_.status -eq 'IDLE' -and $_.orgName -like '*二院区*' }) | Select-Object -First 1
$bedCIdle2 = @($beds | Where-Object { $_.status -eq 'IDLE' -and $_.orgName -like '*二院区*' }) | Select-Object -Skip 1 -First 1
Check '取到一院区空闲床 / 二院区空闲床 ×2' (($null -ne $bedAIdle) -and ($null -ne $bedCIdle) -and ($null -ne $bedCIdle2)) "A=$($bedAIdle.id) C1=$($bedCIdle.id) C2=$($bedCIdle2.id)"

# --- 读流水：本院区 200、别院区 403 ---
$r = Req -Path "/api/v1/elders/$($elderC.id)/admissions" -Token $tokC
$admC = @(D $r)
Check 'campus2 读二院区老人入住流水 → 200 且有记录' ($r.StatusCode -eq 200 -and $admC.Count -ge 1) "HTTP $($r.StatusCode) 条数=$($admC.Count)"
$r = Req -Path "/api/v1/elders/$($elderA.id)/admissions" -Token $tokC
$j = J $r
Check 'campus2 读一院区老人入住流水 → 403 且话术含「院区」' ($r.StatusCode -eq 403 -and $j.message -like '*院区*') "HTTP $($r.StatusCode) msg=$($j.message)"

# --- 写动作：暂离 / 退院跨院区 403（且不动数据） ---
$r = Req -Method POST -Path "/api/v1/elders/$($elderA.id)/admissions" -Token $tokC -Body @{ type = 'LEAVE'; reason = 'cross-campus-probe' }
Check 'campus2 给一院区老人办暂离 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$($elderA.id)/admissions" -Token $tokC -Body @{ type = 'DISCHARGE'; reason = 'cross-campus-probe' }
$j = J $r
Check 'campus2 给一院区老人办退院 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode) msg=$($j.message)"
$after = D (Req -Path "/api/v1/elders/$($elderA.id)" -Token $tokA)
Check '越权退院未生效：一院区老人床位仍在（数据没动）' ($after.currentBedId -eq $elderA.currentBedId -and $after.status -eq 'IN_CARE') "bedId=$($after.currentBedId) status=$($after.status)"

# --- 转床：目标床位跨院区 403；本院区内成功且占用数不变、可转回 ---
$beforeReport = D (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
$occBefore = @($beforeReport.orgs)[0].bedOccupied

$r = Req -Method POST -Path "/api/v1/elders/$($elderC.id)/admissions" -Token $tokC -Body @{ type = 'TRANSFER'; toBedId = $bedAIdle.id; reason = 'cross-campus-probe' }
$j = J $r
Check 'campus2 把二院区老人转到一院区床位 → 403「目标床位属于其他院区」' ($r.StatusCode -eq 403 -and $j.message -like '*院区*') "HTTP $($r.StatusCode) msg=$($j.message)"
Check '越权转床未生效：一院区靶床位仍 IDLE' ((BedStatus $tokA $bedAIdle.id) -eq 'IDLE') "status=$(BedStatus $tokA $bedAIdle.id)"

$r = Req -Method POST -Path "/api/v1/elders/$($elderC.id)/admissions" -Token $tokC -Body @{ type = 'TRANSFER'; toBedId = $bedCIdle.id; reason = 'same-campus-smoke' }
$j = J $r
Check 'campus2 本院区内转床 → 200（原床释放、新床占用）' ($r.StatusCode -eq 200 -and $j.data.type -eq 'TRANSFER' -and $j.data.fromBedId -eq $elderC.currentBedId -and $j.data.toBedId -eq $bedCIdle.id) "HTTP $($r.StatusCode) from=$($j.data.fromBedId) to=$($j.data.toBedId)"
Check '转床后新床 OCCUPIED / 原床 IDLE' (((BedStatus $tokA $bedCIdle.id) -eq 'OCCUPIED') -and ((BedStatus $tokA $elderC.currentBedId) -eq 'IDLE')) "new=$(BedStatus $tokA $bedCIdle.id) old=$(BedStatus $tokA $elderC.currentBedId)"
$midReport = D (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
Check '转床不改变报表占用数（同一院区内换床）' (@($midReport.orgs)[0].bedOccupied -eq $occBefore) "before=$occBefore after=$(@($midReport.orgs)[0].bedOccupied)"

$r = Req -Method POST -Path "/api/v1/elders/$($elderC.id)/admissions" -Token $tokC -Body @{ type = 'TRANSFER'; toBedId = $elderC.currentBedId; reason = 'restore-smoke' }
Check '转回原床 → 200（数据复原）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$backA = D (Req -Path "/api/v1/elders/$($elderC.id)" -Token $tokA)
Check '复原：老人 currentBedId 回到原床位' ($backA.currentBedId -eq $elderC.currentBedId) "currentBedId=$($backA.currentBedId) 原=$($elderC.currentBedId)"
Check '复原后新床 IDLE、原床重新 OCCUPIED' (((BedStatus $tokA $bedCIdle.id) -eq 'IDLE') -and ((BedStatus $tokA $elderC.currentBedId) -eq 'OCCUPIED')) "new=$(BedStatus $tokA $bedCIdle.id) old=$(BedStatus $tokA $elderC.currentBedId)"
$r = Req -Path "/api/v1/elders/$($elderC.id)" -Token $tokC
Check 'campus2 读档案详情 → 403（它只有 data.bed.manage，没有档案权限）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 暂离本院区：200（床位仍占用，报表占用不变） ---
$r = Req -Method POST -Path "/api/v1/elders/$($elderC.id)/admissions" -Token $tokC -Body @{ type = 'LEAVE'; reason = 'same-campus-smoke' }
Check 'campus2 本院区老人暂离 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$afterLeave = D (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
Check '暂离后床位仍占用（报表占用不变）' (@($afterLeave.orgs)[0].bedOccupied -eq $occBefore) "occ=$(@($afterLeave.orgs)[0].bedOccupied)"

# --- 无床位老人（公共池）：本院区可入住、可退院；床位数与在住数往返平衡 ---
$elderNo = "SMK-STAY-$rand"
$r = Req -Method POST -Path '/api/v1/elders' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{ elderNo = $elderNo; name = '入住冒烟老人'; gender = 'MALE'; birthDate = '1942-02-02' }
$j = J $r
$newElder = $j.data.id
Check "admin 新建临时档案 $elderNo" ($r.StatusCode -eq 200 -and $newElder) "id=$newElder"

$resBefore = @($beforeReport.orgs)[0].residentCount
$occBefore2 = @($beforeReport.orgs)[0].bedOccupied
$r = Req -Method POST -Path "/api/v1/elders/$newElder/admissions" -Token $tokC -Body @{ type = 'ADMISSION'; toBedId = $bedCIdle2.id; reason = 'public-pool-smoke' }
$j = J $r
Check 'campus2 给无床位（公共池）老人办二院区入住 → 200' ($r.StatusCode -eq 200 -and $j.data.toBedId -eq $bedCIdle2.id) "HTTP $($r.StatusCode) msg=$($j.message)"
Check '入住后靶床 OCCUPIED' ((BedStatus $tokA $bedCIdle2.id) -eq 'OCCUPIED') "status=$(BedStatus $tokA $bedCIdle2.id)"
$rep2 = D (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
Check '报表在住 +1、占用 +1' ((@($rep2.orgs)[0].residentCount -eq $resBefore + 1) -and (@($rep2.orgs)[0].bedOccupied -eq $occBefore2 + 1)) "resident=$(@($rep2.orgs)[0].residentCount) occupied=$(@($rep2.orgs)[0].bedOccupied)"

$r = Req -Method POST -Path "/api/v1/elders/$newElder/admissions" -Token $tokC -Body @{ type = 'DISCHARGE'; reason = 'public-pool-smoke' }
Check 'campus2 给本院区在住的临时老人办退院 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Check '退院后靶床回 IDLE' ((BedStatus $tokA $bedCIdle2.id) -eq 'IDLE') "status=$(BedStatus $tokA $bedCIdle2.id)"
$rep3 = D (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
Check '退院后报表在住、占用回到原值' ((@($rep3.orgs)[0].residentCount -eq $resBefore) -and (@($rep3.orgs)[0].bedOccupied -eq $occBefore2)) "resident=$(@($rep3.orgs)[0].residentCount) occupied=$(@($rep3.orgs)[0].bedOccupied)"

$r = Req -Method DELETE -Path "/api/v1/elders/$newElder" -Token $tokA
Check '删除临时档案（清理）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 区间入住计数：admin 各院区之和 == totals ---
$ranks = D (Req -Path '/api/v1/reports/campus-overview' -Token $tokA)
$sumIn = (@($ranks.orgs) | Measure-Object -Property admissionCount -Sum).Sum
$sumOut = (@($ranks.orgs) | Measure-Object -Property dischargeCount -Sum).Sum
Check 'admin 报表 admissionCount 行和 == totals' ($sumIn -eq $ranks.totals.admissionCount) "sum=$sumIn totals=$($ranks.totals.admissionCount)"
Check 'admin 报表 dischargeCount 行和 == totals' ($sumOut -eq $ranks.totals.dischargeCount) "sum=$sumOut totals=$($ranks.totals.dischargeCount)"
$newIn = @($ranks.orgs | Where-Object { $_.orgId -eq 4 })[0].admissionCount
Check '本次冒烟的二院区入住已计入 admissionCount（>=1）' ($newIn -ge 1) "org4 admissionCount=$newIn"

# --- ALL 与无权限 ---
$r = Req -Path "/api/v1/elders/$($elderA.id)/admissions" -Token $tokA
Check 'admin（ALL）读一院区老人流水 → 200（不受院区限制）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$($elderA.id)/admissions" -Token $tokS
Check 'staff1（无 data.bed.manage）读流水 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$($elderA.id)/admissions" -Token $tokS -Body @{ type = 'LEAVE' }
Check 'staff1 办暂离 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 汇总 ---
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
$script:rows | ForEach-Object { "$($_.结果)  $($_.用例)  ($($_.详情))" }
"PASS=$pass FAIL=$fail"
if ($fail -gt 0) { exit 1 }
