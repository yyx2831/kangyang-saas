#!/usr/bin/env pwsh
# L1e 院区范围（床位 + 报表）端到端冒烟。前置：dev-up 跑过（含 seed_l1e_campus_admin）、应用在 $BaseUrl。
# 覆盖：院区管理员只看本院区床位、跨院区读/改/删/建 403、本院区可建可改可删、
#       ALL 角色（ORG_ADMIN）拿全量、院区报表按范围出一行/多行且数字与床位列表对得上、无 data.bed.manage 403。
# v5.15 补：业务工作台 /dashboard/overview 的今日四数与任务页 total 相等、report 与 /reports/campus-overview 逐项相等。
# v5.25 补：工作台的逾期数 = /care-tasks/overdue-summary 各院区之和（首页那条分布与卡上数字必须同口径，执行侧同样成立）。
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

$rand = Get-Random -Maximum 99999

# --- 账号 ---
$admin = Login 'DEMO' 'admin'
$tokA = $admin.data.token
Check 'admin（ORG_ADMIN / ALL）登录' ($tokA.Length -gt 10) "userId=$($admin.data.userId)"

$ca = Login 'DEMO' 'campus2'
$tokC = $ca.data.token
$permsC = @($ca.data.perms)
Check 'campus2（CAMPUS_ADMIN / ORG，绑二院区）登录' ($tokC.Length -gt 10) "userId=$($ca.data.userId) perms=$($permsC -join ',')"
Check 'campus2 权限点只有 data.bed.manage（没有档案/照护）' (($permsC -contains 'data.bed.manage') -and ($permsC.Count -eq 1)) "perms=$($permsC -join ',')"

$s1 = Login 'DEMO' 'staff1'
$tokS = $s1.data.token
$permsS = @($s1.data.perms)
Check 'staff1 没有 data.bed.manage' (-not ($permsS -contains 'data.bed.manage')) "perms=$($permsS -join ',')"

# --- 床位列表按院区收窄 ---
$lc = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $tokC)
$bedsC = @($lc.data.records)
Check 'campus2 床位列表 200 且有数据' ($lc.code -eq 0 -and $bedsC.Count -gt 0) "total=$($lc.data.total) count=$($bedsC.Count)"
Check 'campus2 列表每张床位都属于二院区（orgId=4）' ((@($bedsC | Where-Object { $_.orgId -ne 4 }).Count) -eq 0) "非4条数=$(@($bedsC | Where-Object { $_.orgId -ne 4 }).Count)"
$namesC = @($bedsC | ForEach-Object { $_.orgName } | Sort-Object -Unique)
Check 'campus2 列表 orgName 只有二院区' ($namesC.Count -eq 1 -and $namesC[0] -like '*二院区*') "orgNames=$($namesC -join ',')"

# v5.18：床位数已超过单页 200 上限（冒烟反复造床），只看第一页会出现「一院区占满 200 条、二院区一条不见」，
# 断言随即误判。改为按 total 翻页取全量（最多 5 页 / 1000 张），语义仍是「admin 能同时看到两个院区」。
$la = J (Req -Path '/api/v1/beds?page=1&size=200' -Token $tokA)
$bedsA = @($la.data.records)
$bPages = [int][Math]::Ceiling([double]$la.data.total / 200.0)
for ($bp = 2; $bp -le [Math]::Min(5, $bPages); $bp++) {
  $bedsA += @((J (Req -Path "/api/v1/beds?page=$bp&size=200" -Token $tokA)).data.records)
}
$namesA = @($bedsA | ForEach-Object { $_.orgName } | Sort-Object -Unique)
Check 'admin 列表同时出现一院区与二院区' ($namesA.Count -ge 2) "orgNames=$($namesA -join ',')"
Check 'admin 床位翻页取全量与 total 对齐（否则上面的双院区断言不可信）' ($bedsA.Count -eq [Math]::Min($la.data.total, 1000)) "取到=$($bedsA.Count) total=$($la.data.total) 页=$bPages"
Check 'admin 全量 > campus2 单院区（ALL 才拿全量）' ($la.data.total -gt $lc.data.total) "admin=$($la.data.total) campus2=$($lc.data.total)"

# --- 跨院区读/改/删/建：一律 403 ---
$bed1 = @($bedsA | Where-Object { $_.orgId -ne 4 -and $_.status -eq 'IDLE' }) | Select-Object -First 1
if (-not $bed1) { $bed1 = @($bedsA | Where-Object { $_.orgId -ne 4 }) | Select-Object -First 1 }
Check '取到一院区空闲床位做靶子' ($null -ne $bed1) "bedId=$($bed1.id) orgName=$($bed1.orgName)"

$r = Req -Path "/api/v1/beds/$($bed1.id)" -Token $tokC
$j = J $r
Check 'campus2 读一院区床位 → 403 且话术含「院区」' ($r.StatusCode -eq 403 -and $j.message -like '*院区*') "HTTP $($r.StatusCode) msg=$($j.message)"
$r = Req -Method PATCH -Path "/api/v1/beds/$($bed1.id)" -Token $tokC -Body @{ roomNo = 'X' }
Check 'campus2 改一院区床位 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method DELETE -Path "/api/v1/beds/$($bed1.id)" -Token $tokC
Check 'campus2 删一院区床位 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/beds' -Token $tokC -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{ orgId = $bed1.orgId; roomNo = "X-$rand"; bedNo = "X-$rand" }
$j = J $r
Check 'campus2 在一院区建床 → 403 且话术含「院区」' ($r.StatusCode -eq 403 -and $j.message -like '*院区*') "HTTP $($r.StatusCode) msg=$($j.message)"

# --- 本院区可建 / 可改 / 可删 ---
$r = Req -Method POST -Path '/api/v1/beds' -Token $tokC -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{ orgId = 4; roomNo = "C-$rand"; bedNo = "C-$rand" }
$j = J $r
$bedC = $j.data.id
Check 'campus2 在二院区建床 → 200' ($r.StatusCode -eq 200 -and $bedC) "HTTP $($r.StatusCode) id=$bedC"
Check '新床位带回院区名（orgName=二院区）' ($j.data.orgName -like '*二院区*') "orgName=$($j.data.orgName)"

$rc1 = J (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
$bedTotalAfterCreate = @($rc1.data.orgs)[0].bedTotal
Check '报表随建床实时 +1' ($bedTotalAfterCreate -eq ($lc.data.total + 1)) "before=$($lc.data.total) after=$bedTotalAfterCreate"

$r = Req -Method PATCH -Path "/api/v1/beds/$bedC" -Token $tokC -Body @{ status = 'MAINTENANCE' }
Check 'campus2 改本院区床位状态 → 200' ($r.StatusCode -eq 200 -and (J $r).data.status -eq 'MAINTENANCE') "HTTP $($r.StatusCode)"
$r = Req -Method GET -Path "/api/v1/beds/$bedC" -Token $tokC
Check 'campus2 读本院区床位 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method DELETE -Path "/api/v1/beds/$bedC" -Token $tokC
Check 'campus2 删本院区床位 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/beds/$bedC" -Token $tokC
Check '删完再读 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# --- ALL 角色跨院区仍可写（org 管理能力没被收掉） ---
$r = Req -Method POST -Path '/api/v1/beds' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{ orgId = 4; roomNo = "A-$rand"; bedNo = "A-$rand" }
$j = J $r
$bedA4 = $j.data.id
Check 'admin（ALL）在二院区建床 → 200' ($r.StatusCode -eq 200 -and $bedA4) "HTTP $($r.StatusCode) id=$bedA4"
$r = Req -Method DELETE -Path "/api/v1/beds/$bedA4" -Token $tokA
Check 'admin 删自己建的二院区床 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 院区报表 ---
$rc = J (Req -Path '/api/v1/reports/campus-overview' -Token $tokC)
$orgsC = @($rc.data.orgs)
Check 'campus2 报表 200 且只有 1 个院区' ($rc.code -eq 0 -and $orgsC.Count -eq 1) "orgs=$($orgsC.Count) scopeOrgIds=$($rc.data.scopeOrgIds -join ',')"
Check 'campus2 报表那行就是二院区、tenantWide=false' (($orgsC[0].orgId -eq 4) -and (-not $rc.data.tenantWide)) "orgId=$($orgsC[0].orgId) tenantWide=$($rc.data.tenantWide)"
Check 'campus2 报表 scopeOrgIds 与行一致' (@($rc.data.scopeOrgIds) -contains 4 -and @($rc.data.scopeOrgIds).Count -eq 1) "scopeOrgIds=$($rc.data.scopeOrgIds -join ',')"
Check 'campus2 报表 bedTotal == 床位列表 total' ($orgsC[0].bedTotal -eq $lc.data.total) "report=$($orgsC[0].bedTotal) list=$($lc.data.total)"
Check 'campus2 报表 空闲+占用+维护 == 总数' (($orgsC[0].bedIdle + $orgsC[0].bedOccupied + $orgsC[0].bedMaintenance) -eq $orgsC[0].bedTotal) "idle=$($orgsC[0].bedIdle) occ=$($orgsC[0].bedOccupied) maint=$($orgsC[0].bedMaintenance) total=$($orgsC[0].bedTotal)"
Check 'campus2 报表使用率与占用/总数对得上（±0.1）' ([Math]::Abs($orgsC[0].bedUsageRate - ($orgsC[0].bedOccupied * 100 / $orgsC[0].bedTotal)) -le 0.1) "rate=$($orgsC[0].bedUsageRate) 精确=$([Math]::Round($orgsC[0].bedOccupied * 100 / $orgsC[0].bedTotal, 2))"
Check 'campus2 报表在住人数 > 0 且 <= 占用床位数' ($orgsC[0].residentCount -gt 0 -and $orgsC[0].residentCount -le $orgsC[0].bedOccupied) "residents=$($orgsC[0].residentCount) occupied=$($orgsC[0].bedOccupied)"
Check 'campus2 报表 totals 与单院区一致（orgCount=1）' ($rc.data.totals.bedTotal -eq $orgsC[0].bedTotal -and $rc.data.totals.orgCount -eq 1) "totals.bedTotal=$($rc.data.totals.bedTotal) orgCount=$($rc.data.totals.orgCount)"

$ra = J (Req -Path '/api/v1/reports/campus-overview' -Token $tokA)
$orgsA = @($ra.data.orgs)
Check 'admin 报表 200 且两个院区都在' ($ra.code -eq 0 -and $orgsA.Count -ge 2 -and @($orgsA | Where-Object { $_.orgId -eq 4 }).Count -eq 1) "orgs=$($orgsA.Count)"
Check 'admin 报表 tenantWide=true' ($ra.data.tenantWide -eq $true) "tenantWide=$($ra.data.tenantWide)"
Check 'admin 报表 totals.bedTotal == 床位列表 total' ($ra.data.totals.bedTotal -eq $la.data.total) "report=$($ra.data.totals.bedTotal) list=$($la.data.total)"
Check 'admin 报表 各院区 bedTotal 之和 == totals' (($orgsA | Measure-Object -Property bedTotal -Sum).Sum -eq $ra.data.totals.bedTotal) "sum=$(($orgsA | Measure-Object -Property bedTotal -Sum).Sum)"
Check 'admin 报表 taskUnassigned 是非负整数' ($ra.data.totals.taskUnassigned -ge 0) "taskUnassigned=$($ra.data.totals.taskUnassigned)"

$rs = Req -Path '/api/v1/reports/campus-overview' -Token $tokS
Check 'staff1（无 data.bed.manage）报表 → 403' ($rs.StatusCode -eq 403) "HTTP $($rs.StatusCode)"
$rs2 = Req -Path '/api/v1/beds?page=1&size=20' -Token $tokS
Check 'staff1 看床位列表 → 403' ($rs2.StatusCode -eq 403) "HTTP $($rs2.StatusCode)"

# --- v3.6：时间区间与 CSV 导出 ---
$today = (Get-Date).ToString('yyyy-MM-dd')
Check '无区间时 range.applied=false 且 scope 文案说明全量累计' ((-not $rc.data.range.applied) -and ($rc.data.range.scope -like '*全量累计*')) "scope=$($rc.data.range.scope)"

$rd = J (Req -Path "/api/v1/reports/campus-overview?from=$today&to=$today" -Token $tokC)
Check 'campus2 带今天区间 → 200 且 applied=true' ($rd.code -eq 0 -and $rd.data.range.applied -eq $true) "from=$($rd.data.range.from) to=$($rd.data.range.to)"
Check '区间报表床位/在住仍与不带区间一致（当前快照不受区间影响）' ((@($rd.data.orgs)[0].bedTotal -eq @($rc.data.orgs)[0].bedTotal) -and (@($rd.data.orgs)[0].residentCount -eq @($rc.data.orgs)[0].residentCount)) "bedTotal=$(@($rd.data.orgs)[0].bedTotal) resident=$(@($rd.data.orgs)[0].residentCount)"
Check '区间任务数 <= 全量任务数（区间只会更少）' (@($rd.data.orgs)[0].taskTotal -le @($rc.data.orgs)[0].taskTotal) "ranged=$(@($rd.data.orgs)[0].taskTotal) all=$(@($rc.data.orgs)[0].taskTotal)"
Check '区间 scope 文案点明「任务按创建时间、入住/退院按办理时间」' ($rd.data.range.scope -like '*任务按创建时间*' -and $rd.data.range.scope -like '*当前快照*') "scope=$($rd.data.range.scope)"

$r = Req -Path '/api/v1/reports/campus-overview?from=2026-13-45' -Token $tokC
Check '非法日期 → 400 且话术含 yyyy-MM-dd' ($r.StatusCode -eq 400 -and (J $r).message -like '*yyyy-MM-dd*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Path '/api/v1/reports/campus-overview?from=2026-12-26&to=2026-12-01' -Token $tokC
Check 'from 晚于 to → 400 且话术含「不能晚于」' ($r.StatusCode -eq 400 -and (J $r).message -like '*不能晚于*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Path '/api/v1/reports/campus-overview/export' -Token $tokC
$csvText = if ($r.Content -is [byte[]]) { [Text.Encoding]::UTF8.GetString($r.Content) } else { [string]$r.Content }
Check 'campus2 导出 CSV → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Check '导出 Content-Type 是 text/csv' ("$($r.Headers['Content-Type'])" -like 'text/csv*') "Content-Type=$($r.Headers['Content-Type'])"
Check '导出文件名带租户与区间（campus-report-1-all.csv）' ("$($r.Headers['Content-Disposition'])" -like '*campus-report-1-all.csv*') "Disposition=$($r.Headers['Content-Disposition'])"
Check '导出带 UTF-8 BOM（Excel 打开不乱码）' ($csvText.StartsWith([char]0xFEFF)) "首字符=$([int][char]$csvText[0])"
$csvLines = @($csvText.TrimStart([char]0xFEFF) -split "`n" | Where-Object { $_.Trim() -ne '' })
Check 'CSV 结构 = 表头 + 1 院区行 + 合计行 + 2 行注释' ($csvLines.Count -eq 5) "行数=$($csvLines.Count)"
Check 'CSV 表头含「区间入住」「区间退院」' ($csvLines[0] -like '*区间入住*' -and $csvLines[0] -like '*区间退院*') "header=$($csvLines[0])"
Check 'CSV 数据行院区名是二院区' ($csvLines[1] -like '*二院区*') "row=$($csvLines[1])"
$csvBedTotal = [long](($csvLines[1] -split ',')[3])
Check 'CSV 数据行 bedTotal 与接口一致（同一份聚合）' ($csvBedTotal -eq @($rc.data.orgs)[0].bedTotal) "csv=$csvBedTotal api=$(@($rc.data.orgs)[0].bedTotal)"
Check 'CSV 有合计行且与接口 totals 一致' ($csvLines[2] -like '*合计*' -and [long](($csvLines[2] -split ',')[3]) -eq $rc.data.totals.bedTotal) "合计行=$($csvLines[2])"
Check 'CSV 注释行说明公共池任务数' ($csvText -like '*公共池（未挂院区）任务*') "bytes=$($csvText.Length)"

$r = Req -Path '/api/v1/reports/campus-overview/export' -Token $tokS
Check 'staff1 导出 CSV → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/reports/campus-overview/export'
Check '无 token 导出 CSV → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

# --- 业务工作台（v5.15）：这一屏的数字必须与各业务页同一口径，不许出现「工作台说一套、报表页说一套」 ---
$d0 = J (Req -Path '/api/v1/dashboard/overview' -Token $tokA)
Check 'admin 工作台 overview → 200 且 date/range/today/report 齐' ($d0.data.date -and $d0.data.range.from -and $d0.data.today -and $d0.data.report) "date=$($d0.data.date)"
Check '窗口固定 7 天且 date = range.to' ($d0.data.range.days -eq 7 -and $d0.data.date -eq $d0.data.range.to) "days=$($d0.data.range.days) date=$($d0.data.date) to=$($d0.data.range.to)"
Check 'range.from 正好是 to 往前 6 天' (((Get-Date $d0.data.range.to).AddDays(-6)).ToString('yyyy-MM-dd') -eq $d0.data.range.from) "from=$($d0.data.range.from)"
$todayDate = $d0.data.date

$tp = [long](J (Req -Path "/api/v1/care-tasks?shiftDate=$todayDate&status=PENDING&size=1" -Token $tokA)).data.total
$tdn = [long](J (Req -Path "/api/v1/care-tasks?shiftDate=$todayDate&status=DONE&size=1" -Token $tokA)).data.total
$ts = [long](J (Req -Path "/api/v1/care-tasks?shiftDate=$todayDate&status=SKIPPED&size=1" -Token $tokA)).data.total
Check '今日待执行 = 任务页同一筛选的 total' ($tp -eq [long]$d0.data.today.pending) "dashboard=$($d0.data.today.pending) 任务页=$tp"
Check '今日已完成 = 任务页同一筛选的 total' ($tdn -eq [long]$d0.data.today.done) "dashboard=$($d0.data.today.done) 任务页=$tdn"
Check '今日已跳过 = 任务页同一筛选的 total' ($ts -eq [long]$d0.data.today.skipped) "dashboard=$($d0.data.today.skipped) 任务页=$ts"
$ovDb = [long](& docker exec -i -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N -B --default-character-set=utf8mb4 -e "select count(*) from care_tasks where shift_date < '$todayDate' and status='PENDING' and deleted_at is null" kangyang_poc)
Check '逾期未做 = 库内「班次日期早于今天 + 仍 PENDING」' ([long]$d0.data.today.overdue -eq $ovDb) "dashboard=$($d0.data.today.overdue) db=$ovDb"

# v5.16：工作台的逾期数字要能点开（overdue=true），两边必须是同一份口径
$ovList = J (Req -Path '/api/v1/care-tasks?overdue=true&size=1' -Token $tokA)
Check '工作台逾期未做 = /care-tasks?overdue=true 的 total（可下钻口径一致）' ([long]$d0.data.today.overdue -eq [long]$ovList.data.total) "dashboard=$($d0.data.today.overdue) list=$($ovList.data.total)"
$ovRows = @((J (Req -Path '/api/v1/care-tasks?overdue=true&size=100' -Token $tokA)).data.records)
$sumOv = @((J (Req -Path '/api/v1/care-tasks/overdue-summary' -Token $tokA)).data)
$sumOvTotal = ($sumOv | Measure-Object -Property count -Sum).Sum
Check '工作台逾期未做 = 院区分布合计（同一个 countOverdue 口径，v5.25 首页入口前提）' ([long]$sumOvTotal -eq [long]$d0.data.today.overdue) "sum=$sumOvTotal dashboard=$($d0.data.today.overdue) orgs=$($sumOv.Count)"
Check '逾期清单里没有今天的任务（早于今天才叫逾期）' (@($ovRows | Where-Object { $_.shiftDate -ge $todayDate }).Count -eq 0) "today=$todayDate rows=$($ovRows.Count)"
# v5.17：移动端摘要条「逾期未做 N」+ 清单按「我名下 / 没人认领」拆数，前提是执行侧只给自己与抢单池
$ovStaff = @((J (Req -Path '/api/v1/care-tasks?overdue=true&size=100' -Token $tokS)).data.records)
$staffMe = ($s1.data.userId)
Check 'staff1 逾期清单只有「我名下的」与「没人认领的」（移动端拆数前提）' (@($ovStaff | Where-Object { $_.executorId -ne $null -and $_.executorId -ne $staffMe }).Count -eq 0) "越界=$( @($ovStaff | Where-Object { $_.executorId -ne $null -and $_.executorId -ne $staffMe }).Count )"

$rep0 = J (Req -Path "/api/v1/reports/campus-overview?from=$($d0.data.range.from)&to=$($d0.data.range.to)" -Token $tokA)
Check '工作台 report 与报表接口同一份（orgCount / bedTotal / taskTotal）' (
    [int]$d0.data.report.totals.orgCount -eq [int]$rep0.data.totals.orgCount -and
    [long]$d0.data.report.totals.bedTotal -eq [long]$rep0.data.totals.bedTotal -and
    [long]$d0.data.report.totals.taskTotal -eq [long]$rep0.data.totals.taskTotal) "dash=$($d0.data.report.totals.bedTotal)/$($d0.data.report.totals.taskTotal) rep=$($rep0.data.totals.bedTotal)/$($rep0.data.totals.taskTotal)"
Check '工作台 report 与报表接口同一份（在住 / 入住 / 退院 / 占用率）' (
    [long]$d0.data.report.totals.residentCount -eq [long]$rep0.data.totals.residentCount -and
    [long]$d0.data.report.totals.admissionCount -eq [long]$rep0.data.totals.admissionCount -and
    [long]$d0.data.report.totals.dischargeCount -eq [long]$rep0.data.totals.dischargeCount -and
    [double]$d0.data.report.totals.bedUsageRate -eq [double]$rep0.data.totals.bedUsageRate) "resident=$($d0.data.report.totals.residentCount) in=$($d0.data.report.totals.admissionCount) out=$($d0.data.report.totals.dischargeCount)"
Check '工作台带区间口径说明（applied=true 且 scope 说床位是快照）' ($d0.data.report.range.applied -eq $true -and $d0.data.report.range.scope -like '*当前快照*') "scope=$($d0.data.report.range.scope)"

$dC = J (Req -Path '/api/v1/dashboard/overview' -Token $tokC)
Check 'campus2 工作台只有本院区一行（二院区）' (@($dC.data.report.orgs).Count -eq 1 -and @($dC.data.report.orgs)[0].orgName -like '*二院区*') "orgs=$(@($dC.data.report.orgs).Count)"
$lcLive = J (Req -Path '/api/v1/beds?page=1&size=1' -Token $tokC)
Check 'campus2 工作台床位总数与床位列表 total 一致' ([long]$dC.data.report.totals.bedTotal -eq [long]$lcLive.data.total) "dashboard=$($dC.data.report.totals.bedTotal) beds=$($lcLive.data.total)"

$dS = J (Req -Path '/api/v1/dashboard/overview' -Token $tokS)
Check 'staff1（执行侧、无 data.bed.manage）工作台 → 200 且范围收窄' ($dS.data.report.tenantWide -eq $false -and [long]$dS.data.report.totals.bedTotal -lt [long]$d0.data.report.totals.bedTotal) "tenantWide=$($dS.data.report.tenantWide) bedTotal=$($dS.data.report.totals.bedTotal)"
Check 'staff1 工作台的今日任务数是「我名下 + 抢单池」口径（不大于 admin 全租户）' ([long]$dS.data.today.pending -le [long]$d0.data.today.pending) "staff1=$($dS.data.today.pending) admin=$($d0.data.today.pending)"

$sumOvS = @((J (Req -Path '/api/v1/care-tasks/overdue-summary' -Token $tokS)).data)
$sumOvSTotal = ($sumOvS | Measure-Object -Property count -Sum).Sum
Check 'staff1 工作台逾期数 = 自己范围内的院区分布合计（执行侧上首页也不许两套数）' ([long]$sumOvSTotal -eq [long]$dS.data.today.overdue) "sum=$sumOvSTotal dashboard=$($dS.data.today.overdue)"
Check 'staff1 的院区分布不含二院区（本院区=机构 1）' (@($sumOvS | Where-Object { $_.id -eq 4 }).Count -eq 0) "orgs=$((@($sumOvS | ForEach-Object { $_.id }) -join ','))"

$r = Req -Path '/api/v1/dashboard/overview'
Check '无 token 工作台 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

# --- 汇总 ---
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
$script:rows | ForEach-Object { "$($_.结果)  $($_.用例)  ($($_.详情))" }
"PASS=$pass FAIL=$fail"
if ($fail -gt 0) { exit 1 }
