#!/usr/bin/env pwsh
# L1c 护理员执行侧端到端冒烟。前置：dev-up 跑过（含 seed_l1c_care_staff）、应用在 $BaseUrl。
# 覆盖：权限分层（manage / execute）、数据范围收窄（护理员只看自己）、接单 CAS、越权 403、APP 来源落记录。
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

function J($resp) { $resp.Content | ConvertFrom-Json }

function Login([string]$tenantCode, [string]$user, [string]$pwd = $Password) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $tenantCode; username = $user; password = $pwd }
    J $r
}

$today = Get-Date -Format 'yyyy-MM-dd'
$rand = Get-Random -Maximum 99999

# --- 账号前置 ---
$adminJ = Login 'DEMO' 'admin'
$tokA = $adminJ.data.token
$staffJ = Login 'DEMO' 'staff1'
$tokS = $staffJ.data.token
$staffId = $staffJ.data.userId
$perms = @($staffJ.data.perms)

Check 'staff1 登录成功' ($tokS.Length -gt 10) "userId=$staffId"
Check 'staff1 只持有 data.care.execute' (($perms -contains 'data.care.execute') -and -not ($perms -contains 'data.care.manage')) "perms=$($perms -join ',')"

# --- 可执行人目录 ---
$r = Req -Path '/api/v1/care-tasks/executors' -Token $tokS
Check '护理员查派单目录 → 403（那是管理侧功能）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/care-tasks/executors' -Token $tokA
$dir = @((J $r).data)
Check '管理员查派单目录含 staff1' (($dir | Where-Object { $_.id -eq $staffId }).Count -eq 1) "count=$($dir.Count)"
# v5.48：派单下拉要按院区分组、把班组写进选项文案，目录必须带 teamName，且只能是 /care-tasks/teams 里那几个名字
$staffRow = $dir | Where-Object { $_.id -eq $staffId } | Select-Object -First 1
Check '派单目录带 teamName：staff1 = 早班组（没编班组的给 null）' ([string]$staffRow.teamName -eq '早班组') "staff1.teamName=[$($staffRow.teamName)]"
$teamDir = @((J (Req -Path '/api/v1/care-tasks/teams' -Token $tokA)).data | ForEach-Object { [string]$_ })
$dirTeams = @($dir | Where-Object { $_.teamName } | ForEach-Object { [string]$_.teamName } | Select-Object -Unique)
$dirTeamsOk = @($dirTeams | Where-Object { $teamDir -notcontains $_ }).Count -eq 0
Check '派单目录里的 teamName 都在班组目录内（同源，不带野名字）' $dirTeamsOk "目录班组=$($dirTeams -join ',') / 班组端点=$($teamDir -join ',')"

# --- 护理员不能建任务 ---
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tokS -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = 16; shiftDate = $today; timeSlot = '早'; content = "越权建任务-$rand"
}
Check '护理员 POST /care-tasks → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 未指派任务：护理员看不见、也动不了 ---
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = 16; shiftDate = $today; timeSlot = '晚'; content = "L1c 未指派任务-$rand"
}
$t1 = (J $r).data.id
Check '管理员建未指派任务' ($r.StatusCode -eq 200 -and $t1 -gt 0) "taskId=$t1 executor=$((J $r).data.executorId)"

# 坑 41 同款：任务列表按时间升序，历史任务累积过 200 条后新任务会落到第 2 页，不能只看第一页
$mineBefore = 0
for ($pg = 1; $pg -le 6; $pg++) {
    $rp = Req -Path "/api/v1/care-tasks?page=$pg&size=200" -Token $tokS
    $rpRecs = @((J $rp).data.records)
    $mineBefore += @($rpRecs | Where-Object { $_.id -eq $t1 }).Count
    if ($rpRecs.Count -lt 200) { break }
}
Check '未指派任务进护理员的抢单池（列表可见）' ($mineBefore -eq 1) "命中 $mineBefore 条"

$r = Req -Path "/api/v1/care-tasks/$t1" -Token $tokS
Check '护理员能打开未指派任务详情（要能接单）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$t1/done" -Token $tokS -Body '{}'
Check '未接单直接完成 → 400（必须先接单）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

# --- 接单 ---
$r = Req -Method POST -Path "/api/v1/care-tasks/$t1/claim" -Token $tokS
$c1 = J $r
Check '护理员接单成功（executor 写自己）' ($r.StatusCode -eq 200 -and $c1.data.executorId -eq $staffId -and $c1.data.status -eq 'PENDING') "executor=$($c1.data.executorId) status=$($c1.data.status)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$t1/claim" -Token $tokS
Check '重复接单幂等（还是自己，不报错）' ($r.StatusCode -eq 200 -and (J $r).data.executorId -eq $staffId) "HTTP $($r.StatusCode)"

# --- 别人的任务：四条动作全 403 ---
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = 16; executorId = 1; shiftDate = $today; timeSlot = '中'; content = "L1c 派给管理员-$rand"
}
$t2 = (J $r).data.id
Check '管理员建任务并指派给 admin(1)' ($r.StatusCode -eq 200 -and (J $r).data.executorId -eq 1) "taskId=$t2"

$r = Req -Path "/api/v1/care-tasks/$t2" -Token $tokS
Check '护理员 GET 他人任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/care-tasks/$t2/done" -Token $tokS -Body '{}'
Check '护理员完成他人任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/care-tasks/$t2/skip" -Token $tokS
Check '护理员跳过他人任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/care-tasks/$t2/claim" -Token $tokS
Check '护理员抢已指派任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 列表收窄：塞 executorId=1 也看不到别人的 ---
$r = Req -Path '/api/v1/care-tasks?page=1&size=200&executorId=1' -Token $tokS
$leaked = @((J $r).data.records | Where-Object { $null -ne $_.executorId -and $_.executorId -ne $staffId }).Count
Check '护理员传 executorId=1 仍看不到别人的任务' ($leaked -eq 0) "混入他人任务 $leaked 条"

# --- 完成：落记录且来源 APP ---
$r = Req -Method POST -Path "/api/v1/care-tasks/$t1/done" -Token $tokS -Body @{
    note = '接单后完成，皮肤完好'; category = '护理'; source = 'APP'
}
$d1 = J $r
$recId = $d1.data.recordId
Check '护理员完成任务 → DONE + 生成记录' ($r.StatusCode -eq 200 -and $d1.data.status -eq 'DONE' -and $recId -gt 0) "status=$($d1.data.status) recordId=$recId"

$r = Req -Path "/api/v1/care-records/$recId" -Token $tokA
$rec = (J $r).data
Check '记录来源为 APP（移动端口径）' ($rec.source -eq 'APP') "source=$($rec.source)"
Check '记录执行人是接单护理员' ($rec.executorId -eq $staffId) "executorId=$($rec.executorId)"
Check '记录内容含补充说明' ($rec.content -like '*皮肤完好*') "content=$($rec.content)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$t1/done" -Token $tokS -Body '{}'
Check '已完成任务再完成 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/care-tasks/$t1/claim" -Token $tokS
Check '已完成任务再接单 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 派单直达：管理员指派给 staff1，护理员直接可见并完成（记录来源 WEB）---
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = 16; executorId = $staffId; shiftDate = $today; timeSlot = '早'; content = "L1c 派单直达-$rand"
}
$t3 = (J $r).data.id
$r = Req -Path '/api/v1/care-tasks?page=1&size=200' -Token $tokS
$visible = 0
# 坑 41（v5.13）：列表升序分页、单页上限 200，库内累积超 200 后第一页不含新任务 → 翻页找
for ($pg = 1; $pg -le 12; $pg++) {
    $rr = Req -Path "/api/v1/care-tasks?page=$pg&size=200" -Token $tokS
    $dd = (J $rr).data
    if (@($dd.records | Where-Object { $_.id -eq $t3 }).Count -eq 1) { $visible = 1; break }
    if (@($dd.records).Count -lt 200) { break }
}
Check '被派单的任务护理员列表里可见' ($visible -eq 1) "taskId=$t3 命中 $visible"

$r = Req -Method POST -Path "/api/v1/care-tasks/$t3/done" -Token $tokS -Body @{ note = '代填，不传 source' }
$rec3 = (J $r).data.recordId
$r = Req -Path "/api/v1/care-records/$rec3" -Token $tokA
Check '不传 source 默认 WEB（不冒充移动端）' ((J $r).data.source -eq 'WEB') "source=$((J $r).data.source)"

# --- 跳过自己的任务 ---
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = 16; executorId = $staffId; shiftDate = $today; timeSlot = '夜间'; content = "L1c 跳过用例-$rand"
}
$t4 = (J $r).data.id
$r = Req -Method POST -Path "/api/v1/care-tasks/$t4/skip" -Token $tokS
Check '护理员跳过自己的任务 → SKIPPED' ($r.StatusCode -eq 200 -and (J $r).data.status -eq 'SKIPPED') "status=$((J $r).data.status)"
$r = Req -Method POST -Path "/api/v1/care-tasks/$t4/done" -Token $tokS -Body '{}'
Check '已跳过任务不能完成 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 老人档案：护理员可读、不可写 ---
$r = Req -Path '/api/v1/elders/16' -Token $tokS
Check '护理员读长者档案 → 200（执行需要过敏史/护理等级）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/elders' -Token $tokS -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderNo = "HACK-$rand"; name = '越权建档'
}
Check '护理员建档案 → 403（写仍归 manage）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 无角色账号仍被挡 ---
$none = Login 'DEMO' 't1staff'
$r = Req -Path '/api/v1/care-tasks' -Token $none.data.token
Check 't1staff（无角色）访问任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 跨租户：T2 管理员有 manage 也看不到租户1 任务 ---
$t2a = Login 'T2' 't2admin'
$r = Req -Path '/api/v1/care-tasks?page=1&size=200' -Token $t2a.data.token
Check 't2admin 任务列表为空（租户隔离）' ((J $r).data.total -eq 0) "total=$((J $r).data.total)"

# --- 汇总 ---
$script:rows | Format-Table -AutoSize | Out-String -Width 200
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
if ($fail -eq 0) {
    "全部通过（$($script:rows.Count) 条）。"
    exit 0
} else {
    "失败 $fail / $($script:rows.Count) 条。"
    exit 1
}
