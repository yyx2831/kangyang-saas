#!/usr/bin/env pwsh
# L2 结算最小纵切冒烟（v5.60 账单 / v5.61 月度账目汇总）：fee_bills / bill_items + GET /bills/summary。
# 前置：V12__l2_fee_bill.sql 已执行（业务表 47）、应用在 $BaseUrl（双实例时 $BaseUrl2 一并探活）。
# 覆盖：鉴权与权限点 / 生成 / 价目三项 / 快照 / 幂等（同实例 + 跨实例）/ 账期校验 / 明细归属 / 空护理等级档 /
#       非在住拦截 / 汇总分组与合计自洽 / 汇总六档顺序 / 汇总只读 / 汇总账期校验 / 孤儿账单不进合计 / 范围子集 / 收尾。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$BaseUrl2 = 'http://127.0.0.1:38081',
    [string]$Password = 'Kangyang@123'
)
$ErrorActionPreference = 'Stop'
$script:rows = @()

function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:rows += [pscustomobject]@{ 用例 = $name; 结果 = if ($ok) { 'PASS' } else { 'FAIL' }; 详情 = $detail }
}

function Req {
    param([string]$Method = 'GET', [string]$Path, [string]$Token, $Body, [hashtable]$Extra, [string]$Base = $BaseUrl)
    $p = @{ Method = $Method; Uri = "$Base$Path"; SkipHttpErrorCheck = $true }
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

$RULE = '演示价目：床位费 1200 / 餐饮费 900 / 护理费按档案护理等级（能力完好 1200、半失能 1800、失能 2400、重度 3000、完全失能 3600、未评估 1500），全部按月计，项目演示口径，待机构确认'
$rand = Get-Random -Maximum 99999
$PERIOD = '2026-12'
$FUTURE = '2027-01'

# --- 登录与权限点 ---
$admin = Login 'DEMO' 'admin'
$tok = $admin.data.token
$have = @($admin.data.perms)
Check 'admin 登录且含 data.elder.manage' ($have -contains 'data.elder.manage') "perms=$($have -join ',')"

# --- 鉴权 ---
$r = Req -Path '/api/v1/elders/1/bills'
Check '未登录 GET 账单列表 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$staff = Login 'DEMO' 't1staff'
$tokStaff = $staff.data.token

# --- 建档（A：半失能；B：空护理等级；C：用来退院） ---
$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{
    elderNo = "BILLA-$rand"; name = '账单老人甲'; gender = 'FEMALE'; birthDate = '1941-03-05'; careLevel = '半失能'
}
$j = J $r
$idA = $j.data.id
Check "POST /elders 建档 BILLA-$rand" ($r.StatusCode -eq 200 -and $idA -and $j.data.status -eq 'IN_CARE') "id=$idA status=$($j.data.status) careLevel=$($j.data.careLevel)"

$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{
    elderNo = "BILLB-$rand"; name = '账单老人乙'; gender = 'MALE'; birthDate = '1942-07-09'
}
$idB = (J $r).data.id
Check "POST /elders 建档 BILLB-$rand（护理等级留空）" ($r.StatusCode -eq 200 -and $idB -and -not (J $r).data.careLevel) "id=$idB careLevel=$((J $r).data.careLevel)"

$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{
    elderNo = "BILLC-$rand"; name = '账单老人丙'; gender = 'FEMALE'; birthDate = '1939-11-20'; careLevel = '失能'
}
$idC = (J $r).data.id
Check "POST /elders 建档 BILLC-$rand（用来退院）" ($r.StatusCode -eq 200 -and $idC) "id=$idC"

# --- 列表初始为空 ---
$r = Req -Path "/api/v1/elders/$idA/bills" -Token $tok
$j = J $r
Check '新档案账单列表 0 条' ($r.StatusCode -eq 200 -and @($j.data).Count -eq 0) "count=$(@($j.data).Count)"

# --- 生成账单 ---
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tok
$j = J $r
$bill = $j.data.bill
$billIdA = $bill.id
$items = @($bill.items)
Check "POST 生成 $PERIOD 账单" ($r.StatusCode -eq 200 -and $j.data.repeat -eq $false -and $billIdA) "HTTP $($r.StatusCode) id=$billIdA repeat=$($j.data.repeat)"
Check '账单号格式 FY{YYYYMM}-E{elderId}' ($bill.billNo -eq "FY202612-E$idA") "billNo=$($bill.billNo)"
Check '状态 DRAFT 且账期 = 2026-12' ($bill.status -eq 'DRAFT' -and $bill.period -eq $PERIOD) "status=$($bill.status) period=$($bill.period)"
Check '账期起止 = 2026-12-01 / 2026-12-31' ("$($bill.periodStart)".StartsWith('2026-12-01') -and "$($bill.periodEnd)".StartsWith('2026-12-31')) "start=$($bill.periodStart) end=$($bill.periodEnd)"
Check '护理等级快照落库 = 半失能' ($bill.careLevel -eq '半失能') "careLevel=$($bill.careLevel)"
Check '合计 3900.00（1200+1800+900）' ([decimal]$bill.amount -eq 3900) "amount=$($bill.amount)"
Check '明细 3 条且编码顺序 BED,CARE,MEAL' ($items.Count -eq 3 -and ($items | ForEach-Object { $_.itemCode }) -join ',' -eq 'BED,CARE,MEAL') "count=$($items.Count) codes=$(($items | ForEach-Object { $_.itemCode }) -join ',')"
$bed = $items | Where-Object { $_.itemCode -eq 'BED' }
$care = $items | Where-Object { $_.itemCode -eq 'CARE' }
$meal = $items | Where-Object { $_.itemCode -eq 'MEAL' }
Check '床位费 1200 护理床月费' ([decimal]$bed.unitPrice -eq 1200 -and $bed.remark -eq '护理床月费（演示固定）') "unitPrice=$($bed.unitPrice) remark=$($bed.remark)"
Check '餐饮费 900 三餐月包' ([decimal]$meal.unitPrice -eq 900 -and $meal.remark -eq '三餐月包（演示固定）') "unitPrice=$($meal.unitPrice) remark=$($meal.remark)"
Check '半失能护理费 1800 且备注写等级' ([decimal]$care.unitPrice -eq 1800 -and $care.remark -eq '档案护理等级：半失能') "unitPrice=$($care.unitPrice) remark=$($care.remark)"
$sum = ($items | ForEach-Object { [decimal]$_.amount } | Measure-Object -Sum).Sum
Check '合计 = 明细金额之和' ([decimal]$bill.amount -eq $sum) "amount=$($bill.amount) sum=$sum"
Check '价目口径原文原样回给界面' ($bill.priceRule -eq $RULE) "priceRule=$($bill.priceRule)"
Check '生成时间已回读（不是 null）' ($null -ne $bill.createdAt -and $null -ne $bill.generatedAt) "createdAt=$($bill.createdAt) generatedAt=$($bill.generatedAt)"
Check '备注写明「快照」语义' ("$($bill.note)" -like '*快照*') "note=$($bill.note)"

# --- 幂等：同实例再生成 ---
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tok
$j = J $r
Check '同月重复生成 → repeat=true 且同一张账单' ($r.StatusCode -eq 200 -and $j.data.repeat -eq $true -and $j.data.bill.id -eq $billIdA) "HTTP $($r.StatusCode) repeat=$($j.data.repeat) id=$($j.data.bill.id)"
Check '重复生成不新增：列表仍 1 条' (@((J (Req -Path "/api/v1/elders/$idA/bills" -Token $tok)).data).Count -eq 1) "count=$(@((J (Req -Path "/api/v1/elders/$idA/bills" -Token $tok)).data).Count)"

# --- 幂等：跨实例（另一台实例生成同月） ---
$alive2 = $false
try { $alive2 = ((Invoke-WebRequest -SkipHttpErrorCheck -Uri "$BaseUrl2/api/v1/health" -TimeoutSec 5).StatusCode -eq 401) } catch { $alive2 = $false }
if ($alive2) {
    $r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tok -Base $BaseUrl2
    $j = J $r
    Check '跨实例重复生成 → repeat=true 且同一张账单' ($r.StatusCode -eq 200 -and $j.data.repeat -eq $true -and $j.data.bill.id -eq $billIdA) "HTTP $($r.StatusCode) repeat=$($j.data.repeat) id=$($j.data.bill.id)"
} else {
    Write-Host "跳过跨实例幂等：$BaseUrl2 未在运行" -ForegroundColor Yellow
}

# --- 账期校验 ---
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$FUTURE" -Token $tok
Check "未来月份 $FUTURE → 400 且说明原因" ($r.StatusCode -eq 400 -and (J $r).message -like '*不能给未来的月份出账*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=2026-13" -Token $tok
Check '月份越界 2026-13 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=202612" -Token $tok
Check '格式不是 YYYY-MM（202612）→ 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=" -Token $tok
Check 'period 传空 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"

# --- 明细 ---
$r = Req -Path "/api/v1/elders/$idA/bills/$billIdA" -Token $tok
$j = J $r
Check 'GET 单张账单明细 → 200 且 3 条' ($r.StatusCode -eq 200 -and @($j.data.items).Count -eq 3) "HTTP $($r.StatusCode) items=$(@($j.data.items).Count)"
$r = Req -Path "/api/v1/elders/$idB/bills/$billIdA" -Token $tok
Check '账单不属于该老人 → 404（不泄漏探测面）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$idA/bills/999999" -Token $tok
Check '不存在的账单 id → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# --- 空护理等级 → 未评估档 1500 ---
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/generate?period=$PERIOD" -Token $tok
$j = J $r
$billB = $j.data.bill
$careB = @($billB.items) | Where-Object { $_.itemCode -eq 'CARE' }
Check '护理等级空 → 护理费按未评估档 1500' ($r.StatusCode -eq 200 -and [decimal]$careB.unitPrice -eq 1500) "HTTP $($r.StatusCode) carePrice=$($careB.unitPrice)"
Check '护理等级空 → 合计 3600.00' ([decimal]$billB.amount -eq 3600) "amount=$($billB.amount)"
Check '未评估档备注写明「按未评估档」' ("$($careB.remark)" -like '*未评估*1500*') "remark=$($careB.remark)"
Check '空护理等级快照回 null（不伪造等级）' ($null -eq $billB.careLevel -or "$($billB.careLevel)" -eq '') "careLevel=[$($billB.careLevel)]"

# --- 非在住拦截：C 建档 → 入住 → 退院 → 生成 400 ---
$r = Req -Method POST -Path '/api/v1/beds' -Token $tok -Body @{ orgId = 1; roomNo = "RB-$rand"; bedNo = "RB-$rand"; bedType = '护理床' }
$bedC = (J $r).data.id
Check "POST 床位 RB-$rand（给退院用例）" ($r.StatusCode -eq 200 -and $bedC) "bedId=$bedC"
$r = Req -Method POST -Path "/api/v1/elders/$idC/admissions" -Token $tok -Body @{ type = 'ADMISSION'; toBedId = $bedC; reason = '账单用例入住' }
Check 'C 入住（ADMISSION）→ 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idC/admissions" -Token $tok -Body @{ type = 'DISCHARGE'; reason = '账单用例退院' }
Check 'C 退院（DISCHARGE）→ 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$eC = (J (Req -Path "/api/v1/elders/$idC" -Token $tok)).data
Check 'C 退院后状态 LEFT' ($eC.status -eq 'LEFT') "status=$($eC.status)"
$r = Req -Method POST -Path "/api/v1/elders/$idC/bills/generate?period=$PERIOD" -Token $tok
Check '已退院档案不给按月账单 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*在住*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

# --- v5.61 月度账目汇总（只读，GET /bills/summary） ---
# 口径：与列表同一份范围判定；金额叫「已出账」不叫「已收账」；孤儿账单（档案已删、账还在）单独计数、不进合计。
$CURRENT_PERIOD = (Get-Date).ToString('yyyy-MM')
$ORDER = @('能力完好', '半失能', '失能', '重度', '完全失能', '未评估')

$r = Req -Path '/api/v1/bills/summary'
Check '未登录 GET /bills/summary → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Path '/api/v1/bills/summary' -Token $tok
$sCur = (J $r).data
Check 'GET /bills/summary 不传 period → 200 且直接回当前月' ($r.StatusCode -eq 200 -and $sCur.period -eq $CURRENT_PERIOD) "HTTP $($r.StatusCode) period=$($sCur.period) expect=$CURRENT_PERIOD"

$r = Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok
$s = (J $r).data
Check "GET ?period=$PERIOD → 200 且账期起止正确" ($r.StatusCode -eq 200 -and $s.period -eq $PERIOD -and "$($s.periodStart)".StartsWith('2026-12-01') -and "$($s.periodEnd)".StartsWith('2026-12-31')) "HTTP $($r.StatusCode) period=$($s.period) $($s.periodStart)~$($s.periodEnd)"
Check '汇总里有本组刚出的两张账（billCount ≥ 2）' ([int]$s.billCount -ge 2) "billCount=$($s.billCount)"
Check '覆盖老人去重数 ≥ 2（A 半失能 + B 未评估）' ([int]$s.elderCount -ge 2) "elderCount=$($s.elderCount)"
$amt = [decimal]$s.amount
Check '合计金额 ≥ 7500（A 3900 + B 3600）' ($amt -ge 7500) "amount=$amt"
Check '本组还没删档 → 孤儿账单 0' ([int]$s.orphanBills -eq 0) "orphanBills=$($s.orphanBills)"

$sumOrgAmt = [decimal](($s.byOrg | ForEach-Object { [decimal]$_.amount } | Measure-Object -Sum).Sum)
$sumOrgBills = [int](($s.byOrg | ForEach-Object { [int]$_.bills } | Measure-Object -Sum).Sum)
Check 'byOrg 金额之和 = 合计金额' ($sumOrgAmt -eq $amt) "sum=$sumOrgAmt amount=$amt"
Check 'byOrg 张数之和 = 合计张数' ($sumOrgBills -eq [int]$s.billCount) "sum=$sumOrgBills billCount=$($s.billCount)"
$sumLvAmt = [decimal](($s.byCareLevel | ForEach-Object { [decimal]$_.amount } | Measure-Object -Sum).Sum)
$sumLvBills = [int](($s.byCareLevel | ForEach-Object { [int]$_.bills } | Measure-Object -Sum).Sum)
Check 'byCareLevel 金额之和 = 合计金额' ($sumLvAmt -eq $amt) "sum=$sumLvAmt amount=$amt"
Check 'byCareLevel 张数之和 = 合计张数' ($sumLvBills -eq [int]$s.billCount) "sum=$sumLvBills billCount=$($s.billCount)"

$lv = @($s.byCareLevel | ForEach-Object { $_.careLevel })
Check '护理档只出现六档固定值' (@($lv | Where-Object { $ORDER -notcontains $_ }).Count -eq 0) "levels=$($lv -join ',')"
Check '含「半失能」与「未评估」两档（A / B 分别命中）' (($lv -contains '半失能') -and ($lv -contains '未评估')) "levels=$($lv -join ',')"
$lvIdx = @($lv | ForEach-Object { $ORDER.IndexOf($_) })
Check '护理档按六档固定顺序输出' ((($lvIdx | Sort-Object) -join ',') -eq ($lvIdx -join ',')) "index=$($lvIdx -join ',')"

$nonPool = @($s.byOrg | Where-Object { $null -ne $_.orgId })
$nonPoolRaw = @($nonPool | ForEach-Object { [decimal]$_.amount })
$nonPoolSorted = @($nonPool | Sort-Object -Property @{ Expression = { [decimal]$_.amount }; Descending = $true } | ForEach-Object { [decimal]$_.amount })
Check 'byOrg 金额倒序（公共池除外）' (($nonPoolRaw -join '|') -eq ($nonPoolSorted -join '|')) "raw=$($nonPoolRaw -join '|') sorted=$($nonPoolSorted -join '|')"
$hasPool = @($s.byOrg | Where-Object { $null -eq $_.orgId }).Count -gt 0
$lastOrg = @($s.byOrg) | Select-Object -Last 1
Check '公共池（若有）排最后' ((-not $hasPool) -or ($null -eq $lastOrg.orgId)) "hasPool=$hasPool lastOrgId=$($lastOrg.orgId) lastName=$($lastOrg.orgName)"

Check '价目口径原文原样回给界面' ($s.priceRule -eq $RULE) "priceRule=$($s.priceRule)"
Check '状态口径同时写明「已出账」与「已收账」' ("$($s.statusNote)" -like '*已出账*' -and "$($s.statusNote)" -like '*已收账*') "statusNote=$($s.statusNote)"
Check '范围口径写明「数据范围」' ("$($s.scopeNote)" -like '*数据范围*') "scopeNote=$($s.scopeNote)"
Check 'hint 明说这张表只读、不会帮你出账' ("$($s.hint)" -like '*只读*' -and "$($s.hint)" -like '*不会帮你生成账单*') "hint=$($s.hint)"

$r = Req -Path '/api/v1/bills/summary?period=2026-13' -Token $tok
Check '汇总月份越界 2026-13 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Path '/api/v1/bills/summary?period=202612' -Token $tok
Check '汇总格式不是 YYYY-MM（202612）→ 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Path "/api/v1/bills/summary?period=$FUTURE" -Token $tok
$sFuture = (J $r).data
Check "汇总查未来月 $FUTURE → 200 且合计为 0（查不等于出账）" ($r.StatusCode -eq 200 -and [int]$sFuture.billCount -eq 0 -and [decimal]$sFuture.amount -eq 0 -and @($sFuture.byOrg).Count -eq 0) "HTTP $($r.StatusCode) billCount=$($sFuture.billCount) amount=$($sFuture.amount) byOrg=$(@($sFuture.byOrg).Count)"

$r = Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok
$s2 = (J $r).data
Check '汇总只读：再查一次张数与金额都不变' ([int]$s2.billCount -eq [int]$s.billCount -and [decimal]$s2.amount -eq $amt) "before=$($s.billCount)/$amt after=$($s2.billCount)/$($s2.amount)"

$r = Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tokStaff
Check 't1staff（无 data.elder.manage）看汇总 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 孤儿账单：建档 → 出账 → 删档，账留着 → 单独计数、从合计里减掉 ---
$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{
    elderNo = "BILLD-$rand"; name = '账单老人丁'; gender = 'MALE'; birthDate = '1940-05-06'; careLevel = '失能'
}
$idD = (J $r).data.id
Check "POST /elders 建档 BILLD-$rand（孤儿账单用）" ($r.StatusCode -eq 200 -and $idD) "id=$idD"
$r = Req -Method POST -Path "/api/v1/elders/$idD/bills/generate?period=$PERIOD" -Token $tok
$billD = (J $r).data.bill
Check 'D 出账 → 200（失能档 2400 + 1200 + 900 = 4500）' ($r.StatusCode -eq 200 -and [decimal]$billD.amount -eq 4500) "HTTP $($r.StatusCode) amount=$($billD.amount)"
$before = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
$poolBefore = @($before.byOrg | Where-Object { $null -eq $_.orgId })
Check 'D 出账后汇总里能看到这张（张数 +1）' ([int]$before.billCount -eq [int]$s.billCount + 1) "before=$($before.billCount) prev=$($s.billCount)"
Check 'D 归公共池（建档没传 orgId）→ 公共池行张数 +1' (([int]$poolBefore[0].bills) -eq ([int](@($s.byOrg | Where-Object { $null -eq $_.orgId })[0].bills) + 1)) "poolBills=$($poolBefore[0].bills)"
$r = Req -Method DELETE -Path "/api/v1/elders/$idD" -Token $tok
Check 'D 删档（账单是流水，留在库里）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$after = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '删档后孤儿账单 ≥ 1' ([int]$after.orphanBills -ge 1) "orphanBills=$($after.orphanBills)"
Check '合计张数与金额都减掉那张孤儿账（孤儿不进合计）' ([int]$after.billCount -eq [int]$before.billCount - 1 -and [decimal]$after.amount -eq ([decimal]$before.amount - [decimal]$billD.amount)) "before=$($before.billCount)/$($before.amount) after=$($after.billCount)/$($after.amount) bill=$($billD.amount)"
$afterOrgSum = [decimal](($after.byOrg | ForEach-Object { [decimal]$_.amount } | Measure-Object -Sum).Sum)
$afterLvSum = [decimal](($after.byCareLevel | ForEach-Object { [decimal]$_.amount } | Measure-Object -Sum).Sum)
Check '孤儿账不进任何分组（byOrg / byCareLevel 之和仍等于合计）' (($afterOrgSum -eq [decimal]$after.amount) -and ($afterLvSum -eq [decimal]$after.amount)) "orgSum=$afterOrgSum lvSum=$afterLvSum amount=$($after.amount)"

# --- 范围：二院区账号的汇总不能超过整租户，且院区集合是子集 ---
$ca = Login 'DEMO' 'campus2'
$tokCampus = $ca.data.token
$r = Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tokCampus
if ($r.StatusCode -eq 200) {
    $sC = (J $r).data
    $adminOrgIds = @($s.byOrg | Where-Object { $null -ne $_.orgId } | ForEach-Object { [int]$_.orgId })
    $campusOrgIds = @($sC.byOrg | Where-Object { $null -ne $_.orgId } | ForEach-Object { [int]$_.orgId })
    Check 'campus2 的院区集合是 admin 的子集' (@($campusOrgIds | Where-Object { $adminOrgIds -notcontains $_ }).Count -eq 0) "campus=[$($campusOrgIds -join ',')] admin=[$($adminOrgIds -join ',')]"
    Check 'campus2 的张数与金额都不超过 admin（范围更窄）' ([int]$sC.billCount -le [int]$s.billCount -and [decimal]$sC.amount -le $amt) "campus=$($sC.billCount)/$($sC.amount) admin=$($s.billCount)/$amt"
} else {
    Check 'campus2 看汇总（没有 data.elder.manage 就 403）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
}

# --- 权限点 ---
$r = Req -Path "/api/v1/elders/$idA/bills" -Token $tokStaff
Check 't1staff（无 data.elder.manage）看账单 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tokStaff
Check 't1staff 生成账单 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 收尾：删档（账单是流水，只能从库里清演示数据） ---
foreach ($e in @($idA, $idB)) {
    $r = Req -Method DELETE -Path "/api/v1/elders/$e" -Token $tok
    Check "清理档案 id=$e" ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
}
$r = Req -Method DELETE -Path "/api/v1/elders/$idC" -Token $tok
Check "清理退院档案 id=$idC" ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method DELETE -Path "/api/v1/beds/$bedC" -Token $tok
Check '清理床位 RB-*' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$docker = 'C:\Program Files\Docker\Docker\resources\bin\docker.exe'
if (Test-Path -LiteralPath $docker) {
    try {
        & $docker exec -e MYSQL_PWD=root kangyang-mysql mysql -uroot --default-character-set=utf8mb4 -D kangyang_poc -e "delete from bill_items where bill_id in (select id from fee_bills where elder_id in ($idA,$idB,$idC,$idD)); delete from fee_bills where elder_id in ($idA,$idB,$idC,$idD);" *> $null
        Write-Host "已清理演示账单（elder_id $idA/$idB/$idC/$idD）" -ForegroundColor DarkGray
    } catch {
        Write-Host "演示账单未能自动清理（藏着不影响其他组）：elder_id $idA/$idB/$idC/$idD" -ForegroundColor Yellow
    }
} else {
    Write-Host "未找到 docker，演示账单需手工清：elder_id $idA/$idB/$idC/$idD" -ForegroundColor Yellow
}

$script:rows | Format-Table -AutoSize
if ($script:rows.Where({ $_.结果 -eq 'FAIL' }).Count -gt 0) {
    Write-Host '有 FAIL 用例。' -ForegroundColor Red
    exit 1
}
Write-Host "全部通过（$($script:rows.Count) 条）。" -ForegroundColor Green
