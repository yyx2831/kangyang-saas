#!/usr/bin/env pwsh
# L1d 数据范围（院区）端到端冒烟。前置：dev-up 跑过（含 seed_l1d_org_scope）、应用在 $BaseUrl。
# 覆盖：派单目录按院区收窄、建单自动落 org、抢单池跨院区不可见/不可看/不可抢、显式跨院区代派、记录继承任务院区、管理侧不受限。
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

function NewTask([string]$token, [hashtable]$body) {
    $h = @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() }
    $r = Req -Method POST -Path '/api/v1/care-tasks' -Token $token -Extra $h -Body $body
    return $r
}

# 坑 41：任务列表按 shiftDate/timeSlot/id **升序**分页，单页 size 上限 200；库内任务累积超过 200 条后，
#        新建任务会落到第 2 页，任何「只看第一页」的断言都会假阴/假阳（v5.13 实测：库内 359 条 → 5 条断言全红）。
#        凡「某任务可见 / 不可见」的断言一律用本函数翻页找，别再用 page=1。
function FindTask([string]$tok, [long]$wantId) {
    $pageNo = 1
    $lastTotal = 0
    while ($pageNo -le 12) {
        $resp = Req -Path "/api/v1/care-tasks?page=$pageNo&size=200" -Token $tok
        $d = (J $resp).data
        $lastTotal = $d.total
        $hit = @($d.records | Where-Object { $_.id -eq $wantId })
        if ($hit.Count -eq 1) { return [pscustomobject]@{ Found = $hit[0]; Total = $lastTotal } }
        if (@($d.records).Count -lt 200) { break }
        $pageNo++
    }
    [pscustomobject]@{ Found = $null; Total = $lastTotal }
}

$today = Get-Date -Format 'yyyy-MM-dd'
$rand = Get-Random -Maximum 99999

# --- 账号前置 ---
$adminJ = Login 'DEMO' 'admin'
$tokA = $adminJ.data.token
$s1 = Login 'DEMO' 'staff1'
$tok1 = $s1.data.token
$id1 = $s1.data.userId
$s2 = Login 'DEMO' 'staff2'
$tok2 = $s2.data.token
$id2 = $s2.data.userId
$perms2 = @($s2.data.perms)

Check 'staff2（二院区护理员）登录成功' ($tok2.Length -gt 10) "userId=$id2"
Check 'staff2 只持有 data.care.execute' (($perms2 -contains 'data.care.execute') -and -not ($perms2 -contains 'data.care.manage')) "perms=$($perms2 -join ',')"

# --- 派单目录按院区收窄（v3.5 起 ORG_ADMIN 显式改为 ALL：admin 看全租户，两个院区护理员都该在目录里）---
$r = Req -Path '/api/v1/care-tasks/executors' -Token $tokA
$dir = @((J $r).data)
$hasS1 = @($dir | Where-Object { $_.id -eq $id1 }).Count
$hasS2 = @($dir | Where-Object { $_.id -eq $id2 }).Count
Check '派单目录含本院区护理员 staff1' ($hasS1 -eq 1) "ids=$($dir.id -join ',')"
Check 'admin（ALL）派单目录也含二院区护理员 staff2（v3.5 口径：ORG_ADMIN=ALL）' ($hasS2 -eq 1) "ids=$($dir.id -join ',')"
Check '目录项带院区名称' (@($dir | Where-Object { $_.id -eq $id1 })[0].orgName -eq '示范养老机构') "orgName=$(@($dir | Where-Object { $_.id -eq $id1 })[0].orgName)"

# --- 建单自动落 org：派给二院区护理员（不传 orgId）---
$r = NewTask $tokA @{
    elderId = 16; shiftDate = $today; timeSlot = '晚'; content = "L1d 跨院区派单-$rand"; executorId = $id2
}
$tA = (J $r).data
Check '派给二院区护理员后任务自动落二院区' ($r.StatusCode -eq 200 -and $tA.orgId -gt 0 -and $tA.orgId -ne 1) "orgId=$($tA.orgId)"
Check '任务返回院区名称（示范养老机构-二院区）' ($tA.orgName -eq '示范养老机构-二院区') "orgName=$($tA.orgName)"
$org2 = $tA.orgId

# --- 一院区护理员：跨院区任务不可见、不可看 ---
$r = Req -Path '/api/v1/care-tasks?page=1&size=200' -Token $tok1
$f = FindTask $tok1 $tA.id
Check '一院区护理员列表看不到二院区任务' ($null -eq $f.Found) "total=$($f.Total) 命中=$(if ($null -eq $f.Found) { 0 } else { 1 })"

$r = Req -Path "/api/v1/care-tasks/$($tA.id)" -Token $tok1
Check '一院区护理员打开二院区任务详情 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$($tA.id)/claim" -Token $tok1
Check '一院区护理员抢二院区任务 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode) $((J $r).message)"

# --- 二院区护理员：派给自己的任务可见可完成 ---
$f = FindTask $tok2 $tA.id
Check '二院区护理员能看到派给自己的任务' ($null -ne $f.Found) "total=$($f.Total)"

# --- 显式 orgId 造二院区抢单池任务 ---
$r = NewTask $tokA @{
    elderId = 16; shiftDate = $today; timeSlot = '夜间'; content = "L1d 二院区抢单池-$rand"; orgId = $org2
}
$tB = (J $r).data
Check '显式 orgId 生效（未指派任务落二院区）' ($r.StatusCode -eq 200 -and $tB.orgId -eq $org2 -and $null -eq $tB.executorId) "orgId=$($tB.orgId) executor=$($tB.executorId)"

$f = FindTask $tok1 $tB.id
Check '一院区护理员看不到二院区抢单池任务' ($null -eq $f.Found) "total=$($f.Total) 命中=$(if ($null -eq $f.Found) { 0 } else { 1 })"

$r = Req -Method POST -Path "/api/v1/care-tasks/$($tB.id)/claim" -Token $tok1
Check '一院区护理员抢二院区抢单池 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$($tB.id)/claim" -Token $tok2
Check '二院区护理员接本院区抢单池任务成功' ($r.StatusCode -eq 200 -and (J $r).data.executorId -eq $id2) "executor=$((J $r).data.executorId)"

# --- 不传 orgId 时落管理侧本院区（一院区）---
$r = NewTask $tokA @{
    elderId = 16; shiftDate = $today; timeSlot = '早'; content = "L1d 一院区抢单池-$rand"
}
$tC = (J $r).data
Check '管理侧建单不传 orgId 时自动落本院区' ($r.StatusCode -eq 200 -and $tC.orgId -eq 1) "orgId=$($tC.orgId) orgName=$($tC.orgName)"

$f = FindTask $tok1 $tC.id
Check '一院区护理员能看到本院区抢单池任务' ($null -ne $f.Found) "total=$($f.Total)"

$f = FindTask $tok2 $tC.id
Check '二院区护理员看不到一院区抢单池任务' ($null -eq $f.Found) "total=$($f.Total) 命中=$(if ($null -eq $f.Found) { 0 } else { 1 })"

$r = Req -Method POST -Path "/api/v1/care-tasks/$($tC.id)/claim" -Token $tok1
Check '一院区护理员接本院区抢单池任务成功' ($r.StatusCode -eq 200 -and (J $r).data.executorId -eq $id1) "executor=$((J $r).data.executorId)"

# --- 完成 → 护理记录继承任务院区 ---
$r = Req -Method POST -Path "/api/v1/care-tasks/$($tC.id)/done" -Token $tok1 -Body @{ note = '院区范围冒烟'; category = '护理'; source = 'APP' }
Check '一院区护理员完成自己的任务 → DONE' ($r.StatusCode -eq 200 -and (J $r).data.status -eq 'DONE') "status=$((J $r).data.status)"

$r = Req -Path "/api/v1/care-records?page=1&size=20&taskId=$($tC.id)" -Token $tokA
$rec = @((J $r).data.records)[0]
Check '护理记录继承任务院区（org=1）' ($null -ne $rec -and $rec.orgId -eq 1) "recordId=$($rec.id) orgId=$($rec.orgId)"

# --- 管理侧不受院区限制 ---
# 坑 41（v5.13 起全部断言统一走 helper 里的 FindTask）：列表升序分页、单页 200，库内累积超 200 后第一页不含新任务。
$found = FindTask $tokA $tB.id
Check '管理侧列表能看到二院区任务（不受范围限制）' ($null -ne $found.Found) "total=$($found.Total)"
Check '管理侧列表项带院区名称' ($found.Found.orgName -eq '示范养老机构-二院区') "orgName=$($found.Found.orgName)"

# --- 租户隔离仍成立 ---
$t2a = Login 'T2' 't2admin'
$r = Req -Path '/api/v1/care-tasks?page=1&size=200' -Token $t2a.data.token
Check 't2admin 任务列表为空（租户隔离）' ((J $r).data.total -eq 0) "total=$((J $r).data.total)"

# --- 汇总 ---
$script:rows | Format-Table -AutoSize | Out-String -Width 220
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
if ($fail -eq 0) {
    "全部通过（$($script:rows.Count) 条）。"
    exit 0
} else {
    "失败 $fail / $($script:rows.Count) 条。"
    exit 1
}
