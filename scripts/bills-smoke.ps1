#!/usr/bin/env pwsh
# L2 结算最小纵切冒烟（v5.60 账单 / v5.61 汇总 / v5.66 冲正 / v5.70 重出 / v5.79 出账 / v5.80 收款）：fee_bills / bill_items / payments。
# 前置：V15__l2_payment.sql 已执行（业务表 48）、应用在 $BaseUrl（双实例时 $BaseUrl2 一并探活）。
# 覆盖：鉴权与权限点 / 生成 / 价目三项 / 快照 / 幂等（同实例 + 跨实例）/ 账期校验 / 明细归属 / 空护理等级档 /
#       非在住拦截 / 汇总分组与合计自洽 / 汇总六档顺序 / 汇总只读 / 汇总账期校验 / 孤儿账单不进合计 / 范围子集 /
#       汇总导出 CSV（表头口径／合计与汇总同源／分组行自洽／无千分位／BOM）/
#       账龄导出 CSV（v6.7：五桶与 JSON 同源／合计／清单段头报总数／topN 截断）与催收清单（v6.6）/
#       应收账龄七桶（v6.5 五桶只认 ISSUED／结清不进桶／多收单列／等式闭合；v6.8 未到期拆成 7 天内／8–30／31+）
#       到期提醒（v6.9：dueSoon 只取 7 天内到期、剩余天数升序、不截断）
#       院区×桶交叉（v7.0：每院区七桶、0 张也打、每行相加 = 该院区合计）/
#       名单带院区（v7.1：催收清单与到期提醒每行补 orgId/orgName，公共池与查不到各有兜底写法）/
#       多收待退清单（v7.2：overpaidBills 列「该退给谁」、只收有档案的单、按多收金额降序、不截断不受 topN）/
#       多收退款（v7.3：负数收款单退多收、缺省退全额、账单状态推进、流水 kind=退款、回单号独立键空间）/
#       退款台账（v7.4：只列退款单、金额正数、每行带原单应收/净收/累计已退/剩余多收/状态、账期与退款日期双过滤）/
#       账单行带已退（v7.5：GET /elders/{id}/bills 每单瞬态回填 refunded/overpaid，与账龄、台账同算法）/
#       收款流水（三种状态／已收与汇总同一判据／按方式／范围过滤／导出 BOM 与行数）/
#       出账（DRAFT→ISSUED）/ 收款（不超收、钱够即 SETTLED、回单号幂等）/ 冲回收款（负数单 + 账单退回 ISSUED）/ 收尾。
#       v7.17：三路并发冲回同一笔收款（锁后重读原收款：只许一路 200、负数单恰好 1 条）。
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

# --- v5.79 出账（DRAFT → ISSUED，POST /elders/{id}/bills/{billId}/issue，V14） ---
# 出账是「发给家属、开始要钱」的动作，与「生成（把价算出来）」分开；幂等靠状态，不改写已记的出账时间。
$billBId = [long]$billB.id
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/issue"
Check '未登录出账 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/issue" -Token $tok
$j = J $r
$issuedB = $j.data.bill
Check 'DRAFT 账单出账 → 200 且 repeat=false' ($r.StatusCode -eq 200 -and $j.data.repeat -eq $false) "HTTP $($r.StatusCode) repeat=$($j.data.repeat)"
Check '出账后状态 ISSUED 且 issuedAt 有值' ($issuedB.status -eq 'ISSUED' -and $null -ne $issuedB.issuedAt) "status=$($issuedB.status) issuedAt=$($issuedB.issuedAt)"
Check '出账金额不变（出账不改钱）' ([decimal]$issuedB.amount -eq 3600) "amount=$($issuedB.amount)"
$firstIssuedAt = "$($issuedB.issuedAt)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/issue" -Token $tok
$j = J $r
Check '再出账一次 → 200 且 repeat=true、同一张' ($r.StatusCode -eq 200 -and $j.data.repeat -eq $true -and [long]$j.data.bill.id -eq $billBId) "HTTP $($r.StatusCode) repeat=$($j.data.repeat) id=$($j.data.bill.id)"
Check '重复出账不改写出账时间（第二次不是新事实）' ("$($j.data.bill.issuedAt)" -eq $firstIssuedAt) "first=$firstIssuedAt now=$($j.data.bill.issuedAt)"
Check '出账持久化：GET 单张仍是 ISSUED' ((J (Req -Path "/api/v1/elders/$idB/bills/$billBId" -Token $tok)).data.status -eq 'ISSUED') 'persisted'
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/999999/issue" -Token $tok
Check '出账不存在的账单 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idC/bills/$billBId/issue" -Token $tok
Check '出账不属于该老人的账单 → 404（不泄漏探测面）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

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
Check '状态口径写明「应收／已收／未收」三个数是三种说法（v5.81）' ("$($s.statusNote)" -like '*应收*' -and "$($s.statusNote)" -like '*已收*' -and "$($s.statusNote)" -like '*未收 = 应收*') "statusNote=$($s.statusNote)"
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

# v7.16：账龄名单（老人姓名 + 院区 + 欠款金额）原来「只验 token」——任何持 token 的账号都能拉走整张表，
# 契约写着 403 但代码里从来没发生过（v6.5 起漏挂 @RequiresPerm）。这条就是那个缺口的回归。
$r = Req -Path "/api/v1/bills/aging" -Token $tokStaff
Check 't1staff（无 data.elder.manage）拉账龄应收名单 → 403（v7.16 前是 200）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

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

# --- v5.82 汇总导出 CSV（GET /bills/summary/export） ---
# 口径：与 GET /bills/summary 同一份计算（同一 service 方法），导出只是把它摊平；孤儿账单的钱同样不在表里。
$r = Req -Path "/api/v1/bills/summary/export?period=$PERIOD"
Check '未登录导出汇总 CSV → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/bills/summary/export?period=$PERIOD" -Token $tok
$csv = "$($r.Content)"
$lines = $csv -split "\r?\n"
Check '导出 → 200 + text/csv' ($r.StatusCode -eq 200 -and (($r.Headers['Content-Type'] -join '') -like 'text/csv*')) "HTTP $($r.StatusCode) type=$($r.Headers['Content-Type'])"
Check '导出带 UTF-8 BOM（Excel 双击不乱码）' ($csv.Length -gt 0 -and [int][char]$csv[0] -eq 65279) "first=$([int][char]$csv[0])"
Check '文件名按账期（bill-summary-202612.csv）' ((($r.Headers['Content-Disposition'] -join '') -like '*bill-summary-202612.csv*')) "cd=$($r.Headers['Content-Disposition'])"
$hdrRows = [int](($r.Headers['X-Report-Rows'] -join ''))
$expRows = 1 + @($after.byOrg).Count + @($after.byCareLevel).Count
Check 'X-Report-Rows = 合计 + 各院区 + 各护理档' ($hdrRows -eq $expRows) "hdr=$hdrRows expect=$expRows"
Check '明细表头列名齐全（段/键/名称/老人数/账单张数/应收/已收/未收）' (@($lines) -contains '段,键,名称,老人数,账单张数,应收,已收,未收') "hdr=$((@($lines) | Where-Object { $_ -like '段,*' }) -join '|')"

$expTotal = '合计,,,{0},{1},{2:F2},{3:F2},{4:F2}' -f ([int]$after.elderCount), ([int]$after.billCount), `
    ([decimal]$after.amount), ([decimal]$after.receivedAmount), ([decimal]$after.outstandingAmount)
$totalLine = @($lines | Where-Object { $_ -like '合计,*' })[0]
Check '合计行三个数与汇总一致（应收/已收/未收）' ($totalLine -eq $expTotal) "line=$totalLine expect=$expTotal"
Check '合计行老人数与张数也与汇总一致' ($totalLine -like "合计,,,$([int]$after.elderCount),$([int]$after.billCount),*") "line=$totalLine"

$orgLines = @($lines | Where-Object { $_ -like '按院区,*' })
$lvLines = @($lines | Where-Object { $_ -like '按护理档,*' })
Check '按院区行数与 byOrg 一致' ($orgLines.Count -eq @($after.byOrg).Count) "csv=$($orgLines.Count) api=$(@($after.byOrg).Count)"
Check '按护理档行数与 byCareLevel 一致' ($lvLines.Count -eq @($after.byCareLevel).Count) "csv=$($lvLines.Count) api=$(@($after.byCareLevel).Count)"
$badRows = @(@($orgLines) + @($lvLines) | Where-Object {
    $c = $_.Split(',')
    ([decimal]$c[$c.Count - 3] - [decimal]$c[$c.Count - 2]) -ne [decimal]$c[$c.Count - 1]
})
Check '每个分组行都自洽（应收 − 已收 = 未收）' ($badRows.Count -eq 0) "bad=$($badRows.Count)"
$badFmt = @(@($orgLines) + @($lvLines) | Where-Object { $_ -notmatch ',-?\d+\.\d{2},-?\d+\.\d{2},-?\d+\.\d{2}$' })
Check '每个分组行金额都是两位小数（Excel 才认成数字）' ($badFmt.Count -eq 0) "bad=$($badFmt.Count) $(@($badFmt) -join ' / ')"
$orgAmtSum = [decimal](($orgLines | ForEach-Object { $c = $_.Split(','); [decimal]$c[$c.Count - 3] } | Measure-Object -Sum).Sum)
$lvRecvSum = [decimal](($lvLines | ForEach-Object { $c = $_.Split(','); [decimal]$c[$c.Count - 2] } | Measure-Object -Sum).Sum)
Check '按院区应收之和 = 合计应收' ($orgAmtSum -eq [decimal]$after.amount) "sum=$orgAmtSum amount=$($after.amount)"
Check '按护理档已收之和 = 合计已收' ($lvRecvSum -eq [decimal]$after.receivedAmount) "sum=$lvRecvSum received=$($after.receivedAmount)"

$orphanLine = @($lines | Where-Object { $_ -like '孤儿账单,*' })[0]
Check '表头区写明孤儿账单张数（≥ 1，且说清钱不进合计）' ($orphanLine -like "孤儿账单,$([int]$after.orphanBills) 张*既不进应收也不进已收*") "line=$orphanLine"
Check '口径行写明三个数的关系（应收/已收/未收 = 应收 − 已收）' ((@($lines | Where-Object { $_ -like '口径,*' })[0]) -like '*未收 = 应收 − 已收*') "line=$(@($lines | Where-Object { $_ -like '口径,*' })[0])"
Check '金额无千分位（带千分位 Excel 会当文本）' (-not ($csv -match ',\d{1,3}(,\d{3})+\.\d{2}')) "sample=$(@($lines | Where-Object { $_ -like '合计,*' })[0])"
Check '注行把 statusNote 原样带上' ((@($lines | Where-Object { $_ -like '注,*' })[0]) -like '*拿这张表当收银对账单之前先看这一条*') "line=$(@($lines | Where-Object { $_ -like '注,*' })[0])"

$after2 = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '导出不改账单：再查汇总三个数都不变' ([int]$after2.billCount -eq [int]$after.billCount -and [decimal]$after2.amount -eq [decimal]$after.amount -and [decimal]$after2.receivedAmount -eq [decimal]$after.receivedAmount) "billCount=$($after2.billCount) amount=$($after2.amount) received=$($after2.receivedAmount)"

$r = Req -Path '/api/v1/bills/summary/export?period=2026-13' -Token $tok
Check '导出账期越界 2026-13 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Path "/api/v1/bills/summary/export?period=$PERIOD" -Token $tokStaff
Check 't1staff（无 data.elder.manage）导出 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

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

# --- v5.66 冲正（负数红冲，POST /elders/{id}/bills/{billId}/reverse，V13） ---
# 口径：负数单 + 原单 CANCELLED，两者相加 = 0；CANCELLED 只由冲正产生；冲正单不能再冲正；幂等靠状态。
$sumBefore = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data

$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$billIdA/reverse"
Check '未登录冲正 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$why = [uri]::EscapeDataString('护理等级录错，重出')
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$billIdA/reverse?reason=$why" -Token $tok
$j = J $r
$rb = $j.data.reversed
$orig = $j.data.original
Check 'POST 冲正 DRAFT 账单 → 200 且出新单' ($r.StatusCode -eq 200 -and $rb.id -and [int]$rb.id -ne $billIdA) "HTTP $($r.StatusCode) newId=$($rb.id)"
Check '冲正单号 = FY202612-E{idA}-R2' ($rb.billNo -eq "FY202612-E$idA-R2") "billNo=$($rb.billNo)"
Check '冲正单 version=2 且 correctionOf=原单 id' ([int]$rb.version -eq 2 -and [int]$rb.correctionOf -eq $billIdA) "version=$($rb.version) correctionOf=$($rb.correctionOf)"
Check '冲正单金额为负（-3900.00）' ([decimal]$rb.amount -eq -3900) "amount=$($rb.amount)"
Check '冲正单状态 DRAFT、账期与原单一致' ($rb.status -eq 'DRAFT' -and $rb.period -eq $PERIOD) "status=$($rb.status) period=$($rb.period)"
$rItems = @($rb.items)
Check '冲正单明细 3 条且金额全为负' ($rItems.Count -eq 3 -and @($rItems | Where-Object { [decimal]$_.amount -le 0 }).Count -eq 3) "count=$($rItems.Count) amts=$(($rItems | ForEach-Object { $_.amount }) -join ',')"
Check '冲正单备注带原单号与原因' ("$($rb.note)" -like "*冲正 FY202612-E$idA*" -and "$($rb.note)" -like '*护理等级录错*') "note=$($rb.note)"
Check '原单已置 CANCELLED 且 note 记冲正去向' ($orig.status -eq 'CANCELLED' -and "$($orig.note)" -like "*已冲正 → $($rb.billNo)*") "status=$($orig.status) note=$($orig.note)"

$r = Req -Path "/api/v1/elders/$idA/bills/$billIdA" -Token $tok
$orig2 = (J $r).data
Check 'GET 原单：CANCELLED 已持久化、version 仍 1' ($orig2.status -eq 'CANCELLED' -and [int]$orig2.version -eq 1) "status=$($orig2.status) version=$($orig2.version)"
$listA = @((J (Req -Path "/api/v1/elders/$idA/bills" -Token $tok)).data)
Check 'A 的列表 2 条且同账期倒序（冲正单在前）' ($listA.Count -eq 2 -and [int]$listA[0].version -eq 2 -and [int]$listA[1].version -eq 1) "count=$($listA.Count) versions=$(($listA | ForEach-Object { $_.version }) -join ',')"

$sumAfter = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '冲正后合计 = 冲正前 - 3900（正单与负数单相加为 0）' ([decimal]$sumAfter.amount -eq ([decimal]$sumBefore.amount - 3900)) "before=$($sumBefore.amount) after=$($sumAfter.amount)"
Check '冲正后张数 +1（作废正单仍占一张、冲正单占一张）' ([int]$sumAfter.billCount -eq ([int]$sumBefore.billCount + 1)) "before=$($sumBefore.billCount) after=$($sumAfter.billCount)"
$lvB = @($sumBefore.byCareLevel | Where-Object { $_.careLevel -eq '半失能' })
$lvA = @($sumAfter.byCareLevel | Where-Object { $_.careLevel -eq '半失能' })
Check '半失能档合计比冲正前少 3900（按等级分组同样反映冲正）' ($lvB.Count -ge 1 -and $lvA.Count -ge 1 -and [decimal]$lvA[0].amount -eq ([decimal]$lvB[0].amount - 3900)) "before=$($lvB[0].amount) after=$($lvA[0].amount)"

$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$billIdA/reverse?reason=dup" -Token $tok
Check '同一原单二次冲正 → 400（已 CANCELLED，幂等靠状态）' ($r.StatusCode -eq 400 -and (J $r).message -like '*只有草稿*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$($rb.id)/reverse" -Token $tok
Check '冲正单再冲正 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*不能再冲正*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/999999/reverse" -Token $tok
Check '冲正不存在的账单 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billIdA/reverse" -Token $tok
Check '冲正不属于该老人的账单 → 404（不泄漏探测面）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# v5.79：已作废（CANCELLED）的单不能出账——作废只由冲正产生，要改就重新出账成下一版
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$billIdA/issue" -Token $tok
Check '已冲正（CANCELLED）的账单再出账 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*已作废*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$billIdA/reverse" -Token $tokStaff
Check 't1staff 冲正 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- v5.70 冲正后重出（同账期 version 继续递增，不再返回那张已作废的） ---
# 口径：正单 correctionOf 恒空；已被冲正（CANCELLED）的正单不会被幂等命中，重出会新建 -C{version} 正单。
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tok
$j = J $r
$re = $j.data.bill
Check '冲正后重新出账 → 200 且 repeat=false（不是作废的那张）' ($r.StatusCode -eq 200 -and -not $j.data.repeat -and [int]$re.id -ne $billIdA -and [int]$re.id -ne [int]$rb.id) "HTTP $($r.StatusCode) repeat=$($j.data.repeat) id=$($re.id)"
Check '重出单号 = FY202612-E{idA}-C3（正单第 2 张，加 -C 后缀）' ($re.billNo -eq "FY202612-E$idA-C3") "billNo=$($re.billNo)"
Check '重出单 version=3、correctionOf 为空、状态 DRAFT' ([int]$re.version -eq 3 -and $null -eq $re.correctionOf -and $re.status -eq 'DRAFT') "version=$($re.version) correctionOf=$($re.correctionOf) status=$($re.status)"
Check '重出单金额回到 3900（按当前档案重新计算）' ([decimal]$re.amount -eq 3900) "amount=$($re.amount)"
Check '重出单明细 3 条、金额全为正' (@($re.items).Count -eq 3 -and @($re.items | Where-Object { [decimal]$_.amount -gt 0 }).Count -eq 3) "items=$(@($re.items).Count)"
Check '重出单备注写「重出（第 3 版）」' ("$($re.note)" -like '*重出（第 3 版）*') "note=$($re.note)"

$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tok
$j2 = J $r
Check '再点一次出账 → repeat=true 且返回同一张重出单（幂等只认有效正单）' ($j2.data.repeat -and [int]$j2.data.bill.id -eq [int]$re.id) "repeat=$($j2.data.repeat) id=$($j2.data.bill.id)"

$listA2 = @((J (Req -Path "/api/v1/elders/$idA/bills" -Token $tok)).data)
Check 'A 的列表 3 条、同账期倒序（3 重出 → 2 冲正 → 1 作废）' ($listA2.Count -eq 3 -and [int]$listA2[0].version -eq 3 -and [int]$listA2[1].version -eq 2 -and [int]$listA2[2].version -eq 1) "count=$($listA2.Count) versions=$(($listA2 | ForEach-Object { $_.version }) -join ',')"

$sumRe = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '重出后合计回到冲正前水平（作废 + 负数冲正 + 新正单 = 新正单）' ([decimal]$sumRe.amount -eq [decimal]$sumBefore.amount) "before=$($sumBefore.amount) after=$($sumRe.amount)"
Check '重出后张数 = 冲正后 + 1（新正单占一张）' ([int]$sumRe.billCount -eq ([int]$sumAfter.billCount + 1)) "after=$($sumAfter.billCount) now=$($sumRe.billCount)"

$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$($re.id)/reverse?reason=$why" -Token $tok
$j3 = J $r
$rb2 = $j3.data.reversed
Check '重出单可以再冲正 → 200，version=4、单号 -R4' ($r.StatusCode -eq 200 -and [int]$rb2.version -eq 4 -and $rb2.billNo -eq "FY202612-E$idA-R4") "HTTP $($r.StatusCode) version=$($rb2.version) billNo=$($rb2.billNo)"
Check '再冲正后新正单也变 CANCELLED' ($j3.data.original.status -eq 'CANCELLED') "status=$($j3.data.original.status)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$($re.id)/reverse?reason=dup" -Token $tok
Check '重出单二次冲正 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- v5.80 收款流水（POST /elders/{id}/bills/{billId}/payments，V15；§4.92 的 vB） ---
# 口径：只有 ISSUED 能收；不许超收；钱够了账单自己 SETTLED；冲回记负数单、原单 REVERSED、账单退回 ISSUED。
# 「有效收款」= RECORDED 且 reversalOf 为空——冲回单不进合计，否则「冲回一笔 + 重收一笔」会互相抵成 0。
$DUE_B = 3600

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Body @{ amount = 1000; method = 'CASH' }
Check '未登录收款 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 0; method = 'CASH' }
Check '收款金额 0 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*必须大于 0*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = -100; method = 'CASH' }
Check '收款金额为负 → 400 且提示走冲回' ($r.StatusCode -eq 400 -and (J $r).message -like '*冲回*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 100; method = 'BITCOIN' }
Check '收款方式非法（BITCOIN）→ 400 且列出允许值' ($r.StatusCode -eq 400 -and (J $r).message -like '*CASH*BANK*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/999999/payments" -Token $tok -Body @{ amount = 100; method = 'CASH' }
Check '给不存在的账单收款 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$billBId/payments" -Token $tok -Body @{ amount = 100; method = 'CASH' }
Check '收款挂在别人名下的账单 → 404（不泄漏探测面）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 1000; method = 'CASH' }
$j = J $r
$pay1 = $j.data.payment
Check '收现金 1000 → 200 且 repeat=false' ($r.StatusCode -eq 200 -and $j.data.repeat -eq $false -and [decimal]$pay1.amount -eq 1000) "HTTP $($r.StatusCode) repeat=$($j.data.repeat) amount=$($pay1.amount)"
Check '已收 1000 / 未收 2600；账单仍是 ISSUED（没凑满不结清）' ([decimal]$j.data.received -eq 1000 -and [decimal]$j.data.outstanding -eq 2600 -and $j.data.bill.status -eq 'ISSUED') "received=$($j.data.received) outstanding=$($j.data.outstanding) status=$($j.data.bill.status)"
Check '现金没有回单号 → voucherNo 为 null' ($null -eq $pay1.voucherNo -or "$($pay1.voucherNo)" -eq '') "voucherNo=[$($pay1.voucherNo)]"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 2700; method = 'CASH' }
Check '超额收款 2700 → 400 且带「应收/已收/本次」三个数' ($r.StatusCode -eq 400 -and (J $r).message -like '*应收*3600*' -and (J $r).message -like '*已收*1000*' -and (J $r).message -like '*本次*2700*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 500; method = 'CASH' }
$j = J $r
Check '再收现金 500 → 200（现金无回单、不去重）' ($r.StatusCode -eq 200 -and [decimal]$j.data.received -eq 1500) "HTTP $($r.StatusCode) received=$($j.data.received)"

$paysB = @((J (Req -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok)).data)
Check '收款流水 2 条、全为 RECORDED、正序' ($paysB.Count -eq 2 -and @($paysB | Where-Object { $_.status -ne 'RECORDED' }).Count -eq 0 -and [decimal]$paysB[0].amount -eq 1000 -and [decimal]$paysB[1].amount -eq 500) "count=$($paysB.Count) amts=$(($paysB | ForEach-Object { $_.amount }) -join ',')"
Check '流水里带操作人（不是只有金额）' (-not [string]::IsNullOrWhiteSpace("$($paysB[0].operatorName)")) "operatorName=$($paysB[0].operatorName) operatorId=$($paysB[0].operatorId)"

$BK = "BK-$rand"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 2100; method = 'BANK'; voucherNo = $BK; note = '转账尾款' }
$j = J $r
$pay3 = $j.data.payment
Check "收银行转账 2100（回单 $BK）→ 钱够了账单自己变 SETTLED" ($r.StatusCode -eq 200 -and $j.data.bill.status -eq 'SETTLED' -and [decimal]$j.data.outstanding -eq 0) "HTTP $($r.StatusCode) status=$($j.data.bill.status) outstanding=$($j.data.outstanding)"
Check 'SETTLED 时 issuedAt 仍在（结清不改写出账事实）' ($null -ne $j.data.bill.issuedAt) "issuedAt=$($j.data.bill.issuedAt)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 2100; method = 'BANK'; voucherNo = $BK }
$j = J $r
Check '同回单号同金额再录一次 → 200 且 repeat=true（手抖点两次不算两笔）' ($r.StatusCode -eq 200 -and $j.data.repeat -eq $true -and [long]$j.data.payment.id -eq [long]$pay3.id) "HTTP $($r.StatusCode) repeat=$($j.data.repeat) id=$($j.data.payment.id) msg=$((J $r).message)"
$paysB2 = @((J (Req -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok)).data)
Check '重录没有多出记账行（仍 3 条）' ($paysB2.Count -eq 3) "count=$($paysB2.Count)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok -Body @{ amount = 100; method = 'CASH' }
Check '已结清的账单再收款 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*已结清*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$whyPay = [uri]::EscapeDataString('客户退款，钱先退回')
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments/$([long]$pay3.id)/reverse?reason=$whyPay" -Token $tok
$j = J $r
$neg = $j.data.reversal
Check "冲回 2100 → 200：负数单 -2100、原收款 REVERSED" ($r.StatusCode -eq 200 -and [decimal]$neg.amount -eq -2100 -and $neg.reversalOf -eq [long]$pay3.id -and $j.data.original.status -eq 'REVERSED') "HTTP $($r.StatusCode) amount=$($neg.amount) origStatus=$($j.data.original.status)"
Check '冲回后账单退回 ISSUED、已收回到 1500' ($j.data.bill.status -eq 'ISSUED' -and [decimal]$j.data.received -eq 1500 -and [decimal]$j.data.outstanding -eq 2100) "status=$($j.data.bill.status) received=$($j.data.received) outstanding=$($j.data.outstanding)"
Check '冲回单备注带原收款号与原因' ("$($neg.note)" -like "*冲回收款*$BK*" -and "$($neg.note)" -like '*客户退款*') "note=$($neg.note)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments/$([long]$neg.id)/reverse" -Token $tok
Check '冲回单本身再冲回 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*冲回单*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments/$([long]$pay3.id)/reverse" -Token $tok
Check '已冲回的收款再冲回 → 400（幂等靠状态）' ($r.StatusCode -eq 400 -and (J $r).message -like '*已经冲回过*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/reverse?reason=$why" -Token $tok
Check '账单上还有有效收款时冲正账单 → 400（先冲钱、再冲账）' ($r.StatusCode -eq 400 -and (J $r).message -like '*先把收款冲回*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments/$([long]$pay1.id)/reverse" -Token $tok
$j = J $r
Check '冲回现金 1000 → 已收 500、未收 3100' ($r.StatusCode -eq 200 -and [decimal]$j.data.received -eq 500 -and [decimal]$j.data.outstanding -eq 3100) "HTTP $($r.StatusCode) received=$($j.data.received) outstanding=$($j.data.outstanding)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/payments/$([long]$paysB2[1].id)/reverse" -Token $tok
$j = J $r
Check '冲回最后一笔现金 → 已收 0，账单仍 ISSUED' ($r.StatusCode -eq 200 -and [decimal]$j.data.received -eq 0 -and $j.data.bill.status -eq 'ISSUED') "HTTP $($r.StatusCode) received=$($j.data.received) status=$($j.data.bill.status)"

$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/reverse?reason=$why" -Token $tok
$j = J $r
Check '收款全冲回后冲正账单 → 200（先冲钱再冲账走通了）' ($r.StatusCode -eq 200 -and $j.data.original.status -eq 'CANCELLED') "HTTP $($r.StatusCode) status=$($j.data.original.status)"

$paysB3 = @((J (Req -Path "/api/v1/elders/$idB/bills/$billBId/payments" -Token $tok)).data)
Check '流水共 6 条：3 笔正收款 + 3 张冲回单（负数凭证留着，不删）' ($paysB3.Count -eq 6 -and @($paysB3 | Where-Object { $_.reversalOf -ne $null }).Count -eq 3 -and @($paysB3 | Where-Object { [decimal]$_.amount -lt 0 }).Count -eq 3) "count=$($paysB3.Count) negs=$(@($paysB3 | Where-Object { [decimal]$_.amount -lt 0 }).Count)"

# --- E：DRAFT 不能收钱 + 同回单号不同金额要拒 ---
$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{
    elderNo = "BILLE-$rand"; name = '账单老人戊'; gender = 'MALE'; birthDate = '1945-02-11'; careLevel = '自理'
}
$idE = (J $r).data.id
Check "POST /elders 建档 BILLE-$rand（收款边界用例）" ($r.StatusCode -eq 200 -and $idE) "id=$idE"
$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/generate?period=$PERIOD" -Token $tok
$billE = (J $r).data.bill
$billEId = [long]$billE.id
Check 'E 生成 → 200（能力完好 1200+1200+900 = 3300）' ($r.StatusCode -eq 200 -and [decimal]$billE.amount -eq 3300 -and $billE.status -eq 'DRAFT') "HTTP $($r.StatusCode) amount=$($billE.amount) status=$($billE.status)"

$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/payments" -Token $tok -Body @{ amount = 1000; method = 'CASH' }
Check 'DRAFT（还没出账）收款 → 400 且提示先出账' ($r.StatusCode -eq 400 -and (J $r).message -like '*先出账*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/$([long]$re.id)/payments" -Token $tok -Body @{ amount = 100; method = 'CASH' }
Check 'CANCELLED（已作废）账单收款 → 400' ($r.StatusCode -eq 400 -and (J $r).message -like '*已作废*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/issue" -Token $tok
Check 'E 出账 → 200（后面要收钱）' ($r.StatusCode -eq 200 -and (J $r).data.bill.status -eq 'ISSUED') "HTTP $($r.StatusCode)"
$BK2 = "BK-E-$rand"
$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/payments" -Token $tok -Body @{ amount = 1000; method = 'BANK'; voucherNo = $BK2 }
Check "E 收 1000（回单 $BK2）→ 200" ($r.StatusCode -eq 200 -and [decimal](J $r).data.received -eq 1000) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/payments" -Token $tok -Body @{ amount = 500; method = 'BANK'; voucherNo = $BK2 }
Check '同一回单号录不同金额 → 400（同一笔钱不要录两次）' ($r.StatusCode -eq 400 -and (J $r).message -like '*已经录过一笔*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/payments" -Token $tokStaff -Body @{ amount = 100; method = 'CASH' }
Check 't1staff（无 data.elder.manage）收款 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- v5.81 汇总拆「已出账／已收／未收」（同一批账单的三种说法） ---
$s0 = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '汇总带三个数（amount / receivedAmount / outstandingAmount）' ($null -ne $s0.receivedAmount -and $null -ne $s0.outstandingAmount) "amt=$($s0.amount) recv=$($s0.receivedAmount) out=$($s0.outstandingAmount)"
Check '三个数自洽：应收 − 已收 = 未收' ([decimal]$s0.amount - [decimal]$s0.receivedAmount -eq [decimal]$s0.outstandingAmount) "amt=$($s0.amount) recv=$($s0.receivedAmount) out=$($s0.outstandingAmount)"
$orgRecv = (@($s0.byOrg) | Measure-Object -Property received -Sum).Sum
Check 'byOrg 的已收相加 = 顶层已收' ([decimal]$orgRecv -eq [decimal]$s0.receivedAmount) "byOrg=$orgRecv top=$($s0.receivedAmount)"
$lvRecv = (@($s0.byCareLevel) | Measure-Object -Property received -Sum).Sum
Check 'byCareLevel 的已收相加 = 顶层已收' ([decimal]$lvRecv -eq [decimal]$s0.receivedAmount) "byCareLevel=$lvRecv top=$($s0.receivedAmount)"
Check 'statusNote 说清三数口径（不再把「拆两个数」当下一步）' ($s0.statusNote -like '*未收*' -and $s0.statusNote -notlike '*下一步*' -and $s0.statusNote -like '*有效收款*') "note=$($s0.statusNote)"

$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/payments" -Token $tok -Body @{ amount = 2000; method = 'CASH'; note = '汇总口径用例' }
$payESum = (J $r).data.payment
Check 'E 再收 2000 → 200（已收 3000）' ($r.StatusCode -eq 200 -and [decimal](J $r).data.received -eq 3000) "HTTP $($r.StatusCode) recv=$((J $r).data.received)"
$s1 = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '收款后汇总已收 +2000' ([decimal]$s1.receivedAmount - [decimal]$s0.receivedAmount -eq 2000) "before=$($s0.receivedAmount) after=$($s1.receivedAmount)"
Check '收款后汇总未收 −2000' ([decimal]$s0.outstandingAmount - [decimal]$s1.outstandingAmount -eq 2000) "before=$($s0.outstandingAmount) after=$($s1.outstandingAmount)"

$whySum = [uri]::EscapeDataString('汇总口径用例：这笔记错了')
$r = Req -Method POST -Path "/api/v1/elders/$idE/bills/$billEId/payments/$([long]$payESum.id)/reverse?reason=$whySum" -Token $tok
Check '冲回这 2000 → 200（负数单）' ($r.StatusCode -eq 200 -and [decimal](J $r).data.reversal.amount -eq -2000) "HTTP $($r.StatusCode) amount=$((J $r).data.reversal.amount)"
$s2 = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '冲回后汇总已收回到基线（负数单不进合计）' ([decimal]$s2.receivedAmount -eq [decimal]$s0.receivedAmount) "base=$($s0.receivedAmount) now=$($s2.receivedAmount)"
Check '冲回后汇总未收回到基线' ([decimal]$s2.outstandingAmount -eq [decimal]$s0.outstandingAmount) "base=$($s0.outstandingAmount) now=$($s2.outstandingAmount)"
Check '冲回后三个数仍自洽' ([decimal]$s2.amount - [decimal]$s2.receivedAmount -eq [decimal]$s2.outstandingAmount) "amt=$($s2.amount) recv=$($s2.receivedAmount) out=$($s2.outstandingAmount)"

# --- v5.83 收款流水（GET /bills/payments + /payments/export） ---
# 口径：一张单三种样子（有效收款 / 已冲回 / 冲回单），已收只加「有效收款」，与汇总的 receivedAmount 同一判据。
$r = Req -Path "/api/v1/bills/payments?period=$PERIOD"
Check '未登录看收款流水 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/bills/payments?period=$PERIOD" -Token $tok
$pf = (J $r).data
Check 'GET /bills/payments → 200 且账期起止正确' ($r.StatusCode -eq 200 -and $pf.period -eq $PERIOD -and "$($pf.periodStart)".StartsWith('2026-12-01')) "HTTP $($r.StatusCode) period=$($pf.period)"
Check '流水共 9 条（B 3 正 + 3 冲回单；E 1 有效 + 1 已冲回 + 1 冲回单）' ([int]$pf.rows -eq 9) "rows=$($pf.rows)"
$kinds = @($pf.list | ForEach-Object { $_.kind })
Check '三种状态都出现：有效收款 / 已冲回 / 冲回单' (($kinds -contains '有效收款') -and ($kinds -contains '已冲回') -and ($kinds -contains '冲回单')) "kinds=$(($kinds | Sort-Object -Unique) -join ',')"
Check '有效收款 1 笔 1000 元（E 的尾款；B 的钱全冲回了）' ([int]$pf.recordedCount -eq 1 -and [decimal]$pf.recordedAmount -eq 1000) "count=$($pf.recordedCount) amount=$($pf.recordedAmount)"
Check '已冲回 4 笔 5600 元（B 三笔 3600 + E 的 2000）' ([int]$pf.reversedCount -eq 4 -and [decimal]$pf.reversedAmount -eq 5600) "count=$($pf.reversedCount) amount=$($pf.reversedAmount)"
Check '冲回单 4 笔 5600 元（负数凭证按绝对值计）' ([int]$pf.reversalCount -eq 4 -and [decimal]$pf.reversalAmount -eq 5600) "count=$($pf.reversalCount) amount=$($pf.reversalAmount)"

$sumNow = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '流水「已收」= 汇总「已收」（同一个判据 RECORDED 且不是冲回单）' ([decimal]$pf.recordedAmount -eq [decimal]$sumNow.receivedAmount) "flow=$($pf.recordedAmount) summary=$($sumNow.receivedAmount)"
$mSum = (@($pf.byMethod) | Measure-Object -Property amount -Sum).Sum
Check '按方式的合计相加 = 已收（冲回单不进方式汇总）' ([decimal]$mSum -eq [decimal]$pf.recordedAmount) "byMethod=$mSum recorded=$($pf.recordedAmount)"
$mCount = (@($pf.byMethod) | Measure-Object -Property count -Sum).Sum
Check '按方式的笔数相加 = 有效收款笔数' ([int]$mCount -eq [int]$pf.recordedCount) "byMethod=$mCount count=$($pf.recordedCount)"
$mBank = @($pf.byMethod | Where-Object { $_.method -eq 'BANK' })
Check 'BANK 一笔 1000（E 的尾款是转账）' ($mBank.Count -eq 1 -and [int]$mBank[0].count -eq 1 -and [decimal]$mBank[0].amount -eq 1000) "bank=$($mBank[0].count)/$($mBank[0].amount)"

$negRows = @($pf.list | Where-Object { $_.kind -eq '冲回单' })
$origRows = @($pf.list | Where-Object { $_.kind -eq '已冲回' })
Check '冲回单金额为负、且都指向一张原单' (@($negRows | Where-Object { [decimal]$_.amount -ge 0 -or $null -eq $_.reversalOf }).Count -eq 0) "negs=$($negRows.Count)"
Check '已冲回行金额为正（原单不改成负数）' (@($origRows | Where-Object { [decimal]$_.amount -le 0 }).Count -eq 0) "orig=$($origRows.Count)"
Check '冲回单的 reversalOf 都能在流水里找到那张原单' (@($negRows | Where-Object { $rid = [long]$_.reversalOf; @($pf.list | Where-Object { [long]$_.id -eq $rid }).Count -eq 0 }).Count -eq 0) "pairs checked=$($negRows.Count)"
Check '最新一笔排第一（按收款时间倒序）' ($pf.list.Count -gt 0 -and $pf.list[0].kind -eq '冲回单' -and "$($pf.list[0].note)" -like '*汇总口径用例*') "first=$($pf.list[0].kind) note=$($pf.list[0].note)"
Check '范围内每条都带账单号与老人（不是只有一个金额）' (@($pf.list | Where-Object { [string]::IsNullOrWhiteSpace("$($_.billNo)") -or [string]::IsNullOrWhiteSpace("$($_.elderName)") }).Count -eq 0) "billNo=$($pf.list[0].billNo) elder=$($pf.list[0].elderName)"
Check '本组档案都在公共池（orgId 为空、名称写明公共池）' (@($pf.list | Where-Object { $null -ne $_.orgId }).Count -eq 0 -and "$($pf.list[0].orgName)" -like '*公共池*') "orgName=$($pf.list[0].orgName)"
Check '孤儿账单上没有收款 → orphanCount 0' ([int]$pf.orphanCount -eq 0) "orphanCount=$($pf.orphanCount)"
Check 'statusNote 写明三种样子且不许再减一次冲回单' ($pf.statusNote -like '*有效收款*' -and $pf.statusNote -like '*已冲回*' -and $pf.statusNote -like '*冲回单*' -and $pf.statusNote -like '*再减一次*') "note=$($pf.statusNote)"

$r = Req -Path "/api/v1/bills/payments?period=$PERIOD&orgId=1" -Token $tok
$pfOrg = (J $r).data
Check '按院区过滤：orgId=1（本组账单都在公共池）→ 0 条' ($r.StatusCode -eq 200 -and [int]$pfOrg.rows -eq 0 -and @($pfOrg.list).Count -eq 0) "HTTP $($r.StatusCode) rows=$($pfOrg.rows)"

$r = Req -Path "/api/v1/bills/payments?period=$FUTURE" -Token $tok
$pfFut = (J $r).data
Check "未来月 $FUTURE 的流水 → 200 且全为 0（查不等于有过账）" ($r.StatusCode -eq 200 -and [int]$pfFut.rows -eq 0 -and [decimal]$pfFut.recordedAmount -eq 0) "HTTP $($r.StatusCode) rows=$($pfFut.rows)"
$r = Req -Path '/api/v1/bills/payments?period=2026-13' -Token $tok
Check '流水账期越界 2026-13 → 400（与汇总同一套校验）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Path "/api/v1/bills/payments?period=$PERIOD" -Token $tokStaff
Check 't1staff（无 data.elder.manage）看流水 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 收款流水导出 CSV ---
$r = Req -Path "/api/v1/bills/payments/export?period=$PERIOD"
Check '未登录导出收款流水 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/bills/payments/export?period=$PERIOD" -Token $tok
$pfCsv = "$($r.Content)"
$pfLines = $pfCsv -split "\r?\n"
Check '导出流水 → 200 + text/csv + BOM' ($r.StatusCode -eq 200 -and (($r.Headers['Content-Type'] -join '') -like 'text/csv*') -and [int][char]$pfCsv[0] -eq 65279) "HTTP $($r.StatusCode) type=$($r.Headers['Content-Type'])"
Check '文件名 bill-payments-202612.csv' ((($r.Headers['Content-Disposition'] -join '') -like '*bill-payments-202612.csv*')) "cd=$($r.Headers['Content-Disposition'])"
$pfRows = [int](($r.Headers['X-Report-Rows'] -join ''))
Check 'X-Report-Rows = 明细行数（= JSON 的 list 条数）' ($pfRows -eq @($pf.list).Count) "hdr=$pfRows list=$(@($pf.list).Count)"
Check '表头区写明「已收（有效收款合计）」与口径' ((@($pfLines) -contains '已收（有效收款合计）,1 笔 / 1000.00 元') -and (@($pfLines | Where-Object { $_ -like '口径,已收只加有效收款*' }).Count -eq 1)) "line=$(@($pfLines | Where-Object { $_ -like '已收*' }) -join '|')"
$pfData = @($pfLines | Where-Object { $_ -match '^\d+,' })
Check '明细行数 = X-Report-Rows' ($pfData.Count -eq $pfRows) "data=$($pfData.Count) hdr=$pfRows"
Check '明细列固定 13 列（收款ID…备注）' ((@($pfLines | Where-Object { $_ -like '收款ID,账单号*' }).Count -eq 1) -and (@($pfData | Where-Object { $_.Split(',').Count -lt 13 }).Count -eq 0)) "cols=$($pfData[0].Split(',').Count)"
Check '金额无千分位（带千分位 Excel 会当文本）' (-not ($pfCsv -match ',\d{1,3}(,\d{3})+\.[0-9]+')) "sample=$($pfData[0])"
$sumAfter = (J (Req -Path "/api/v1/bills/summary?period=$PERIOD" -Token $tok)).data
Check '导出不改账：汇总与流水都还是原样' ([decimal]$sumAfter.receivedAmount -eq [decimal]$sumNow.receivedAmount -and [decimal]$pf.recordedAmount -eq 1000) "summary=$($sumAfter.receivedAmount) flow=$($pf.recordedAmount)"

# --- v5.84 收款流水按院区合计（与汇总 byOrg 同一套排法、同一条「只算有效收款」判据） ---
$pfOrgRows = @($pf.byOrg)
Check '按院区合计只有一桶：公共池 1 笔 1000（B 的钱全冲回了、不算）' ($pfOrgRows.Count -eq 1 -and [int]$pfOrgRows[0].count -eq 1 -and [decimal]$pfOrgRows[0].amount -eq 1000) "buckets=$($pfOrgRows.Count) first=$($pfOrgRows[0].count)/$($pfOrgRows[0].amount)"
Check '公共池这一桶 orgId 为空、名称写明「公共池（未指定院区）」' ($null -eq $pfOrgRows[0].orgId -and "$($pfOrgRows[0].orgName)" -eq '公共池（未指定院区）') "orgId=$($pfOrgRows[0].orgId) name=$($pfOrgRows[0].orgName)"
$oAmt = (@($pf.byOrg) | Measure-Object -Property amount -Sum).Sum
Check '各院区金额相加 = 已收（与 recordedAmount 同源）' ([decimal]$oAmt -eq [decimal]$pf.recordedAmount) "byOrg=$oAmt recorded=$($pf.recordedAmount)"
$oCnt = (@($pf.byOrg) | Measure-Object -Property count -Sum).Sum
Check '各院区笔数相加 = 有效收款笔数' ([int]$oCnt -eq [int]$pf.recordedCount) "byOrg=$oCnt recorded=$($pf.recordedCount)"
Check '孤儿账单的钱不进按院区分组（没有「孤儿」这一桶）' (@($pf.byOrg | Where-Object { "$($_.orgName)" -like '*孤儿*' }).Count -eq 0) "buckets=$($pfOrgRows.Count)"
Check '按院区的名字与明细行一致（不是另起一套叫法）' ("$($pfOrgRows[0].orgName)" -eq "$($pf.list[0].orgName)") "byOrg=$($pfOrgRows[0].orgName) row=$($pf.list[0].orgName)"
$iOrgBlock = [array]::IndexOf(@($pfLines), '按院区合计（只算有效收款）：')
$iDetailHdr = [array]::IndexOf(@($pfLines), '收款ID,账单号,老人,档案号,院区,金额,状态,方式,回单号,收款时间,操作人,冲回指向,备注')
Check '按院区合计排在明细表头之前（先看合计、再看明细）' ($iOrgBlock -ge 0 -and $iDetailHdr -gt $iOrgBlock) "iOrg=$iOrgBlock iHdr=$iDetailHdr"
Check 'orgId=1 过滤后按院区合计为空（该院区本月没收到钱）' (@($pfOrg.byOrg).Count -eq 0) "buckets=$(@($pfOrg.byOrg).Count)"
Check '导出含「按院区合计（只算有效收款）」块，且公共池一行与 JSON 一致' ((@($pfLines) -contains '按院区合计（只算有效收款）：') -and (@($pfLines) -contains '公共池（未指定院区）,1 笔 / 1000.00 元')) "block=$(@($pfLines | Where-Object { $_ -like '*按院区合计*' }) -join '|')"

# --- v6.5 应收账款账龄（GET /bills/aging） ---
# 口径：只认已出账（ISSUED）；账龄桶只含仍有未收余额的单；单张多收不进账龄、单独计入 overpaid。
# 样本直插库里：走接口的话 period_end 由账期推，五个桶要五个不同账期，还得再出账一遍；
# 这里一次造齐，断完按 bill_no / voucher_key 前缀删干净（不留脏数据）。
$AGING_ASOF = '2026-12-29'
$docker = 'C:\Program Files\Docker\Docker\resources\bin\docker.exe'
function Mysql([string]$sql) {
    $out = & $docker exec -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N -B --default-character-set=utf8mb4 -D kangyang_poc -e $sql 2>&1
    return @($out | ForEach-Object { "$_".Trim() } | Where-Object { $_ -ne '' })
}

$ag0 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '账龄 7 桶齐全且顺序固定（未到期三档 → 逾期四档）' ((@($ag0.buckets) | ForEach-Object { $_.code }) -join ',' -eq 'NOT_DUE_7,NOT_DUE_8_30,NOT_DUE_31P,D0_30,D31_60,D61_90,D90P') "codes=$((@($ag0.buckets) | ForEach-Object { $_.code }) -join ',')"
Check '桶标签中文可读（不把 code 直接给界面）' ((@($ag0.buckets) | ForEach-Object { $_.label }) -join ',' -eq '7 天内到期,8–30 天到期,30 天以上到期,0–30 天,31–60 天,61–90 天,90 天以上') "labels=$((@($ag0.buckets) | ForEach-Object { $_.label }) -join ',')"
Check 'basis=periodEnd 且 countedStatus=ISSUED（口径写在响应里）' ($ag0.basis -eq 'periodEnd' -and $ag0.countedStatus -eq 'ISSUED') "basis=$($ag0.basis) counted=$($ag0.countedStatus)"
Check 'asOf 原样回（不补时区、不截断）' ("$($ag0.asOf)" -eq $AGING_ASOF) "asOf=$($ag0.asOf)"
Check 'statusNote 说清三条口径（结清不进桶／多收单列／只认 ISSUED）' ($ag0.statusNote -like '*只含仍有未收余额*' -and $ag0.statusNote -like '*overpaid*' -and $ag0.statusNote -like '*ISSUED*') "note=$($ag0.statusNote)"
$agDef = (J (Req -Path '/api/v1/bills/aging' -Token $tok)).data
Check '不传 asOf → 默认今天（不是 null 也不是 1970）' ("$($agDef.asOf)" -eq (Get-Date).ToString('yyyy-MM-dd')) "asOf=$($agDef.asOf) today=$((Get-Date).ToString('yyyy-MM-dd'))"
Check 'asOf 写坏（2026-13-99）→ 400 且指到参数名' ((Req -Path '/api/v1/bills/aging?asOf=2026-13-99' -Token $tok).StatusCode -eq 400 -and (J (Req -Path '/api/v1/bills/aging?asOf=2026-13-99' -Token $tok)).message -like '*asOf*') "HTTP $((Req -Path '/api/v1/bills/aging?asOf=2026-13-99' -Token $tok).StatusCode)"
Check '未登录 → 401' ((Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF").StatusCode -eq 401) "HTTP $((Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF").StatusCode)"

$sqlSeed = "set @tid=(select tenant_id from elderly_profiles where id=$idA); insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (@tid,$idA,'smoke-aging-NOTDUE','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9001,0,now(),'smoke aging',now(),now()),(@tid,$idA,'smoke-aging-D030','2026-11','2026-11-01','2026-11-30','半失能',200.00,'ISSUED',now(),9002,0,now(),'smoke aging',now(),now()),(@tid,$idA,'smoke-aging-D3160','2026-10','2026-10-01','2026-10-31','半失能',300.00,'ISSUED',now(),9003,0,now(),'smoke aging',now(),now()),(@tid,$idA,'smoke-aging-D6190','2026-09','2026-09-01','2026-09-30','半失能',400.00,'ISSUED',now(),9004,0,now(),'smoke aging',now(),now()),(@tid,$idA,'smoke-aging-D90P','2026-06','2026-06-01','2026-06-30','半失能',500.00,'ISSUED',now(),9005,0,now(),'smoke aging',now(),now()),(@tid,$idA,'smoke-aging-OVER','2026-12','2026-12-01','2026-12-31','半失能',10.00,'ISSUED',now(),9006,0,now(),'smoke aging overpaid',now(),now()),(@tid,$idA,'smoke-aging-PAID','2026-12','2026-12-01','2026-12-31','半失能',50.00,'ISSUED',now(),9007,0,now(),'smoke aging settled',now(),now()),(@tid,$idA,'smoke-aging-DRAFT','2027-01','2027-01-01','2027-01-30','半失能',600.00,'DRAFT',null,9008,0,now(),'smoke aging draft',now(),now()),(@tid,$idA,'smoke-aging-CANCEL','2027-01','2027-01-01','2027-01-30','半失能',700.00,'CANCELLED',now(),9009,0,now(),'smoke aging cancelled',now(),now()); insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select @tid,id,20.00,'CASH','smoke-aging-20','smoke-aging-key-20',now(),0,'smoke','RECORDED',null,null,'smoke aging',now(),now() from fee_bills where bill_no='smoke-aging-OVER'; insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select @tid,id,50.00,'CASH','smoke-aging-50','smoke-aging-key-50',now(),0,'smoke','RECORDED',null,null,'smoke aging',now(),now() from fee_bills where bill_no='smoke-aging-PAID'; select count(*) from fee_bills where bill_no like 'smoke-aging-%';"
$seed = Mysql $sqlSeed
Check '造样本：9 张账单（5 分桶 + 多收 + 结清 + 草稿 + 作废）落库' ($seed[-1] -eq '9') "count=$($seed -join '|')"

$ag1 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$b1 = @($ag1.buckets)
$b0 = @($ag0.buckets)
Check '五个账期各落一个桶：还差 2 天的那张进「7 天内到期」，另两档未到期不动（每桶 +1 张）' (($b1[0].bills - $b0[0].bills -eq 1) -and ($b1[1].bills - $b0[1].bills -eq 0) -and ($b1[2].bills - $b0[2].bills -eq 0) -and ($b1[3].bills - $b0[3].bills -eq 1) -and ($b1[4].bills - $b0[4].bills -eq 1) -and ($b1[5].bills - $b0[5].bills -eq 1) -and ($b1[6].bills - $b0[6].bills -eq 1)) "now=$(($b1 | ForEach-Object { "$($_.code):$($_.bills)" }) -join ',')"
Check '桶内未收对得上金额（100/200/300/400/500 各落一档）' (([decimal]$b1[0].outstanding - [decimal]$b0[0].outstanding -eq 100) -and ([decimal]$b1[3].outstanding - [decimal]$b0[3].outstanding -eq 200) -and ([decimal]$b1[4].outstanding - [decimal]$b0[4].outstanding -eq 300) -and ([decimal]$b1[5].outstanding - [decimal]$b0[5].outstanding -eq 400) -and ([decimal]$b1[6].outstanding - [decimal]$b0[6].outstanding -eq 500)) "out=$(($b1 | ForEach-Object { "$($_.code):$($_.outstanding)" }) -join ',')"
Check 'DRAFT 与 CANCELLED 不进账龄：totals 只 +7 张' ([int]$ag1.totals.bills - [int]$ag0.totals.bills -eq 7) "bills $($ag0.totals.bills) → $($ag1.totals.bills)"
Check 'totals 应收 +1560（多收单 10 与结清单 50 也算应收）' ([decimal]$ag1.totals.amount - [decimal]$ag0.totals.amount -eq 1560) "amount $($ag0.totals.amount) → $($ag1.totals.amount)"
Check 'totals 已收 +70（只认 RECORDED 的收款）' ([decimal]$ag1.totals.received - [decimal]$ag0.totals.received -eq 70) "received $($ag0.totals.received) → $($ag1.totals.received)"
Check '多收单不进桶、单列 overpaid（1 张 / 多出来的 10.00，不是把收的 20 都算多收）' ([int]$ag1.overpaid.bills - [int]$ag0.overpaid.bills -eq 1 -and [decimal]$ag1.overpaid.amount - [decimal]$ag0.overpaid.amount -eq 10) "overpaid=$($ag1.overpaid.bills) 张 / $($ag1.overpaid.amount)"
$bucketSum = (@($ag1.buckets) | Measure-Object -Property outstanding -Sum).Sum
$orgSum = (@($ag1.byOrg) | Measure-Object -Property outstanding -Sum).Sum
$lvSum = (@($ag1.byCareLevel) | Measure-Object -Property outstanding -Sum).Sum
Check '等式闭合：五桶未收之和 = totals 未收 + 多收（多收不是欠款，是待退）' ([decimal]$bucketSum -eq [decimal]$ag1.totals.outstanding + [decimal]$ag1.overpaid.amount) "bucket=$bucketSum totals=$($ag1.totals.outstanding) over=$($ag1.overpaid.amount)"
Check 'byOrg 未收之和 = 五桶之和（每个欠钱的单只进一处）' ([decimal]$orgSum -eq [decimal]$bucketSum) "org=$orgSum bucket=$bucketSum"
Check 'byCareLevel 未收之和 = 五桶之和' ([decimal]$lvSum -eq [decimal]$bucketSum) "level=$lvSum bucket=$bucketSum"
$lvNow = @($ag1.byCareLevel | Where-Object { $_.key -eq '半失能' })
$lvOld = @($ag0.byCareLevel | Where-Object { $_.key -eq '半失能' })
$lvOldBills = if ($lvOld.Count -gt 0) { [int]$lvOld[0].bills } else { 0 }
$lvOldOut = if ($lvOld.Count -gt 0) { [decimal]$lvOld[0].outstanding } else { [decimal]0 }
Check '半失能档只算欠钱的单：+5 张、未收 +1500（多收与结清的单不进分组）' ($lvNow.Count -eq 1 -and ([int]$lvNow[0].bills - $lvOldBills -eq 5) -and ([decimal]$lvNow[0].outstanding - $lvOldOut -eq 1500)) "bills $lvOldBills → $($lvNow[0].bills) out=$($lvNow[0].outstanding)"

$offenders = @($ag1.worstOffenders)
$off0 = @($ag0.worstOffenders)
Check '催收清单字段齐全（老人/单号/账期/到期日/未收/逾期天数/桶）' ($offenders.Count -ge 4 -and @($offenders[0].PSObject.Properties.Name | Where-Object { $_ -in 'elderId','elderName','billNo','period','periodEnd','outstanding','daysPastDue','bucket' }).Count -eq 8) "count=$($offenders.Count) fields=$($offenders[0].PSObject.Properties.Name -join ',')"
Check '清单按逾期天数降序（不出现后一条比前一条更久）' ((@(0..([Math]::Max(0, $offenders.Count - 2)) | Where-Object { [long]$offenders[$_].daysPastDue -lt [long]$offenders[$_ + 1].daysPastDue }).Count -eq 0) -and @($offenders | Where-Object { [long]$_.daysPastDue -le 0 }).Count -eq 0) "days=$(($offenders | ForEach-Object { $_.daysPastDue }) -join ',')"
Check '未到期（含快到期的那张）不进催收名单（过了到期日才算逾期）' (@($offenders | Where-Object { $_.billNo -eq 'smoke-aging-NOTDUE' }).Count -eq 0 -and @($offenders | Where-Object { $_.bucket -like 'NOT_DUE*' }).Count -eq 0) "codes=$(($offenders | ForEach-Object { $_.bucket }) -join ',')"
Check '已过期未收的单四张都进名单（D0_30/D31_60/D61_90/D90P 各一）' (@($offenders | Where-Object { $_.bucket -eq 'D0_30' }).Count -eq 1 -and @($offenders | Where-Object { $_.bucket -eq 'D31_60' }).Count -eq 1 -and @($offenders | Where-Object { $_.bucket -eq 'D61_90' }).Count -eq 1 -and @($offenders | Where-Object { $_.bucket -eq 'D90P' }).Count -eq 1) "codes=$(($offenders | ForEach-Object { $_.bucket }) -join ',')"
Check '清单里的老人名与档案一致（不是「未知老人」）' (@($offenders | Where-Object { "$($_.elderName)" -eq '账单老人甲' }).Count -eq 4) "names=$(($offenders | ForEach-Object { $_.elderName }) -join ',')"
Check 'offenderBills 相对基线 +4（截断前总数，不等于清单条数）' ([int]$ag1.offenderBills - [int]$ag0.offenderBills -eq 4) "bills $($ag0.offenderBills) → $($ag1.offenderBills) list=$($offenders.Count)"
$agTop1 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=1" -Token $tok)).data
Check 'topN=1 → 清单 1 条、仍报全量 offenderBills（能写「共 N 张，这里显示 1 张」）' (@($agTop1.worstOffenders).Count -eq 1 -and [int]$agTop1.offenderBills -eq [int]$ag1.offenderBills -and $agTop1.worstOffenders[0].billNo -eq $offenders[0].billNo) "list=$(@($agTop1.worstOffenders).Count) total=$($agTop1.offenderBills) first=$($agTop1.worstOffenders[0].billNo)"
Check 'topN 越界（0 / 101）→ 400 且指到参数名' ((Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=0" -Token $tok).StatusCode -eq 400 -and (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=101" -Token $tok).StatusCode -eq 400 -and (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=0" -Token $tok)).message -like '*topN*') "HTTP $((Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=0" -Token $tok).StatusCode)/$((Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=101" -Token $tok).StatusCode)"

# --- v6.7 账龄导出 CSV（GET /bills/aging/export） ---
# 口径：与 GET /bills/aging 同一份计算。导出的五桶/合计必须与 JSON 一分不差——否则打电话的人和表上的人对不上。
# 样本此刻仍在库里（3/4 张已过期单 + 多收 + 结清 + 草稿 + 作废），正好验「清单段头报总数、行数受 topN 约束」。
$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF"
Check '未登录导出账龄 CSV → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF" -Token $tok
$agCsv = "$($r.Content)"
$agLines = $agCsv -split "\r?\n"
Check '账龄导出 → 200 + text/csv' ($r.StatusCode -eq 200 -and (($r.Headers['Content-Type'] -join '') -like 'text/csv*')) "HTTP $($r.StatusCode) type=$($r.Headers['Content-Type'])"
Check '账龄导出带 UTF-8 BOM（Excel 双击不乱码）' ($agCsv.Length -gt 0 -and [int][char]$agCsv[0] -eq 65279) "first=$([int][char]$agCsv[0])"
Check '文件名按观察日（bill-aging-20261229.csv）' ((($r.Headers['Content-Disposition'] -join '') -like '*bill-aging-20261229.csv*')) "cd=$($r.Headers['Content-Disposition'])"
$agRows = [int](($r.Headers['X-Report-Rows'] -join ''))
$agExp = 1 + @($ag1.buckets).Count + @($ag1.byOrg).Count + (@($ag1.byOrg).Count * 7) + @($ag1.byCareLevel).Count + @($ag1.dueSoon).Count + 1 + @($ag1.overpaidBills).Count + $offenders.Count
Check 'X-Report-Rows = 合计 + 七桶 + 按院区 + 院区×桶 + 按护理档 + 到期提醒 + 多收 + 多收明细条数 + 清单条数' ($agRows -eq $agExp) "hdr=$agRows expect=$agExp"

$bucketLines = @($agLines | Where-Object { $_ -like '按桶,*' })
Check '七桶各一行且顺序与 JSON 一致（未到期三档 → 逾期四档）' ($bucketLines.Count -eq 7 -and (($bucketLines | ForEach-Object { $_.Split(',')[1] }) -join ',' -eq (@($ag1.buckets) | ForEach-Object { $_.code }) -join ',') -and (($bucketLines | ForEach-Object { $_.Split(',')[2] }) -join ',' -eq (@($ag1.buckets) | ForEach-Object { $_.label }) -join ',')) "csv=$(($bucketLines | ForEach-Object { $_.Split(',')[1] }) -join ',')"
$badAggRows = @($bucketLines | Where-Object { $c = $_.Split(','); ([decimal]$c[$c.Count - 3] - [decimal]$c[$c.Count - 2]) -ne [decimal]$c[$c.Count - 1] })
Check '每个桶行都自洽（应收 − 已收 = 未收）' ($badAggRows.Count -eq 0) "bad=$($badAggRows.Count)"
$badAgFmt = @($bucketLines | Where-Object { $_ -notmatch ',-?\d+\.\d{2},-?\d+\.\d{2},-?\d+\.\d{2}$' })
Check '桶行金额都是两位小数（Excel 才认成数字）' ($badAgFmt.Count -eq 0) "bad=$($badAgFmt.Count) $(@($badAgFmt) -join ' / ')"
$agTotal = @($agLines | Where-Object { $_ -like '合计,*' })[0]
$expAgTotal = '合计,,,{0},,{1:F2},{2:F2},{3:F2}' -f ([int]$ag1.totals.bills), ([decimal]$ag1.totals.amount), `
    ([decimal]$ag1.totals.received), ([decimal]$ag1.totals.outstanding)
Check '合计行与账龄 JSON 一致（老人数留空：五桶各自去重，相加不等于全租户）' ($agTotal -eq $expAgTotal) "line=$agTotal expect=$expAgTotal"
$overLine = @($agLines | Where-Object { $_ -like '多收,0*' -or $_ -like '多收,1*' })[0]
Check '多收单列一段（张数与金额与 overpaid 一致，不混进欠款）' ($overLine -eq ('多收,{0},{1:F2}' -f ([int]$ag1.overpaid.bills), [decimal]$ag1.overpaid.amount)) "line=$overLine"

$offHdr = @($agLines | Where-Object { $_ -like '催收清单,*' })[0]
$offExpect = '催收清单,共 {0} 张，这里显示前 {1} 张（topN=20）' -f ([int]$ag1.offenderBills), $offenders.Count
Check '清单段头报总数（只说前 20 张、不说共几张，等于让人以为只有 20 个人欠钱）' ($offHdr -eq $offExpect) "hdr=$offHdr expect=$offExpect"
$offIdx = [array]::IndexOf($agLines, $offHdr)
Check '清单列名齐全（老人ID/姓名/院区/单号/账期/到期日/未收/逾期天数/桶）' ($agLines[$offIdx + 1] -eq '老人ID,老人姓名,院区,单号,账期,到期日,未收,逾期天数,桶') "cols=$($agLines[$offIdx + 1])"
$offCsvRows = @($agLines[($offIdx + 2)..($offIdx + 1 + $offenders.Count)])
Check '清单行数 = worstOffenders 条数，首行就是最久那张（单号与 API 第一条一致）' ($offCsvRows.Count -eq $offenders.Count -and $offCsvRows[0] -like "*$($offenders[0].billNo)*") "rows=$($offCsvRows.Count) first=$($offCsvRows[0])"
$noName = @($offCsvRows | Where-Object { ($_.Split(',')[1]) -eq '' })
Check '清单每行都带老人姓名（查不到档案也不能留空冒充「无名」）' ($noName.Count -eq 0) "blank=$($noName.Count)"
Check '清单段每行 9 个字段（新增「院区」列不塌陷）' (@($offCsvRows | Where-Object { $_.Split(',').Count -ne 9 }).Count -eq 0) "bad=$(@($offCsvRows | Where-Object { $_.Split(',').Count -ne 9 }).Count)"

$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF&topN=1" -Token $tok
$agLines1 = "$($r.Content)" -split "\r?\n"
$rows1 = [int](($r.Headers['X-Report-Rows'] -join ''))
Check 'topN=1 导出：清单只剩 1 行、行数少 N−1，段头仍报全量' ($r.StatusCode -eq 200 -and $rows1 -eq ($agRows - ($offenders.Count - 1)) -and (@($agLines1 | Where-Object { $_ -like '催收清单,*' })[0]) -like "*共 $([int]$ag1.offenderBills) 张，这里显示前 1 张*") "rows=$rows1/$agRows hdr=$(@($agLines1 | Where-Object { $_ -like '催收清单,*' })[0])"
$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF&topN=0" -Token $tok
Check '导出 topN 越界（0）→ 400 且指到参数名' ($r.StatusCode -eq 400 -and (J $r).message -like '*topN*') "HTTP $($r.StatusCode) msg=$((J $r).message)"

$agAfter = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '导出不改账：再查五桶与清单都与导出前一致' (((@($agAfter.buckets) | ForEach-Object { "$($_.code):$($_.bills):$($_.outstanding)" }) -join ',' -eq (@($ag1.buckets) | ForEach-Object { "$($_.code):$($_.bills):$($_.outstanding)" }) -join ',') -and [int]$agAfter.offenderBills -eq [int]$ag1.offenderBills) "off=$($agAfter.offenderBills)"

$left = Mysql "delete from payments where voucher_key like 'smoke-aging-%'; delete from fee_bills where bill_no like 'smoke-aging-%'; select count(*) from fee_bills where bill_no like 'smoke-aging-%'; select count(*) from payments where voucher_key like 'smoke-aging-%';"
Check '造样本删干净（账单 0 行 / 收款 0 行）' ($left[-2] -eq '0' -and $left[-1] -eq '0') "left=$($left -join '|')"
$ag2 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '清场后回到基线：催收清单与张数也回到段首' ([int]$ag2.offenderBills -eq [int]$ag0.offenderBills -and @($ag2.worstOffenders).Count -eq @($off0).Count) "off $($ag0.offenderBills) → $($ag2.offenderBills) list=$(@($ag2.worstOffenders).Count)"
Check '清场后回到基线：五桶与 totals 与段首一致' ((@($ag2.buckets) | ForEach-Object { "$($_.code):$($_.bills):$($_.outstanding)" }) -join ',' -eq (@($ag0.buckets) | ForEach-Object { "$($_.code):$($_.bills):$($_.outstanding)" }) -join ',' -and [decimal]$ag2.totals.amount -eq [decimal]$ag0.totals.amount) "now=$(($ag2.buckets | ForEach-Object { $_.bills }) -join ',')"
# --- v6.8 未到期拆三档（NOT_DUE → 7 天内 / 8–30 天 / 31 天以上） ---
# 口径：只有「未到期」一档时，财务看不出「谁下周就该交钱了」——而那才是到期前该做的事。
# 拆档只改分档、不改口径：仍是同一批单，等式 Σ七桶 = totals 未收 + 多收 不变。
# 四张边界单（剩 7／8／30／31 天）压死分档线；另一张「到期日当天」证明它算逾期第 0 天、但不进催收清单。
$base3 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$bb = @($base3.buckets)
$sqlDue = "set @tid=(select tenant_id from elderly_profiles where id=$idA); insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (@tid,$idA,'smoke-aging-DUE7','2027-01','2027-01-01','2027-01-05','半失能',10.00,'ISSUED',now(),9111,0,now(),'smoke due',now(),now()),(@tid,$idA,'smoke-aging-DUE8','2027-01','2027-01-01','2027-01-06','半失能',20.00,'ISSUED',now(),9112,0,now(),'smoke due',now(),now()),(@tid,$idA,'smoke-aging-DUE30','2027-01','2027-01-01','2027-01-28','半失能',30.00,'ISSUED',now(),9113,0,now(),'smoke due',now(),now()),(@tid,$idA,'smoke-aging-DUE31','2027-01','2027-01-01','2027-01-29','半失能',40.00,'ISSUED',now(),9114,0,now(),'smoke due',now(),now()),(@tid,$idA,'smoke-aging-DUETODAY','2026-12','2026-12-01','2026-12-29','半失能',50.00,'ISSUED',now(),9115,0,now(),'smoke due',now(),now()); select count(*) from fee_bills where bill_no like 'smoke-aging-%';"
$seedDue = Mysql $sqlDue
Check '造未到期样本：5 张（剩 7／8／30／31 天 + 到期日当天）落库' ($seedDue[-1] -eq '5') "count=$($seedDue -join '|')"
$ag3 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$bd = @($ag3.buckets)
Check '还剩 7 天的那张 →「7 天内到期」（+1 张 / +10）' (([int]$bd[0].bills - [int]$bb[0].bills -eq 1) -and ([decimal]$bd[0].outstanding - [decimal]$bb[0].outstanding -eq 10)) "bills $($bb[0].bills) → $($bd[0].bills) out=$($bd[0].outstanding)"
Check '还剩 8 天与 30 天的两张 →「8–30 天到期」（+2 张 / +50，边界不多不少）' (([int]$bd[1].bills - [int]$bb[1].bills -eq 2) -and ([decimal]$bd[1].outstanding - [decimal]$bb[1].outstanding -eq 50)) "bills $($bb[1].bills) → $($bd[1].bills) out=$($bd[1].outstanding)"
Check '还剩 31 天的进「30 天以上到期」（+1 张 / +40）' (([int]$bd[2].bills - [int]$bb[2].bills -eq 1) -and ([decimal]$bd[2].outstanding - [decimal]$bb[2].outstanding -eq 40)) "bills $($bb[2].bills) → $($bd[2].bills)"
Check '到期日当天算逾期第 0 天（进 0–30 天），但不进催收清单' (([int]$bd[3].bills - [int]$bb[3].bills -eq 1) -and @($ag3.worstOffenders | Where-Object { $_.billNo -eq 'smoke-aging-DUETODAY' }).Count -eq 0 -and [int]$ag3.offenderBills -eq [int]$base3.offenderBills) "bills $($bb[3].bills) → $($bd[3].bills) off=$($ag3.offenderBills)"
$sum3 = (@($ag3.buckets) | Measure-Object -Property outstanding -Sum).Sum
Check '七桶未收之和仍 = totals 未收 + 多收（拆档不改等式）' ([decimal]$sum3 -eq [decimal]$ag3.totals.outstanding + [decimal]$ag3.overpaid.amount) "sum=$sum3 totals=$($ag3.totals.outstanding) over=$($ag3.overpaid.amount)"
$left2 = Mysql "delete from fee_bills where bill_no like 'smoke-aging-DUE%'; select count(*) from fee_bills where bill_no like 'smoke-aging-%';"
$ag2b = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$nowSig = (@($ag2b.buckets) | ForEach-Object { "$($_.code):$($_.bills):$($_.outstanding)" }) -join ','
$baseSig = (@($bb) | ForEach-Object { "$($_.code):$($_.bills):$($_.outstanding)" }) -join ','
Check '未到期样本删干净，七桶回段首基线' ($left2[-1] -eq '0' -and $nowSig -eq $baseSig) "left=$($left2 -join '|') now=$(($ag2b.buckets | ForEach-Object { $_.bills }) -join ',')"

# --- v6.9 到期提醒清单（GET /bills/aging 的 dueSoon） ---
# 口径：只取「7 天内到期」（还剩 1–7 天）且仍有未收的单，按剩余天数升序（越早到期越前，与催收清单反向），
# 而且**不截断**——快到期被 topN 藏起来比欠款更危险。这里造 4 张（剩 1／5／7／8 天），压住「7 天进、8 天不进」。
$base9 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$ds0 = @($base9.dueSoon)
$sqlSoon = "set @tid=(select tenant_id from elderly_profiles where id=$idA); insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (@tid,$idA,'smoke-aging-SOON1','2026-12','2026-12-01','2026-12-30','半失能',100.00,'ISSUED',now(),9201,0,now(),'smoke soon',now(),now()),(@tid,$idA,'smoke-aging-SOON5','2027-01','2027-01-01','2027-01-03','半失能',300.00,'ISSUED',now(),9202,0,now(),'smoke soon',now(),now()),(@tid,$idA,'smoke-aging-SOON7','2027-01','2027-01-01','2027-01-05','半失能',200.00,'ISSUED',now(),9203,0,now(),'smoke soon',now(),now()),(@tid,$idA,'smoke-aging-SOON8','2027-01','2027-01-01','2027-01-06','半失能',900.00,'ISSUED',now(),9204,0,now(),'smoke soon',now(),now()); select count(*) from fee_bills where bill_no like 'smoke-aging-%';"
$seedSoon = Mysql $sqlSoon
Check '造到期样本：4 张（剩 1／5／7／8 天）落库' ($seedSoon[-1] -eq '4') "count=$($seedSoon -join '|')"
$ag9 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$ds = @($ag9.dueSoon)
$dsNew = @($ds | Where-Object { $_.billNo -like 'smoke-aging-SOON*' })
Check 'dueSoon 字段齐全（老人ID/姓名/院区ID/院区名/单号/账期/到期日/未收/剩余天数/桶）' ($ds.Count -ge 4 -and @($ds[0].PSObject.Properties.Name | Where-Object { $_ -in 'elderId','elderName','orgId','orgName','billNo','period','periodEnd','outstanding','daysUntilDue','bucket' }).Count -eq 10) "count=$($ds.Count) fields=$($ds[0].PSObject.Properties.Name -join ',')"
Check '只含 7 天内到期：8 天那张不进（bucket 全是 NOT_DUE_7、剩余天数都在 1..7）' (@($ds | Where-Object { $_.billNo -eq 'smoke-aging-SOON8' }).Count -eq 0 -and @($ds | Where-Object { $_.bucket -ne 'NOT_DUE_7' }).Count -eq 0 -and @($ds | Where-Object { [long]$_.daysUntilDue -lt 1 -or [long]$_.daysUntilDue -gt 7 }).Count -eq 0) "soon8=$(@($ds | Where-Object { $_.billNo -eq 'smoke-aging-SOON8' }).Count) days=$(($ds | ForEach-Object { $_.daysUntilDue }) -join ',')"
Check '按剩余天数升序（越早到期越前，与催收清单正好反向）' (@(0..([Math]::Max(0, $ds.Count - 2)) | Where-Object { [long]$ds[$_].daysUntilDue -gt [long]$ds[$_ + 1].daysUntilDue }).Count -eq 0 -and [long]$ds[0].daysUntilDue -eq 1) "days=$(($ds | ForEach-Object { $_.daysUntilDue }) -join ',')"
Check '同天数按未收降序（1 天那张是本次新造的 100，前面不能有更小的）' ([long]$ds[0].daysUntilDue -eq 1 -and [decimal]$ds[0].outstanding -eq 100) "first=$($ds[0].billNo) $($ds[0].outstanding)"
Check '不截断：条数与 NOT_DUE_7 桶张数相等（快到期被 topN 藏起来比欠款更危险）' ($ds.Count -eq [int](@($ag9.buckets) | Where-Object { $_.code -eq 'NOT_DUE_7' })[0].bills) "list=$($ds.Count) bucket=$((@($ag9.buckets) | Where-Object { $_.code -eq 'NOT_DUE_7' })[0].bills)"
Check '剩余天数与到期日对得上（观察日 + 剩余天数 = 到期日）' ((([datetime]::ParseExact($AGING_ASOF, 'yyyy-MM-dd', $null)).AddDays([long]$ds[0].daysUntilDue)).ToString('yyyy-MM-dd') -eq $ds[0].periodEnd) "asOf=$AGING_ASOF days=$($ds[0].daysUntilDue) end=$($ds[0].periodEnd)"
Check 'dueSoon 老人名与档案一致（查不到也不留空）' (@($dsNew | Where-Object { "$($_.elderName)" -eq '账单老人甲' }).Count -eq 3 -and @($dsNew | Where-Object { "$($_.elderName)" -eq '' }).Count -eq 0) "names=$(($dsNew | ForEach-Object { $_.elderName }) -join ',')"
Check '到期提醒不影响催收清单（offenderBills 不动，两批单不重叠）' ([int]$ag9.offenderBills -eq [int]$base9.offenderBills -and @($ag9.worstOffenders | Where-Object { $_.billNo -like 'smoke-aging-SOON*' }).Count -eq 0) "off=$($base9.offenderBills) → $($ag9.offenderBills)"

$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF" -Token $tok
$soonCsv = @(("$($r.Content)" -split "\r?\n"))
$soonHdr = @($soonCsv | Where-Object { $_ -like '到期提醒,*' })[0]
Check '导出含「到期提醒」段，段头报张数并写明不截断' ($soonHdr -eq ('到期提醒,共 {0} 张（7 天内到期、仍有未收；按剩余天数升序，不截断）' -f $ds.Count)) "hdr=$soonHdr"
$soonIdx = [array]::IndexOf($soonCsv, $soonHdr)
Check '导出到期段列名是「剩余天数」（不是「逾期天数」；院区插在姓名之后）' ($soonCsv[$soonIdx + 1] -eq '老人ID,老人姓名,院区,单号,账期,到期日,未收,剩余天数,桶') "cols=$($soonCsv[$soonIdx + 1])"
$soonRows = @($soonCsv[($soonIdx + 2)..($soonIdx + 1 + $ds.Count)])
Check '导出到期段行数 = dueSoon 条数、首行与 API 第一条一致' ($soonRows.Count -eq $ds.Count -and $soonRows[0] -like "*$($ds[0].billNo)*") "rows=$($soonRows.Count) first=$($soonRows[0])"
Check '到期段每行 9 个字段（新增「院区」列不塌陷）' (@($soonRows | Where-Object { $_.Split(',').Count -ne 9 }).Count -eq 0) "bad=$(@($soonRows | Where-Object { $_.Split(',').Count -ne 9 }).Count)"
$exp9 = 1 + 7 + @($ag9.byOrg).Count + (@($ag9.byOrg).Count * 7) + @($ag9.byCareLevel).Count + $ds.Count + 1 + @($ag9.overpaidBills).Count + @($ag9.worstOffenders).Count
Check 'X-Report-Rows 计入到期提醒、多收明细与院区×桶（合计+七桶+院区+院区×桶+护理档+到期+多收+清单）' ([int](($r.Headers['X-Report-Rows'] -join '')) -eq $exp9) "hdr=$($r.Headers['X-Report-Rows']) expect=$exp9"

$left3 = Mysql "delete from fee_bills where bill_no like 'smoke-aging-SOON%'; select count(*) from fee_bills where bill_no like 'smoke-aging-%';"
$ag9b = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '到期样本删干净，dueSoon 回段首条数' ($left3[-1] -eq '0' -and @($ag9b.dueSoon).Count -eq $ds0.Count) "left=$($left3 -join '|') now=$(@($ag9b.dueSoon).Count) base=$($ds0.Count)"

# --- v7.0 院区×桶交叉（GET /bills/aging 的 byOrgBucket） ---
# 口径：每个院区都给七桶（0 张的桶也给 0），单元复用 AgingBucket；每院区七桶未收相加 = 该院区合计，全院区相加 = 七桶之和。
# 造两张分属两个院区（org4 剩 3 天 / org1 逾期 44 天），压住「按院区分开算、不串院区」。
$ORD7 = 'NOT_DUE_7,NOT_DUE_8_30,NOT_DUE_31P,D0_30,D31_60,D61_90,D90P'
$b0 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$ob0 = @($b0.byOrgBucket)
Check 'byOrgBucket 与 byOrg 一一对应（行数相同、key 顺序一致）' ($ob0.Count -eq @($b0.byOrg).Count -and (($ob0 | ForEach-Object { $_.key }) -join ',') -eq ((@($b0.byOrg) | ForEach-Object { $_.key }) -join ',')) "rows=$($ob0.Count)/$(@($b0.byOrg).Count) keys=$(($ob0 | ForEach-Object { $_.key }) -join ',')"
Check '每个院区都给七桶、顺序固定（NOT_DUE_7 → D90P），0 张的桶也给 0' (@($ob0 | Where-Object { @($_.cells).Count -ne 7 -or (($_.cells | ForEach-Object { $_.code }) -join ',') -ne $ORD7 }).Count -eq 0) "orgs=$($ob0.Count) first=$(if($ob0.Count -gt 0){($ob0[0].cells | ForEach-Object { $_.code }) -join ','}else{''})"
$badCell = @()
foreach ($ob in $ob0) {
    $cellSum = [decimal](($ob.cells | Measure-Object -Property outstanding -Sum).Sum)
    $orgRow = @($b0.byOrg | Where-Object { $_.key -eq $ob.key })[0]
    if ($cellSum -ne [decimal]$orgRow.outstanding) { $badCell += "$($ob.key):$cellSum/$($orgRow.outstanding)" }
}
Check '每院区七桶未收相加 = 该院区合计（交叉表不能自己造数）' ($badCell.Count -eq 0) "bad=$($badCell -join ';')"
$allCell = [decimal](($ob0 | ForEach-Object { [decimal](($_.cells | Measure-Object -Property outstanding -Sum).Sum) } | Measure-Object -Sum).Sum)
$allBkt = [decimal](($b0.buckets | Measure-Object -Property outstanding -Sum).Sum)
Check '全院区相加 = 七桶之和' ($allCell -eq $allBkt) "all=$allCell buckets=$allBkt"

$sqlOrg = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (1,31,'smoke-orgbucket-B','2027-01','2027-01-01','2027-01-01','半失能',200.00,'ISSUED',now(),9401,0,now(),'smoke orgbucket',now(),now()),(1,1469,'smoke-orgbucket-A','2026-11','2026-11-01','2026-11-15','半失能',300.00,'ISSUED',now(),9402,0,now(),'smoke orgbucket',now(),now()); select count(*) from fee_bills where bill_no like 'smoke-orgbucket-%';"
$seedOrg = Mysql $sqlOrg
Check '造跨院区样本：2 张（org4 剩 3 天 / org1 逾期 44 天）落库' ($seedOrg[-1] -eq '2') "count=$($seedOrg -join '|')"
$b1 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$obB4 = @(@($b1.byOrgBucket) | Where-Object { $_.key -eq '4' })[0]
$obB1 = @(@($b1.byOrgBucket) | Where-Object { $_.key -eq '1' })[0]
$c4 = @(@($obB4.cells) | Where-Object { $_.code -eq 'NOT_DUE_7' })[0]
$c1 = @(@($obB1.cells) | Where-Object { $_.code -eq 'D31_60' })[0]
Check 'org4 一行独立出现，NOT_DUE_7 = 1 张 / 200（样本只进这一个院区）' ($null -ne $obB4 -and [int]$c4.bills -eq 1 -and [decimal]$c4.outstanding -eq 200) "bills=$($c4.bills) out=$($c4.outstanding)"
Check 'org1 的 D31_60 = 1 张 / 300（逾期样本落到自己院区的桶里）' ([int]$c1.bills -eq 1 -and [decimal]$c1.outstanding -eq 300) "bills=$($c1.bills) out=$($c1.outstanding)"
$c4deep = @(@($obB4.cells) | Where-Object { $_.code -eq 'D31_60' })[0]
Check '跨院区不串（org4 的 D31_60 仍是 0 张）' ([int]$c4deep.bills -eq 0) "bills=$($c4deep.bills)"
$pB = @(@($b1.dueSoon) | Where-Object { $_.billNo -eq 'smoke-orgbucket-B' })[0]
$pA = @(@($b1.worstOffenders) | Where-Object { $_.billNo -eq 'smoke-orgbucket-A' })[0]
Check 'org4 的单在到期提醒里带自己的院区（orgId=4 / 示范养老机构-二院区）' ([string]$pB.orgId -eq '4' -and "$($pB.orgName)" -eq '示范养老机构-二院区') "org=$($pB.orgId)/$($pB.orgName)"
Check 'org1 的逾期单在催收清单里带自己的院区（orgId=1 / 示范养老机构）' ([string]$pA.orgId -eq '1' -and "$($pA.orgName)" -eq '示范养老机构') "org=$($pA.orgId)/$($pA.orgName)"
Check '两个名单按院区分开（到期提醒里没有 org1 那张、催收清单里没有 org4 那张）' (@($b1.dueSoon | Where-Object { $_.billNo -eq 'smoke-orgbucket-A' }).Count -eq 0 -and @($b1.worstOffenders | Where-Object { $_.billNo -eq 'smoke-orgbucket-B' }).Count -eq 0) "soon=$(@($b1.dueSoon | Where-Object { $_.billNo -eq 'smoke-orgbucket-A' }).Count) off=$(@($b1.worstOffenders | Where-Object { $_.billNo -eq 'smoke-orgbucket-B' }).Count)"
$badCell2 = @()
foreach ($ob in @($b1.byOrgBucket)) {
    $cellSum = [decimal](($ob.cells | Measure-Object -Property outstanding -Sum).Sum)
    $orgRow = @($b1.byOrg | Where-Object { $_.key -eq $ob.key })[0]
    if ($cellSum -ne [decimal]$orgRow.outstanding) { $badCell2 += "$($ob.key)" }
}
Check '造样本后恒等式仍成立（每院区 cells 相加 = 该院区合计）' ($badCell2.Count -eq 0) "bad=$($badCell2 -join ',')"

$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF" -Token $tok
$obLines = @(("$($r.Content)" -split "\r?\n") | Where-Object { $_ -like '按院区×桶,*' })
$orgN = @($b1.byOrg).Count
Check '导出「按院区×桶」行数 = 院区数 × 7（0 张的桶也打）' ($obLines.Count -eq $orgN * 7) "rows=$($obLines.Count) expect=$($orgN * 7)"
Check '导出交叉行带院区名与桶代码（段,桶,名称 三列对齐汇总表）' ($obLines[0] -like '按院区×桶,NOT_DUE_7,*' -and $obLines.Count -eq ($obLines | Where-Object { $_.Split(',').Count -eq 8 }).Count) "first=$($obLines[0])"

$leftOb = Mysql "delete from fee_bills where bill_no like 'smoke-orgbucket-%'; select count(*) from fee_bills where bill_no like 'smoke-orgbucket-%';"
$b2 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '跨院区样本删干净，byOrgBucket 回段首行数' ($leftOb[-1] -eq '0' -and @($b2.byOrgBucket).Count -eq $ob0.Count) "left=$($leftOb -join '|') now=$(@($b2.byOrgBucket).Count) base=$($ob0.Count)"
# --- v7.1 公共池兜底：org_id 为空的老人，两份名单与导出怎么写院区 ---
# 口径：公共池固定写「公共池（未指定院区）」；院区查不到写「院区 #id」。造 1 张公共池老人（elder 1）的单验证。
$sqlPool = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (1,1,'smoke-orgpool-P','2027-01','2027-01-01','2027-01-01','半失能',150.00,'ISSUED',now(),9503,0,now(),'smoke orgpool',now(),now()); select count(*) from fee_bills where bill_no like 'smoke-orgpool-%';"
$seedPool = Mysql $sqlPool
Check '造公共池样本：1 张（org_id 为空、剩 3 天）落库' ($seedPool[-1] -eq '1') "count=$($seedPool -join '|')"
$b3 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$pP = @(@($b3.dueSoon) | Where-Object { $_.billNo -eq 'smoke-orgpool-P' })[0]
Check '公共池的单 orgId 为 null、院区名兜「公共池（未指定院区）」' ($null -eq $pP.orgId -and "$($pP.orgName)" -eq '公共池（未指定院区）') "org=$($pP.orgId)/$($pP.orgName)"
$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF" -Token $tok
$poolRows = @(("$($r.Content)" -split "\r?\n") | Where-Object { $_ -like '*smoke-orgpool-P*' })
Check '导出里这张公共池单的「院区」列 = 公共池（未指定院区），仍是 9 列' ($poolRows.Count -eq 1 -and $poolRows[0].Split(',').Count -eq 9 -and $poolRows[0].Split(',')[2] -eq '公共池（未指定院区）') "row=$($poolRows -join ' / ')"
$leftPool = Mysql "delete from fee_bills where bill_no like 'smoke-orgpool-%'; select count(*) from fee_bills where bill_no like 'smoke-orgpool-%';"
$b4 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '公共池样本删干净，dueSoon 回段首条数' ($leftPool[-1] -eq '0' -and @($b4.dueSoon).Count -eq @($b0.dueSoon).Count) "left=$($leftPool -join '|') now=$(@($b4.dueSoon).Count) base=$(@($b0.dueSoon).Count)"
# --- v7.2 多收待退清单（GET /bills/aging 的 overpaidBills） ---
# 口径：已收 > 应收 的单不进账龄桶，单独计入 overpaid；这版把「该退给谁」列成清单（overpaid = 已收 − 应收）。
# 只收有档案的单（无档案：账上有钱也找不到人退，仍计入 overpaid 的张数金额）；排序多收金额降序 → 老人ID → 单号，不截断、不受 topN。
# 造三张分属三处（org1 / org4 / 公共池），多收故意 30／15／10：既压住排序，也压住「多收单不进 byOrg、院区名不能退化成 院区 #4」。
$baseR = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$rf0 = @($baseR.overpaidBills)
$sqlRefund = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (1,1469,'smoke-refund-A','2026-12','2026-12-01','2026-12-31','半失能',10.00,'ISSUED',now(),9601,0,now(),'smoke refund',now(),now()),(1,31,'smoke-refund-B','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9602,0,now(),'smoke refund',now(),now()),(1,1,'smoke-refund-P','2026-12','2026-12-01','2026-12-31','半失能',50.00,'ISSUED',now(),9603,0,now(),'smoke refund',now(),now()); insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,25.00,'CASH','smoke-refund-25','smoke-refund-key-25',now(),0,'smoke','RECORDED',null,null,'smoke refund',now(),now() from fee_bills where bill_no='smoke-refund-A'; insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,130.00,'CASH','smoke-refund-130','smoke-refund-key-130',now(),0,'smoke','RECORDED',null,null,'smoke refund',now(),now() from fee_bills where bill_no='smoke-refund-B'; insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,60.00,'CASH','smoke-refund-60','smoke-refund-key-60',now(),0,'smoke','RECORDED',null,null,'smoke refund',now(),now() from fee_bills where bill_no='smoke-refund-P'; select count(*) from fee_bills where bill_no like 'smoke-refund-%'; select count(*) from payments where voucher_key like 'smoke-refund-key-%';"
$seedR = Mysql $sqlRefund
Check '造多收样本：3 张账单 + 3 笔收款落库' ($seedR[-2] -eq '3' -and $seedR[-1] -eq '3') "bills=$($seedR[-2]) pays=$($seedR[-1])"

$agR = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$rf = @($agR.overpaidBills)
Check '多收张数与金额：overpaid +3 张 / +55（只算超出应收的那部分）' ([int]$agR.overpaid.bills - [int]$baseR.overpaid.bills -eq 3 -and [decimal]$agR.overpaid.amount - [decimal]$baseR.overpaid.amount -eq 55) "over=$($agR.overpaid.bills) 张 / $($agR.overpaid.amount)"
Check '清单条数 = 多收张数（有档案的单都列出来了，不是只给个总数）' ($rf.Count -eq 3) "list=$($rf.Count)"
Check '清单字段齐全（老人ID/姓名/院区ID/院区名/单号/账期/到期日/应收/已收/多收）' ($rf.Count -ge 1 -and @($rf[0].PSObject.Properties.Name | Where-Object { $_ -in 'elderId','elderName','orgId','orgName','billNo','period','periodEnd','amount','received','overpaid' }).Count -eq 10) "fields=$($rf[0].PSObject.Properties.Name -join ',')"
Check '按多收金额降序（30 → 15 → 10，先退得多的）' (@(0..([Math]::Max(0, $rf.Count - 2)) | Where-Object { [decimal]$rf[$_].overpaid -lt [decimal]$rf[$_ + 1].overpaid }).Count -eq 0) "ov=$(($rf | ForEach-Object { $_.overpaid }) -join ',')"
$rfB = @($rf | Where-Object { $_.billNo -eq 'smoke-refund-B' })[0]
$rfA = @($rf | Where-Object { $_.billNo -eq 'smoke-refund-A' })[0]
$rfP = @($rf | Where-Object { $_.billNo -eq 'smoke-refund-P' })[0]
Check 'org4 那张带自己的院区名（orgId=4 / 示范养老机构-二院区；多收单不进 byOrg，不能退化成 院区 #4）' ([string]$rfB.orgId -eq '4' -and "$($rfB.orgName)" -eq '示范养老机构-二院区') "org=$($rfB.orgId)/$($rfB.orgName)"
Check '多收金额自洽（应收 100 / 已收 130 / 多收 30 = 已收 − 应收）' ([decimal]$rfB.amount -eq 100 -and [decimal]$rfB.received -eq 130 -and [decimal]$rfB.overpaid -eq 30) "amt=$($rfB.amount) rec=$($rfB.received) over=$($rfB.overpaid)"
Check 'org1 那张：应收 10 / 已收 25 / 多收 15，院区名不错位' ([string]$rfA.orgId -eq '1' -and "$($rfA.orgName)" -eq '示范养老机构' -and [decimal]$rfA.overpaid -eq 15) "org=$($rfA.orgId)/$($rfA.orgName) over=$($rfA.overpaid)"
Check '公共池那张：orgId 为 null、院区名兜「公共池（未指定院区）」' ($null -eq $rfP.orgId -and "$($rfP.orgName)" -eq '公共池（未指定院区）') "org=$($rfP.orgId)/$($rfP.orgName)"
Check '清单里的老人名与档案一致（不是「未知老人」，查不到也不留空）' ("$($rfB.elderName)" -eq '范围乙' -and "$($rfA.elderName)" -eq '范围甲' -and @($rf | Where-Object { "$($_.elderName)" -eq '' }).Count -eq 0) "names=$(($rf | ForEach-Object { $_.elderName }) -join ',')"
Check '多收单仍不进账龄桶：七桶未收之和 = totals 未收 + 多收' ([decimal]((@($agR.buckets) | Measure-Object -Property outstanding -Sum).Sum) -eq [decimal]$agR.totals.outstanding + [decimal]$agR.overpaid.amount) "bucket=$((@($agR.buckets) | Measure-Object -Property outstanding -Sum).Sum) totals=$($agR.totals.outstanding)"
Check '多收单不进两份名单（催收清单与到期提醒都看不到它们，待退不是欠款）' (@($agR.worstOffenders | Where-Object { $_.billNo -like 'smoke-refund-*' }).Count -eq 0 -and @($agR.dueSoon | Where-Object { $_.billNo -like 'smoke-refund-*' }).Count -eq 0) "off=$(@($agR.worstOffenders).Count) soon=$(@($agR.dueSoon).Count)"
Check 'statusNote 写明清单口径（只列有档案的多收单、按多收金额降序、不截断）' ($agR.statusNote -like '*overpaidBills*' -and $agR.statusNote -like '*没有档案*' -and $agR.statusNote -like '*不截断*') "note=$($agR.statusNote)"
$agR1 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF&topN=1" -Token $tok)).data
Check '不受 topN 影响（topN=1 时清单仍 3 条：把待退款藏起来比藏欠款更不能接受）' (@($agR1.overpaidBills).Count -eq $rf.Count) "list=$(@($agR1.overpaidBills).Count) base=$($rf.Count)"

$r = Req -Path "/api/v1/bills/aging/export?asOf=$AGING_ASOF" -Token $tok
$rfCsv = @(("$($r.Content)" -split "\r?\n"))
$rfIdx = [array]::IndexOf($rfCsv, '老人ID,老人姓名,院区,单号,账期,到期日,应收,已收,多收')
Check '导出含「多收待退」明细表头（9 列，与两份名单同一套列名）' ($rfIdx -ge 0) "idx=$rfIdx"
$rfRows = @($rfCsv[($rfIdx + 1)..($rfIdx + $rf.Count)])
Check '导出多收明细行数 = 清单条数、首行就是多收最多的那张' ($rfRows.Count -eq $rf.Count -and $rfRows[0] -like "*$($rfB.billNo)*") "rows=$($rfRows.Count) first=$($rfRows[0])"
Check '多收明细每行 9 个字段（「院区」插在姓名之后不塌陷）' (@($rfRows | Where-Object { $_.Split(',').Count -ne 9 }).Count -eq 0) "bad=$(@($rfRows | Where-Object { $_.Split(',').Count -ne 9 }).Count)"
Check '明细行三个金额都是两位小数（Excel 才认成数字）' (@($rfRows | Where-Object { $_ -notmatch ',\d+\.\d{2},\d+\.\d{2},\d+\.\d{2}$' }).Count -eq 0) "bad=$(@($rfRows | Where-Object { $_ -notmatch ',\d+\.\d{2},\d+\.\d{2},\d+\.\d{2}$' }).Count)"
$offIdxR = [array]::IndexOf($rfCsv, (@($rfCsv | Where-Object { $_ -like '催收清单,*' })[0]))
Check '多收段排在催收清单之前（先看要退的、再看要收的）' ($rfIdx -ge 0 -and $offIdxR -gt $rfIdx) "rf=$rfIdx off=$offIdxR"
Check '导出总行数计入明细（X-Report-Rows 随明细条数增长）' ([int](($r.Headers['X-Report-Rows'] -join '')) -eq (1 + 7 + @($agR.byOrg).Count + (@($agR.byOrg).Count * 7) + @($agR.byCareLevel).Count + @($agR.dueSoon).Count + 1 + $rf.Count + @($agR.worstOffenders).Count)) "hdr=$($r.Headers['X-Report-Rows'])"

$leftR = Mysql "delete from payments where voucher_key like 'smoke-refund-key-%'; delete from fee_bills where bill_no like 'smoke-refund-%'; select count(*) from fee_bills where bill_no like 'smoke-refund-%'; select count(*) from payments where voucher_key like 'smoke-refund-key-%';"
Check '多收样本删干净（账单 0 行 / 收款 0 行）' ($leftR[-2] -eq '0' -and $leftR[-1] -eq '0') "left=$($leftR -join '|')"
$agR2 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '清场后回到基线：多收张数、金额与清单条数都回段首' ([int]$agR2.overpaid.bills -eq [int]$baseR.overpaid.bills -and [decimal]$agR2.overpaid.amount -eq [decimal]$baseR.overpaid.amount -and @($agR2.overpaidBills).Count -eq $rf0.Count) "over $($baseR.overpaid.bills) → $($agR2.overpaid.bills) list=$(@($agR2.overpaidBills).Count)"



# --- v7.3 多收退款（POST /elders/{id}/bills/{billId}/refund） ---
# 口径：退款 = 一条 status=RECORDED、reversal_of 为空、amount<0 的收款单（「钱退出去了」的事实），不是冲回。
# 原收款单原样保留，负数单进「已收」净额 → 多收自己归零、账龄里的 overpaid 与清单自己消失。
# 边界：只能退「多收」那部分（缺省 = 全部多收）、没有多收的单 400、回单号走独立键空间 REF: / 现金 CASHREF-。
$flow0 = (J (Req -Path "/api/v1/bills/payments?period=$PERIOD" -Token $tok)).data
"  段前流水：rows=$($flow0.rows) 有效收款=$($flow0.recordedCount) 笔 / $($flow0.recordedAmount) 退款=$($flow0.refundCount) 净额=$($flow0.receivedAmount)"

$sqlV73 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v73-A','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9801,0,now(),'smoke v73',now(),now())," +
"(1,31,'smoke-v73-B','2026-12','2026-12-01','2026-12-31','半失能',50.00,'ISSUED',now(),9802,0,now(),'smoke v73',now(),now())," +
"(1,1,'smoke-v73-C','2026-12','2026-12-01','2026-12-31','半失能',40.00,'DRAFT',null,9803,0,now(),'smoke v73',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,130.00,'CASH','smoke-v73-130','smoke-v73-key-130',now(),0,'smoke','RECORDED',null,null,'smoke v73',now(),now() from fee_bills where bill_no='smoke-v73-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,60.00,'CASH','smoke-v73-60','smoke-v73-key-60',now(),0,'smoke','RECORDED',null,null,'smoke v73',now(),now() from fee_bills where bill_no='smoke-v73-B'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v73-%'; select count(*) from payments where voucher_key like 'smoke-v73-key-%';"
$seed73 = Mysql $sqlV73
Check '造退款样本：3 张账单（2 张多收 + 1 张 DRAFT）+ 2 笔收款落库' ($seed73[-2] -eq '3' -and $seed73[-1] -eq '2') "bills=$($seed73[-2]) pays=$($seed73[-1])"
$id73A = [string](Mysql "select id from fee_bills where bill_no='smoke-v73-A'")
$id73B = [string](Mysql "select id from fee_bills where bill_no='smoke-v73-B'")
$id73C = [string](Mysql "select id from fee_bills where bill_no='smoke-v73-C'")

$ag73 = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
$rf73 = @($ag73.overpaidBills)
Check '造样本后账龄认出 2 张多收 / 40 元，清单 2 条且按多收降序（30 → 10）' ([int]$ag73.overpaid.bills -eq [int]$agR2.overpaid.bills + 2 -and [decimal]$ag73.overpaid.amount -eq [decimal]$agR2.overpaid.amount + 40 -and $rf73.Count -eq 2 -and [decimal]$rf73[0].overpaid -eq 30 -and [decimal]$rf73[1].overpaid -eq 10) "over=$($ag73.overpaid.bills)/$($ag73.overpaid.amount) list=$($rf73.Count)"
$rf73A = @($rf73 | Where-Object { $_.billNo -eq 'smoke-v73-A' })[0]
Check '多收单在清单里带自己的院区名（org1 / 示范养老机构，不退化成 院区 #1）' ([string]$rf73A.orgId -eq '1' -and "$($rf73A.orgName)" -eq '示范养老机构') "org=$($rf73A.orgId)/$($rf73A.orgName)"

# ① 全额退 A：不传 refundAmount = 退全部多收 30；带回去单号走 REF: 键空间
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id73A/refund" -Token $tok -Body @{ method = 'CASH'; voucherNo = 'smoke-v73-rA'; note = 'smoke 多收退回' }
$d = (J $r).data
Check '全额退 A → 200：负数单 -30 / 已收 100 / 未收 0 / 还剩多收 0' ($r.StatusCode -eq 200 -and [decimal]$d.payment.amount -eq -30 -and [decimal]$d.received -eq 100 -and [decimal]$d.outstanding -eq 0 -and [decimal]$d.overpaidRemaining -eq 0 -and $d.repeat -eq $false) "amt=$($d.payment.amount) rec=$($d.received) rem=$($d.overpaidRemaining)"
Check '退完多收「刚刚好」的单由 ISSUED 推进到 SETTLED（账单状态只由钱推，两个方向都要推）' ("$($d.bill.status)" -eq 'SETTLED') "status=$($d.bill.status)"
Check '退款单形态：reversal_of 为空 + status=RECORDED + 键走 REF:（与收款键空间分开）' ($null -eq $d.payment.reversalOf -and "$($d.payment.status)" -eq 'RECORDED' -and "$($d.payment.voucherKey)" -eq 'REF:smoke-v73-rA') "rev=$($d.payment.reversalOf) key=$($d.payment.voucherKey)"

$ag73b = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '退完 A 后多收自己消化：剩 1 张 / 10，清单只剩 B（不再列已退的）' ([int]$ag73b.overpaid.bills -eq [int]$agR2.overpaid.bills + 1 -and [decimal]$ag73b.overpaid.amount -eq [decimal]$agR2.overpaid.amount + 10 -and @($ag73b.overpaidBills).Count -eq 1 -and @($ag73b.overpaidBills)[0].billNo -eq 'smoke-v73-B') "over=$($ag73b.overpaid.bills)/$($ag73b.overpaid.amount)"

$flow1 = (J (Req -Path "/api/v1/bills/payments?period=$PERIOD" -Token $tok)).data
Check '收款流水认出退款：退款 +1 笔 / +30 元，有效收款 +190（A130+B60），净额 +160 = 有效收款 − 退款' ([int]$flow1.refundCount - [int]$flow0.refundCount -eq 1 -and [decimal]$flow1.refundAmount - [decimal]$flow0.refundAmount -eq 30 -and [decimal]$flow1.recordedAmount - [decimal]$flow0.recordedAmount -eq 190 -and [decimal]$flow1.receivedAmount - [decimal]$flow0.receivedAmount -eq 160) "refund=$($flow1.refundCount)/$($flow1.refundAmount) rec=$($flow1.recordedAmount) net=$($flow1.receivedAmount)"
$refRow73 = @($flow1.list | Where-Object { "$($_.kind)" -eq '退款' -and "$($_.billNo)" -eq 'smoke-v73-A' })
Check '流水明细多出 kind=退款 的一行（金额 -30，界面照原样列、不替人合并）' ($refRow73.Count -eq 1 -and [decimal]$refRow73[0].amount -eq -30) "rows=$($refRow73.Count) amt=$($refRow73[0].amount)"

# ② 幂等：同回单号再退一次 → repeat=true，不新增记账
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id73A/refund" -Token $tok -Body @{ method = 'CASH'; voucherNo = 'smoke-v73-rA'; note = '手抖重发' }
$d = (J $r).data
$cntA73 = [string](Mysql "select count(*) from payments where bill_id=$id73A")
Check '同回单号再退 → 200 + repeat=true，这张单记账仍 2 条（不多记一笔）' ($r.StatusCode -eq 200 -and $d.repeat -eq $true -and $cntA73 -eq '2') "repeat=$($d.repeat) cnt=$cntA73"

# ③ 没有多收的单不能退（换了回单号也一样）
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id73A/refund" -Token $tok -Body @{ method = 'CASH'; voucherNo = 'smoke-v73-rA2' }
Check '没有多收的单再退 → 400，消息带应收与已收（不让人拿退款当预收退回用）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*没有多收*') "HTTP $($r.StatusCode)"

# ④ 退超额 / 金额 0 / 方式非法 / DRAFT
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id73B/refund" -Token $tok -Body @{ refundAmount = 20; method = 'BANK' }
$m73 = "$((J $r).message)"
Check '退款超过多收 → 400，消息带应收/已收/多收/最多能退' ($r.StatusCode -eq 400 -and $m73 -like '*退款超额*' -and $m73 -like '*最多能退 10.00*') "msg=$m73"
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id73B/refund" -Token $tok -Body @{ refundAmount = 0; method = 'CASH' }
Check '退款金额 0 → 400（必须大于 0）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*必须大于 0*') "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id73B/refund" -Token $tok -Body @{ refundAmount = 5; method = 'BITCOIN' }
Check '退款方式非法 → 400，消息列允许值' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*收款方式只认*') "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/1/bills/$id73C/refund" -Token $tok -Body @{ method = 'CASH' }
Check 'DRAFT 账单退款 → 400（还没出账，账上没有钱）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*还没出账*') "HTTP $($r.StatusCode)"

# ⑤ 鉴权与权限点
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id73B/refund" -Body @{ method = 'CASH' }
Check '未登录退款 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id73B/refund" -Token $tokStaff -Body @{ refundAmount = 5; method = 'CASH' }
Check 't1staff（无 data.elder.manage）退款 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# ⑥ 跨实例：B 的全额退款打到另一台实例（双实例共享一个库，钱不能退两遍）
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id73B/refund" -Token $tok -Body @{ method = 'WECHAT'; note = 'smoke 微信原路退回' } -Base $BaseUrl2
$d = (J $r).data
Check '跨实例全额退 B → 200：-10 / 剩 0 / 账单 SETTLED' ($r.StatusCode -eq 200 -and [decimal]$d.payment.amount -eq -10 -and [decimal]$d.overpaidRemaining -eq 0 -and "$($d.bill.status)" -eq 'SETTLED') "amt=$($d.payment.amount) rem=$($d.overpaidRemaining)"
$key73B = [string](Mysql "select voucher_key from payments where bill_id=$id73B and amount<0")
Check '现金/无回单号退款键走 CASHREF- 前缀（与收款的 CASH- 分开，不会撞）' ($key73B -like 'CASHREF-*') "key=$key73B"

$ag73c = (J (Req -Path "/api/v1/bills/aging?asOf=$AGING_ASOF" -Token $tok)).data
Check '两张都退干净：多收张数、金额、清单都回段首（退款不是新增一种欠账）' ([int]$ag73c.overpaid.bills -eq [int]$agR2.overpaid.bills -and [decimal]$ag73c.overpaid.amount -eq [decimal]$agR2.overpaid.amount -and @($ag73c.overpaidBills).Count -eq 0) "over=$($ag73c.overpaid.bills)/$($ag73c.overpaid.amount)"

$audit73 = [string](Mysql "select count(*) from audit_logs where action='payment.refund' and resource_type='payment'")
Check '每次真退款都落审计（action=payment.refund，resource_type=payment）' ([int]$audit73 -ge 2) "rows=$audit73"

$left73 = Mysql "delete from payments where voucher_key like 'smoke-v73-key-%' or voucher_key like 'REF:smoke-v73-%' or voucher_key like 'CASHREF-%'; delete from fee_bills where bill_no like 'smoke-v73-%'; select count(*) from fee_bills where bill_no like 'smoke-v73-%'; select count(*) from payments where voucher_key like 'smoke-v73-key-%' or voucher_key like 'REF:smoke-v73-%';"
Check '退款样本删干净（账单 0 行 / 收款与退款 0 行）' ($left73[-2] -eq '0' -and $left73[-1] -eq '0') "left=$($left73 -join '|')"
$flow2 = (J (Req -Path "/api/v1/bills/payments?period=$PERIOD" -Token $tok)).data
Check '清场后收款流水回段首（退款笔数与净额都退回去）' ([int]$flow2.refundCount -eq [int]$flow0.refundCount -and [decimal]$flow2.receivedAmount -eq [decimal]$flow0.receivedAmount) "refund=$($flow2.refundCount) net=$($flow2.receivedAmount)"

# --- v7.4 退款台账（GET /bills/refunds 与 /bills/refunds/export） ---
# 口径：只列退款单（RECORDED + reversal_of 空 + 金额为负），金额一律正数展示——账上它是负数、减的是「已收」。
# 每行补原账单的应收、「账单净收」（有效收款合计，含退款）、累计已退、剩余多收（净收 − 应收，小于 0 记 0）、账单状态。
# 过滤：period 按账单账期，from/to 按退款发生时间；孤儿账单（档案已删）上的退款单列进 orphan、不进任何合计。
$led0 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
"  段前台账：$($led0.refundCount) 笔 / $($led0.refundAmount) 元（$($led0.rows) 行，孤儿 $($led0.orphanCount) 笔）"

$sqlV74 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v74-A','2026-12','2026-12-01','2026-12-31','半失能',200.00,'ISSUED',now(),9901,0,now(),'smoke v74',now(),now())," +
"(1,31,'smoke-v74-B','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9902,0,now(),'smoke v74',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,260.00,'CASH','smoke-v74-260','smoke-v74-key-260',now(),0,'smoke','RECORDED',null,null,'smoke v74',now(),now() from fee_bills where bill_no='smoke-v74-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,130.00,'CASH','smoke-v74-130','smoke-v74-key-130',now(),0,'smoke','RECORDED',null,null,'smoke v74',now(),now() from fee_bills where bill_no='smoke-v74-B'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v74-%'; select count(*) from payments where voucher_key like 'smoke-v74-key-%';"
$seed74 = Mysql $sqlV74
Check '造台账样本：2 张多收单（A 应收200收260 / B 应收100收130）+ 2 笔收款落库' ($seed74[-2] -eq '2' -and $seed74[-1] -eq '2') "bills=$($seed74[-2]) pays=$($seed74[-1])"
$id74A = [string](Mysql "select id from fee_bills where bill_no='smoke-v74-A'")
$id74B = [string](Mysql "select id from fee_bills where bill_no='smoke-v74-B'")

# ① 部分退 A 40（还剩 20 多收）、全额退 B 30（退干净 → SETTLED）
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id74A/refund" -Token $tok -Body @{ refundAmount = 40; method = 'BANK'; voucherNo = 'smoke-v74-rA'; note = 'smoke v74 部分退' }
$d = (J $r).data
Check '部分退 A 40 → 200：账单净收 220、还剩多收 20（没有一次退干净，单子还在待退清单里）' ($r.StatusCode -eq 200 -and [decimal]$d.received -eq 220 -and [decimal]$d.overpaidRemaining -eq 20) "rec=$($d.received) rem=$($d.overpaidRemaining)"
$r = Req -Method POST -Path "/api/v1/elders/31/bills/$id74B/refund" -Token $tok -Body @{ method = 'WECHAT'; voucherNo = 'smoke-v74-rB'; note = 'smoke v74 全额退' }
$d = (J $r).data
Check '全额退 B 30 → 200：剩 0 / SETTLED（净收退到等于应收，状态自己推过去）' ($r.StatusCode -eq 200 -and [decimal]$d.overpaidRemaining -eq 0 -and "$($d.bill.status)" -eq 'SETTLED') "rem=$($d.overpaidRemaining) status=$($d.bill.status)"

# ② 台账主体：笔数/金额/行数与段前增量
$led1 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
$l1 = @($led1.list)
Check '台账增量：退款 +2 笔 / +70 元，总行数 +2（合计按全量算，等于明细条数）' ([int]$led1.refundCount - [int]$led0.refundCount -eq 2 -and [decimal]$led1.refundAmount - [decimal]$led0.refundAmount -eq 70 -and [int]$led1.rows - [int]$led0.rows -eq 2 -and $l1.Count -eq [int]$led1.rows) "count=$($led1.refundCount) amt=$($led1.refundAmount) rows=$($led1.rows)"
Check '台账每行字段齐全（20 列：退款单 + 账单号/账期/老人/院区 + 原单应收/净收/累计已退/剩余多收/状态）' ($l1.Count -ge 2 -and @($l1[0].PSObject.Properties.Name).Count -eq 20 -and @($l1[0].PSObject.Properties.Name | Where-Object { $_ -in 'id','billId','billNo','period','elderName','orgName','amount','method','voucherNo','refundedAt','operatorName','billDue','billReceived','billRefunded','billOverpaid','billStatus' }).Count -eq 16) "fields=$($l1[0].PSObject.Properties.Name -join ',')"
Check '台账金额一律正数（账上是负数、报表按正数看；再出现负号就是对账时正负各算一遍）' (@($l1 | Where-Object { [decimal]$_.amount -le 0 }).Count -eq 0) "bad=$(@($l1 | Where-Object { [decimal]$_.amount -le 0 }).Count)"

$row74A = @($l1 | Where-Object { "$($_.billNo)" -eq 'smoke-v74-A' })[0]
Check 'A 行：退款 40 / 原单应收 200 / 净收 220 / 累计已退 40 / 剩余多收 20 / 仍 ISSUED' ([decimal]$row74A.amount -eq 40 -and [decimal]$row74A.billDue -eq 200 -and [decimal]$row74A.billReceived -eq 220 -and [decimal]$row74A.billRefunded -eq 40 -and [decimal]$row74A.billOverpaid -eq 20 -and "$($row74A.billStatus)" -eq 'ISSUED') "amt=$($row74A.amount) due=$($row74A.billDue) rec=$($row74A.billReceived) refunded=$($row74A.billRefunded) over=$($row74A.billOverpaid) st=$($row74A.billStatus)"
$row74B = @($l1 | Where-Object { "$($_.billNo)" -eq 'smoke-v74-B' })[0]
Check 'B 行：退款 30 / 净收 100 / 累计已退 30 / 剩余多收 0 / SETTLED' ([decimal]$row74B.amount -eq 30 -and [decimal]$row74B.billReceived -eq 100 -and [decimal]$row74B.billRefunded -eq 30 -and [decimal]$row74B.billOverpaid -eq 0 -and "$($row74B.billStatus)" -eq 'SETTLED') "amt=$($row74B.amount) rec=$($row74B.billReceived) over=$($row74B.billOverpaid) st=$($row74B.billStatus)"
Check '台账行带老人姓名与院区名（不给「未知老人」和 院区 #id）' ("$($row74A.elderName)" -eq '范围甲' -and "$($row74A.orgName)" -eq '示范养老机构' -and "$($row74B.elderName)" -eq '范围乙' -and "$($row74B.orgName)" -eq '示范养老机构-二院区') "A=$($row74A.elderName)/$($row74A.orgName) B=$($row74B.elderName)/$($row74B.orgName)"
$ledBills = @(($l1 | ForEach-Object { "$($_.billNo)" }))
Check '按退款发生时间倒序（后发生的 B 排在先发生的 A 之前）' ([array]::IndexOf($ledBills, 'smoke-v74-B') -lt [array]::IndexOf($ledBills, 'smoke-v74-A')) "order=$($ledBills -join ',')"

# ③ 分组：退款自己的按院区/按方式（与流水不同——流水的分组只算有效收款）
$sumOrg = [decimal]((@($led1.byOrg) | Measure-Object -Property amount -Sum).Sum)
Check '按院区合计 = 退款合计（各桶相加必须等于总金额）' ($sumOrg -eq [decimal]$led1.refundAmount) "sum=$sumOrg total=$($led1.refundAmount)"
$org4_1 = @($led1.byOrg | Where-Object { "$($_.orgId)" -eq '4' })[0]
$org4_0 = @($led0.byOrg | Where-Object { "$($_.orgId)" -eq '4' })[0]
$org40 = if ($null -eq $org4_0) { 0 } else { [decimal]$org4_0.amount }
Check '按院区：org4 本段 +30（B 的退款进自己院区的桶，不进 org1）' ([decimal]$org4_1.amount - $org40 -eq 30 -and "$($org4_1.orgName)" -eq '示范养老机构-二院区') "org4=$($org4_1.amount) base=$org40"
$bank = @($led1.byMethod | Where-Object { "$($_.method)" -eq 'BANK' })[0]
$wechat = @($led1.byMethod | Where-Object { "$($_.method)" -eq 'WECHAT' })[0]
$bank0 = @($led0.byMethod | Where-Object { "$($_.method)" -eq 'BANK' })[0]
$wechat0 = @($led0.byMethod | Where-Object { "$($_.method)" -eq 'WECHAT' })[0]
$bankBase = if ($null -eq $bank0) { 0 } else { [decimal]$bank0.amount }
$wechatBase = if ($null -eq $wechat0) { 0 } else { [decimal]$wechat0.amount }
Check '按退款方式：BANK +40 / WECHAT +30（钱怎么出去的要对得上）' ([decimal]$bank.amount - $bankBase -eq 40 -and [decimal]$wechat.amount - $wechatBase -eq 30) "bank=$($bank.amount) wechat=$($wechat.amount)"

# ④ 过滤：院区、退款发生日期、账期
$ledOrg4 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD&orgId=4" -Token $tok)).data
Check 'orgId=4 过滤：B 在、A 不在（院区过滤按老人所属院区判）' (@($ledOrg4.list | Where-Object { "$($_.billNo)" -eq 'smoke-v74-B' }).Count -eq 1 -and @($ledOrg4.list | Where-Object { "$($_.billNo)" -eq 'smoke-v74-A' }).Count -eq 0) "rows=$($ledOrg4.rows)"
$today = (Get-Date).ToString('yyyy-MM-dd')
$ledToday = (J (Req -Path "/api/v1/bills/refunds?from=$today&to=$today" -Token $tok)).data
Check 'from=to=今天：本段两笔都在（按退款发生时间过滤，跨月退款也能按日期找到）' (@($ledToday.list | Where-Object { "$($_.billNo)" -like 'smoke-v74-*' }).Count -eq 2) "rows=$($ledToday.rows)"
$ledOld = (J (Req -Path "/api/v1/bills/refunds?from=2020-01-01&to=2020-12-31" -Token $tok)).data
Check '日期区间落在 2020 年：0 行、0 笔（区间两端都含当天，不越界）' ([int]$ledOld.rows -eq 0 -and [int]$ledOld.refundCount -eq 0) "rows=$($ledOld.rows)"
$r = Req -Path "/api/v1/bills/refunds?period=1999-01" -Token $tok
Check '不存在的账期：200 + 0 笔（不是 404，也不报错）' ($r.StatusCode -eq 200 -and [int]((J $r).data.rows) -eq 0) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/bills/refunds?from=2026-13-01" -Token $tok
Check '日期格式错（2026-13-01）→ 400，消息说明要写 yyyy-MM-dd' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*yyyy-MM-dd*') "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/bills/refunds?period=$PERIOD&from=2026-12-31&to=2026-12-01" -Token $tok
Check 'from 晚于 to → 400（不悄悄给个空表）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*起始日期不能晚于结束日期*') "HTTP $($r.StatusCode)"

# ⑤ 鉴权：查询不写审计、导出写；导出列数与明细条数
$r = Req -Path "/api/v1/bills/refunds?period=$PERIOD"
Check '未登录看退款台账 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tokStaff
Check 't1staff（无 data.elder.manage）看退款台账 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/bills/refunds/export?period=$PERIOD" -Token $tok
$csv74 = @(("$($r.Content)" -split "\r?\n"))
$hdrIdx74 = [array]::IndexOf($csv74, '退款单ID,账单号,账期,老人,档案号,院区,退款金额,方式,回单号,退款时间,操作人,原单应收,账单净收,累计已退,剩余多收,账单状态,备注')
Check '导出含明细表头（17 列：原单应收/净收/累计已退/剩余多收/状态都在）' ($hdrIdx74 -ge 0) "idx=$hdrIdx74"
$rows74 = @($csv74[($hdrIdx74 + 1)..($hdrIdx74 + [int]$led1.rows)])
Check '导出明细行数 = rows、每行 17 列、金额两位小数' ($rows74.Count -eq [int]$led1.rows -and @($rows74 | Where-Object { $_.Split(',').Count -ne 17 }).Count -eq 0) "rows=$($rows74.Count) expect=$($led1.rows)"
$line74A = @($rows74 | Where-Object { $_ -like '*smoke-v74-A*' })[0]
Check '导出 A 行：退款金额 40.00、方式 BANK、原单应收 200.00、账单净收 220.00、剩余多收 20.00' ($line74A.Split(',')[6] -eq '40.00' -and $line74A.Split(',')[7] -eq 'BANK' -and $line74A.Split(',')[11] -eq '200.00' -and $line74A.Split(',')[12] -eq '220.00' -and $line74A.Split(',')[14] -eq '20.00') "row=$line74A"
Check '导出带 BOM、X-Report-Rows = 明细条数、按院区与按方式段都在' ("$($r.Content)".StartsWith([char]0xFEFF) -and "$($r.Headers['X-Report-Rows'] -join '')" -eq "$($led1.rows)" -and @($csv74 | Where-Object { $_ -like '按退款方式：*' }).Count -eq 1) "bom=$("$($r.Content)".StartsWith([char]0xFEFF)) hdr=$($r.Headers['X-Report-Rows'])"
$audit74 = [string](Mysql "select count(*) from audit_logs where action='bill.refund.export' and resource_type='payment'")
Check '台账导出落审计（bill.refund.export；查询本身只读不写，与 /summary 同一条线）' ([int]$audit74 -ge 1) "rows=$audit74"

# ⑥ 清场
$left74 = Mysql "delete from payments where voucher_key like 'smoke-v74-key-%' or voucher_key like 'REF:smoke-v74-%'; delete from fee_bills where bill_no like 'smoke-v74-%'; select count(*) from fee_bills where bill_no like 'smoke-v74-%'; select count(*) from payments where voucher_key like 'smoke-v74-key-%' or voucher_key like 'REF:smoke-v74-%';"
Check '台账样本删干净（账单 0 行 / 收款与退款 0 行）' ($left74[-2] -eq '0' -and $left74[-1] -eq '0') "left=$($left74 -join '|')"
$led2 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
Check '清场后台账回段前：笔数、金额、行数都退回去' ([int]$led2.refundCount -eq [int]$led0.refundCount -and [decimal]$led2.refundAmount -eq [decimal]$led0.refundAmount -and [int]$led2.rows -eq [int]$led0.rows) "count=$($led2.refundCount) amt=$($led2.refundAmount) rows=$($led2.rows)"

# --- v7.5 账单行带「已退 / 剩余多收」（GET /elders/{id}/bills 的瞬态字段） ---
# 口径：fee_bills 表不加列，FeeBill 实体两个 @TableField(exist=false) 瞬态字段在读端回填：
# refunded = 该单所有退款单合计（正数），overpaid = 有效收款净额 − 应收（小于 0 记 0）——与账龄 overpaid、台账 billOverpaid 同算法。
$bills0 = (J (Req -Path "/api/v1/elders/1469/bills" -Token $tok)).data
"  段前账单行：$(@($bills0).Count) 张"

$sqlV75 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v75-A','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9911,0,now(),'smoke v75',now(),now())," +
"(1,1469,'smoke-v75-B','2026-12','2026-12-01','2026-12-31','半失能',50.00,'ISSUED',now(),9912,0,now(),'smoke v75',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,150.00,'CASH','smoke-v75-150','smoke-v75-key-150',now(),0,'smoke','RECORDED',null,null,'smoke v75',now(),now() from fee_bills where bill_no='smoke-v75-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,80.00,'CASH','smoke-v75-80','smoke-v75-key-80',now(),0,'smoke','RECORDED',null,null,'smoke v75',now(),now() from fee_bills where bill_no='smoke-v75-B'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v75-%'; select count(*) from payments where voucher_key like 'smoke-v75-key-%';"
$seed75 = Mysql $sqlV75
Check '造样本：2 张多收单（A 应收100收150 / B 应收50收80）+ 2 笔收款落库' ($seed75[-2] -eq '2' -and $seed75[-1] -eq '2') "bills=$($seed75[-2]) pays=$($seed75[-1])"
$id75A = [string](Mysql "select id from fee_bills where bill_no='smoke-v75-A'")
$id75B = [string](Mysql "select id from fee_bills where bill_no='smoke-v75-B'")

# ① 退钱：A 部分退 30（还剩 20 多收）、B 全额退 30（退干净）
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id75A/refund" -Token $tok -Body @{ refundAmount = 30; method = 'BANK'; voucherNo = 'smoke-v75-rA' }
Check '部分退 A 30 → 200，剩多收 20' ($r.StatusCode -eq 200 -and [decimal]((J $r).data.overpaidRemaining) -eq 20) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id75B/refund" -Token $tok -Body @{ method = 'WECHAT'; voucherNo = 'smoke-v75-rB' }
Check '全额退 B 30 → 200，剩 0 / SETTLED' ($r.StatusCode -eq 200 -and [decimal]((J $r).data.overpaidRemaining) -eq 0 -and "$((J $r).data.bill.status)" -eq 'SETTLED') "HTTP $($r.StatusCode)"

# ② 账单列表：每单直接带 refunded / overpaid（不用跳台账）
$bills1 = (J (Req -Path "/api/v1/elders/1469/bills" -Token $tok)).data
$b75A = @($bills1 | Where-Object { "$($_.billNo)" -eq 'smoke-v75-A' })[0]
$b75B = @($bills1 | Where-Object { "$($_.billNo)" -eq 'smoke-v75-B' })[0]
Check 'A 行：refunded=30、overpaid=20（部分退的单还剩多少多收，列表里就能看到）' ([decimal]$b75A.refunded -eq 30 -and [decimal]$b75A.overpaid -eq 20) "refunded=$($b75A.refunded) over=$($b75A.overpaid)"
Check 'B 行：refunded=30、overpaid=0（退干净的单多收归零，不发负数）' ([decimal]$b75B.refunded -eq 30 -and [decimal]$b75B.overpaid -eq 0) "refunded=$($b75B.refunded) over=$($b75B.overpaid)"
Check '没退过款的账单行也给 0.00（不是 null——界面拿到 null 会显示成空白）' (@($bills1 | Where-Object { $null -eq $_.refunded -or $null -eq $_.overpaid }).Count -eq 0 -and @($bills0 | Where-Object { $null -eq $_.refunded -or $null -eq $_.overpaid }).Count -eq 0) "nulls=$(@($bills1 | Where-Object { $null -eq $_.refunded -or $null -eq $_.overpaid }).Count)"
Check '列表条数不变（只加字段，不多出账单；也不因为退款造出新单）' (@($bills1).Count -eq @($bills0).Count + 2) "now=$(@($bills1).Count) base=$(@($bills0).Count)"

$bOne = (J (Req -Path "/api/v1/elders/1469/bills/$id75A" -Token $tok)).data
Check '单张详情同样带两字段（refunded=30 / overpaid=20），与列表一致' ([decimal]$bOne.refunded -eq 30 -and [decimal]$bOne.overpaid -eq 20) "refunded=$($bOne.refunded) over=$($bOne.overpaid)"

$led75 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
$r75A = @($led75.list | Where-Object { "$($_.billNo)" -eq 'smoke-v75-A' })[0]
Check '与退款台账同源：台账 billRefunded/billOverpaid = 列表 refunded/overpaid（三处一个算法）' ([decimal]$r75A.billRefunded -eq [decimal]$b75A.refunded -and [decimal]$r75A.billOverpaid -eq [decimal]$b75A.overpaid) "led=$($r75A.billRefunded)/$($r75A.billOverpaid) list=$($b75A.refunded)/$($b75A.overpaid)"

# ③ 把 A 退干净后列表立刻跟着变（读端现算，不是缓存的旧值）
$r = Req -Method POST -Path "/api/v1/elders/1469/bills/$id75A/refund" -Token $tok -Body @{ method = 'BANK'; voucherNo = 'smoke-v75-rA2' }
Check '再退 A 20（退干净）→ 200 / 剩 0' ($r.StatusCode -eq 200 -and [decimal]((J $r).data.overpaidRemaining) -eq 0) "HTTP $($r.StatusCode)"
$bills2 = (J (Req -Path "/api/v1/elders/1469/bills" -Token $tok)).data
$b75A2 = @($bills2 | Where-Object { "$($_.billNo)" -eq 'smoke-v75-A' })[0]
Check '退干净后 A 行变成 refunded=50、overpaid=0（累计已退是累加，不是最后一次）' ([decimal]$b75A2.refunded -eq 50 -and [decimal]$b75A2.overpaid -eq 0) "refunded=$($b75A2.refunded) over=$($b75A2.overpaid)"

# ④ 清场
$left75 = Mysql "delete from payments where voucher_key like 'smoke-v75-key-%' or voucher_key like 'REF:smoke-v75-%'; delete from fee_bills where bill_no like 'smoke-v75-%'; select count(*) from fee_bills where bill_no like 'smoke-v75-%'; select count(*) from payments where voucher_key like 'smoke-v75-key-%' or voucher_key like 'REF:smoke-v75-%';"
Check '样本删干净（账单 0 行 / 收款与退款 0 行）' ($left75[-2] -eq '0' -and $left75[-1] -eq '0') "left=$($left75 -join '|')"
$bills3 = (J (Req -Path "/api/v1/elders/1469/bills" -Token $tok)).data
Check '清场后账单行数回段前' (@($bills3).Count -eq @($bills0).Count) "now=$(@($bills3).Count) base=$(@($bills0).Count)"

# --- v7.6 批量退款（POST /bills/refunds/batch） ---
# 口径：不传 ids = 退 GET /bills/aging 的 overpaidBills（只含有档案的多收单、跨全部账期）；传 period 只是过滤。
# 逐张调单张退款、单张失败只记该条 error，**不整体回滚**——每张单的退款都独立成立（自己的负数单、审计行、状态推进）。
# v7.16 审计水位：批量退款逐张补写 payment.refund 后，断言改成「段内新增行数 == 本批成功张数」。
# 原来那句 count(*) -ge 4 用的是全局存量：退 30 张只写 1 行也照样绿（缺口被存量盖住）。
$audW76 = [string](Mysql "select ifnull(max(id),0) from audit_logs where action='payment.refund'")
$id76 = 1469
$id76B = 31          # org 4「二院区」：验证清单跨院区时也会带上另一院区的老人
$ag0 = (J (Req -Path "/api/v1/bills/aging" -Token $tok)).data
$over0Bills = [int]$ag0.overpaid.bills
$over0Amount = [decimal]$ag0.overpaid.amount
Check '段前库里没有多收单（批量全退才有确定的总数可比）' ($over0Bills -eq 0) "overpaid.bills=$over0Bills"

# 造样本：org1 两张多收 + org4 一张多收（合计 50+40+30=120），另加一张已结清单（给显式 ids 的失败用例）
$sqlV76 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,$id76,'smoke-v76-A','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9921,0,now(),'smoke v76',now(),now())," +
"(1,$id76,'smoke-v76-B','2026-12','2026-12-01','2026-12-31','半失能',80.00,'ISSUED',now(),9922,0,now(),'smoke v76',now(),now())," +
"(1,$id76B,'smoke-v76-C','2026-12','2026-12-01','2026-12-31','能力完好',60.00,'ISSUED',now(),9923,0,now(),'smoke v76',now(),now())," +
"(1,$id76,'smoke-v76-E','2026-12','2026-12-01','2026-12-31','半失能',50.00,'ISSUED',now(),9925,0,now(),'smoke v76',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,150.00,'CASH','smoke-v76-150','smoke-v76-key-150',now(),0,'smoke','RECORDED',null,null,'smoke v76',now(),now() from fee_bills where bill_no='smoke-v76-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,120.00,'CASH','smoke-v76-120','smoke-v76-key-120',now(),0,'smoke','RECORDED',null,null,'smoke v76',now(),now() from fee_bills where bill_no='smoke-v76-B'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,90.00,'CASH','smoke-v76-90','smoke-v76-key-90',now(),0,'smoke','RECORDED',null,null,'smoke v76',now(),now() from fee_bills where bill_no='smoke-v76-C'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,50.00,'CASH','smoke-v76-50','smoke-v76-key-50',now(),0,'smoke','RECORDED',null,null,'smoke v76',now(),now() from fee_bills where bill_no='smoke-v76-E'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v76-%'; select count(*) from payments where voucher_key like 'smoke-v76-key-%';"
$seed76 = Mysql $sqlV76
Check '造样本：3 张多收单（org1 两张 org4 一张）+ 1 张已结清单 + 4 笔收款' ($seed76[-2] -eq '4' -and $seed76[-1] -eq '4') "bills=$($seed76[-2]) pays=$($seed76[-1])"
$ag1 = (J (Req -Path "/api/v1/bills/aging" -Token $tok)).data
Check '清单认到 3 张多收单、合计 120（扫全部 ISSUED 单，org4 那张也在，已结清的不进）' ([int]$ag1.overpaid.bills -eq 3 -and [decimal]$ag1.overpaid.amount -eq 120) "bills=$($ag1.overpaid.bills) amt=$($ag1.overpaid.amount)"

# ① 清单全退：不传 ids，一次退完多收清单
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ method = 'BANK'; note = 'smoke v76 全退' }
$bt1 = (J $r).data
Check '清单全退 → 200：3 张全成，合计退 120，没有失败' ($r.StatusCode -eq 200 -and [int]$bt1.total -eq 3 -and [int]$bt1.succeeded -eq 3 -and [int]$bt1.failed -eq 0 -and [decimal]$bt1.refundedAmount -eq 120) "HTTP $($r.StatusCode) total=$($bt1.total) ok=$($bt1.succeeded) fail=$($bt1.failed) amt=$($bt1.refundedAmount)"
Check '逐张明细对得上（50/40/30 三种多收各一张），退完剩余多收归 0、无 error' (
    @($bt1.items).Count -eq 3 -and
    [decimal](@($bt1.items | Where-Object { "$($_.billNo)" -eq 'smoke-v76-A' })[0].refundedAmount) -eq 50 -and
    [decimal](@($bt1.items | Where-Object { "$($_.billNo)" -eq 'smoke-v76-B' })[0].refundedAmount) -eq 40 -and
    [decimal](@($bt1.items | Where-Object { "$($_.billNo)" -eq 'smoke-v76-C' })[0].refundedAmount) -eq 30 -and
    @($bt1.items | Where-Object { $null -ne $_.error }).Count -eq 0 -and
    @($bt1.items | Where-Object { [decimal]$_.overpaidRemaining -ne 0 }).Count -eq 0
) "items=$(@($bt1.items).Count)"
Check 'period 缺省 = 全部账期，回显为 null（不假装「只退了本月」）' ($null -eq $bt1.period) "period=$($bt1.period)"
$ag2 = (J (Req -Path "/api/v1/bills/aging" -Token $tok)).data
Check '退完清单空：aging 多收 0 张 0 元（不是还挂在那里）' ([int]$ag2.overpaid.bills -eq 0 -and [decimal]$ag2.overpaid.amount -eq 0) "bills=$($ag2.overpaid.bills) amt=$($ag2.overpaid.amount)"
$led76 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
Check '台账多出 3 笔退款、金额 120（批量不是另开一套账，仍然逐张落退款单）' ([int]$led76.refundCount -ge 3 -and [decimal]$led76.refundAmount -ge 120) "count=$($led76.refundCount) amt=$($led76.refundAmount)"

# ② 再退一次：清单已空 → 200 + total 0（不是 400「没东西退」）
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ method = 'CASH' }
$bt2 = (J $r).data
Check '空清单再退 → 200 且 total/succeeded/failed 全 0（手滑点第二次不该报错）' ($r.StatusCode -eq 200 -and [int]$bt2.total -eq 0 -and [int]$bt2.succeeded -eq 0 -and [int]$bt2.failed -eq 0 -and [decimal]$bt2.refundedAmount -eq 0) "HTTP $($r.StatusCode) total=$($bt2.total)"

# ③ 显式 ids + 部分失败：一张能退、一张没有多收、一张不存在
$sqlF = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values (1,$id76,'smoke-v76-F','2026-12','2026-12-01','2026-12-31','半失能',40.00,'ISSUED',now(),9926,0,now(),'smoke v76',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,70.00,'CASH','smoke-v76-70','smoke-v76-key-70',now(),0,'smoke','RECORDED',null,null,'smoke v76',now(),now() from fee_bills where bill_no='smoke-v76-F'; select count(*) from fee_bills where bill_no='smoke-v76-F';"
$seedF = Mysql $sqlF
Check '造一张 30 多收的单（F 应收 40 收 70）给显式 ids 用' ($seedF[-1] -eq '1') "rows=$($seedF[-1])"
$id76F = [string](Mysql "select id from fee_bills where bill_no='smoke-v76-F'")
$id76E = [string](Mysql "select id from fee_bills where bill_no='smoke-v76-E'")
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ ids = @([long]$id76F, [long]$id76E, 99999999); method = 'WECHAT'; voucherNo = 'smoke-v76-r76'; note = 'smoke v76 ids' }
$bt3 = (J $r).data
Check '混合 ids → 200：1 成 2 败，成功的照样退（不整体回滚）' ($r.StatusCode -eq 200 -and [int]$bt3.total -eq 3 -and [int]$bt3.succeeded -eq 1 -and [int]$bt3.failed -eq 2 -and [decimal]$bt3.refundedAmount -eq 30) "total=$($bt3.total) ok=$($bt3.succeeded) fail=$($bt3.failed) amt=$($bt3.refundedAmount)"
Check '失败原因分得清：没有多收 ≠ 账单不存在（不是一句「失败」糊过去）' (
    "$(@($bt3.items | Where-Object { [string]$_.billNo -eq 'smoke-v76-E' })[0].error)" -like '*没有多收*' -and
    "$(@($bt3.items | Where-Object { -not $_.ok -and $null -eq $_.billNo })[0].error)" -like '*账单不存在*'
) "errors=$(@($bt3.items | Where-Object { -not $_.ok } | ForEach-Object { $_.error }) -join ' | ')"
$bF = (J (Req -Path "/api/v1/elders/$id76/bills/$id76F" -Token $tok)).data
Check '显式退的那张 F 读端跟着变：refunded=30 / overpaid=0（批量退的是真账）' ([decimal]$bF.refunded -eq 30 -and [decimal]$bF.overpaid -eq 0) "refunded=$($bF.refunded) over=$($bF.overpaid)"

# ④ 参数校验：method 必填、非法值 400、一次最多 200 张、period 只是过滤器
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ note = 'no method' }
Check '不传 method → 400（钱怎么出去的要能对上，不猜默认）' ($r.StatusCode -eq 400 -and "$((J $r).message)".Length -gt 0) "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ method = 'STRIPE' }
Check 'method 非法（STRIPE）→ 400，消息里列出可用值' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*CASH*') "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ ids = (1..201); method = 'CASH' }
Check '一次超过 201 张 → 400（先拦数量，不会退到一半停下）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*200*') "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tok -Body @{ period = '1999-01'; method = 'CASH' }
$bt4 = (J $r).data
Check 'period 是过滤器不是校验：不存在的账期 → 200 + 0 张（不是 400）' ($r.StatusCode -eq 200 -and [int]$bt4.total -eq 0 -and "$($bt4.period)" -eq '1999-01') "HTTP $($r.StatusCode) total=$($bt4.total)"

# ⑤ 鉴权与审计
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Body @{ method = 'CASH' }
Check '未登录批量退款 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/bills/refunds/batch" -Token $tokStaff -Body @{ method = 'CASH' }
Check 't1staff（无 data.elder.manage）批量退款 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$aud76 = [string](Mysql "select count(*) from audit_logs where action='payment.refund.batch' and resource_type='payment'")
Check '批量动作自己落一条审计（payment.refund.batch）' ([int]$aud76 -ge 1) "rows=$aud76"
$aud76r = [string](Mysql "select count(*) from audit_logs where action='payment.refund' and id > $audW76")
$exp76 = [int]$bt1.succeeded + [int]$bt3.succeeded
Check '每一张单还各自落 payment.refund（水位法：段内新增行数 == 本批成功张数 4）' ([int]$aud76r -eq $exp76) "new=$aud76r expect=$exp76（清单 $($bt1.succeeded) + ids $($bt3.succeeded)）"
$names76 = [string](Mysql "select count(distinct json_unquote(json_extract(after_digest,'$.billNo'))) from audit_logs where action='payment.refund' and id > $audW76")
Check '四条审计各自带单号（A/B/C/F 四张，不是同一张写四遍）' ([int]$names76 -eq 4) "distinctBillNo=$names76"
$idA76 = [string](Mysql "select id from fee_bills where bill_no='smoke-v76-A'")
$ridA76 = [string](Mysql "select resource_id from audit_logs where action='payment.refund' and id > $audW76 and json_unquote(json_extract(after_digest,'$.billNo'))='smoke-v76-A' limit 1")
Check '审计行点得回那张单（resource_id = 账单 id）' ($ridA76 -eq $idA76) "resource_id=$ridA76 billId=$idA76"

# ⑥ 清场
# 清场按 note 匹配：全额退款不给回单号时键是 CASHREF-{billId}-{nano}，只按 'REF:smoke-v76-%' 删会漏掉它们
$left76 = Mysql "delete from payments where note like '%smoke v76%' or voucher_key like 'REF:smoke-v76-%' or voucher_key like 'smoke-v76-key-%'; delete from fee_bills where bill_no like 'smoke-v76-%'; select count(*) from fee_bills where bill_no like 'smoke-v76-%'; select count(*) from payments where note like '%smoke v76%' or voucher_key like 'REF:smoke-v76-%' or voucher_key like 'smoke-v76-key-%';"
Check '样本删干净（账单 0 行 / 收款与退款 0 行）' ($left76[-2] -eq '0' -and $left76[-1] -eq '0') "left=$($left76 -join '|')"
$ag3 = (J (Req -Path "/api/v1/bills/aging" -Token $tok)).data
Check '清场后多收回段前（张数与金额都退回去）' ([int]$ag3.overpaid.bills -eq $over0Bills -and [decimal]$ag3.overpaid.amount -eq $over0Amount) "bills=$($ag3.overpaid.bills) amt=$($ag3.overpaid.amount)"

# --- v7.7 单张账单导出 CSV（GET /elders/{id}/bills/{billId}/export） ---
# 口径：与 GET /elders/{id}/bills/{billId} 同一份计算（直接复用 FeeService#billCsv，不另算一套）；
# 抬头 12 行（账单号/长者/院区/账期/护理等级/状态/开具时间/应收/净收/累计已退/剩余多收/未收）
# + 明细逐行（项目/单位/数量/单价/金额/说明）+ 合计核对 + 注与提示；净收 = 有效收款净额（含退款，退完多收归零）；
# X-Report-Rows = 明细行数（不含抬头与空行）。
$E77 = 1469
$el77 = (J (Req -Path "/api/v1/elders/$E77" -Token $tok)).data
$name77 = "$($el77.name)"
$no77 = "$($el77.elderNo)"

# 造样本：一张 100 应收的单（明细床位费 60 + 护理费 40）+ 一笔 130 收款（多收 30）
$sqlV77 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,$E77,'smoke-v77-A','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9931,0,now(),'smoke v77',now(),now()); " +
"insert into bill_items (tenant_id,bill_id,item_code,item_name,unit,quantity,unit_price,amount,remark) select 1,id,'BED','床位费','床/日',1.00,60.00,60.00,'smoke v77 明细1' from fee_bills where bill_no='smoke-v77-A'; " +
"insert into bill_items (tenant_id,bill_id,item_code,item_name,unit,quantity,unit_price,amount,remark) select 1,id,'CARE','护理费','人/月',1.00,40.00,40.00,'smoke v77 明细2' from fee_bills where bill_no='smoke-v77-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,130.00,'CASH','smoke-v77-130','smoke-v77-key-130',now(),0,'smoke','RECORDED',null,null,'smoke v77',now(),now() from fee_bills where bill_no='smoke-v77-A'; " +
"select count(*) from fee_bills where bill_no='smoke-v77-A'; select count(*) from bill_items where remark like 'smoke v77%'; select count(*) from payments where voucher_key like 'smoke-v77-key-%';"
$seed77 = Mysql $sqlV77
Check '造样本：1 张 100 应收单（2 条明细）+ 1 笔 130 收款（多收 30）' ($seed77[-3] -eq '1' -and $seed77[-2] -eq '2' -and $seed77[-1] -eq '1') "bills=$($seed77[-3]) items=$($seed77[-2]) pays=$($seed77[-1])"
$id77 = [string](Mysql "select id from fee_bills where bill_no='smoke-v77-A'")

# ① 鉴权
$r = Req -Path "/api/v1/elders/$E77/bills/$id77/export"
Check '未登录导出账单 CSV → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$E77/bills/$id77/export" -Token $tokStaff
Check 't1staff（无 data.elder.manage）导出账单 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# ② 正常导出（还没退款：净收 130、剩余多收 30）
$r = Req -Path "/api/v1/elders/$E77/bills/$id77/export" -Token $tok
$csv77 = "$($r.Content)"
$lines77 = $csv77 -split "\r?\n"
$head77 = @{}
foreach ($ln in $lines77) {
    $ln = $ln.TrimStart([char]0xFEFF)
    $i = $ln.IndexOf(',')
    if ($i -gt 0) { $head77[$ln.Substring(0, $i)] = $ln.Substring($i + 1) }
}
Check '导出 → 200 + text/csv' ($r.StatusCode -eq 200 -and (($r.Headers['Content-Type'] -join '') -like 'text/csv*')) "HTTP $($r.StatusCode) type=$($r.Headers['Content-Type'])"
Check '导出带 UTF-8 BOM（Excel 双击不乱码）' ($csv77.Length -gt 0 -and [int][char]$csv77[0] -eq 65279) "first=$([int][char]$csv77[0])"
Check '文件名按账单号（bill-smoke-v77-A.csv）' ((($r.Headers['Content-Disposition'] -join '') -like '*bill-smoke-v77-A.csv*')) "cd=$($r.Headers['Content-Disposition'])"
Check 'X-Report-Rows = 明细 2 行（不含抬头与空行）' ([int](($r.Headers['X-Report-Rows'] -join '')) -eq 2) "hdr=$($r.Headers['X-Report-Rows'])"
Check '账单号行' ("$($head77['账单号'])" -eq 'smoke-v77-A') "line=$($head77['账单号'])"
Check '长者行带姓名与档案号（一份能直接交给家属的单）' ("$($head77['长者'])" -like "*$name77*" -and "$($head77['长者'])" -like '*档案号*') "line=$($head77['长者']) name=$name77"
Check '院区行 = 老人所在院区（示范养老机构）' ("$($head77['院区'])" -eq '示范养老机构') "line=$($head77['院区'])"
Check '账期行带起止（2026-12（2026-12-01 ~ 2026-12-31））' ("$($head77['账期'])" -eq '2026-12（2026-12-01 ~ 2026-12-31）') "line=$($head77['账期'])"
Check '状态行写中文（已出账，不裸露 ISSUED）' ("$($head77['状态'])" -eq '已出账') "line=$($head77['状态'])"
Check '开具时间不是空（出过账的单要有时间）' ("$($head77['开具时间'])" -ne '未出账' -and "$($head77['开具时间'])".Length -ge 19) "line=$($head77['开具时间'])"
Check '应收 100.00 / 净收 130.00 / 未收 0.00（未收不写负数，多收单独一列）' ("$($head77['应收'])" -eq '100.00' -and "$($head77['净收'])" -eq '130.00' -and "$($head77['未收'])" -eq '0.00') "due=$($head77['应收']) net=$($head77['净收']) unpaid=$($head77['未收'])"
Check '累计已退 0.00 / 剩余多收 30.00（两列各说一件事，不混成一个「差额」）' ("$($head77['累计已退'])" -eq '0.00' -and "$($head77['剩余多收'])" -eq '30.00') "refunded=$($head77['累计已退']) over=$($head77['剩余多收'])"

$rowLines = @($lines77 | Where-Object { $_ -like '床位费,*' -or $_ -like '护理费,*' })
Check '明细逐行（2 行），金额两位小数、说明列带出来' ($rowLines.Count -eq 2 -and (@($rowLines | Where-Object { $_ -like '床位费,床/日,1,60.00,60.00,smoke v77 明细1' }).Count -eq 1) -and (@($rowLines | Where-Object { $_ -like '护理费,人/月,1,40.00,40.00,smoke v77 明细2' }).Count -eq 1)) "rows=$($rowLines -join ' | ')"
Check '明细表头列名齐全（项目/单位/数量/单价/金额/说明）' (@($lines77) -contains '项目,单位,数量,单价,金额,说明') "hdr=$(@($lines77) | Where-Object { $_ -like '项目,*' })"
Check '合计行自洽（应收 100.00 / 明细之和 100.00 一致）' ("$($head77['合计'])" -like '应收 100.00 / 明细之和 100.00（一致）*') "line=$($head77['合计'])"
Check '金额无千分位（带千分位 Excel 会当文本）' (-not ($csv77 -match ',\d{1,3}(,\d{3})+\.\d{2}')) "sample=$($head77['应收'])"
Check '注行把净收与未收的口径写清（净收含退款 / 未收小于 0 记 0）' ("$($head77['注'])" -like '*净收 = 有效收款净额（含退款*' -and "$($head77['注'])" -like '*小于 0 记 0*') "line=$($head77['注'])"
Check '提示行提醒「账单不能改不能删，错了走冲正」（导出也是在教规矩）' ("$($head77['提示'])" -like '*不能改不能删*' -and "$($head77['提示'])" -like '*冲正*') "line=$($head77['提示'])"

# ③ 与页面同源：detail 的 items/refunded/overpaid 与文件逐项对上
$d77 = (J (Req -Path "/api/v1/elders/$E77/bills/$id77" -Token $tok)).data
Check '与单张详情同源：明细 2 条、refunded 0、overpaid 30 都对得上' (@($d77.items).Count -eq 2 -and [decimal]$d77.refunded -eq 0 -and [decimal]$d77.overpaid -eq 30) "items=$(@($d77.items).Count) refunded=$($d77.refunded) over=$($d77.overpaid)"

# ④ 退掉那 30 再导出：净收含退款、状态跟着变
$r = Req -Method POST -Path "/api/v1/elders/$E77/bills/$id77/refund" -Token $tok -Body @{ method = 'BANK'; voucherNo = 'smoke-v77-rA'; note = 'smoke v77 退款' }
Check '退 30（退干净）→ 200 / 剩 0 / SETTLED' ($r.StatusCode -eq 200 -and [decimal]((J $r).data.overpaidRemaining) -eq 0) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$E77/bills/$id77/export" -Token $tok
$csv77b = "$($r.Content)"
$lines77b = $csv77b -split "\r?\n"
$head77b = @{}
foreach ($ln in $lines77b) {
    $ln = $ln.TrimStart([char]0xFEFF)
    $i = $ln.IndexOf(',')
    if ($i -gt 0) { $head77b[$ln.Substring(0, $i)] = $ln.Substring($i + 1) }
}
Check '再导出 → 200（同一张单，重导出不受影响）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Check '净收 100.00（净额含退款：130 收 − 30 退），不是 130' ("$($head77b['净收'])" -eq '100.00') "net=$($head77b['净收'])"
Check '累计已退 30.00 / 剩余多收 0.00（退干净后多收归零，不发负数）' ("$($head77b['累计已退'])" -eq '30.00' -and "$($head77b['剩余多收'])" -eq '0.00') "refunded=$($head77b['累计已退']) over=$($head77b['剩余多收'])"
Check '状态行跟着变成已结清（钱推着状态走，文件里也一致）' ("$($head77b['状态'])" -eq '已结清') "line=$($head77b['状态'])"

# ⑤ 边界：DRAFT 单、账单不属于该老人、账单不存在
$csvDraft = "$((Req -Path "/api/v1/elders/$E77/bills/20/export" -Token $tok).Content)"
$linesDraft = $csvDraft -split "\r?\n"
$headDraft = @{}
foreach ($ln in $linesDraft) {
    $ln = $ln.TrimStart([char]0xFEFF)
    $i = $ln.IndexOf(',')
    if ($i -gt 0) { $headDraft[$ln.Substring(0, $i)] = $ln.Substring($i + 1) }
}
Check '草稿单（DRAFT）也能导：状态写「草稿（还没出账，不算应收）」、开具时间「未出账」' ("$($headDraft['状态'])" -like '草稿（还没出账*' -and "$($headDraft['开具时间'])" -eq '未出账') "status=$($headDraft['状态']) at=$($headDraft['开具时间'])"
Check '草稿单净收 0.00、剩余多收 0.00（没出账就没有钱，不瞎算）' ("$($headDraft['净收'])" -eq '0.00' -and "$($headDraft['剩余多收'])" -eq '0.00') "net=$($headDraft['净收']) over=$($headDraft['剩余多收'])"
$r = Req -Path "/api/v1/elders/1/bills/19/export" -Token $tok
Check '账单不属于这个老人 → 404（不泄漏探测面，与详情同一条线）' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$E77/bills/99999999/export" -Token $tok
Check '不存在的账单 → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

# ⑥ 审计：导出写、查询不写（「给家属的那张单被带走」要能追溯）
$aud77 = [string](Mysql "select count(*) from audit_logs where action='elder.bill.export' and resource_type='fee_bill'")
Check '导出落审计 elder.bill.export（同日去重，≥1 条足够）' ([int]$aud77 -ge 1) "rows=$aud77"

# ⑦ 清场
$left77 = Mysql "delete from bill_items where remark like 'smoke v77%'; delete from payments where note like '%smoke v77%' or voucher_key like 'REF:smoke-v77-%' or voucher_key like 'smoke-v77-key-%'; delete from fee_bills where bill_no like 'smoke-v77-%'; select count(*) from fee_bills where bill_no like 'smoke-v77-%'; select count(*) from bill_items where remark like 'smoke v77%'; select count(*) from payments where note like '%smoke v77%' or voucher_key like 'REF:smoke-v77-%' or voucher_key like 'smoke-v77-key-%';"
Check '样本删干净（账单 0 / 明细 0 / 收款退款 0）' ($left77[-3] -eq '0' -and $left77[-2] -eq '0' -and $left77[-1] -eq '0') "left=$($left77 -join '|')"
# --- v7.8 退款台账按经手人分组（refundLedger.byOperator + CSV「按经手人」段） ---
# 口径：只算可判归属的退款（孤儿不进），与按院区/按方式同口径；各桶金额相加必须等于 refundAmount。
# 没记操作人的那桶（operator=null）单列、排序放最后，不冒充某个真人；CSV 里写「未记录（接口直调）」。
# 样本只能直接 SQL 插：退款端点永远记当前登录人，造不出第二个人。
$led0b = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
Check '段前台账带 byOperator（v7.8 新字段；以前没有，缺了要当场看出来）' ($null -ne $led0b.PSObject.Properties['byOperator'] -and @($led0b.byOperator).Count -ge 0) "exists=$($null -ne $led0b.PSObject.Properties['byOperator']) n=$(@($led0b.byOperator).Count)"

$sqlV78 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v78-A','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9901,0,now(),'smoke v78',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,250.00,'CASH','smoke-v78-250','smoke-v78-key-250',now(),0,'smoke','RECORDED',null,null,'smoke v78',now(),now() from fee_bills where bill_no='smoke-v78-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-40.00,'BANK','smoke-v78-rA','REF:smoke-v78-a',now(),9901,'张护士','RECORDED',null,null,'多收退款：smoke v78 张护士',now(),now() from fee_bills where bill_no='smoke-v78-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-60.00,'CASH','smoke-v78-rB','REF:smoke-v78-b',now(),9902,'李会计','RECORDED',null,null,'多收退款：smoke v78 李会计',now(),now() from fee_bills where bill_no='smoke-v78-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-10.00,'CASH','smoke-v78-rC','REF:smoke-v78-c',now(),0,null,'RECORDED',null,null,'多收退款：smoke v78 空操作人',now(),now() from fee_bills where bill_no='smoke-v78-A'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v78-%'; select count(*) from payments where voucher_key like 'smoke-v78-key-%' or voucher_key like 'REF:smoke-v78-%';"
$seed78 = Mysql $sqlV78
Check '造经手人样本：1 张多收单（应收100收250）+ 3 笔退款（张护士40 / 李会计60 / 空操作人10）落库' ($seed78[-2] -eq '1' -and $seed78[-1] -eq '4') "bills=$($seed78[-2]) pays=$($seed78[-1])"

$led1b = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
$op78 = @($led1b.byOperator)
$opZhang = @($op78 | Where-Object { "$($_.operator)" -eq '张护士' })[0]
$opLi = @($op78 | Where-Object { "$($_.operator)" -eq '李会计' })[0]
$opNull = @($op78 | Where-Object { $null -eq $_.operator -or "$($_.operator)" -eq '' })[0]
$baseBuckets = @($led0b.byOperator)
$bz0 = @($baseBuckets | Where-Object { "$($_.operator)" -eq '张护士' })[0]
$bl0 = @($baseBuckets | Where-Object { "$($_.operator)" -eq '李会计' })[0]
$bn0 = @($baseBuckets | Where-Object { $null -eq $_.operator -or "$($_.operator)" -eq '' })[0]
$bzAmt = if ($null -eq $bz0) { 0 } else { [decimal]$bz0.amount }
$blAmt = if ($null -eq $bl0) { 0 } else { [decimal]$bl0.amount }
$bnAmt = if ($null -eq $bn0) { 0 } else { [decimal]$bn0.amount }
Check '按经手人：张护士 +1 笔 40 元、李会计 +1 笔 60 元、空操作人 +1 笔 10 元（各进各的桶）' (
    $null -ne $opZhang -and $null -ne $opLi -and $null -ne $opNull -and
    [decimal]$opZhang.amount - $bzAmt -eq 40 -and [int]$opZhang.count -eq 1 -and
    [decimal]$opLi.amount - $blAmt -eq 60 -and [int]$opLi.count -eq 1 -and
    [decimal]$opNull.amount - $bnAmt -eq 10 -and [int]$opNull.count -eq 1
) "zhang=$($opZhang.amount)/$($opZhang.count) li=$($opLi.amount)/$($opLi.count) nul=$($opNull.amount)/$($opNull.count)"
Check '空操作人的桶 operator 是 null（不是空串、不是「unknown」——前端才能认出这是没记人的）' ($null -eq $opNull.operator) "op=[$($opNull.operator)]"
$sumOp = [decimal]((@($led1b.byOperator) | Measure-Object -Property amount -Sum).Sum)
Check '各经手人桶相加 = 退款合计（与按院区、按方式同口径，全量不截断）' ($sumOp -eq [decimal]$led1b.refundAmount) "sum=$sumOp total=$($led1b.refundAmount)"
$opAmts = @($led1b.byOperator | ForEach-Object { [decimal]$_.amount })
$desc78 = $true
for ($k = 1; $k -lt $opAmts.Count; $k++) { if ($opAmts[$k - 1] -lt $opAmts[$k]) { $desc78 = $false } }
Check '按经手人按金额倒序排（谁退得多谁在前，同额按名字定序）' ($desc78) "amts=$($opAmts -join ',')"
Check '空操作人的桶排最后（不冒充某个真人、也不插在中间挡视线）' ([array]::IndexOf(@($led1b.byOperator), $opNull) -eq (@($led1b.byOperator).Count - 1)) "idx=$([array]::IndexOf(@($led1b.byOperator), $opNull)) n=$(@($led1b.byOperator).Count)"

$r = Req -Path "/api/v1/bills/refunds/export?period=$PERIOD" -Token $tok
$csv78 = @(("$($r.Content)" -split "\r?\n"))
$idx780 = [array]::IndexOf($csv78, '按院区（只算可判归属的退款）：')
$idx781 = [array]::IndexOf($csv78, '按经手人（没记操作人的单列最后一桶）：')
$idx782 = [array]::IndexOf($csv78, '按退款方式：')
Check '导出有「按经手人」段，位置在按院区之后、按退款方式之前（顺序与 JSON 一致）' ($idx781 -ge 0 -and $idx781 -gt $idx780 -and $idx781 -lt $idx782) "院区=$idx780 经手人=$idx781 方式=$idx782"
$opLines = @($csv78[($idx781 + 1)..($idx782 - 1)] | Where-Object { $_ -ne '' })
Check '段内三行，金额两位小数：张护士 40.00 / 李会计 60.00 / 未记录（接口直调）10.00' (
    @($opLines | Where-Object { $_ -eq '张护士,1 笔 / 40.00 元' }).Count -eq 1 -and
    @($opLines | Where-Object { $_ -eq '李会计,1 笔 / 60.00 元' }).Count -eq 1 -and
    @($opLines | Where-Object { $_ -eq '未记录（接口直调）,1 笔 / 10.00 元' }).Count -eq 1
) "lines=$($opLines -join ' | ')"
$hdrIdx78 = [array]::IndexOf($csv78, '退款单ID,账单号,账期,老人,档案号,院区,退款金额,方式,回单号,退款时间,操作人,原单应收,账单净收,累计已退,剩余多收,账单状态,备注')
$line78Z = @($csv78[($hdrIdx78 + 1)..($hdrIdx78 + [int]$led1b.rows)] | Where-Object { $_ -like '*smoke-v78-rA*' })[0]
$line78N = @($csv78[($hdrIdx78 + 1)..($hdrIdx78 + [int]$led1b.rows)] | Where-Object { $_ -like '*smoke-v78-rC*' })[0]
Check '明细里「操作人」列照原样：张护士那笔写张护士，空操作人那笔留空（不塞占位文）' (
    $line78Z.Split(',')[10] -eq '张护士' -and $line78N.Split(',')[10] -eq ''
) "z=$($line78Z.Split(',')[10]) n=[$($line78N.Split(',')[10])]"

$left78 = Mysql "delete from payments where voucher_key like 'smoke-v78-key-%' or voucher_key like 'REF:smoke-v78-%'; delete from fee_bills where bill_no like 'smoke-v78-%'; select count(*) from fee_bills where bill_no like 'smoke-v78-%'; select count(*) from payments where voucher_key like 'smoke-v78-key-%' or voucher_key like 'REF:smoke-v78-%';"
Check '经手人样本删干净（账单 0 行 / 收款与退款 0 行）' ($left78[-2] -eq '0' -and $left78[-1] -eq '0') "left=$($left78 -join '|')"
$led2b = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
Check '清场后台账回段前：笔数、金额、行数、经手人桶数都退回去' (
    [int]$led2b.refundCount -eq [int]$led0b.refundCount -and [decimal]$led2b.refundAmount -eq [decimal]$led0b.refundAmount -and
    [int]$led2b.rows -eq [int]$led0b.rows -and @($led2b.byOperator).Count -eq @($led0b.byOperator).Count
) "count=$($led2b.refundCount) amt=$($led2b.refundAmount) rows=$($led2b.rows) buckets=$(@($led2b.byOperator).Count)"

# --- v7.9 退款台账分页（GET /bills/refunds 的 page／pageSize + hasMore） ---
# 口径：分页只裁 list——合计、孤儿、三个分桶一律按全量算，翻到第 2 页「退款合计」不能变成「本页合计」。
# page 从 1 开始、pageSize 默认 200、最大 500（超了 400）；页数越过末尾回 200 + 空表 + hasMore=false。
# 导出不分页：一次把 REFUND_LIMIT 内的行都摊开，纸上没有「翻页」这件事。
$led79_0 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
Check '段前退款台账为空（下面分页断言按绝对数 5 笔算）' ([int]$led79_0.rows -eq 0) "rows=$($led79_0.rows)"

$sqlV79 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v79-A','2026-12','2026-12-01','2026-12-31','半失能',100.00,'ISSUED',now(),9901,0,now(),'smoke v79',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,200.00,'CASH','smoke-v79-200','smoke-v79-key-200',now(),0,'smoke','RECORDED',null,null,'smoke v79',now(),now() from fee_bills where bill_no='smoke-v79-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-11.00,'CASH','smoke-v79-r1','REF:smoke-v79-a',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v79 a',now(),now() from fee_bills where bill_no='smoke-v79-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-12.00,'CASH','smoke-v79-r2','REF:smoke-v79-b',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v79 b',now(),now() from fee_bills where bill_no='smoke-v79-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-13.00,'CASH','smoke-v79-r3','REF:smoke-v79-c',now(),0,'李会计','RECORDED',null,null,'多收退款：smoke v79 c',now(),now() from fee_bills where bill_no='smoke-v79-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-14.00,'CASH','smoke-v79-r4','REF:smoke-v79-d',now(),0,'李会计','RECORDED',null,null,'多收退款：smoke v79 d',now(),now() from fee_bills where bill_no='smoke-v79-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-15.00,'CASH','smoke-v79-r5','REF:smoke-v79-e',now(),0,'王出纳','RECORDED',null,null,'多收退款：smoke v79 e',now(),now() from fee_bills where bill_no='smoke-v79-A'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v79-%'; select count(*) from payments where voucher_key like 'smoke-v79-key-%' or voucher_key like 'REF:smoke-v79-%';"
$seed79 = Mysql $sqlV79
Check '造分页样本：1 张多收单（应收100收200）+ 5 笔退款 11/12/13/14/15（合计 65）' ($seed79[-2] -eq '1' -and $seed79[-1] -eq '6') "bills=$($seed79[-2]) pays=$($seed79[-1])"

$q79 = "/api/v1/bills/refunds?period=$PERIOD"
$p1 = (J (Req -Path "$q79&page=1&pageSize=2" -Token $tok)).data
Check '第 1 页（pageSize=2）：list 2 条、page=1、pageSize=2、hasMore=true' (@($p1.list).Count -eq 2 -and [int]$p1.page -eq 1 -and [int]$p1.pageSize -eq 2 -and $p1.hasMore -eq $true) "n=$(@($p1.list).Count) page=$($p1.page) size=$($p1.pageSize) more=$($p1.hasMore)"
$p2 = (J (Req -Path "$q79&page=2&pageSize=2" -Token $tok)).data
Check '第 2 页：list 2 条、hasMore=true' (@($p2.list).Count -eq 2 -and $p2.hasMore -eq $true) "n=$(@($p2.list).Count) more=$($p2.hasMore)"
$p3 = (J (Req -Path "$q79&page=3&pageSize=2" -Token $tok)).data
Check '第 3 页：list 1 条（5 笔的最后一笔）、hasMore=false' (@($p3.list).Count -eq 1 -and $p3.hasMore -eq $false) "n=$(@($p3.list).Count) more=$($p3.hasMore)"
$r4 = Req -Path "$q79&page=4&pageSize=2" -Token $tok
$p4 = (J $r4).data
Check '第 4 页越过末尾：200 + 空表 + hasMore=false（不报错，与「不存在的账期回 0 笔」同一个脾气）' ($r4.StatusCode -eq 200 -and @($p4.list).Count -eq 0 -and $p4.hasMore -eq $false) "HTTP $($r4.StatusCode) n=$(@($p4.list).Count)"
$pAll = (J (Req -Path "$q79&pageSize=500" -Token $tok)).data
$idsPaged = @(@($p1.list) + @($p2.list) + @($p3.list) | ForEach-Object { [string]$_.id })
$idsFull = @(@($pAll.list) | ForEach-Object { [string]$_.id })
Check '三页拼接与一页全量顺序完全一致（无重复、无遗漏、排序不分页就变）' ($idsPaged.Count -eq 5 -and ($idsPaged -join ',') -eq ($idsFull -join ',')) "paged=$($idsPaged -join ',') full=$($idsFull -join ',')"
Check '合计不随分页变（第 2 页的笔数/金额/分桶与全量相同）' (
    [int]$p2.refundCount -eq [int]$pAll.refundCount -and
    [decimal]$p2.refundAmount -eq [decimal]$pAll.refundAmount -and
    ([decimal]((@($p2.byOperator) | Measure-Object -Property amount -Sum).Sum)) -eq [decimal]$pAll.refundAmount
) "c2=$($p2.refundCount) a2=$($p2.refundAmount) all=$($pAll.refundAmount)"
$pDef = (J (Req -Path $q79 -Token $tok)).data
Check '不带 page/pageSize：默认 page=1、pageSize=200（界面不传也能直接拿）' ([int]$pDef.page -eq 1 -and [int]$pDef.pageSize -eq 200) "page=$($pDef.page) size=$($pDef.pageSize)"
$r = Req -Path "$q79&page=0" -Token $tok
Check 'page=0 → 400，说明页码从 1 开始' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*页码从 1 开始*') "HTTP $($r.StatusCode)"
$r = Req -Path "$q79&pageSize=0" -Token $tok
Check 'pageSize=0 → 400（每页 0 条等于什么也拿不到，不能当合法参数）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*每页条数要在 1–500*') "HTTP $($r.StatusCode)"
$r = Req -Path "$q79&pageSize=501" -Token $tok
Check 'pageSize=501 → 400（上限 500，再多就缩窄账期）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*1–500*') "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/bills/refunds/export?period=$PERIOD" -Token $tok
$csv79 = @(("$($r.Content)" -split "\r?\n"))
$hdrIdx79 = [array]::IndexOf($csv79, '退款单ID,账单号,账期,老人,档案号,院区,退款金额,方式,回单号,退款时间,操作人,原单应收,账单净收,累计已退,剩余多收,账单状态,备注')
$rows79 = @($csv79[($hdrIdx79 + 1)..($hdrIdx79 + [int]$pAll.rows)] | Where-Object { $_ -like '*smoke-v79-*' })
Check '导出不分页：明细 5 行全在（纸上没有翻页这件事）' ($rows79.Count -eq 5 -and "$($r.Headers['X-Report-Rows'] -join '')" -eq "$($pAll.rows)") "rows=$($rows79.Count) hdr=$($r.Headers['X-Report-Rows'])"

$left79 = Mysql "delete from payments where voucher_key like 'smoke-v79-key-%' or voucher_key like 'REF:smoke-v79-%'; delete from fee_bills where bill_no like 'smoke-v79-%'; select count(*) from fee_bills where bill_no like 'smoke-v79-%'; select count(*) from payments where voucher_key like 'smoke-v79-key-%' or voucher_key like 'REF:smoke-v79-%';"
Check '分页样本删干净（账单 0 行 / 收款与退款 0 行）' ($left79[-2] -eq '0' -and $left79[-1] -eq '0') "left=$($left79 -join '|')"
$led79_2 = (J (Req -Path "/api/v1/bills/refunds?period=$PERIOD" -Token $tok)).data
Check '清场后台账回段前：rows、笔数、金额、桶数都退回去' (
    [int]$led79_2.rows -eq [int]$led79_0.rows -and [int]$led79_2.refundCount -eq [int]$led79_0.refundCount -and
    [decimal]$led79_2.refundAmount -eq [decimal]$led79_0.refundAmount -and
    @($led79_2.byOperator).Count -eq @($led79_0.byOperator).Count
) "rows=$($led79_2.rows) count=$($led79_2.refundCount) amt=$($led79_2.refundAmount)"

# --- v7.10 收款流水分页（GET /bills/payments 的 page／pageSize + hasMore） ---
# 与退款台账（v7.9）同一套口径：分页只裁 list，各类合计、孤儿与分桶一律按全量；页码从 1 开始、pageSize 默认 200、最大 500。
# 用独立账期 2026-10（别的用例都用 $PERIOD = 2026-12），段前流水必须为 0，5 笔收款数得清。
$P710 = '2026-10'
$q710 = "/api/v1/bills/payments?period=$P710"
$flow710_0 = (J (Req -Path $q710 -Token $tok)).data
Check '段前 2026-10 账期收款流水为空（下面分页断言按绝对数 5 笔算）' ([int]$flow710_0.rows -eq 0) "rows=$($flow710_0.rows)"

$sqlV710 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v710-A','2026-10','2026-10-01','2026-10-31','半失能',100.00,'ISSUED',now(),9911,0,now(),'smoke v710',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,11.00,'CASH','smoke-v710-1','smoke-v710-key-1',now(),0,'smoke','RECORDED',null,null,'smoke v710 1',now(),now() from fee_bills where bill_no='smoke-v710-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,12.00,'TRANSFER','smoke-v710-2','smoke-v710-key-2',now(),0,'smoke','RECORDED',null,null,'smoke v710 2',now(),now() from fee_bills where bill_no='smoke-v710-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,13.00,'CASH','smoke-v710-3','smoke-v710-key-3',now(),0,'smoke','RECORDED',null,null,'smoke v710 3',now(),now() from fee_bills where bill_no='smoke-v710-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,14.00,'WECHAT','smoke-v710-4','smoke-v710-key-4',now(),0,'smoke','RECORDED',null,null,'smoke v710 4',now(),now() from fee_bills where bill_no='smoke-v710-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,15.00,'CASH','smoke-v710-5','smoke-v710-key-5',now(),0,'smoke','RECORDED',null,null,'smoke v710 5',now(),now() from fee_bills where bill_no='smoke-v710-A'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v710-%'; select count(*) from payments where voucher_key like 'smoke-v710-key-%';"
$seed710 = Mysql $sqlV710
Check '造分页样本：1 张 ISSUED 单（应收 100）+ 5 笔有效收款 11/12/13/14/15（合计 65）' ($seed710[-2] -eq '1' -and $seed710[-1] -eq '5') "bills=$($seed710[-2]) pays=$($seed710[-1])"

$fp1 = (J (Req -Path "$q710&page=1&pageSize=2" -Token $tok)).data
Check '第 1 页（pageSize=2）：list 2 条、page=1、pageSize=2、hasMore=true' (@($fp1.list).Count -eq 2 -and [int]$fp1.page -eq 1 -and [int]$fp1.pageSize -eq 2 -and $fp1.hasMore -eq $true) "n=$(@($fp1.list).Count) page=$($fp1.page) size=$($fp1.pageSize) more=$($fp1.hasMore)"
$fp2 = (J (Req -Path "$q710&page=2&pageSize=2" -Token $tok)).data
Check '第 2 页：list 2 条、hasMore=true' (@($fp2.list).Count -eq 2 -and $fp2.hasMore -eq $true) "n=$(@($fp2.list).Count) more=$($fp2.hasMore)"
$fp3 = (J (Req -Path "$q710&page=3&pageSize=2" -Token $tok)).data
Check '第 3 页：list 1 条（5 笔的最后一笔）、hasMore=false' (@($fp3.list).Count -eq 1 -and $fp3.hasMore -eq $false) "n=$(@($fp3.list).Count) more=$($fp3.hasMore)"
$fr4 = Req -Path "$q710&page=4&pageSize=2" -Token $tok
$fp4 = (J $fr4).data
Check '第 4 页越过末尾：200 + 空表 + hasMore=false（不报错，与「不存在的账期回 0 笔」同一个脾气）' ($fr4.StatusCode -eq 200 -and @($fp4.list).Count -eq 0 -and $fp4.hasMore -eq $false) "HTTP $($fr4.StatusCode) n=$(@($fp4.list).Count)"
$fpAll = (J (Req -Path "$q710&pageSize=500" -Token $tok)).data
$fpIdsPaged = @(@($fp1.list) + @($fp2.list) + @($fp3.list) | ForEach-Object { [string]$_.id })
$fpIdsFull = @(@($fpAll.list) | ForEach-Object { [string]$_.id })
Check '三页拼接与一页全量顺序完全一致（无重复、无遗漏、排序不分页就变）' ($fpIdsPaged.Count -eq 5 -and ($fpIdsPaged -join ',') -eq ($fpIdsFull -join ',')) "paged=$($fpIdsPaged -join ',') full=$($fpIdsFull -join ',')"
Check '合计不随分页变（第 2 页的已收笔数/金额/按院区之和与全量相同）' (
    [int]$fp2.recordedCount -eq [int]$fpAll.recordedCount -and
    [decimal]$fp2.recordedAmount -eq [decimal]$fpAll.recordedAmount -and
    ([decimal]((@($fp2.byOrg) | Measure-Object -Property amount -Sum).Sum)) -eq [decimal]$fpAll.recordedAmount
) "c2=$($fp2.recordedCount) a2=$($fp2.recordedAmount) all=$($fpAll.recordedAmount)"
$fpDef = (J (Req -Path $q710 -Token $tok)).data
Check '不带 page/pageSize：默认 page=1、pageSize=200（界面不传也能直接拿）' ([int]$fpDef.page -eq 1 -and [int]$fpDef.pageSize -eq 200) "page=$($fpDef.page) size=$($fpDef.pageSize)"
$r = Req -Path "$q710&page=0" -Token $tok
Check 'page=0 → 400，说明页码从 1 开始' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*页码从 1 开始*') "HTTP $($r.StatusCode)"
$r = Req -Path "$q710&pageSize=0" -Token $tok
Check 'pageSize=0 → 400（每页 0 条等于什么也拿不到，不能当合法参数）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*每页条数要在 1–500*') "HTTP $($r.StatusCode)"
$r = Req -Path "$q710&pageSize=501" -Token $tok
Check 'pageSize=501 → 400（上限 500，再多就缩窄账期）' ($r.StatusCode -eq 400 -and "$((J $r).message)" -like '*1–500*') "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/bills/payments/export?period=$P710" -Token $tok
$csv710 = @(("$($r.Content)" -split "\r?\n"))
$hdrIdx710 = [array]::IndexOf($csv710, '收款ID,账单号,老人,档案号,院区,金额,状态,方式,回单号,收款时间,操作人,冲回指向,备注')
$rows710 = @($csv710[($hdrIdx710 + 1)..($hdrIdx710 + [int]$fpAll.rows)] | Where-Object { $_ -like '*smoke-v710*' })
Check '导出不分页：明细 5 行全在（纸上没有翻页这件事）' ($rows710.Count -eq 5 -and "$($r.Headers['X-Report-Rows'] -join '')" -eq "$($fpAll.rows)") "rows=$($rows710.Count) hdr=$($r.Headers['X-Report-Rows'])"

$left710 = Mysql "delete from payments where voucher_key like 'smoke-v710-key-%'; delete from fee_bills where bill_no like 'smoke-v710-%'; select count(*) from fee_bills where bill_no like 'smoke-v710-%'; select count(*) from payments where voucher_key like 'smoke-v710-key-%';"
Check '分页样本删干净（账单 0 行 / 收款 0 行）' ($left710[-2] -eq '0' -and $left710[-1] -eq '0') "left=$($left710 -join '|')"
$flow710_2 = (J (Req -Path $q710 -Token $tok)).data
Check '清场后流水回段前：rows、笔数、金额都退回去' (
    [int]$flow710_2.rows -eq [int]$flow710_0.rows -and
    [int]$flow710_2.recordedCount -eq [int]$flow710_0.recordedCount -and
    [decimal]$flow710_2.recordedAmount -eq [decimal]$flow710_0.recordedAmount
) "rows=$($flow710_2.rows) count=$($flow710_2.recordedCount) amt=$($flow710_2.recordedAmount)"

# --- v7.11 退款台账按经手人筛选（GET /bills/refunds 与 /refunds/export 的 operator） ---
# 口径：operator 精确匹配经手人；__none__ 只看「没记操作人」的单；空/空白 = 不筛；不存在的名字回 200 + 0 条（不 400）。
# 关键：筛选在统计之前做——筛完的合计与三个分桶就是「这部分退款」的全量，不是「全租户合计里挑几行」。
# 用独立账期 2026-09（别的用例都用 $PERIOD = 2026-12），段前台账必须为 0，5 笔退款（张护士 3／李会计 1／未记 1）数得清。
$P711 = '2026-09'
$q711 = "/api/v1/bills/refunds?period=$P711"
$encZ = [uri]::EscapeDataString('张护士')
$led711_0 = (J (Req -Path $q711 -Token $tok)).data
Check '段前 2026-09 账期退款台账为空（下面按绝对数 5 笔算）' ([int]$led711_0.rows -eq 0) "rows=$($led711_0.rows)"

$sqlV711 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v711-A','2026-09','2026-09-01','2026-09-30','半失能',100.00,'ISSUED',now(),9921,0,now(),'smoke v711',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,200.00,'CASH','smoke-v711-200','smoke-v711-key-200',now(),0,'smoke','RECORDED',null,null,'smoke v711',now(),now() from fee_bills where bill_no='smoke-v711-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-11.00,'CASH','smoke-v711-r1','REF:smoke-v711-a',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v711 a',now(),now() from fee_bills where bill_no='smoke-v711-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-12.00,'CASH','smoke-v711-r2','REF:smoke-v711-b',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v711 b',now(),now() from fee_bills where bill_no='smoke-v711-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-13.00,'TRANSFER','smoke-v711-r3','REF:smoke-v711-c',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v711 c',now(),now() from fee_bills where bill_no='smoke-v711-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-14.00,'CASH','smoke-v711-r4','REF:smoke-v711-d',now(),0,'李会计','RECORDED',null,null,'多收退款：smoke v711 d',now(),now() from fee_bills where bill_no='smoke-v711-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-15.00,'CASH','smoke-v711-r5','REF:smoke-v711-e',now(),0,null,'RECORDED',null,null,'多收退款：smoke v711 e',now(),now() from fee_bills where bill_no='smoke-v711-A'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v711-%'; select count(*) from payments where voucher_key like 'smoke-v711-key-%' or voucher_key like 'REF:smoke-v711-%';"
$seed711 = Mysql $sqlV711
Check '造筛选样本：1 张多收单（应收 100 收 200）+ 5 笔退款 11/12/13（张护士）14（李会计）15（未记操作人）' ($seed711[-2] -eq '1' -and $seed711[-1] -eq '6') "bills=$($seed711[-2]) pays=$($seed711[-1])"

$led711_all = (J (Req -Path $q711 -Token $tok)).data
Check '不传 operator：5 笔全在、合计 65、按经手人 3 桶、operator 回显为空' (
    [int]$led711_all.rows -eq 5 -and [int]$led711_all.refundCount -eq 5 -and
    [decimal]$led711_all.refundAmount -eq 65 -and @($led711_all.byOperator).Count -eq 3 -and
    "$($led711_all.operator)" -eq ''
) "rows=$($led711_all.rows) count=$($led711_all.refundCount) amt=$($led711_all.refundAmount) ops=$(@($led711_all.byOperator).Count)"

$byZ = (J (Req -Path "$q711&operator=$encZ" -Token $tok)).data
Check '按经手人「张护士」筛：合计跟着筛（3 笔 / 36 元）、分桶只剩张护士一桶、operator 回显' (
    [int]$byZ.rows -eq 3 -and [int]$byZ.refundCount -eq 3 -and [decimal]$byZ.refundAmount -eq 36 -and
    @($byZ.list).Count -eq 3 -and @($byZ.byOperator).Count -eq 1 -and
    "$($byZ.byOperator[0].operator)" -eq '张护士' -and [int]$byZ.byOperator[0].count -eq 3 -and
    [decimal]$byZ.byOperator[0].amount -eq 36 -and "$($byZ.operator)" -eq '张护士'
) "rows=$($byZ.rows) count=$($byZ.refundCount) amt=$($byZ.refundAmount) echo=$($byZ.operator)"

$byL = (J (Req -Path "$q711&operator=$([uri]::EscapeDataString('李会计'))" -Token $tok)).data
Check '按经手人「李会计」筛：1 笔 / 14 元，按方式只剩 CASH 一桶' (
    [int]$byL.rows -eq 1 -and [decimal]$byL.refundAmount -eq 14 -and @($byL.list).Count -eq 1 -and
    @($byL.byMethod).Count -eq 1 -and "$($byL.byMethod[0].method)" -eq 'CASH'
) "rows=$($byL.rows) amt=$($byL.refundAmount) methods=$(@($byL.byMethod).Count)"

$byN = (J (Req -Path "$q711&operator=__none__" -Token $tok)).data
Check '__none__ 只看没记操作人的单：1 笔 / 15 元，分桶唯一一桶 operator=null，operator 回显 __none__' (
    [int]$byN.rows -eq 1 -and [decimal]$byN.refundAmount -eq 15 -and @($byN.list).Count -eq 1 -and
    @($byN.byOperator).Count -eq 1 -and $null -eq $byN.byOperator[0].operator -and "$($byN.operator)" -eq '__none__'
) "rows=$($byN.rows) amt=$($byN.refundAmount) echo=$($byN.operator)"

$rX = Req -Path "$q711&operator=$([uri]::EscapeDataString('张三不存在'))" -Token $tok
$byX = (J $rX).data
Check '不存在的经手人：200 + 0 笔 + 空表（不 400，与「不存在的账期回 0 笔」同一个脾气）' (
    $rX.StatusCode -eq 200 -and [int]$byX.rows -eq 0 -and [decimal]$byX.refundAmount -eq 0 -and
    @($byX.list).Count -eq 0 -and @($byX.byOperator).Count -eq 0
) "HTTP $($rX.StatusCode) rows=$($byX.rows)"

$byP2 = (J (Req -Path "$q711&operator=$encZ&page=2&pageSize=2" -Token $tok)).data
Check '筛选与分页同时生效：第 2 页 1 条、hasMore=false、rows 仍 3（分页只裁 list）' (
    @($byP2.list).Count -eq 1 -and $byP2.hasMore -eq $false -and [int]$byP2.rows -eq 3 -and
    [decimal]$byP2.refundAmount -eq 36 -and "$($byP2.operator)" -eq '张护士'
) "n=$(@($byP2.list).Count) more=$($byP2.hasMore) rows=$($byP2.rows)"

$byBlank = (J (Req -Path "$q711&operator=$([uri]::EscapeDataString(' '))" -Token $tok)).data
Check 'operator 只有空白：当不筛（仍 5 笔），不回 400' ([int]$byBlank.rows -eq 5 -and "$($byBlank.operator)" -eq '') "rows=$($byBlank.rows)"

$ez = Req -Path "/api/v1/bills/refunds/export?period=$P711&operator=$encZ" -Token $tok
$csvZ = @(("$($ez.Content)" -split "\r?\n"))
$hdrIdxZ = [array]::IndexOf($csvZ, '退款单ID,账单号,账期,老人,档案号,院区,退款金额,方式,回单号,退款时间,操作人,原单应收,账单净收,累计已退,剩余多收,账单状态,备注')
$rowsZ = @($csvZ[($hdrIdxZ + 1)..($hdrIdxZ + [int]$byZ.rows)] | Where-Object { $_ -like '*smoke-v711-*' })
Check '导出跟随筛选：表头有一行「筛选：经手人,张护士」，明细 3 行、X-Report-Rows=3' (
    ($csvZ -contains '筛选：经手人,张护士') -and $rowsZ.Count -eq 3 -and
    "$($ez.Headers['X-Report-Rows'] -join '')" -eq '3'
) "rows=$($rowsZ.Count) hdr=$($ez.Headers['X-Report-Rows'] -join '')"

$ea = Req -Path "/api/v1/bills/refunds/export?period=$P711" -Token $tok
$csvA = @(("$($ea.Content)" -split "\r?\n"))
$hdrIdxA = [array]::IndexOf($csvA, '退款单ID,账单号,账期,老人,档案号,院区,退款金额,方式,回单号,退款时间,操作人,原单应收,账单净收,累计已退,剩余多收,账单状态,备注')
$rowsA = @($csvA[($hdrIdxA + 1)..($hdrIdxA + [int]$led711_all.rows)] | Where-Object { $_ -like '*smoke-v711-*' })
Check '不筛时导出不带「筛选：经手人」行、明细 5 行、X-Report-Rows=5' (
    @($csvA | Where-Object { $_ -like '筛选：经手人*' }).Count -eq 0 -and $rowsA.Count -eq 5 -and
    "$($ea.Headers['X-Report-Rows'] -join '')" -eq '5'
) "rows=$($rowsA.Count)"

$left711 = Mysql "delete from payments where voucher_key like 'smoke-v711-key-%' or voucher_key like 'REF:smoke-v711-%'; delete from fee_bills where bill_no like 'smoke-v711-%'; select count(*) from fee_bills where bill_no like 'smoke-v711-%'; select count(*) from payments where voucher_key like 'smoke-v711-key-%' or voucher_key like 'REF:smoke-v711-%';"
Check '筛选样本删干净（账单 0 行 / 收款与退款 0 行）' ($left711[-2] -eq '0' -and $left711[-1] -eq '0') "left=$($left711 -join '|')"
$led711_1 = (J (Req -Path $q711 -Token $tok)).data
Check '清场后台账回段前：rows、笔数、金额、桶数都退回去' (
    [int]$led711_1.rows -eq [int]$led711_0.rows -and [int]$led711_1.refundCount -eq [int]$led711_0.refundCount -and
    [decimal]$led711_1.refundAmount -eq [decimal]$led711_0.refundAmount -and
    @($led711_1.byOperator).Count -eq @($led711_0.byOperator).Count
) "rows=$($led711_1.rows) count=$($led711_1.refundCount) amt=$($led711_1.refundAmount)"

# --- v7.12 收款流水按经手人筛（GET /bills/payments 与 /payments/export 的 operator） ---
# 与退款台账（v7.11）同一套口径：筛选在范围判定之后、统计之前做——筛完的合计与分桶就是「这部分流水」的全量。
# byOperator 只算有效收款（与 byOrg／byMethod 同源），各桶相加必须等于 recordedAmount；__none__ = 没记操作人的单。
# 用独立账期 2026-08（2026-09／2026-10 已被 v7.11／v7.10 占），段前流水必须为 0，5 行（4 笔有效收款 + 1 笔退款）数得清。
$P712 = '2026-08'
$encZ = [uri]::EscapeDataString('张护士')
$q712 = "/api/v1/bills/payments?period=$P712"
$flow712_0 = (J (Req -Path $q712 -Token $tok)).data
Check '段前 2026-08 账期收款流水为空（下面按绝对数 5 行算）' ([int]$flow712_0.rows -eq 0) "rows=$($flow712_0.rows)"

$sqlV712 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
"(1,1469,'smoke-v712-A','2026-08','2026-08-01','2026-08-31','半失能',100.00,'ISSUED',now(),9931,0,now(),'smoke v712',now(),now()); " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,11.00,'CASH','smoke-v712-1','smoke-v712-key-1',now(),0,'张护士','RECORDED',null,null,'smoke v712 1',now(),now() from fee_bills where bill_no='smoke-v712-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,12.00,'TRANSFER','smoke-v712-2','smoke-v712-key-2',now(),0,'张护士','RECORDED',null,null,'smoke v712 2',now(),now() from fee_bills where bill_no='smoke-v712-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,13.00,'CASH','smoke-v712-3','smoke-v712-key-3',now(),0,'李会计','RECORDED',null,null,'smoke v712 3',now(),now() from fee_bills where bill_no='smoke-v712-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,15.00,'WECHAT','smoke-v712-4','smoke-v712-key-4',now(),0,'未记','RECORDED',null,null,'smoke v712 4',now(),now() from fee_bills where bill_no='smoke-v712-A'; " +
"insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-14.00,'CASH','smoke-v712-r1','REF:smoke-v712-r1',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v712 r1',now(),now() from fee_bills where bill_no='smoke-v712-A'; " +
"update payments set operator_name = null where voucher_key = 'smoke-v712-key-4'; " +
"select count(*) from fee_bills where bill_no like 'smoke-v712-%'; select count(*) from payments where voucher_key like 'smoke-v712-key-%' or voucher_key like 'REF:smoke-v712-%' or note like '多收退款：smoke v712%';"
$seed712 = Mysql $sqlV712
Check '造筛选样本：1 张 ISSUED 单 + 4 笔有效收款（张护士 11/12，李会计 13，未记 15）+ 1 笔退款 -14（张护士）' ($seed712[-2] -eq '1' -and $seed712[-1] -eq '5') "bills=$($seed712[-2]) pays=$($seed712[-1])"

$flow712_all = (J (Req -Path $q712 -Token $tok)).data
Check '不传 operator：5 行全在、已收 4 笔 51、退款 1 笔 14、净额 37、按经手人 3 桶且相加 = 已收' (
    [int]$flow712_all.rows -eq 5 -and [int]$flow712_all.recordedCount -eq 4 -and
    [decimal]$flow712_all.recordedAmount -eq 51 -and [int]$flow712_all.refundCount -eq 1 -and
    [decimal]$flow712_all.refundAmount -eq 14 -and [decimal]$flow712_all.receivedAmount -eq 37 -and
    @($flow712_all.byOperator).Count -eq 3 -and
    ([decimal]((@($flow712_all.byOperator) | Measure-Object -Property amount -Sum).Sum)) -eq [decimal]$flow712_all.recordedAmount -and
    "$($flow712_all.operator)" -eq ''
) "rows=$($flow712_all.rows) rec=$($flow712_all.recordedCount)/$($flow712_all.recordedAmount) refund=$($flow712_all.refundCount) net=$($flow712_all.receivedAmount) ops=$(@($flow712_all.byOperator).Count)"

$byZ12 = (J (Req -Path "$q712&operator=$encZ" -Token $tok)).data
Check '按经手人「张护士」筛：3 行（2 笔有效收款 23 + 1 笔退款 14）、净额 9、按经手人只剩一桶' (
    [int]$byZ12.rows -eq 3 -and [int]$byZ12.recordedCount -eq 2 -and
    [decimal]$byZ12.recordedAmount -eq 23 -and [int]$byZ12.refundCount -eq 1 -and
    [decimal]$byZ12.refundAmount -eq 14 -and [decimal]$byZ12.receivedAmount -eq 9 -and
    @($byZ12.byOperator).Count -eq 1 -and "$($byZ12.byOperator[0].operator)" -eq '张护士' -and
    [int]$byZ12.byOperator[0].count -eq 2 -and [decimal]$byZ12.byOperator[0].amount -eq 23 -and
    "$($byZ12.operator)" -eq '张护士'
) "rows=$($byZ12.rows) rec=$($byZ12.recordedAmount) net=$($byZ12.receivedAmount) ops=$(@($byZ12.byOperator).Count)"

$byL12 = (J (Req -Path "$q712&operator=$([uri]::EscapeDataString('李会计'))" -Token $tok)).data
Check '按经手人「李会计」筛：1 行 13 元，按方式只剩 CASH 一桶' (
    [int]$byL12.rows -eq 1 -and [decimal]$byL12.recordedAmount -eq 13 -and
    @($byL12.byMethod).Count -eq 1 -and "$($byL12.byMethod[0].method)" -eq 'CASH'
) "rows=$($byL12.rows) rec=$($byL12.recordedAmount)"

$byN12 = (J (Req -Path "$q712&operator=__none__" -Token $tok)).data
Check '__none__ 只看没记操作人的单：1 行 15 元，桶 operator=null，回显 __none__' (
    [int]$byN12.rows -eq 1 -and [decimal]$byN12.recordedAmount -eq 15 -and
    @($byN12.byOperator).Count -eq 1 -and $null -eq $byN12.byOperator[0].operator -and "$($byN12.operator)" -eq '__none__'
) "rows=$($byN12.rows) rec=$($byN12.recordedAmount)"

$rX12 = Req -Path "$q712&operator=$([uri]::EscapeDataString('张三不存在'))" -Token $tok
$byX12 = (J $rX12).data
Check '不存在的经手人：200 + 0 行 + 空表（不 400）' (
    $rX12.StatusCode -eq 200 -and [int]$byX12.rows -eq 0 -and
    [decimal]$byX12.recordedAmount -eq 0 -and @($byX12.list).Count -eq 0 -and @($byX12.byOperator).Count -eq 0
) "HTTP $($rX12.StatusCode) rows=$($byX12.rows)"

$byP12 = (J (Req -Path "$q712&operator=$encZ&page=2&pageSize=2" -Token $tok)).data
Check '筛选与分页同时生效：第 2 页 1 行、hasMore=false、rows 仍 3、合计仍 23（分页只裁 list）' (
    @($byP12.list).Count -eq 1 -and $byP12.hasMore -eq $false -and [int]$byP12.rows -eq 3 -and
    [decimal]$byP12.recordedAmount -eq 23 -and "$($byP12.operator)" -eq '张护士'
) "n=$(@($byP12.list).Count) more=$($byP12.hasMore) rows=$($byP12.rows)"

$byBlank12 = (J (Req -Path "$q712&operator=$([uri]::EscapeDataString(' '))" -Token $tok)).data
Check 'operator 只有空白：当不筛（仍 5 行）' ([int]$byBlank12.rows -eq 5 -and "$($byBlank12.operator)" -eq '') "rows=$($byBlank12.rows)"

$ez12 = Req -Path "/api/v1/bills/payments/export?period=$P712&operator=$encZ" -Token $tok
$csvZ12 = @(("$($ez12.Content)" -split "\r?\n"))
$hdrZ12 = [array]::IndexOf($csvZ12, '收款ID,账单号,老人,档案号,院区,金额,状态,方式,回单号,收款时间,操作人,冲回指向,备注')
$rowsZ12 = @($csvZ12[($hdrZ12 + 1)..($hdrZ12 + [int]$byZ12.rows)] | Where-Object { $_ -like '*smoke-v712-*' })
$opSec12 = [array]::IndexOf($csvZ12, '按经手人合计（只算有效收款）：')
$opLine12 = $csvZ12[$opSec12 + 1]
Check '导出跟随筛选：有「筛选：经手人,张护士」行、按经手人段只剩张护士 2 笔 23、明细 3 行、X-Report-Rows=3' (
    ($csvZ12 -contains '筛选：经手人,张护士') -and $opLine12 -like '张护士,2 笔 / 23.00 元*' -and
    $rowsZ12.Count -eq 3 -and "$($ez12.Headers['X-Report-Rows'] -join '')" -eq '3'
) "op=$($opLine12) rows=$($rowsZ12.Count)"

$ea12 = Req -Path "/api/v1/bills/payments/export?period=$P712" -Token $tok
$csvA12 = @(("$($ea12.Content)" -split "\r?\n"))
$hdrA12 = [array]::IndexOf($csvA12, '收款ID,账单号,老人,档案号,院区,金额,状态,方式,回单号,收款时间,操作人,冲回指向,备注')
$rowsA12 = @($csvA12[($hdrA12 + 1)..($hdrA12 + [int]$flow712_all.rows)] | Where-Object { $_ -like '*smoke-v712-*' })
$opSecA12 = [array]::IndexOf($csvA12, '按经手人合计（只算有效收款）：')
$opLinesA12 = @($csvA12[($opSecA12 + 1)..($opSecA12 + 3)])
Check '不筛时导出没有筛选行、按经手人段 3 行（张护士/李会计/未记录）、明细 5 行、X-Report-Rows=5' (
    @($csvA12 | Where-Object { $_ -like '筛选：经手人*' }).Count -eq 0 -and $opLinesA12.Count -eq 3 -and
    @($opLinesA12 | Where-Object { $_ -like '未记录（接口直调）,1 笔 / 15.00 元*' }).Count -eq 1 -and
    $rowsA12.Count -eq 5 -and "$($ea12.Headers['X-Report-Rows'] -join '')" -eq '5'
) "ops=$($opLinesA12.Count) rows=$($rowsA12.Count)"

$left712 = Mysql "delete from payments where voucher_key like 'smoke-v712-key-%' or voucher_key like 'REF:smoke-v712-%'; delete from fee_bills where bill_no like 'smoke-v712-%'; select count(*) from fee_bills where bill_no like 'smoke-v712-%'; select count(*) from payments where voucher_key like 'smoke-v712-key-%' or voucher_key like 'REF:smoke-v712-%' or note like '多收退款：smoke v712%';"
Check '筛选样本删干净（账单 0 行 / 收款与退款 0 行）' ($left712[-2] -eq '0' -and $left712[-1] -eq '0') "left=$($left712 -join '|')"
$flow712_1 = (J (Req -Path $q712 -Token $tok)).data
Check '清场后流水回段前：rows、已收笔数金额、净额都退回去' (
    [int]$flow712_1.rows -eq [int]$flow712_0.rows -and
    [int]$flow712_1.recordedCount -eq [int]$flow712_0.recordedCount -and
    [decimal]$flow712_1.recordedAmount -eq [decimal]$flow712_0.recordedAmount -and
    [decimal]$flow712_1.receivedAmount -eq [decimal]$flow712_0.receivedAmount
) "rows=$($flow712_1.rows) rec=$($flow712_1.recordedCount) net=$($flow712_1.receivedAmount)"

# --- v7.13 月度汇总按经手人（GET /bills/summary 的 byOperator + 导出「按经手人」段） ---
# 口径：与顶层 receivedAmount **同一批凭证**（status=RECORDED 且 reversal_of 为空，含退款负数单），
# 所以各行净额相加必须等于「已收」；refunded 是其中退出去的钱（正数）。冲回单（reversal_of 非空）不进。
# 用独立账期 2026-07（2026-08/09/10/12 已被上面几段占用），段前汇总必须为空，样本数得清。
$P713 = '2026-07'
$q713 = "/api/v1/bills/summary?period=$P713"
$sum713_0 = (J (Req -Path $q713 -Token $tok)).data
Check '段前 2026-07 汇总为空、byOperator 是空数组（字段在、不给 null）' (
    [int]$sum713_0.billCount -eq 0 -and [decimal]$sum713_0.amount -eq 0 -and
    $null -ne $sum713_0.PSObject.Properties['byOperator'] -and @($sum713_0.byOperator).Count -eq 0
) "bills=$($sum713_0.billCount) amt=$($sum713_0.amount) ops=$(@($sum713_0.byOperator).Count) has=$($null -ne $sum713_0.PSObject.Properties['byOperator'])"

$sqlV713 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
    "(1,1469,'smoke-v713-A','2026-07','2026-07-01','2026-07-31','半失能',100.00,'ISSUED',now(),9931,0,now(),'smoke v713',now(),now()); " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,11.00,'CASH','smoke-v713-1','smoke-v713-key-1',now(),0,'张护士','RECORDED',null,null,'smoke v713 1',now(),now() from fee_bills where bill_no='smoke-v713-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,12.00,'TRANSFER','smoke-v713-2','smoke-v713-key-2',now(),0,'张护士','RECORDED',null,null,'smoke v713 2',now(),now() from fee_bills where bill_no='smoke-v713-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,13.00,'CASH','smoke-v713-3','smoke-v713-key-3',now(),0,'李会计','RECORDED',null,null,'smoke v713 3',now(),now() from fee_bills where bill_no='smoke-v713-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,15.00,'WECHAT','smoke-v713-4','smoke-v713-key-4',now(),0,'未记','RECORDED',null,null,'smoke v713 4',now(),now() from fee_bills where bill_no='smoke-v713-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-14.00,'CASH','smoke-v713-r1','REF:smoke-v713-r1',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v713 r1',now(),now() from fee_bills where bill_no='smoke-v713-A'; " +
    "update payments set operator_name = null where voucher_key = 'smoke-v713-key-4'; " +
    "select count(*) from fee_bills where bill_no like 'smoke-v713-%'; select count(*) from payments where voucher_key like 'smoke-v713-key-%' or voucher_key like 'REF:smoke-v713-%' or note like '多收退款：smoke v713%';"
$seed713 = Mysql $sqlV713
Check '造样本：1 张 ISSUED 100 元 + 4 笔有效收款（张护士 11/12，李会计 13，未记 15）+ 1 笔退款 -14（张护士）' ($seed713[-2] -eq '1' -and $seed713[-1] -eq '5') "bills=$($seed713[-2]) pays=$($seed713[-1])"

$sum713_1 = (J (Req -Path $q713 -Token $tok)).data
$op713 = @($sum713_1.byOperator)
Check '汇总带 byOperator、3 桶（一个经手人一桶，没记操作人的也单独一桶）' (@($op713).Count -eq 3) "ops=$($op713 | ForEach-Object { $_.operator } )"
Check '顶层三个数照旧：应收 100、已收净额 37、未收 63' (
    [decimal]$sum713_1.amount -eq 100 -and [decimal]$sum713_1.receivedAmount -eq 37 -and
    [decimal]$sum713_1.outstandingAmount -eq 63
) "amt=$($sum713_1.amount) rec=$($sum713_1.receivedAmount) out=$($sum713_1.outstandingAmount)"

$opSum713 = [decimal]((@($op713) | Measure-Object -Property amount -Sum).Sum)
$refSum713 = [decimal]((@($op713) | Measure-Object -Property refunded -Sum).Sum)
Check '按经手人净额相加 = 顶层已收（同一批钱，不是另一套算法）' ($opSum713 -eq [decimal]$sum713_1.receivedAmount) "sum=$opSum713 top=$($sum713_1.receivedAmount)"
Check '按经手人退款相加 = 本月退款 14（refunded 是正数，不是负数）' ($refSum713 -eq 14) "sum=$refSum713"

$opZ713 = @($op713 | Where-Object { "$($_.operator)" -eq '张护士' })
Check '张护士：3 笔（收 11+12、退 1 笔）、净额 9、其中退款 14' (
    $opZ713.Count -eq 1 -and [int]$opZ713[0].payments -eq 3 -and
    [decimal]$opZ713[0].amount -eq 9 -and [decimal]$opZ713[0].refunded -eq 14
) "n=$($opZ713.Count) pays=$($opZ713[0].payments) amt=$($opZ713[0].amount) ref=$($opZ713[0].refunded)"

$opNull713 = @($op713 | Where-Object { $null -eq $_.operator })
Check '没记操作人单独一桶（operator=null、1 笔 15 元、排最后不冒充真人）' (
    $opNull713.Count -eq 1 -and [int]$opNull713[0].payments -eq 1 -and
    [decimal]$opNull713[0].amount -eq 15 -and
    [array]::IndexOf($op713, $opNull713[0]) -eq (@($op713).Count - 1)
) "n=$($opNull713.Count) idx=$([array]::IndexOf($op713, $opNull713[0])) total=$(@($op713).Count)"

$ex713 = Req -Path "/api/v1/bills/summary/export?period=$P713" -Token $tok
$csv713 = @(("$($ex713.Content)" -split "\r?\n"))
$opHdr713 = [array]::IndexOf($csv713, '段,经手人,凭证笔数,净额,其中退款')
$opRows713 = @($csv713[($opHdr713 + 1)..($opHdr713 + 3)])
Check '导出多一段「按经手人」：3 行、张护士 3 笔 9.00 退 14.00、未记录排最后' (
    $opHdr713 -ge 0 -and @($opRows713).Count -eq 3 -and
    ($csv713 -contains '按经手人,张护士,3,9.00,14.00') -and
    ($csv713 -contains '按经手人,未记录（接口直调）,1,15.00,0.00')
) "hdr=$($opHdr713) rows=$($opRows713 -join '|')"
Check '导出行数把按经手人段计入（X-Report-Rows = 合计1 + 院区1 + 护理档1 + 经手人3）' (
    "$($ex713.Headers['X-Report-Rows'] -join '')" -eq '6'
) "hdr=$($ex713.Headers['X-Report-Rows'] -join '')"

# 负向：冲回一笔收款（原单 REVERSED + 冲回单 reversal_of 非空）——两笔都不能进按经手人，
# 否则「收错了冲回」会在汇总里凭空多出一个人的钱。
$sqlV713b = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
    "(1,1469,'smoke-v713-B','2026-07','2026-07-01','2026-07-31','半失能',100.00,'ISSUED',now(),9932,0,now(),'smoke v713 B',now(),now()); " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,20.00,'CASH','smoke-v713-5','smoke-v713-key-5',now(),0,'王出纳','RECORDED',null,null,'smoke v713 5',now(),now() from fee_bills where bill_no='smoke-v713-B'; " +
    "update payments set status='REVERSED', reversed_at=now() where voucher_key='smoke-v713-key-5'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,bill_id,-20.00,'CASH','smoke-v713-c1','REV:smoke-v713-c1',now(),0,'王出纳','REVERSED',id,now(),'冲回：smoke v713 c1',now(),now() from payments where voucher_key='smoke-v713-key-5'; " +
    "select count(*) from fee_bills where bill_no like 'smoke-v713-%'; select count(*) from payments where voucher_key like 'smoke-v713-key-%' or voucher_key like 'REF:smoke-v713-%' or voucher_key like 'REV:smoke-v713-%' or note like '多收退款：smoke v713%' or note like '冲回：smoke v713%';"
$seed713b = Mysql $sqlV713b
Check '造冲回一对（原单 REVERSED + 冲回单 -20）：账单 2 张、付款凭证 7 条' ($seed713b[-2] -eq '2' -and $seed713b[-1] -eq '7') "raw=[$($seed713b -join '|')]"

$sum713_2 = (J (Req -Path $q713 -Token $tok)).data
$op713b = @($sum713_2.byOperator)
Check '冲回不进按经手人：仍 3 桶、王出纳不在里面' (
    @($op713b).Count -eq 3 -and @($op713b | Where-Object { "$($_.operator)" -eq '王出纳' }).Count -eq 0
) "ops=[$($op713b | ForEach-Object { $_.operator })]"
Check '冲回不改两个数：应收 200（多一张单）、已收仍 37（冲回不抵掉别人收的钱）' (
    [decimal]$sum713_2.amount -eq 200 -and [decimal]$sum713_2.receivedAmount -eq 37 -and
    ([decimal]((@($op713b) | Measure-Object -Property amount -Sum).Sum)) -eq 37
) "amt=$($sum713_2.amount) rec=$($sum713_2.receivedAmount) opsum=$((@($op713b) | Measure-Object -Property amount -Sum).Sum)"

$left713 = Mysql "delete from payments where voucher_key like 'smoke-v713-key-%' or voucher_key like 'REF:smoke-v713-%' or voucher_key like 'REV:smoke-v713-%' or note like '多收退款：smoke v713%' or note like '冲回：smoke v713%'; delete from fee_bills where bill_no like 'smoke-v713-%'; select count(*) from fee_bills where bill_no like 'smoke-v713-%'; select count(*) from payments where voucher_key like 'smoke-v713-%' or voucher_key like 'REF:smoke-v713-%' or voucher_key like 'REV:smoke-v713-%' or note like '多收退款：smoke v713%' or note like '冲回：smoke v713%';"
Check '样本删干净（账单 0 张 / 凭证 0 条）' ($left713[-2] -eq '0' -and $left713[-1] -eq '0') "left=$($left713 -join '|')"
$sum713_3 = (J (Req -Path $q713 -Token $tok)).data
Check '清场后汇总与按经手人回段前' (
    [int]$sum713_3.billCount -eq [int]$sum713_0.billCount -and
    [decimal]$sum713_3.amount -eq [decimal]$sum713_0.amount -and
    @($sum713_3.byOperator).Count -eq 0
) "bills=$($sum713_3.billCount) amt=$($sum713_3.amount) ops=$(@($sum713_3.byOperator).Count)"

# --- v7.14 月度汇总按经手人筛（GET /bills/summary 与 /summary/export 的 operator） ---
# 口径：筛完再统计——只有该人名下的有效凭证进「已收」以及按院区/护理档的 received（各处相加仍 = 顶层已收）；
# 但**筛人只收窄收款、不收窄账单**：应收、账单张数、老人数仍是范围内全部（账单不认人，钱才认人）。
# 独立账期 2027-01（2026-07/08/09/10/12 已被上面几段占用）。
$P714 = '2027-01'
$q714 = "/api/v1/bills/summary?period=$P714"
$sum714_0 = (J (Req -Path $q714 -Token $tok)).data
Check '段前 2027-01 汇总为空、operator 回显 null（没筛就不冒充筛过）' (
    [int]$sum714_0.billCount -eq 0 -and [decimal]$sum714_0.amount -eq 0 -and
    $null -eq $sum714_0.operator -and @($sum714_0.byOperator).Count -eq 0
) "bills=$($sum714_0.billCount) op=$($sum714_0.operator) ops=$(@($sum714_0.byOperator).Count)"

$sqlV714 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
    "(1,1469,'smoke-v714-A','2027-01','2027-01-01','2027-01-30','半失能',100.00,'ISSUED',now(),9931,0,now(),'smoke v714',now(),now()); " +
    "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
    "(1,1469,'smoke-v714-B','2027-01','2027-01-01','2027-01-30','半失能',100.00,'ISSUED',now(),9932,0,now(),'smoke v714 B',now(),now()); " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,11.00,'CASH','smoke-v714-1','smoke-v714-key-1',now(),0,'张护士','RECORDED',null,null,'smoke v714 1',now(),now() from fee_bills where bill_no='smoke-v714-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,12.00,'TRANSFER','smoke-v714-2','smoke-v714-key-2',now(),0,'张护士','RECORDED',null,null,'smoke v714 2',now(),now() from fee_bills where bill_no='smoke-v714-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,13.00,'CASH','smoke-v714-3','smoke-v714-key-3',now(),0,'李会计','RECORDED',null,null,'smoke v714 3',now(),now() from fee_bills where bill_no='smoke-v714-B'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,15.00,'WECHAT','smoke-v714-4','smoke-v714-key-4',now(),0,'未记','RECORDED',null,null,'smoke v714 4',now(),now() from fee_bills where bill_no='smoke-v714-B'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,-14.00,'CASH','smoke-v714-r1','REF:smoke-v714-r1',now(),0,'张护士','RECORDED',null,null,'多收退款：smoke v714 r1',now(),now() from fee_bills where bill_no='smoke-v714-A'; " +
    "update payments set operator_name = null where voucher_key = 'smoke-v714-key-4'; " +
    "select count(*) from fee_bills where bill_no like 'smoke-v714-%'; select count(*) from payments where voucher_key like 'smoke-v714-key-%' or voucher_key like 'REF:smoke-v714-%' or note like '多收退款：smoke v714%';"
$seed714 = Mysql $sqlV714
Check '造样本：2 张 ISSUED 各 100（version 9931/9932）+ 4 笔有效收款 + 1 笔退款 -14' ($seed714[-2] -eq '2' -and $seed714[-1] -eq '5') "bills=$($seed714[-2]) pays=$($seed714[-1])"

$sum714_1 = (J (Req -Path $q714 -Token $tok)).data
Check '不筛：应收 200、已收 37、三桶、operator 仍 null' (
    [decimal]$sum714_1.amount -eq 200 -and [decimal]$sum714_1.receivedAmount -eq 37 -and
    @($sum714_1.byOperator).Count -eq 3 -and $null -eq $sum714_1.operator
) "amt=$($sum714_1.amount) rec=$($sum714_1.receivedAmount) ops=$(@($sum714_1.byOperator).Count)"

$encZ14 = [uri]::EscapeDataString('张护士')
$sumZ714 = (J (Req -Path "$q714&operator=$encZ14" -Token $tok)).data
Check '筛张护士：已收 9（11+12−14）、应收仍 200、未收 191、回显 operator=张护士' (
    [decimal]$sumZ714.amount -eq 200 -and [decimal]$sumZ714.receivedAmount -eq 9 -and
    [decimal]$sumZ714.outstandingAmount -eq 191 -and "$($sumZ714.operator)" -eq '张护士'
) "amt=$($sumZ714.amount) rec=$($sumZ714.receivedAmount) out=$($sumZ714.outstandingAmount) op=$($sumZ714.operator)"

$opZ714 = @($sumZ714.byOperator)
Check '筛后按经手人只剩一桶：张护士 3 笔 9 / 退 14' (
    $opZ714.Count -eq 1 -and [int]$opZ714[0].payments -eq 3 -and
    [decimal]$opZ714[0].amount -eq 9 -and [decimal]$opZ714[0].refunded -eq 14
) "n=$($opZ714.Count) pays=$($opZ714[0].payments) amt=$($opZ714[0].amount)"

$zOrg714 = [decimal]((@($sumZ714.byOrg) | Measure-Object -Property received -Sum).Sum)
$zLvl714 = [decimal]((@($sumZ714.byCareLevel) | Measure-Object -Property received -Sum).Sum)
Check '筛后按院区/护理档的已收相加也 = 9（分组合计跟着筛，不给人自己猜）' (
    $zOrg714 -eq 9 -and $zLvl714 -eq 9
) "org=$($zOrg714) lvl=$($zLvl714)"

Check '筛后账单张数与应收不收窄（仍是 2 张、应收 200）' (
    [int]$sumZ714.billCount -eq 2 -and [decimal]$sumZ714.amount -eq 200
) "bills=$($sumZ714.billCount) amt=$($sumZ714.amount)"

$sumL714 = (J (Req -Path "$q714&operator=$([uri]::EscapeDataString('李会计'))" -Token $tok)).data
Check '筛李会计：已收 13、单桶 1 笔' (
    [decimal]$sumL714.receivedAmount -eq 13 -and @($sumL714.byOperator).Count -eq 1 -and
    [int]$sumL714.byOperator[0].payments -eq 1
) "rec=$($sumL714.receivedAmount) n=$(@($sumL714.byOperator).Count)"

$sumN714 = (J (Req -Path "$q714&operator=__none__" -Token $tok)).data
Check '筛 __none__：已收 15、operator 原样回 __none__、桶里 operator=null' (
    [decimal]$sumN714.receivedAmount -eq 15 -and "$($sumN714.operator)" -eq '__none__' -and
    @($sumN714.byOperator).Count -eq 1 -and $null -eq $sumN714.byOperator[0].operator
) "rec=$($sumN714.receivedAmount) op=$($sumN714.operator) n=$(@($sumN714.byOperator).Count)"

$rX714 = Req -Path "$q714&operator=$([uri]::EscapeDataString('不存在的人'))" -Token $tok
$sumX714 = (J $rX714).data
Check '不存在的名字：200、已收 0、byOperator 空、应收仍是 200' (
    $rX714.StatusCode -eq 200 -and [decimal]$sumX714.receivedAmount -eq 0 -and
    @($sumX714.byOperator).Count -eq 0 -and [decimal]$sumX714.amount -eq 200
) "HTTP $($rX714.StatusCode) rec=$($sumX714.receivedAmount) n=$(@($sumX714.byOperator).Count)"

$sumB714 = (J (Req -Path "$q714&operator=$([uri]::EscapeDataString(' '))" -Token $tok)).data
Check 'operator 只有空白：当不筛（已收 37、3 桶、回显 null）' (
    [decimal]$sumB714.receivedAmount -eq 37 -and @($sumB714.byOperator).Count -eq 3 -and $null -eq $sumB714.operator
) "rec=$($sumB714.receivedAmount) n=$(@($sumB714.byOperator).Count)"

$exZ714 = Req -Path "/api/v1/bills/summary/export?period=$P714&operator=$encZ14" -Token $tok
$csvZ714 = @(("$($exZ714.Content)" -split "\r?\n"))
$opHdrZ714 = [array]::IndexOf($csvZ714, '段,经手人,凭证笔数,净额,其中退款')
Check '导出跟随筛选：有「筛选：经手人,张护士」、按经手人段 1 行、X-Report-Rows=4' (
    ($csvZ714 -contains '筛选：经手人,张护士') -and $opHdrZ714 -ge 0 -and
    ($csvZ714 -contains '按经手人,张护士,3,9.00,14.00') -and
    "$($exZ714.Headers['X-Report-Rows'] -join '')" -eq '4'
) "hdr=$($opHdrZ714) rows=$($exZ714.Headers['X-Report-Rows'] -join '')"

$exA714 = Req -Path "/api/v1/bills/summary/export?period=$P714" -Token $tok
$csvA714 = @(("$($exA714.Content)" -split "\r?\n"))
$opHdrA714 = [array]::IndexOf($csvA714, '段,经手人,凭证笔数,净额,其中退款')
$opRowsA714 = @($csvA714[($opHdrA714 + 1)..($opHdrA714 + 3)])
Check '不筛时导出没有筛选行、按经手人段 3 行、X-Report-Rows=6' (
    @($csvA714 | Where-Object { $_ -like '筛选：经手人*' }).Count -eq 0 -and
    @($opRowsA714).Count -eq 3 -and
    "$($exA714.Headers['X-Report-Rows'] -join '')" -eq '6'
) "ops=$($opRowsA714.Count) rows=$($exA714.Headers['X-Report-Rows'] -join '')"

# 负向：冲回一笔收款（原单 REVERSED + 冲回单 reversal_of 非空）——筛这个人必须 0 笔 0 元
$sqlV714b = "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,20.00,'CASH','smoke-v714-5','smoke-v714-key-5',now(),0,'王出纳','RECORDED',null,null,'smoke v714 5',now(),now() from fee_bills where bill_no='smoke-v714-B'; " +
    "update payments set status='REVERSED', reversed_at=now() where voucher_key='smoke-v714-key-5'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,bill_id,-20.00,'CASH','smoke-v714-c1','REV:smoke-v714-c1',now(),0,'王出纳','REVERSED',id,now(),'冲回：smoke v714 c1',now(),now() from payments where voucher_key='smoke-v714-key-5'; " +
    "select count(*) from payments where voucher_key like 'smoke-v714-key-%' or voucher_key like 'REF:smoke-v714-%' or voucher_key like 'REV:smoke-v714-%' or note like '多收退款：smoke v714%' or note like '冲回：smoke v714%';"
$seed714b = Mysql $sqlV714b
Check '造冲回一对（原单 REVERSED + 冲回单 -20）：凭证 7 条' ($seed714b[-1] -eq '7') "pays=$($seed714b[-1])"

$sumW714 = (J (Req -Path "$q714&operator=$([uri]::EscapeDataString('王出纳'))" -Token $tok)).data
Check '筛王出纳（收错了又冲回）：已收 0、byOperator 空——冲回两条都不进' (
    [decimal]$sumW714.receivedAmount -eq 0 -and @($sumW714.byOperator).Count -eq 0
) "rec=$($sumW714.receivedAmount) n=$(@($sumW714.byOperator).Count)"

$sum714_2 = (J (Req -Path $q714 -Token $tok)).data
Check '冲回不改不筛的数：应收 200、已收 37、仍 3 桶' (
    [decimal]$sum714_2.amount -eq 200 -and [decimal]$sum714_2.receivedAmount -eq 37 -and
    @($sum714_2.byOperator).Count -eq 3
) "amt=$($sum714_2.amount) rec=$($sum714_2.receivedAmount) ops=$(@($sum714_2.byOperator).Count)"

$left714 = Mysql "delete from payments where voucher_key like 'smoke-v714-key-%' or voucher_key like 'REF:smoke-v714-%' or voucher_key like 'REV:smoke-v714-%' or note like '多收退款：smoke v714%' or note like '冲回：smoke v714%'; delete from fee_bills where bill_no like 'smoke-v714-%'; select count(*) from fee_bills where bill_no like 'smoke-v714-%'; select count(*) from payments where voucher_key like 'smoke-v714-%' or voucher_key like 'REF:smoke-v714-%' or voucher_key like 'REV:smoke-v714-%' or note like '多收退款：smoke v714%' or note like '冲回：smoke v714%';"
Check '筛选样本删干净（账单 0 张 / 凭证 0 条）' ($left714[-2] -eq '0' -and $left714[-1] -eq '0') "left=$($left714 -join '|')"
$sum714_3 = (J (Req -Path $q714 -Token $tok)).data
Check '清场后汇总回段前（空、operator 回 null、byOperator 空）' (
    [int]$sum714_3.billCount -eq [int]$sum714_0.billCount -and
    [decimal]$sum714_3.amount -eq [decimal]$sum714_0.amount -and
    @($sum714_3.byOperator).Count -eq 0 -and $null -eq $sum714_3.operator
) "bills=$($sum714_3.billCount) amt=$($sum714_3.amount) ops=$(@($sum714_3.byOperator).Count)"

# --- v7.15 月度汇总按院区筛（GET /bills/summary 与 /summary/export 的 orgId） ---
# 口径与筛人**相反**：院区是账上的属性（org_id 优先、为空按床位推导），所以筛院区是「账和钱一起收窄」——
# 应收/张数/老人数/已收/各分组都只剩这个院区那一份，未收 = 该院区应收 − 该院区已收。
# 两层可叠加（叠加时按经手人那段只算该院区凭证）。独立账期 2027-02（2027-01 是 v7.14 的，2026-* 被上面几段占着）。
$P715 = '2027-02'
$q715 = "/api/v1/bills/summary?period=$P715"
$sum715_0 = (J (Req -Path $q715 -Token $tok)).data
Check '段前 2027-02 汇总为空、orgId/orgName 回显 null（没筛就不冒充筛过）' (
    [int]$sum715_0.billCount -eq 0 -and [decimal]$sum715_0.amount -eq 0 -and
    $null -eq $sum715_0.orgId -and $null -eq $sum715_0.orgName
) "bills=$($sum715_0.billCount) org=$($sum715_0.orgId)/$($sum715_0.orgName)"

$sqlV715 = "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
    "(1,1469,'smoke-v715-A','2027-02','2027-02-01','2027-02-28','半失能',100.00,'ISSUED',now(),9941,0,now(),'smoke v715 A',now(),now()); " +
    "insert into fee_bills (tenant_id,elder_id,bill_no,period,period_start,period_end,care_level,amount,status,issued_at,version,generated_by,generated_at,note,created_at,updated_at) values " +
    "(1,31,'smoke-v715-B','2027-02','2027-02-01','2027-02-28','半失能',100.00,'ISSUED',now(),9942,0,now(),'smoke v715 B',now(),now()); " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,60.00,'CASH','smoke-v715-1','smoke-v715-key-1',now(),0,'张护士','RECORDED',null,null,'smoke v715 1',now(),now() from fee_bills where bill_no='smoke-v715-A'; " +
    "insert into payments (tenant_id,bill_id,amount,method,voucher_no,voucher_key,paid_at,operator_id,operator_name,status,reversal_of,reversed_at,note,created_at,updated_at) select 1,id,40.00,'CASH','smoke-v715-2','smoke-v715-key-2',now(),0,'张护士','RECORDED',null,null,'smoke v715 2',now(),now() from fee_bills where bill_no='smoke-v715-B'; " +
    "select count(*) from fee_bills where bill_no like 'smoke-v715-%'; select count(*) from payments where voucher_key like 'smoke-v715-key-%';"
$seed715 = Mysql $sqlV715
Check '造样本：两院区各 1 张 ISSUED 100（version 9941/9942）+ 每张 1 笔收款（张护士 60 / 40）' ($seed715[-2] -eq '2' -and $seed715[-1] -eq '2') "bills=$($seed715[-2]) pays=$($seed715[-1])"

$sum715_1 = (J (Req -Path $q715 -Token $tok)).data
Check '不筛：应收 200、已收 100、2 张单、2 位老人、按院区两行、orgId 仍 null' (
    [decimal]$sum715_1.amount -eq 200 -and [decimal]$sum715_1.receivedAmount -eq 100 -and
    [int]$sum715_1.billCount -eq 2 -and [int]$sum715_1.elderCount -eq 2 -and
    @($sum715_1.byOrg).Count -eq 2 -and $null -eq $sum715_1.orgId
) "amt=$($sum715_1.amount) rec=$($sum715_1.receivedAmount) bills=$($sum715_1.billCount) elders=$($sum715_1.elderCount) orgs=$(@($sum715_1.byOrg).Count)"

$sum715_2 = (J (Req -Path "$q715&orgId=1" -Token $tok)).data
Check '筛 orgId=1：应收 100、已收 60、未收 40、1 张单、1 位老人、回显 orgId=1 与院区名' (
    [decimal]$sum715_2.amount -eq 100 -and [decimal]$sum715_2.receivedAmount -eq 60 -and
    [decimal]$sum715_2.outstandingAmount -eq 40 -and [int]$sum715_2.billCount -eq 1 -and
    [int]$sum715_2.elderCount -eq 1 -and [int]$sum715_2.orgId -eq 1 -and
    "$($sum715_2.orgName)" -eq '示范养老机构'
) "amt=$($sum715_2.amount) rec=$($sum715_2.receivedAmount) out=$($sum715_2.outstandingAmount) bills=$($sum715_2.billCount) org=$($sum715_2.orgId)/$($sum715_2.orgName)"

$o715_2 = @($sum715_2.byOrg)
$c715_2 = [decimal]((@($sum715_2.byCareLevel) | Measure-Object -Property received -Sum).Sum)
$p715_2 = [decimal]((@($sum715_2.byOperator) | Measure-Object -Property amount -Sum).Sum)
Check '筛院区后按院区只剩一行、按护理档/按经手人的已收也收窄到 60（分组合计跟着筛）' (
    $o715_2.Count -eq 1 -and [int]$o715_2[0].orgId -eq 1 -and
    [decimal]$o715_2[0].received -eq 60 -and $c715_2 -eq 60 -and $p715_2 -eq 60
) "orgs=$($o715_2.Count) orgRecv=$($o715_2[0].received) lvl=$($c715_2) op=$($p715_2)"

$sum715_3 = (J (Req -Path "$q715&orgId=4" -Token $tok)).data
Check '筛 orgId=4：拿的是另一院区那一份（应收 100、已收 40）而不是全院区的 100' (
    [decimal]$sum715_3.amount -eq 100 -and [decimal]$sum715_3.receivedAmount -eq 40 -and
    [int]$sum715_3.orgId -eq 4 -and "$($sum715_3.orgName)" -eq '示范养老机构-二院区'
) "amt=$($sum715_3.amount) rec=$($sum715_3.receivedAmount) org=$($sum715_3.orgId)/$($sum715_3.orgName)"

$r715X = Req -Path "$q715&orgId=999999" -Token $tok
$sum715_X = (J $r715X).data
Check '不存在的院区：200 + 整表 0 行 + 回显仍是 999999 与「院区 #999999」（不因没数据变 null）' (
    $r715X.StatusCode -eq 200 -and [decimal]$sum715_X.amount -eq 0 -and
    [int]$sum715_X.billCount -eq 0 -and @($sum715_X.byOrg).Count -eq 0 -and
    [int]$sum715_X.orgId -eq 999999 -and "$($sum715_X.orgName)" -eq '院区 #999999'
) "HTTP $($r715X.StatusCode) amt=$($sum715_X.amount) bills=$($sum715_X.billCount) org=$($sum715_X.orgId)/$($sum715_X.orgName)"

$encZ15 = [uri]::EscapeDataString('张护士')
$sum715_4 = (J (Req -Path "$q715&orgId=1&operator=$encZ15" -Token $tok)).data
Check '两层叠加（orgId=1 + 张护士）：已收 60、应收仍 100、未收 40（筛人不收窄账，筛院区收窄账）' (
    [decimal]$sum715_4.amount -eq 100 -and [decimal]$sum715_4.receivedAmount -eq 60 -and
    [decimal]$sum715_4.outstandingAmount -eq 40 -and [int]$sum715_4.orgId -eq 1 -and
    "$($sum715_4.operator)" -eq '张护士'
) "amt=$($sum715_4.amount) rec=$($sum715_4.receivedAmount) out=$($sum715_4.outstandingAmount) org=$($sum715_4.orgId) op=$($sum715_4.operator)"

$sum715_5 = (J (Req -Path "$q715&orgId=4&operator=$encZ15" -Token $tok)).data
Check '叠加时按经手人只算该院区凭证：orgId=4 下张护士只剩 40（同一人两个院区都有钱）' (
    [decimal]$sum715_5.receivedAmount -eq 40 -and
    @($sum715_5.byOperator).Count -eq 1 -and [decimal]$sum715_5.byOperator[0].amount -eq 40
) "rec=$($sum715_5.receivedAmount) n=$(@($sum715_5.byOperator).Count) amt=$($sum715_5.byOperator[0].amount)"

$ex715 = Req -Path "/api/v1/bills/summary/export?period=$P715&orgId=1" -Token $tok
$csv715 = @([string]($ex715.Content) -split [char]10)
Check '导出跟随院区筛：有「筛选：院区,1 示范养老机构」、明细 4 行、X-Report-Rows=4' (
    ($csv715 -contains '筛选：院区,1 示范养老机构') -and
    "$($ex715.Headers['X-Report-Rows'] -join '')" -eq '4'
) "hdr=$($csv715 -contains '筛选：院区,1 示范养老机构') rows=$($ex715.Headers['X-Report-Rows'] -join '')"

$exA715 = Req -Path "/api/v1/bills/summary/export?period=$P715" -Token $tok
$csvA715 = @([string]($exA715.Content) -split [char]10)
$hdrA715 = @($csvA715 | Where-Object { $_ -like '筛选：院区*' }).Count
Check '不筛时导出没有院区筛选行、明细 5 行、X-Report-Rows=5（合计+2 院区+1 护理档+1 经手人）' (
    $hdrA715 -eq 0 -and
    "$($exA715.Headers['X-Report-Rows'] -join '')" -eq '5'
) "hdrs=$($hdrA715) rows=$($exA715.Headers['X-Report-Rows'] -join '')"

$left715 = Mysql "delete from payments where voucher_key like 'smoke-v715-key-%'; delete from fee_bills where bill_no like 'smoke-v715-%'; select count(*) from fee_bills where bill_no like 'smoke-v715-%'; select count(*) from payments where voucher_key like 'smoke-v715-key-%';"
Check '院区筛样本删干净（账单 0 张 / 凭证 0 条）' ($left715[-2] -eq '0' -and $left715[-1] -eq '0') "left=$($left715 -join '|')"

$sum715_6 = (J (Req -Path $q715 -Token $tok)).data
Check '清场后汇总回段前（空、orgId/orgName 回 null、按院区为空）' (
    [int]$sum715_6.billCount -eq [int]$sum715_0.billCount -and
    [decimal]$sum715_6.amount -eq [decimal]$sum715_0.amount -and
    @($sum715_6.byOrg).Count -eq 0 -and $null -eq $sum715_6.orgId -and $null -eq $sum715_6.orgName
) "bills=$($sum715_6.billCount) amt=$($sum715_6.amount) orgs=$(@($sum715_6.byOrg).Count)"

# --- 权限点 ---
$r = Req -Path "/api/v1/elders/$idA/bills" -Token $tokStaff
Check 't1staff（无 data.elder.manage）看账单 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$PERIOD" -Token $tokStaff
Check 't1staff 生成账单 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path "/api/v1/elders/$idB/bills/$billBId/issue" -Token $tokStaff
Check 't1staff 出账 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- v7.17：三路并发冲回同一笔收款（F13：锁账单行后必须重读原收款再校验） ---
# 修前：锁前那次校验两个请求都会通过，然后各自看到 RECORDED、各插一条负数单 → 一笔钱被冲两次。
# 修后：后到的请求在锁上等前一个提交，拿到锁后重读看到 REVERSED → 400。
# 判据「恰好一路 200、其余 400」+「reversal_of = 原收款 的负数单恰好 1 条」：即使三路没真撞上（串行退化成 1 成功 2 个 400），
# 这条也照样成立，不会变成假红；真撞上时修前会出 2 条以上负数单，这条就红。
$P717 = '2026-05'
$g717 = J (Req -Method POST -Path "/api/v1/elders/$idA/bills/generate?period=$P717" -Token $tok)
$bill717 = [long]$g717.data.bill.id
$null = Req -Method POST -Path "/api/v1/elders/$idA/bills/$bill717/issue" -Token $tok
$pay717 = J (Req -Method POST -Path "/api/v1/elders/$idA/bills/$bill717/payments" -Token $tok -Body @{ amount = 1000; method = 'CASH' })
$payId717 = [long]$pay717.data.payment.id
$rev717 = "/api/v1/elders/$idA/bills/$bill717/payments/$payId717/reverse?reason=race"
$codes717 = @(1..3 | ForEach-Object -Parallel {
    $u = $using:BaseUrl
    $t = $using:tok
    $path = $using:rev717
    try {
        $r = Invoke-WebRequest -Method POST -Uri "$u$path" -Headers @{ Authorization = "Bearer $t" } -SkipHttpErrorCheck
        [int]$r.StatusCode
    } catch { -1 }
} -ThrottleLimit 3)
$ok717 = @($codes717 | Where-Object { $_ -eq 200 }).Count
$odd717 = @($codes717 | Where-Object { $_ -ne 200 -and $_ -ne 400 }).Count
Check '三路并发冲回同一笔收款：恰好一路 200、其余 400，没有 500／-1' `
    ($ok717 -eq 1 -and $odd717 -eq 0) `
    "codes=$($codes717 -join ',') ok=$ok717 odd=$odd717"
$neg717 = [string]((Mysql "select count(*) from payments where bill_id = $bill717 and reversal_of = $payId717") | Select-Object -Last 1)
Check '并发之后「reversal_of = 原收款」的负数单恰好 1 条（一笔钱没被冲两次）' ([int]$neg717 -eq 1) "neg=$neg717"
$revB717 = J (Req -Method POST -Path "/api/v1/elders/$idA/bills/$bill717/reverse?reason=race-clean" -Token $tok)
Check '并发样本账单随后可正常冲正（收款已冲回 → 先冲钱再冲账走通）' `
    ($revB717.data.original.status -eq 'CANCELLED') "status=$($revB717.data.original.status)"

# --- 收尾：删档（账单是流水，只能从库里清演示数据） ---
foreach ($e in @($idA, $idB, $idE)) {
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
        & $docker exec -e MYSQL_PWD=root kangyang-mysql mysql -uroot --default-character-set=utf8mb4 -D kangyang_poc -e "delete from payments where bill_id in (select id from fee_bills where elder_id in ($idA,$idB,$idC,$idD,$idE)); delete from bill_items where bill_id in (select id from fee_bills where elder_id in ($idA,$idB,$idC,$idD,$idE)); delete from fee_bills where elder_id in ($idA,$idB,$idC,$idD,$idE);" *> $null
        Write-Host "已清理演示账单与收款（elder_id $idA/$idB/$idC/$idD/$idE）" -ForegroundColor DarkGray
        # v5.69：DELETE /beds 走软删（deleted_at 置值、行留在表里）。断言「未软删的 RB- 床位为 0」，
        # 免得下次有人看到库里还有一堆 RB- 行就误判成脚本没清理。
        $alive = (& $docker exec -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N -B -D kangyang_poc -e "select count(*) from beds where bed_no like 'RB-%' and deleted_at is null" 2>&1 | Out-String).Trim()
        Check 'RB-* 演示床位已全部软删（未软删 0 张）' ($alive -match '^\d+$' -and [int]$alive -eq 0) "alive=$alive"
    } catch {
        Write-Host "演示账单未能自动清理（藏着不影响其他组）：elder_id $idA/$idB/$idC/$idD/$idE" -ForegroundColor Yellow
    }
} else {
    Write-Host "未找到 docker，演示账单需手工清：elder_id $idA/$idB/$idC/$idD/$idE" -ForegroundColor Yellow
}

$script:rows | Format-Table -AutoSize
if ($script:rows.Where({ $_.结果 -eq 'FAIL' }).Count -gt 0) {
    Write-Host '有 FAIL 用例。' -ForegroundColor Red
    exit 1
}
Write-Host "全部通过（$($script:rows.Count) 条）。" -ForegroundColor Green
