#!/usr/bin/env pwsh
# L1e 院区趋势（v3.9）端到端冒烟。前置：dev-up 跑过、应用在 $BaseUrl、admin/staff1/campus2 可用。
# 覆盖：区间必填 / 日期与分组校验 / 分桶数量与边界 / 完成率口径 / 在住流水链 / 与总览同数 /
#       钉院区（400/403/200）/ 范围收窄（campus2 只本院子）/ 造一条任务看它进桶再清掉。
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
$sevenFrom = (Get-Date).AddDays(-6).ToString('yyyy-MM-dd')

# --- 账号 ---
$adminJ = Login 'DEMO' 'admin'
$tokA = $adminJ.data.token
Check 'admin（ORG_ADMIN / ALL）登录' ($tokA.Length -gt 10) "userId=$($adminJ.data.userId)"

$staffJ = Login 'DEMO' 'staff1'
$tokS = $staffJ.data.token
$staffId = $staffJ.data.userId
Check 'staff1 登录（只 data.care.execute）' ($tokS.Length -gt 10 -and -not (@($staffJ.data.perms) -contains 'data.bed.manage')) "perms=$(@($staffJ.data.perms) -join ',')"

$campusJ = Login 'DEMO' 'campus2'
$tokC = $campusJ.data.token
Check 'campus2（CAMPUS_ADMIN / ORG，绑二院区）登录' ($tokC.Length -gt 10) "userId=$($campusJ.data.userId)"

# --- 参数校验 ---
$r = Req -Path '/api/v1/reports/campus-trend' -Token $tokA
Check '不给区间 → 400（趋势必须带 from/to）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom" -Token $tokA
Check '只给 from → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$today&to=$sevenFrom" -Token $tokA
Check 'from 晚于 to → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/reports/campus-trend?from=abc&to=2026-12-27' -Token $tokA
Check '非法日期 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&groupBy=MONTH" -Token $tokA
Check 'groupBy=MONTH → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/reports/campus-trend?from=2025-01-01&to=2026-12-27' -Token $tokA
Check '按日跨 700 天 → 400（超过 120 个桶）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&groupBy=week" -Token $tokA
Check 'groupBy 小写 week 也认（容忍大小写）' ($r.StatusCode -eq 200 -and (J $r).data.groupBy -eq 'WEEK') "HTTP $($r.StatusCode)"

# --- 按日分桶：边界与内部自洽 ---
$d = (J (Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today" -Token $tokA)).data
$bk = @($d.buckets)
Check '7 天区间 = 7 个桶' ($bk.Count -eq 7) "count=$($bk.Count) groupBy=$($d.groupBy)"
Check '首桶起点 = from、末桶终点 = to' ($bk[0].from -eq $sevenFrom -and $bk[-1].to -eq $today) "first=$($bk[0].from) lastTo=$($bk[-1].to)"
$contOk = $true
for ($i = 1; $i -lt $bk.Count; $i++) {
    $prev = [datetime]$bk[$i - 1].from
    if ($bk[$i].from -ne $prev.AddDays(1).ToString('yyyy-MM-dd')) { $contOk = $false }
}
Check '按日桶起始日逐日连续、无空洞' $contOk "labels=$(@($bk | ForEach-Object { $_.label }) -join ',')"
$chainOk = $true
$prevEnd = $d.totals.residentStart
$snapBuckets = 0
for ($i = 0; $i -lt $bk.Count; $i++) {
    if ($bk[$i].netChange -ne ($bk[$i].admissionCount - $bk[$i].dischargeCount)) { $chainOk = $false }
    $flowEnd = $prevEnd + $bk[$i].netChange
    if ($bk[$i].residentSource -eq 'DERIVED') {
        if ($bk[$i].residentEnd -ne $flowEnd) { $chainOk = $false }
    } else {
        $snapBuckets++
    }
    $prevEnd = $flowEnd
}
Check '期末在住链：DERIVED 桶严格等于「上桶流水累计 + 净变化」；快照桶只校验净变化本身（v4.6 起留档值可以不等于流水）' $chainOk "start=$($d.totals.residentStart) end=$($d.totals.residentEnd) 快照桶=$snapBuckets"
Check '末桶期末在住 = totals.residentEnd' ($bk[-1].residentEnd -eq $d.totals.residentEnd) "last=$($bk[-1].residentEnd) totals=$($d.totals.residentEnd)"

$sumTask = ($bk | Measure-Object -Property taskTotal -Sum).Sum
$sumIn = ($bk | Measure-Object -Property admissionCount -Sum).Sum
$sumOut = ($bk | Measure-Object -Property dischargeCount -Sum).Sum
Check 'Σ桶任务 = totals.taskTotal' ($sumTask -eq $d.totals.taskTotal) "sum=$sumTask totals=$($d.totals.taskTotal)"
Check 'Σ桶入住/退院 = totals' ($sumIn -eq $d.totals.admissionCount -and $sumOut -eq $d.totals.dischargeCount) "in=$sumIn/$($d.totals.admissionCount) out=$sumOut/$($d.totals.dischargeCount)"

$rateOk = $true
foreach ($b in $bk) {
    $expect = if ($b.taskTotal -eq 0) { $null } else { [Math]::Round($b.taskDone * 100.0 / $b.taskTotal, 1) }
    if ($null -eq $expect) {
        if ($null -ne $b.taskDoneRate) { $rateOk = $false }
    } elseif ([Math]::Abs($b.taskDoneRate - $expect) -gt 0.15) {
        $rateOk = $false
    }
    if ($null -ne $b.taskDoneRate -and ($b.taskDoneRate -lt 0 -or $b.taskDoneRate -gt 100)) { $rateOk = $false }
}
Check '每桶完成率 = 已完成 / 新开（0 任务记 null，不拿 0 冒充）' $rateOk "rates=$(@($bk | ForEach-Object { $_.taskDoneRate }) -join ',')"
Check '每桶四个状态数之和 = 新开任务' ((@($bk | Where-Object { ($_.taskDone + $_.taskPending + $_.taskSkipped) -ne $_.taskTotal }).Count) -eq 0) "不等于的桶数=$(@($bk | Where-Object { ($_.taskDone + $_.taskPending + $_.taskSkipped) -ne $_.taskTotal }).Count)"

# --- 按周分桶 ---
$w = (J (Req -Path '/api/v1/reports/campus-trend?from=2026-11-01&to=2026-12-27&groupBy=WEEK' -Token $tokA)).data
$wb = @($w.buckets)
Check '2026-11-01~12-27 按周 = 9 个桶' ($wb.Count -eq 9) "count=$($wb.Count)"
Check '按周首桶起点 = from、末桶终点 = to' ($wb[0].from -eq '2026-11-01' -and $wb[-1].to -eq '2026-12-27') "first=$($wb[0].from) lastTo=$($wb[-1].to)"
$weekStepOk = $true
for ($i = 1; $i -lt $wb.Count; $i++) {
    $prev = [datetime]$wb[$i - 1].from
    if ($wb[$i].from -ne $prev.AddDays(7).ToString('yyyy-MM-dd')) { $weekStepOk = $false }
}
Check '按周桶间隔 7 天（末桶可不足 7 天）' $weekStepOk "labels=$(@($wb | ForEach-Object { $_.label }) -join ',')"
$weekSum = ($wb | Measure-Object -Property taskTotal -Sum).Sum
Check '按周 Σ桶任务 = 按周 totals.taskTotal' ($weekSum -eq $w.totals.taskTotal) "sum=$weekSum totals=$($w.totals.taskTotal)"

# --- 与总览同数（同一区间、同一范围）---
$ov = (J (Req -Path "/api/v1/reports/campus-overview?from=$sevenFrom&to=$today" -Token $tokA)).data
Check '趋势期末快照 = 总览在住合计' ($d.totals.residentSnapshot -eq $ov.totals.residentCount) "trend=$($d.totals.residentSnapshot) overview=$($ov.totals.residentCount)"
Check '趋势任务数 = 总览院区任务合计 + 公共池' ($d.totals.taskTotal -eq ($ov.totals.taskTotal + $ov.totals.taskUnassigned)) "trend=$($d.totals.taskTotal) overview=$($ov.totals.taskTotal)+$($ov.totals.taskUnassigned)"
Check '快照与流水末值的差额 = residentDrift（自洽）' (($d.totals.residentSnapshot - $d.totals.residentEnd) -eq $d.totals.residentDrift) "snapshot=$($d.totals.residentSnapshot) end=$($d.totals.residentEnd) drift=$($d.totals.residentDrift)"

# --- 钉院区 ---
$o4 = (J (Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&orgId=4" -Token $tokA)).data
$row4 = @($ov.orgs | Where-Object { $_.orgId -eq 4 })[0]
Check 'admin 钉 orgId=4 → 归并到二院区且带名字' ($o4.orgId -eq 4 -and $o4.orgName -eq '示范养老机构-二院区') "orgName=$($o4.orgName)"
Check '钉院区后快照 = 总览二院区行在住' ($o4.totals.residentSnapshot -eq $row4.residentCount) "trend=$($o4.totals.residentSnapshot) overview=$($row4.residentCount)"
Check '钉院区后任务数 = 总览二院区行任务' ($o4.totals.taskTotal -eq $row4.taskTotal) "trend=$($o4.totals.taskTotal) overview=$($row4.taskTotal)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&orgId=999999" -Token $tokA
Check '不存在的 orgId → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&orgId=0" -Token $tokA
Check 'orgId=0 → 400（不能拿 0 当院区）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 范围收窄 ---
$cd = (J (Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today" -Token $tokC)).data
Check 'campus2 不钉院区 → tenantWide=false（只本院区）' ($cd.tenantWide -eq $false -and @($cd.scopeOrgIds).Count -eq 1) "scopeOrgIds=$(@($cd.scopeOrgIds) -join ',')"
Check 'campus2 趋势快照 = 自家总览在住（不是全机构 41）' ($cd.totals.residentSnapshot -eq $row4.residentCount) "trend=$($cd.totals.residentSnapshot) campusRow=$($row4.residentCount)"
Check 'campus2 趋势任务 = 自家总览任务（不含一院区）' ($cd.totals.taskTotal -eq $row4.taskTotal) "trend=$($cd.totals.taskTotal) campusRow=$($row4.taskTotal)"
$c4 = (J (Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&orgId=4" -Token $tokC)).data
Check 'campus2 钉自己院区 = 200 且落名字' ($c4.orgId -eq 4 -and $c4.orgName -eq '示范养老机构-二院区') "orgName=$($c4.orgName)"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today" -Token $tokS
Check 'staff1（无 data.bed.manage）→ 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 造一条任务：看它进今日桶，完成后改完成率，最后清掉 ---
$base = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
$baseBucket = @($base.buckets)[0]
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = 16; executorId = $staffId; shiftDate = $today; timeSlot = '中'; content = "趋势进桶验证-$rand"
}
$newTaskId = (J $r).data.id
Check '管理员建一条派给 staff1 的任务' ($r.StatusCode -eq 200 -and $newTaskId -gt 0) "taskId=$newTaskId"

$after = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
$afterBucket = @($after.buckets)[0]
Check '新任务进今日桶：taskTotal +1、taskPending +1' (($afterBucket.taskTotal -eq $baseBucket.taskTotal + 1) -and ($afterBucket.taskPending -eq $baseBucket.taskPending + 1)) "before=$($baseBucket.taskTotal)/$($baseBucket.taskPending) after=$($afterBucket.taskTotal)/$($afterBucket.taskPending)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$newTaskId/done" -Token $tokS -Body '{}'
Check 'staff1 完成该任务' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$done1 = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
$done1Bucket = @($done1.buckets)[0]
Check '完成后：taskDone +1、taskPending 回到基线' (($done1Bucket.taskDone -eq $baseBucket.taskDone + 1) -and ($done1Bucket.taskPending -eq $baseBucket.taskPending)) "done=$($done1Bucket.taskDone) pending=$($done1Bucket.taskPending)"
Check '完成后完成率按新分母重算（不沿用旧值）' ($done1Bucket.taskDoneRate -eq [Math]::Round($done1Bucket.taskDone * 100.0 / $done1Bucket.taskTotal, 1)) "rate=$($done1Bucket.taskDoneRate) calc=$([Math]::Round($done1Bucket.taskDone * 100.0 / $done1Bucket.taskTotal, 1))"

$null = Req -Method DELETE -Path "/api/v1/care-tasks/$newTaskId" -Token $tokA
$clean = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
Check '删除任务后趋势回到基线（软删不进桶）' (@($clean.buckets)[0].taskTotal -eq $baseBucket.taskTotal) "after=$(@($clean.buckets)[0].taskTotal) base=$($baseBucket.taskTotal)"

# --- v4.5 按院区并列（campuses）---
$campuses = @($d.campuses)
Check 'campuses 条数 = 总览院区行数' ($campuses.Count -eq @($ov.orgs).Count) "campuses=$($campuses.Count) overview=$(@($ov.orgs).Count)"
$orgNode = @($campuses | Where-Object { $_.orgId -eq 1 -and $_.orgType -eq 'ORG' })
$campusNode = @($campuses | Where-Object { $_.orgId -eq 4 -and $_.orgType -eq 'CAMPUS' })
Check 'campuses 覆盖一院区（ORG）与二院区（CAMPUS）' ($orgNode.Count -eq 1 -and $campusNode.Count -eq 1) "ids=$(($campuses | ForEach-Object { "$($_.orgId):$($_.orgType)" }) -join ',')"
$sumCampusTask = ($campuses | ForEach-Object { $_.totals.taskTotal } | Measure-Object -Sum).Sum
Check 'Σ院区任务 + 公共池 = 合计任务' (($sumCampusTask + $d.totals.taskUnassigned) -eq $d.totals.taskTotal) "sum=$sumCampusTask + unassigned=$($d.totals.taskUnassigned) vs total=$($d.totals.taskTotal)"
$sumCampusEnd = ($campuses | ForEach-Object { $_.totals.residentEnd } | Measure-Object -Sum).Sum
Check 'Σ院区期末在住 = 合计期末在住' ($sumCampusEnd -eq $d.totals.residentEnd) "sum=$sumCampusEnd vs $($d.totals.residentEnd)"
$sumIn = ($campuses | ForEach-Object { $_.totals.admissionCount } | Measure-Object -Sum).Sum
$sumOut = ($campuses | ForEach-Object { $_.totals.dischargeCount } | Measure-Object -Sum).Sum
Check 'Σ院区入住/退院 = 合计入住/退院' (($sumIn -eq $d.totals.admissionCount) -and ($sumOut -eq $d.totals.dischargeCount)) "in=$sumIn/$($d.totals.admissionCount) out=$sumOut/$($d.totals.dischargeCount)"
$bucketMismatch = 0
for ($i = 0; $i -lt @($d.buckets).Count; $i++) {
    $bt = 0
    foreach ($s in $campuses) { $bt += @($s.buckets)[$i].taskTotal }
    if ($bt -ne @($d.buckets)[$i].taskTotal) { $bucketMismatch++ }
}
Check '每桶 Σ院区任务 = 该桶合计任务（逐桶核对）' ($bucketMismatch -eq 0) "mismatch=$bucketMismatch buckets=$(@($d.buckets).Count)"
$seriesBucketOk = $true
foreach ($s in $campuses) { if (@($s.buckets).Count -ne @($d.buckets).Count) { $seriesBucketOk = $false } }
Check '每条 series 桶数与合计一致' $seriesBucketOk "series=$(($campuses | ForEach-Object { @($_.buckets).Count }) -join ',') total=$(@($d.buckets).Count)"
Check 'series 里不带 taskUnassigned（公共池不进院区）' ($null -eq @($campuses)[0].totals.taskUnassigned) "taskUnassigned=$(@($campuses)[0].totals.taskUnassigned)"
$rowMismatch = 0
foreach ($s in $campuses) {
    $o = @($ov.orgs | Where-Object { $_.orgId -eq $s.orgId })[0]
    if (($s.totals.taskTotal -ne $o.taskTotal) -or ($s.totals.residentSnapshot -ne $o.residentCount)) { $rowMismatch++ }
}
Check '每条 series 与总览同院区行同数（任务/在住）' ($rowMismatch -eq 0) "mismatch=$rowMismatch"
Check '钉院区后 campuses 只有一条且与合计同数' (@($o4.campuses).Count -eq 1 -and @($o4.campuses)[0].orgId -eq 4 -and @($o4.campuses)[0].totals.taskTotal -eq $o4.totals.taskTotal) "count=$(@($o4.campuses).Count) seriesTask=$(@($o4.campuses)[0].totals.taskTotal) totalTask=$($o4.totals.taskTotal)"
Check 'campus2 不钉院区 → campuses 只有自家一条' (@($cd.campuses).Count -eq 1 -and @($cd.campuses)[0].orgId -eq 4) "ids=$((@($cd.campuses) | ForEach-Object { $_.orgId }) -join ',')"
$r = Req -Path "/api/v1/reports/campus-trend?from=$sevenFrom&to=$today&orgId=1" -Token $tokC
Check 'campus2 钉一院区（越权）→ 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
Check '未截断时 range.seriesTruncated = false' ($d.range.seriesTruncated -eq $false) "truncated=$($d.range.seriesTruncated)"

# --- v4.5 趋势 CSV（写临时文件读字节，BOM 与行数才判得准）---
$csvTmp = Join-Path $env:TEMP "trend_v45_$rand.csv"
$exp = @($d.buckets).Count
$r = Invoke-WebRequest -Method GET -Uri "$BaseUrl/api/v1/reports/campus-trend/export?from=$sevenFrom&to=$today&groupBy=DAY" -Headers @{ Authorization = "Bearer $tokA" } -OutFile $csvTmp -SkipHttpErrorCheck -PassThru
$bytes = [IO.File]::ReadAllBytes($csvTmp)
$text = [Text.Encoding]::UTF8.GetString($bytes)
$dataLines = @($text -split "`n" | Where-Object { $_.Trim() -ne '' -and $_ -notmatch '^#' })
$expectRows = 1 + ($exp * (1 + $campuses.Count))
Check '趋势 CSV 200 且带 UTF-8 BOM' ($r.StatusCode -eq 200 -and $bytes[0] -eq 0xEF -and $bytes[1] -eq 0xBB -and $bytes[2] -eq 0xBF) "HTTP $($r.StatusCode) bom=$($bytes[0]),$($bytes[1]),$($bytes[2])"
Check '趋势 CSV 表头 14 列且首列是「范围」' ($dataLines[0].StartsWith('范围,院区ID,院区,') -and ($dataLines[0] -split ',').Count -eq 14) "cols=$(($dataLines[0] -split ',').Count)"
Check '趋势 CSV 行数 = 1 表头 + 桶数 × (1 合计 + 院区数)' ($dataLines.Count -eq $expectRows) "rows=$($dataLines.Count) expect=$expectRows buckets=$exp campuses=$($campuses.Count)"
Check 'CSV 合计行在前（首数据行 = 合计，院区ID 空）' ($dataLines[1].StartsWith('合计,,全部院区,')) "line2=$($dataLines[1])"
Check 'CSV 末行是院区行（不是合计）' ($dataLines[$dataLines.Count - 1].StartsWith('院区,')) "last=$($dataLines[$dataLines.Count - 1])"
Check 'CSV 尾注说明公共池不计入院区行' (@($text -split "`n" | Where-Object { $_ -match '^# 公共池' }).Count -eq 1) "note=$(($text -split "`n" | Where-Object { $_ -match '^# 公共池' }) -join '|')"
$r = Invoke-WebRequest -Method GET -Uri "$BaseUrl/api/v1/reports/campus-trend/export?from=$sevenFrom&to=$today&groupBy=WEEK&orgId=4" -Headers @{ Authorization = "Bearer $tokA" } -OutFile $csvTmp -SkipHttpErrorCheck -PassThru
$disp = ($r.Headers['Content-Disposition'] -join ';')
Check '趋势 CSV 钉院区 + WEEK：文件名带 -WEEK 与 -org4' ($disp -match '-WEEK-org4\.csv') "disp=$disp"
$r = Invoke-WebRequest -Method GET -Uri "$BaseUrl/api/v1/reports/campus-trend/export?from=$today&to=$sevenFrom" -Headers @{ Authorization = "Bearer $tokA" } -SkipHttpErrorCheck
Check '趋势 CSV 反向区间 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Invoke-WebRequest -Method GET -Uri "$BaseUrl/api/v1/reports/campus-trend/export?from=$sevenFrom&to=$today" -Headers @{ Authorization = "Bearer $tokS" } -SkipHttpErrorCheck
Check '趋势 CSV staff1（无 data.bed.manage）→ 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
Remove-Item -LiteralPath $csvTmp -ErrorAction SilentlyContinue

# --- v4.6 在住按日快照（记录 today / 回填历史 / 来源标注 / 覆盖判据）---
$Db = 'kangyang_poc'
function Sql([string]$q) {
    $out = $q | & cmd /c "docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N --default-character-set=utf8mb4 $Db" 2>$null
    return (@($out) | ForEach-Object { ([string]$_).Trim() }) -join '|'
}
$yesterday = (Get-Date).AddDays(-1).ToString('yyyy-MM-dd')

$hasTable = Sql "select count(*) from information_schema.tables where table_schema='$Db' and table_name='occupancy_snapshots';"
Check 'V7 迁移生效：occupancy_snapshots 已建（poc 库）' ($hasTable -eq '1') "count=$hasTable"
$hasKey = Sql "select count(*) from information_schema.statistics where table_schema='$Db' and table_name='occupancy_snapshots' and index_name='uniq_occupancy_snapshot';"
Check '唯一键 uniq_occupancy_snapshot 存在（租户 + 院区 + 日期三列）' ($hasKey -eq '3') "cols=$hasKey"

# 可重跑：清掉今天与昨天的行，后面每条断言都从干净状态起
$null = Sql "delete from occupancy_snapshots where tenant_id = 1 and snapshot_date in ('$today', '$yesterday');"
$beforeRows = Sql "select count(*) from occupancy_snapshots where tenant_id = 1 and snapshot_date in ('$today', '$yesterday');"
Check '前置清理：今天/昨天的快照行已清空' ($beforeRows -eq '0') "rows=$beforeRows"

# 清空后：今日桶没有快照 → DERIVED
$pre = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
Check '无快照时今日桶 residentSource = DERIVED' (@($pre.buckets)[0].residentSource -eq 'DERIVED') "src=$(@($pre.buckets)[0].residentSource)"

# --- 记录今天（admin，全范围）---
$rec = Req -Method POST -Path '/api/v1/reports/occupancy-snapshot' -Token $tokA
$recJ = J $rec
Check 'admin 记录今日快照 → 200、两个院区各一行' ($rec.StatusCode -eq 200 -and $recJ.data.nodes -eq 2 -and $recJ.data.written -eq 2 -and $recJ.data.source -eq 'SNAPSHOT') "HTTP $($rec.StatusCode) nodes=$($recJ.data.nodes) written=$($recJ.data.written)"
$rowsToday = Sql "select count(*) from occupancy_snapshots where tenant_id = 1 and snapshot_date = '$today';"
Check '库里今天恰好 2 行（org1 + org4 各一行）' ($rowsToday -eq '2') "rows=$rowsToday"

$afterRec = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
$ovNow = (J (Req -Path '/api/v1/reports/campus-overview' -Token $tokA)).data
Check '记录后今日桶来源 = SNAPSHOT' (@($afterRec.buckets)[0].residentSource -eq 'SNAPSHOT') "src=$(@($afterRec.buckets)[0].residentSource)"
Check '快照在住 = 总览在住合计（同一口径）' (@($afterRec.buckets)[0].residentEnd -eq $ovNow.totals.residentCount) "snap=$(@($afterRec.buckets)[0].residentEnd) overview=$($ovNow.totals.residentCount)"
Check '记录后末值 = 当前快照，residentDrift = 0' ($afterRec.totals.residentDrift -eq 0) "drift=$($afterRec.totals.residentDrift)"
Check 'snapshotBuckets 记了 1 个（单桶区间全覆盖）' ($afterRec.totals.snapshotBuckets -eq 1) "buckets=$($afterRec.totals.snapshotBuckets)"

$rec2 = Req -Method POST -Path '/api/v1/reports/occupancy-snapshot' -Token $tokA
$rowsToday2 = Sql "select count(*) from occupancy_snapshots where tenant_id = 1 and snapshot_date = '$today';"
Check '重复记录幂等：仍 2 行（原地 update，不追加）' ($rec2.StatusCode -eq 200 -and $rowsToday2 -eq '2') "HTTP $($rec2.StatusCode) rows=$rowsToday2"

# --- 回填昨天 ---
$bf = Req -Method POST -Path "/api/v1/reports/occupancy-snapshot/backfill?from=$yesterday&to=$yesterday" -Token $tokA
$bfJ = J $bf
Check 'admin 回填昨天 → 200、1 天 × 2 院区 = 2 行' ($bf.StatusCode -eq 200 -and $bfJ.data.days -eq 1 -and $bfJ.data.written -eq 2) "HTTP $($bf.StatusCode) days=$($bfJ.data.days) written=$($bfJ.data.written)"
$srcY = Sql "select group_concat(distinct source) from occupancy_snapshots where tenant_id = 1 and snapshot_date = '$yesterday';"
Check '回填行来源记 BACKFILL（不是 SNAPSHOT）' ($srcY -eq 'BACKFILL') "source=$srcY"

$twoDay = (J (Req -Path "/api/v1/reports/campus-trend?from=$yesterday&to=$today" -Token $tokA)).data
$tb = @($twoDay.buckets)
Check '昨天的桶来源 = BACKFILL' ($tb[0].residentSource -eq 'BACKFILL') "src=$($tb[0].residentSource)"
Check '今天的桶来源 = SNAPSHOT' ($tb[1].residentSource -eq 'SNAPSHOT') "src=$($tb[1].residentSource)"
Check '回填值 = 流水反推值（同一段反推，不另算一套）' ($tb[0].residentEnd -eq ($twoDay.totals.residentStart + $tb[0].netChange)) "end=$($tb[0].residentEnd) start=$($twoDay.totals.residentStart) net=$($tb[0].netChange)"

$r = Req -Method POST -Path "/api/v1/reports/occupancy-snapshot/backfill?from=$yesterday&to=$today" -Token $tokA
Check '回填到今天 → 400（今天留给实测）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/reports/occupancy-snapshot/backfill?to=$yesterday" -Token $tokA
Check '回填缺 from → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$bfFrom = (Get-Date).AddDays(-130).ToString('yyyy-MM-dd')
$r = Req -Method POST -Path "/api/v1/reports/occupancy-snapshot/backfill?from=$bfFrom&to=$yesterday" -Token $tokA
Check '回填 130 天 → 400（上限 120 天）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/reports/occupancy-snapshot' -Token $tokS
Check 'staff1（无 data.bed.manage）记录快照 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/reports/occupancy-snapshot/backfill?from=$yesterday&to=$yesterday" -Token $tokS
Check 'staff1 回填 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# campus2 只记本院区
$null = Sql "delete from occupancy_snapshots where tenant_id = 1 and snapshot_date = '$today';"
$recC = J (Req -Method POST -Path '/api/v1/reports/occupancy-snapshot' -Token $tokC)
Check 'campus2 记录 → 只写自家 1 个院区' ($recC.data.nodes -eq 1 -and $recC.data.written -eq 1) "nodes=$($recC.data.nodes) written=$($recC.data.written)"
$rowsC = Sql "select count(*) from occupancy_snapshots where tenant_id = 1 and snapshot_date = '$today';"
Check 'campus2 落库 1 行（不越界写一院区）' ($rowsC -eq '1') "rows=$rowsC"

# --- 覆盖判据：部分覆盖不许冒充全量实测 ---
$partial = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
Check '只有二院区有今日快照 → 合计退回 DERIVED（部分覆盖不冒充）' (@($partial.buckets)[0].residentSource -eq 'DERIVED') "src=$(@($partial.buckets)[0].residentSource)"
$campusSeries = @($partial.campuses | Where-Object { $_.orgId -eq 4 })[0]
Check '二院区自己的 series 仍是 SNAPSHOT（它确实全覆盖）' (@($campusSeries.buckets)[0].residentSource -eq 'SNAPSHOT') "src=$(@($campusSeries.buckets)[0].residentSource)"
$null = Req -Method POST -Path '/api/v1/reports/occupancy-snapshot' -Token $tokA
$full = (J (Req -Path "/api/v1/reports/campus-trend?from=$today&to=$today" -Token $tokA)).data
Check '补齐一院区后合计回 SNAPSHOT' (@($full.buckets)[0].residentSource -eq 'SNAPSHOT') "src=$(@($full.buckets)[0].residentSource)"

# --- BACKFILL 永远不覆盖 SNAPSHOT ---
$null = Sql "update occupancy_snapshots set source = 'SNAPSHOT', resident_count = 999 where tenant_id = 1 and campus_id = 1 and snapshot_date = '$yesterday';"
$null = Req -Method POST -Path "/api/v1/reports/occupancy-snapshot/backfill?from=$yesterday&to=$yesterday" -Token $tokA
$keep = Sql "select concat(resident_count, '|', source) from occupancy_snapshots where tenant_id = 1 and campus_id = 1 and snapshot_date = '$yesterday';"
Check '回填不覆盖实测行（值 999、来源仍 SNAPSHOT）' ($keep -eq '999|SNAPSHOT') "row=$keep"

Check 'range.scope 说清「快照优先 / 没有就反推」' ($full.range.scope -match '快照' -and $full.range.scope -match '反推') "scope=$($full.range.scope)"

# --- 收尾：清掉本轮造的快照行，演示库回到干净状态 ---
$null = Sql "delete from occupancy_snapshots where tenant_id = 1 and snapshot_date in ('$today', '$yesterday');"
$left = Sql "select count(*) from occupancy_snapshots where tenant_id = 1 and snapshot_date in ('$today', '$yesterday');"
Check '收尾：今天/昨天的快照行已清回 0' ($left -eq '0') "rows=$left"

# --- 汇总 ---
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
$script:rows | Format-Table -AutoSize | Out-String -Width 200 | Write-Host
"PASS=$pass FAIL=$fail"
if ($fail -gt 0) { exit 1 }
