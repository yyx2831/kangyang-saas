#!/usr/bin/env pwsh
# L1b 照护执行组端到端冒烟。前置：dev-up 跑过（含 seed_l1b_perms）、应用在 $BaseUrl。
# v5.26 追加 4 条：mine=true（只看我名下）的列表/导出/互斥校验。
# v5.27 追加 7 条：交接班小结（/care-tasks/handover，按时段聚合，不新增表）的口径自洽与 mine 复用。
# v5.28 追加 6 条：交接班的第二个维度 groupBy=org（按院区摊开）+ 非法 groupBy 400。
# v5.30 追加 2 条：显式 slot + mine 矩阵合围、groupBy 空串归一为 slot。
# v5.31 追加 5 条：交接班第三个维度 groupBy=team（班组挂 users.team_name），行合计恒等 + 两行兜底桶 + 三维交叉 + mine + T2 不串租户。
# v5.29 追加 4 条：默认维度回显与显式 slot 等价、坏日期 400（不再 500）、T2 租户按院区不串租户、院区名与目录一致。
# 覆盖 4 张表：照护计划 / 照护任务 / 护理记录 / 附件；重点验证「任务完成自动落记录、记录只增不改」。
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
function CsvDataRows([string]$text) {
    @((($text.TrimStart([char]0xFEFF) -split "`r?`n")) | Where-Object { $_ -ne '' -and -not $_.StartsWith('#') })
}

function Login([string]$tenantCode, [string]$user, [string]$pwd = $Password) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $tenantCode; username = $user; password = $pwd }
    J $r
}

$today = Get-Date -Format 'yyyy-MM-dd'
$rand = Get-Random -Maximum 99999
$elderNo = "CARE-$rand"

# --- 登录与权限点 ---
$admin = Login 'DEMO' 'admin'
$tok = $admin.data.token
$have = @($admin.data.perms)
Check 'admin 登录且含 data.care.manage' ($have -contains 'data.care.manage') "perms=$($have -join ',')"

$staff = Login 'DEMO' 't1staff'
$r = Req -Path '/api/v1/care-tasks' -Token $staff.data.token
Check 't1staff 访问 /care-tasks → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 建档（计划/任务的载体）---
$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderNo = $elderNo; name = '照护冒烟老人'; gender = 'FEMALE'; birthDate = '1942-02-02'; careLevel = '失能'
}
$elderId = (J $r).data.id
Check '建档成功（照护载体）' ($r.StatusCode -eq 200 -and $elderId -gt 0) "elderId=$elderId"

# --- 照护计划 ---
$r = Req -Method POST -Path '/api/v1/care-plans' -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = $elderId; careLevel = '失能'; effectiveFrom = $today
    items = @(
        @{ name = '助浴'; frequency = '每日1次' },
        @{ name = '测量血压'; frequency = '每日2次' },
        @{ name = '翻身拍背'; frequency = '每2小时' }
    )
}
$j = J $r
$planId = $j.data.id
$planNo = $j.data.planNo
Check 'POST 计划（items JSON 数组）' ($r.StatusCode -eq 200 -and $planId -gt 0) "planId=$planId planNo=$planNo status=$($j.data.status)"
Check '计划号自动生成（CP- 前缀）' ($planNo -like 'CP-*') "planNo=$planNo"
Check '计划默认 ACTIVE' ($j.data.status -eq 'ACTIVE') "status=$($j.data.status)"

$r = Req -Method POST -Path '/api/v1/care-plans' -Token $tok -Body @{
    elderId = $elderId; effectiveFrom = $today; items = @{ name = '不是数组' }
}
Check 'items 不是数组 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path '/api/v1/care-plans' -Token $tok -Body @{
    elderId = $elderId; effectiveFrom = $today; effectiveTo = '2020-01-01'
}
Check 'effectiveTo 早于 effectiveFrom → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path '/api/v1/care-plans' -Token $tok -Body @{ effectiveFrom = $today }
Check '缺 elderId → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method PATCH -Path "/api/v1/care-plans/$planId" -Token $tok -Body @{ careLevel = '特级'; effectiveTo = '2027-12-31' }
$j = J $r
Check 'PATCH 计划护理等级与截止日' ($r.StatusCode -eq 200 -and $j.data.careLevel -eq '特级' -and $j.data.effectiveTo -eq '2027-12-31') "careLevel=$($j.data.careLevel) to=$($j.data.effectiveTo)"

$r = Req -Path "/api/v1/care-plans?elderId=$elderId" -Token $tok
Check 'GET 计划列表按 elderId 过滤' ($r.StatusCode -eq 200 -and (J $r).data.total -eq 1) "total=$((J $r).data.total)"

# --- 照护任务 ---
$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tok -Body @{
    planId = $planId; elderId = $elderId; shiftDate = $today; timeSlot = '早'
    content = '协助洗漱与口腔清洁'
}
$j = J $r
$task1 = $j.data.id
Check 'POST 任务（PENDING）' ($r.StatusCode -eq 200 -and $j.data.status -eq 'PENDING') "taskId=$task1 status=$($j.data.status)"
Check '幂等键服务端派生（T- 前缀 42 位）' ($j.data.idempotencyKey -like 'T-*' -and $j.data.idempotencyKey.Length -eq 42) "key=$($j.data.idempotencyKey)"

$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tok -Body @{
    planId = $planId; elderId = $elderId; shiftDate = $today; timeSlot = '早'
    content = '协助洗漱与口腔清洁'
}
Check '同计划/老人/日期/时段/内容重复 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tok -Body @{
    planId = $planId; elderId = $elderId; shiftDate = $today; timeSlot = '中'
    content = '协助进食午餐'
}
$task2 = (J $r).data.id
Check '换时段可再建（幂等键不同）' ($r.StatusCode -eq 200 -and $task2 -gt 0) "taskId=$task2"

$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tok -Body @{
    elderId = $elderId; shiftDate = $today; timeSlot = '夜'
}
Check '缺 content → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/care-tasks' -Token $tok -Body @{
    elderId = $elderId; shiftDate = $today; timeSlot = '错'
    content = '时段非法'
}
Check '时段取值非法 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Path "/api/v1/care-tasks?shiftDate=$today&elderId=$elderId" -Token $tok
Check 'GET 任务列表（当日 2 条）' ($r.StatusCode -eq 200 -and (J $r).data.total -eq 2) "total=$((J $r).data.total)"

# --- 完成任务 → 自动生成护理记录 ---
$r = Req -Method POST -Path "/api/v1/care-tasks/$task1/done" -Token $tok -Body @{ note = '已完成，老人配合'; category = '生活照料' }
$j = J $r
Check '完成任务 → DONE' ($r.StatusCode -eq 200 -and $j.data.status -eq 'DONE') "status=$($j.data.status) doneAt=$($j.data.doneAt)"
Check '完成时回填 recordId' ($j.data.recordId -gt 0) "recordId=$($j.data.recordId)"
$recId = $j.data.recordId

$r = Req -Path "/api/v1/care-records?taskId=$task1" -Token $tok
$j = J $r
$rec = @($j.data.records)[0]
Check '任务完成自动落 1 条记录' ($r.StatusCode -eq 200 -and $j.data.total -eq 1 -and $null -ne $rec) "total=$($j.data.total)"
Check 'record_no 以 CR 开头且按日编号' ($null -ne $rec -and $rec.recordNo -like 'CR*') "recordNo=$($rec.recordNo)"
Check '记录 source=WEB 且 executor 非空' ($rec.source -eq 'WEB' -and $rec.executorId -gt 0) "source=$($rec.source) executor=$($rec.executorId)"
Check '记录内容含任务原文与补充' ($rec.content -like '*协助洗漱与口腔清洁*' -and $rec.content -like '*已完成，老人配合*') "content=$($rec.content)"
Check '记录 taskId 回指来源任务' ($rec.taskId -eq $task1) "taskId=$($rec.taskId) 期望 $task1"

$r = Req -Method POST -Path "/api/v1/care-tasks/$task1/done" -Token $tok -Body @{}
Check '已完成任务再 done → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$task1/skip" -Token $tok
Check '已完成任务 skip → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/care-tasks/$task2/skip" -Token $tok -Body @{}
Check '跳过未完成任务 → SKIPPED' ($r.StatusCode -eq 200 -and (J $r).data.status -eq 'SKIPPED') "status=$((J $r).data.status)"

# --- 记录只增不改 ---
$r = Req -Method POST -Path '/api/v1/care-records' -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = $elderId; shiftDate = $today; category = '护理'; content = '独立登记：测体温 36.6℃'
    attachments = @(@{ name = '体温单.jpg'; path = '/oss/2026/12/x.jpg' })
}
$j = J $r
$rec2 = $j.data.id
Check '独立登记记录（不挂任务）' ($r.StatusCode -eq 200 -and $rec2 -gt 0) "recordId=$rec2 recordNo=$($j.data.recordNo)"
Check '同日两条记录号不同' ($null -ne $rec -and $j.data.recordNo -ne $rec.recordNo) "a=$($j.data.recordNo) b=$($rec.recordNo)"

$r = Req -Method PATCH -Path "/api/v1/care-records/$rec2" -Token $tok -Body @{ content = '想改内容' }
Check '记录不支持 PATCH（405）' ($r.StatusCode -eq 405) "HTTP $($r.StatusCode)"

$r = Req -Method DELETE -Path "/api/v1/care-records/$rec2" -Token $tok
Check '记录不支持 DELETE（405）' ($r.StatusCode -eq 405) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/care-records?elderId=$elderId&shiftDate=$today" -Token $tok
Check 'GET 记录列表（当日 2 条）' ($r.StatusCode -eq 200 -and (J $r).data.total -eq 2) "total=$((J $r).data.total)"

# --- 附件 ---
$r = Req -Method POST -Path '/api/v1/attachments' -Token $tok -Body @{
    bizType = 'care_record'; bizId = $rec2; fileName = '体温单.jpg'
    filePath = '/oss/2026/12/x.jpg'; mime = 'image/jpeg'; sizeBytes = 20480
}
$attId = (J $r).data.id
Check 'POST 附件元数据' ($r.StatusCode -eq 200 -and $attId -gt 0) "attId=$attId"

$r = Req -Path "/api/v1/attachments?bizType=care_record&bizId=$rec2" -Token $tok
Check 'GET 附件按业务对象过滤' ($r.StatusCode -eq 200 -and (J $r).data.total -eq 1) "total=$((J $r).data.total)"

$r = Req -Method POST -Path '/api/v1/attachments' -Token $tok -Body @{ bizType = 'care_record'; fileName = '缺路径.jpg' }
Check '附件缺 filePath → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method DELETE -Path "/api/v1/attachments/$attId" -Token $tok
Check 'DELETE 附件 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/attachments?bizType=care_record&bizId=$rec2" -Token $tok
Check '删除后附件列表为 0（逻辑删除）' ((J $r).data.total -eq 0) "total=$((J $r).data.total)"

# --- 计划号永久不可复用 ---
$r = Req -Method DELETE -Path "/api/v1/care-plans/$planId" -Token $tok
Check 'DELETE 计划 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/care-plans/$planId" -Token $tok
Check '已删计划 GET → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/care-plans' -Token $tok -Body @{ elderId = $elderId; planNo = $planNo; effectiveFrom = $today }
Check '同 plan_no 重建 → 400（编号永久不可复用）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

# --- 逾期未做清单（v5.16：工作台那张卡点进来就是这份清单）---
$r = Req -Path '/api/v1/care-tasks?overdue=true&size=1' -Token $tok
$j = J $r
Check 'overdue=true → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) $($j.message)"
$overdueTotal = $j.data.total
$r = Req -Path '/api/v1/care-tasks?overdue=true&size=50' -Token $tok
Check 'overdue=true 的 total 与 size 无关' ($overdueTotal -eq (J $r).data.total) "size1=$overdueTotal size50=$((J $r).data.total)"

$r = Req -Path '/api/v1/care-tasks?overdue=true&size=100' -Token $tok
$ovRows = @((J $r).data.records)
Check 'overdue 清单每行状态都是 PENDING' (@($ovRows | Where-Object { $_.status -ne 'PENDING' }).Count -eq 0) "非PENDING=$(($ovRows | Where-Object { $_.status -ne 'PENDING' }).Count)"
Check 'overdue 清单每行班次日期都早于今天' (@($ovRows | Where-Object { $_.shiftDate -ge $today }).Count -eq 0) "today=$today"
$bad = 0
for ($i = 1; $i -lt $ovRows.Count; $i++) { if ($ovRows[$i].shiftDate -lt $ovRows[$i - 1].shiftDate) { $bad++ } }
Check 'overdue 清单按班次日期升序（最早的排最前）' ($bad -eq 0) "逆序对=$bad"

$r = Req -Path "/api/v1/care-tasks?overdue=true&shiftDate=$today" -Token $tok
Check 'overdue=true 同时带 shiftDate → 400（互斥参数）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"
$r = Req -Path '/api/v1/care-tasks?overdue=true&status=DONE' -Token $tok
Check 'overdue=true 同时带 status → 400（互斥参数）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"
$r = Req -Path "/api/v1/care-tasks?overdue=true&elderId=$elderId" -Token $tok
Check 'overdue=true 允许叠加 elderId（看某位老人的逾期）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$st = Login 'DEMO' 'staff1'
$sRows = @((J (Req -Path '/api/v1/care-tasks?overdue=true&size=100' -Token $st.data.token)).data.records)
$staffTotal = (J (Req -Path '/api/v1/care-tasks?overdue=true&size=1' -Token $st.data.token)).data.total
$orgs = @($sRows | ForEach-Object { $_.orgName } | Where-Object { $_ } | Sort-Object -Unique)
Check 'staff1 逾期清单只落在一个院区（抢单池按范围收窄）' ($orgs.Count -le 1) "orgs=$($orgs -join ',')"
Check 'staff1 逾期条数不超过 admin（执行侧范围更窄）' ($staffTotal -le $overdueTotal) "staff1=$staffTotal admin=$overdueTotal"

# v5.17：移动端执行侧「逾期」段靠 executorId 拆「我名下 / 没人认领」，先把后端语义钉住
$exId = ($ovRows | ForEach-Object { $_.executorId } | Where-Object { $_ } | Select-Object -First 1)
$r = Req -Path "/api/v1/care-tasks?overdue=true&executorId=$exId&size=100" -Token $tok
$exRows = @((J $r).data.records)
Check 'overdue=true 叠加 executorId 只回该执行人的逾期（管理员侧 eq 生效）' (@($exRows | Where-Object { $_.executorId -ne $exId }).Count -eq 0 -and $exRows.Count -ge 1) "exId=$exId rows=$($exRows.Count)"
$r = Req -Path '/api/v1/care-tasks?overdue=true&executorId=999999' -Token $tok
Check 'overdue=true 叠加不存在的 executorId → 0 条' ((J $r).data.total -eq 0) "total=$((J $r).data.total)"
$staffEx = (J (Req -Path '/api/v1/care-tasks?overdue=true&executorId=999999&size=1' -Token $st.data.token)).data.total
Check '执行侧传 executorId 会被忽略（躺不平：仍看得见自己的与抢单池）' ($staffEx -eq $staffTotal) "withParam=$staffEx 无参数=$staffTotal"

# v5.18：移动端详情页要写「逾期 · 原班次 2026-12-26」，前提是详情接口没把 shiftDate 弄丢
$firstOv = $ovRows[0]
$r = Req -Path "/api/v1/care-tasks/$($firstOv.id)" -Token $tok
Check '逾期任务详情保留原班次日期（移动端详情页依赖）' ((J $r).data.shiftDate -eq $firstOv.shiftDate) "detail=$((J $r).data.shiftDate) list=$($firstOv.shiftDate)"

# v5.19：逾期天数由服务端算好（overdueDays = 今天 - 班次日期），前端只显示、不自己减日期
$badDays = 0
foreach ($x in $ovRows) {
    if ($null -eq $x.overdueDays -or [int]$x.overdueDays -ne ([datetime]$today - [datetime]$x.shiftDate).Days) { $badDays++ }
}
Check 'overdue 清单每行 overdueDays 恰等于「今天 - 班次日期」' ($badDays -eq 0 -and @($ovRows).Count -ge 1) "不一致=$badDays rows=$(@($ovRows).Count)"

# v5.61 修正：原断言查「今天 + PENDING」，但跨日之后今天可能一条待执行都没有（本脚本自造的两条也已 DONE / SKIPPED）。
# 改成查「今天全部任务」（这个集合至少含本脚本刚造的两条，恒非空），口径反而更宽：任何今天任务都不该带逾期天数。
$tdRows = @((J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=100" -Token $tok)).data.records)
$tdBad = @($tdRows | Where-Object { $null -ne $_.overdueDays }).Count
Check '今天任务（含已完成 / 已跳过）都不带 overdueDays（不虚报逾期）' ($tdBad -eq 0 -and @($tdRows).Count -ge 1) "误报=$tdBad rows=$(@($tdRows).Count)"

$dnRows = @((J (Req -Path '/api/v1/care-tasks?status=DONE&size=100' -Token $tok)).data.records)
$dnBad = @($dnRows | Where-Object { $null -ne $_.overdueDays }).Count
Check '已完成任务不带 overdueDays（口径只算 PENDING）' ($dnBad -eq 0 -and @($dnRows).Count -ge 1) "误报=$dnBad rows=$(@($dnRows).Count)"

# v5.20：逾期清单排序显式化（oldest=默认，最久在前；newest=降序）
$oldRows = @((J (Req -Path '/api/v1/care-tasks?overdue=true&overdueSort=oldest&size=100' -Token $tok)).data.records)
$badAsc = 0
for ($i = 1; $i -lt $oldRows.Count; $i++) { if ($oldRows[$i].shiftDate -lt $oldRows[$i - 1].shiftDate) { $badAsc++ } }
Check 'overdueSort=oldest 与不传一致且按班次日期升序（最久在前）' ($badAsc -eq 0 -and @($oldRows).Count -eq @($ovRows).Count -and $oldRows[0].id -eq $ovRows[0].id) "逆序对=$badAsc oldest=$(@($oldRows).Count) 默认=$(@($ovRows).Count)"

$newRows = @((J (Req -Path '/api/v1/care-tasks?overdue=true&overdueSort=newest&size=100' -Token $tok)).data.records)
$badDesc = 0
for ($i = 1; $i -lt $newRows.Count; $i++) { if ($newRows[$i].shiftDate -gt $newRows[$i - 1].shiftDate) { $badDesc++ } }
Check 'overdueSort=newest 是降序（最近欠的在前）且条数与 oldest 相同' ($badDesc -eq 0 -and @($newRows).Count -eq @($oldRows).Count) "逆序对=$badDesc newest=$(@($newRows).Count)"

$r = Req -Path '/api/v1/care-tasks?overdue=true&overdueSort=bad' -Token $tok
Check 'overdueSort 非法值 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Path "/api/v1/care-tasks?shiftDate=$today&overdueSort=oldest" -Token $tok
Check '非逾期查询带 overdueSort → 400（排序只在逾期清单可用）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

# v5.21：逾期截止日 beforeDate（默认今天；只能往前改，晚于今天 400）
$yStr = ([datetime]$today).AddDays(-1).ToString('yyyy-MM-dd')
$tmr = ([datetime]$today).AddDays(1).ToString('yyyy-MM-dd')
$cut = J (Req -Path "/api/v1/care-tasks?overdue=true&beforeDate=$today&size=100" -Token $tok)
$cutRows = @($cut.data.records)
Check 'beforeDate=今天 与不传完全一致（默认口径没变）' ($cut.data.total -eq $overdueTotal -and @($cutRows).Count -eq @($ovRows).Count -and ($cutRows.Count -eq 0 -or $cutRows[0].id -eq $ovRows[0].id)) "total=$($cut.data.total) rows=$(@($cutRows).Count) 默认=$overdueTotal"

$earlier = J (Req -Path "/api/v1/care-tasks?overdue=true&beforeDate=$yStr&size=100" -Token $tok)
$earRows = @($earlier.data.records)
$badCut = @($earRows | Where-Object { $_.shiftDate -ge $yStr }).Count
Check 'beforeDate 往前推到昨天 → 只剩班次日期更早的行（现网 0 条）' ($badCut -eq 0 -and $earlier.data.total -le $overdueTotal) "越界=$badCut total=$($earlier.data.total) 默认=$overdueTotal"

$r = Req -Path "/api/v1/care-tasks?overdue=true&beforeDate=$tmr" -Token $tok
Check 'beforeDate 晚于今天 → 400（未来任务不算逾期）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Path '/api/v1/care-tasks?overdue=true&beforeDate=2026-13-45' -Token $tok
Check 'beforeDate 格式非法 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

$r = Req -Path "/api/v1/care-tasks?shiftDate=$today&beforeDate=$today" -Token $tok
Check '非逾期查询带 beforeDate → 400（截止日只在逾期清单可用）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $((J $r).message)"

# v5.22：任务 / 逾期清单导出 CSV（筛选与列表同一份、单次上限 2000 行、导出写审计）
$ex = Req -Path '/api/v1/care-tasks/export?overdue=true' -Token $tok
$csv = [string]$ex.Content
Check 'GET /care-tasks/export?overdue=true → 200 + text/csv + BOM' ($ex.StatusCode -eq 200 -and (($ex.Headers['Content-Type'] -join '') -like 'text/csv*') -and $csv.StartsWith([string][char]0xFEFF)) "HTTP $($ex.StatusCode) type=$($ex.Headers['Content-Type'])"
Check '导出文件名 care-tasks-overdue-<今天>.csv' ((($ex.Headers['Content-Disposition'] -join '') -match ('attachment; filename="care-tasks-overdue-' + $today + '\.csv"')) -and (($ex.Headers['X-Export-Files'] -join '') -eq '1')) "cd=$($ex.Headers['Content-Disposition']) files=$($ex.Headers['X-Export-Files'])"

$exLines = CsvDataRows $csv
$exHead = $exLines[0]
Check '导出表头 10 列逐字' ($exHead -eq 'ID,老人,班次日期,时段,院区,执行人,任务内容,状态,来源计划,逾期天数') "head=$exHead"
$exRows = $exLines.Count - 1
$exHdr = [int](($ex.Headers['X-Report-Rows'] -join ''))
Check '导出数据行数与列表 total 对账' (($exHdr -eq $exRows) -and ($exHdr -eq $overdueTotal)) "hdr=$exHdr dataRows=$exRows list=$overdueTotal"

# v5.61 修正：原来断言「推到昨天 → 0 行」，这句依赖库里没有更早的欠账。改成与同参列表 total 对账（有几天前的逾期待办也成立）。
$earTotal = [int](J (Req -Path "/api/v1/care-tasks?overdue=true&beforeDate=$yStr&size=1" -Token $tok)).data.total
$exToday = CsvDataRows ([string](Req -Path "/api/v1/care-tasks/export?overdue=true&beforeDate=$yStr" -Token $tok).Content)
Check '导出遵守 beforeDate（行数 = 同参列表 total，且不超过全量）' ((($exToday.Count - 1) -eq $earTotal) -and ($earTotal -le [int]$overdueTotal)) "rows=$($exToday.Count - 1) list=$earTotal 全量=$overdueTotal"

$bad = Req -Path '/api/v1/care-tasks/export?overdue=true&overdueSort=bad' -Token $tok
Check '导出与列表同一套 400（overdueSort 非法值）' ($bad.StatusCode -eq 400 -and ((J $bad).message -eq 'overdueSort 只接受 oldest 或 newest')) "HTTP $($bad.StatusCode) $((J $bad).message)"

# v5.61 修正：原来限定 status=PENDING，跨日后今天可能一条待执行都没有（0 -eq 0 会变成空断言）。
# 改成「今天全部任务」（至少含本脚本刚造的两条），导出仍要与列表对账。
$exDay = CsvDataRows ([string](Req -Path "/api/v1/care-tasks/export?shiftDate=$today" -Token $tok).Content)
$dayTotal = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1" -Token $tok)).data.total
Check '非逾期导出（今天全部任务）行数与列表一致' ((($exDay.Count - 1) -eq [int]$dayTotal) -and [int]$dayTotal -gt 0) "export=$($exDay.Count - 1) list=$dayTotal"

# v5.23：院区筛选（orgId）+ 院区目录（/care-tasks/orgs）
$orgs = @((J (Req -Path '/api/v1/care-tasks/orgs' -Token $tok)).data)
$orgIds = @($orgs | ForEach-Object { $_.id })
Check '院区目录含机构 1、二院区 4 与公共池 0（admin 全租户）' (($orgIds -contains 1) -and ($orgIds -contains 4) -and ($orgIds -contains 0)) "ids=$($orgIds -join ',')"
$lastOrg = $orgs[$orgs.Count - 1]
Check '公共池固定排最后且 id=0' (($lastOrg.id -eq 0) -and ($lastOrg.name -eq '公共池（未指定院区）')) "last=$($lastOrg.id)/$($lastOrg.name)"

# v5.61 修正：原来限定「今天」，跨日后二院区今天可能没有任务。改成不限日期（二院区历史任务一定在），仍要求有行且全部挂 4。
$c4 = @((J (Req -Path '/api/v1/care-tasks?orgId=4&size=100' -Token $tok)).data.records)
$c4Bad = @($c4 | Where-Object { $_.orgId -ne 4 })
Check 'orgId=4 → 有行且全部挂在二院区' (($c4.Count -gt 0) -and ($c4Bad.Count -eq 0)) "rows=$($c4.Count) 异院区=$($c4Bad.Count)"

# v5.61 修正：库里逾期已积到上百条、并分布在多个院区（「机构 1 = 全量」「二院区 0 条」是建库初期的数据假设）。
# 改成子集口径：按院区筛出来的一定不超过全量，且每一行都真的挂在该院区、本页条数 = min(100, total)。
$ov1 = (J (Req -Path '/api/v1/care-tasks?overdue=true&orgId=1&size=100' -Token $tok)).data
$ov1Bad = @($ov1.records | Where-Object { $_.orgId -ne 1 }).Count
Check '逾期清单 orgId=1 是子集且每行都在机构 1' (([int]$ov1.total -le [int]$overdueTotal) -and ([int]$ov1.total -gt 0) -and ($ov1Bad -eq 0) -and (@($ov1.records).Count -eq [Math]::Min(100, [int]$ov1.total))) "orgId1=$($ov1.total) 全量=$overdueTotal 异院区=$ov1Bad"
$ov4 = (J (Req -Path '/api/v1/care-tasks?overdue=true&orgId=4&size=100' -Token $tok)).data
$ov4Bad = @($ov4.records | Where-Object { $_.orgId -ne 4 }).Count
Check '逾期清单 orgId=4 也是子集且每行都在二院区' (([int]$ov4.total -le [int]$overdueTotal) -and ($ov4Bad -eq 0) -and (@($ov4.records).Count -eq [Math]::Min(100, [int]$ov4.total))) "total=$($ov4.total) 全量=$overdueTotal 异院区=$ov4Bad"

$neg = Req -Path '/api/v1/care-tasks?orgId=-1' -Token $tok
Check 'orgId 负数 → 400' (($neg.StatusCode -eq 400) -and ((J $neg).message -eq 'orgId 不能为负数（0 = 未指定院区的公共池，正整数 = 院区）')) "HTTP $($neg.StatusCode) $((J $neg).message)"

# v5.61 修正：同「今天可能没有待执行」的问题，改成不限日期（机构 1 历史任务必在），仍验「导出行数 = 同参列表 total」。
$exOrg = CsvDataRows ([string](Req -Path '/api/v1/care-tasks/export?orgId=1' -Token $tok).Content)
$listOrg = (J (Req -Path '/api/v1/care-tasks?orgId=1&size=1' -Token $tok)).data.total
Check '导出认 orgId（行数 = 同参列表 total）' ((($exOrg.Count - 1) -eq [int]$listOrg) -and [int]$listOrg -gt 0) "export=$($exOrg.Count - 1) list=$listOrg"

# 执行侧：数据范围之外的组织不给筛（403），目录里也不会出现
$s1 = Login 'DEMO' 'staff1'
$s1Orgs = @((J (Req -Path '/api/v1/care-tasks/orgs' -Token $s1.data.token)).data | ForEach-Object { $_.id })
Check 'staff1（本院区=机构 1）院区目录不含二院区 4' (($s1Orgs -contains 1) -and -not ($s1Orgs -contains 4)) "ids=$($s1Orgs -join ',')"
$s1Bad = Req -Path "/api/v1/care-tasks?shiftDate=$today&orgId=4" -Token $s1.data.token
Check 'staff1 拿院区外的 orgId 筛 → 403（不给空表）' (($s1Bad.StatusCode -eq 403) -and ((J $s1Bad).message -eq '该院区不在你的数据范围内，不能按它筛任务')) "HTTP $($s1Bad.StatusCode) $((J $s1Bad).message)"

# v5.24：逾期按院区分布（overdue-summary）
$sum = @((J (Req -Path '/api/v1/care-tasks/overdue-summary' -Token $tok)).data)
$sumIds = @($sum | ForEach-Object { $_.id })
Check '逾期分布含机构 1 / 二院区 4 / 公共池 0（按目录为底，0 条也出现）' (($sumIds -contains 1) -and ($sumIds -contains 4) -and ($sumIds -contains 0)) "ids=$($sumIds -join ',')"
# v5.61 修正：不再断言「机构 1 恰好 2 条」（建库初期的数据），改成与上面按院区清单互证：机构 1 那一格 = orgId=1 的 total。
$c1 = [int]($sum | Where-Object { $_.id -eq 1 } | Select-Object -First 1).count
$sumAll = ($sum | Measure-Object -Property count -Sum).Sum
Check '分布之和 = 逾期清单 total，且机构 1 那一格 = orgId=1 的 total' (([int]$sumAll -eq [int]$overdueTotal) -and ($c1 -eq [int]$ov1.total)) "org1=$c1 orgId1=$($ov1.total) sum=$sumAll list=$overdueTotal"
$sumLast = $sum[$sum.Count - 1]
Check '公共池固定排最后' ($sumLast.id -eq 0) "last=$($sumLast.id)/$($sumLast.name)"
# v5.61 修正：不再断言「推到昨天 → 全部 0」，改成与同参列表 total 对账（两者是同一个 where）。
$sumY = @((J (Req -Path "/api/v1/care-tasks/overdue-summary?beforeDate=$yStr" -Token $tok)).data)
$sumYAll = [int](($sumY | Measure-Object -Property count -Sum).Sum)
Check '分布遵守 beforeDate（分布之和 = 同参列表 total）' ($sumYAll -eq [int]$earTotal) "sum=$sumYAll list=$earTotal"
$sumBad = Req -Path '/api/v1/care-tasks/overdue-summary?beforeDate=2026-13-45' -Token $tok
Check '分布复用 beforeDate 的 400 文案' (($sumBad.StatusCode -eq 400) -and ((J $sumBad).message -eq 'beforeDate 只接受 YYYY-MM-DD 格式的日期')) "HTTP $($sumBad.StatusCode) $((J $sumBad).message)"
$sumS1 = @((J (Req -Path '/api/v1/care-tasks/overdue-summary' -Token $s1.data.token)).data | ForEach-Object { $_.id })
Check 'staff1（本院区=机构 1）分布不含二院区 4' (($sumS1 -contains 1) -and -not ($sumS1 -contains 4)) "ids=$($sumS1 -join ',')"

# v5.26：只看我名下（mine=true）
# v5.61 修正：库里 admin 名下也已经积了逾期任务，不再断言 0 条；改成「每一行执行人都是 admin 自己，且本页条数 = min(100, total)」。
$admId = [int]$admin.data.userId
$admMine = (J (Req -Path '/api/v1/care-tasks?overdue=true&mine=true&size=100' -Token $tok)).data
$admBad = @($admMine.records | Where-Object { [int]$_.executorId -ne $admId }).Count
Check 'admin mine=true → 每行执行人都是 admin 自己，且不超过全量' (($admBad -eq 0) -and ([int]$admMine.total -le [int]$overdueTotal) -and (@($admMine.records).Count -eq [Math]::Min(100, [int]$admMine.total))) "mine=$($admMine.total) 全量=$overdueTotal 异执行人=$admBad uid=$admId"

$s1Id = [int]$s1.data.userId
$s1Mine = (J (Req -Path '/api/v1/care-tasks?overdue=true&mine=true&size=100' -Token $s1.data.token)).data
$s1MineBad = @($s1Mine.records | Where-Object { [int]$_.executorId -ne $s1Id })
Check 'staff1 mine=true → 全部行都是我名下，条数 = 自己可见全量' (($s1MineBad.Count -eq 0) -and ([int]$s1Mine.total -eq [int]$s1Mine.records.Count)) "rows=$($s1Mine.records.Count) total=$($s1Mine.total) 异执行人=$($s1MineBad.Count) uid=$s1Id"

$mineEx = Req -Path '/api/v1/care-tasks?overdue=true&mine=true&executorId=15' -Token $s1.data.token
Check 'mine=true 与 executorId 同时给 → 400' (($mineEx.StatusCode -eq 400) -and ((J $mineEx).message -eq 'mine=true 时不要再带 executorId（mine 就是「我自己名下的」，两个一起给不知道该筛谁）')) "HTTP $($mineEx.StatusCode) $((J $mineEx).message)"

$exMineRaw = [string](Req -Path '/api/v1/care-tasks/export?overdue=true&mine=true' -Token $s1.data.token).Content
$exMine = CsvDataRows $exMineRaw
$exMineNote = @(($exMineRaw -split "`r?`n") | Where-Object { $_.StartsWith('# 筛选：') }) -join ''
Check '导出认 mine（行数 = mine 清单条数，注释写「执行人=只看我名下」）' ((($exMine.Count - 1) -eq [int]$s1Mine.total) -and ($exMineNote.Contains('执行人=只看我名下'))) "export=$($exMine.Count - 1) mine=$($s1Mine.total) note=$($exMineNote.Length) 字"

$s2 = Login 'DEMO' 'staff2'
$s2Orgs = @((J (Req -Path '/api/v1/care-tasks/orgs' -Token $s2.data.token)).data | ForEach-Object { $_.id })
Check 'staff2（本院区=二院区 4）院区目录只有 4 + 公共池' (($s2Orgs -contains 4) -and -not ($s2Orgs -contains 1) -and ($s2Orgs -contains 0)) "ids=$($s2Orgs -join ',')"

$t2t = Login 'T2' 't2admin'
$t2Rows = @((J (Req -Path '/api/v1/care-tasks?overdue=true&size=100' -Token $t2t.data.token)).data.records)
$ids = @($ovRows | ForEach-Object { $_.id })
Check 't2admin 逾期清单不含租户1 的任务' (@($t2Rows | Where-Object { $ids -contains $_.id }).Count -eq 0) "交集=$(@($t2Rows | Where-Object { $ids -contains $_.id }).Count)"

# --- 跨租户 ---
$t2 = Login 'T2' 't2admin'
$r = Req -Path "/api/v1/care-records?elderId=$elderId" -Token $t2.data.token
Check 't2admin 看不到租户1 记录' ((J $r).data.total -eq 0) "total=$((J $r).data.total)"

# --- 交接班小结（v5.27：按班次时段聚合某一天，口径与任务清单同源）---
$hA = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today" -Token $admin.data.token)).data
$hSum = ($hA.rows | Measure-Object -Property total -Sum).Sum
$hDone = ($hA.rows | Measure-Object -Property done -Sum).Sum
$hPend = ($hA.rows | Measure-Object -Property pending -Sum).Sum
$hSkip = ($hA.rows | Measure-Object -Property skipped -Sum).Sum
$hListTotal = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1" -Token $admin.data.token)).data.total
Check '交接班小结：各班次 total 之和 = 同日任务清单 total（不另造口径）' ($hSum -eq $hListTotal) "handover=$hSum list=$hListTotal 班次=$(@($hA.rows).Count)"

$hSelf = @($hA.rows | Where-Object { $_.done + $_.pending + $_.skipped -ne $_.total }).Count
Check '交接班小结：逐行 done+pending+skipped = total' ($hSelf -eq 0) "不自洽行=$hSelf"

$hListDone = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&status=DONE&size=1" -Token $admin.data.token)).data.total
$hListPend = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&status=PENDING&size=1" -Token $admin.data.token)).data.total
$hListSkip = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&status=SKIPPED&size=1" -Token $admin.data.token)).data.total
Check '交接班小结：done / pending / skipped 之和分别等于清单同名状态' (($hDone -eq $hListDone) -and ($hPend -eq $hListPend) -and ($hSkip -eq $hListSkip)) "done=$hDone/$hListDone pend=$hPend/$hListPend skip=$hSkip/$hListSkip"

$hSlots = @($hA.rows | ForEach-Object { $_.slot }) -join '|'
$hOvList = [int](J (Req -Path '/api/v1/care-tasks?overdue=true&size=1' -Token $admin.data.token)).data.total
Check '交接班小结：班次按 早/中/晚/夜间 固定顺序，逾期数 = 逾期清单 total' (($hSlots -eq '早|中|晚|夜间') -and ($hA.overdue -eq $hOvList)) "slots=$hSlots overdue=$($hA.overdue)/$hOvList"

$hS1 = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&mine=true" -Token $s1.data.token)).data
$hS1MineTotal = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&mine=true&size=1" -Token $s1.data.token)).data.total
$hS1OvMine = [int](J (Req -Path '/api/v1/care-tasks?overdue=true&mine=true&size=1' -Token $s1.data.token)).data.total
$hS1Sum = ($hS1.rows | Measure-Object -Property total -Sum).Sum
Check '交接班小结认 mine：合计 = 我名下同日清单 total，逾期 = 我名下逾期数' (($hS1.mine -eq $true) -and ($hS1Sum -eq $hS1MineTotal) -and ($hS1.overdue -eq $hS1OvMine)) "sum=$hS1Sum/$hS1MineTotal overdue=$($hS1.overdue)/$hS1OvMine"

$r = Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&mine=true&executorId=15" -Token $s1.data.token
$body = [string]$r.Content
Check '交接班小结 mine 与 executorId 同给 → 400（不静默忽略）' (($r.StatusCode -eq 400) -and $body.Contains('交接班小结不接受 executorId')) "HTTP $($r.StatusCode) 含关键词=$($body.Contains('交接班小结不接受 executorId'))"

$r = Req -Path '/api/v1/care-tasks/handover' -Token $staff.data.token
Check 't1staff 访问 /care-tasks/handover → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# v5.28：交接班的第二个维度——按院区摊开（范围内的院区一个不少，公共池固定最后）
$hOrg = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=org" -Token $admin.data.token)).data
$hOrgSum = ($hOrg.rows | Measure-Object -Property total -Sum).Sum
$hOrgDone = ($hOrg.rows | Measure-Object -Property done -Sum).Sum
$hOrgPend = ($hOrg.rows | Measure-Object -Property pending -Sum).Sum
$hOrgSkip = ($hOrg.rows | Measure-Object -Property skipped -Sum).Sum
Check '交接班按院区：各行 total 之和 = 同日任务清单 total（换维度不换口径）' (($hOrg.groupBy -eq 'org') -and ($hOrgSum -eq $hListTotal)) "groupBy=$($hOrg.groupBy) sum=$hOrgSum list=$hListTotal 行=$(@($hOrg.rows).Count)"

$hOrgSelf = @($hOrg.rows | Where-Object { $_.done + $_.pending + $_.skipped -ne $_.total }).Count
Check '交接班按院区：逐行 done+pending+skipped = total' ($hOrgSelf -eq 0) "不自洽行=$hOrgSelf"

Check '交接班按院区：done / pending / skipped 之和分别等于清单同名状态' (($hOrgDone -eq $hListDone) -and ($hOrgPend -eq $hListPend) -and ($hOrgSkip -eq $hListSkip)) "done=$hOrgDone/$hListDone pend=$hOrgPend/$hListPend skip=$hOrgSkip/$hListSkip"

$hOrgIds = @($hOrg.rows | ForEach-Object { $_.orgId })
$hOrgLast = @($hOrg.rows)[-1]
$hOrgCat = @((J (Req -Path '/api/v1/care-tasks/orgs' -Token $admin.data.token)).data | ForEach-Object { $_.id })
Check '交接班按院区：院区取全（与 /care-tasks/orgs 目录同一份），公共池 id=0 固定最后' (($hOrgIds.Count -eq $hOrgCat.Count) -and (($hOrgCat | Where-Object { $hOrgIds -notcontains $_ }).Count -eq 0) -and ($hOrgLast.orgId -eq 0)) "rows=$($hOrgIds -join ',') cat=$($hOrgCat -join ',') last=$($hOrgLast.orgId)"

$hS1Org = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&mine=true&groupBy=org" -Token $s1.data.token)).data
$hS1OrgSum = ($hS1Org.rows | Measure-Object -Property total -Sum).Sum
Check '交接班按院区也认 mine：合计 = 我名下同日清单 total' (($hS1Org.mine -eq $true) -and ($hS1OrgSum -eq $hS1MineTotal)) "sum=$hS1OrgSum/$hS1MineTotal"

$r = Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=executor" -Token $admin.data.token
$body = [string]$r.Content
Check '交接班 groupBy 非法值 → 400（只认 slot / org / team），文案点出三个合法值' (($r.StatusCode -eq 400) -and $body.Contains('slot（按班次）') -and $body.Contains('org（按院区）') -and $body.Contains('team（按班组）')) "HTTP $($r.StatusCode) 含关键词=$($body.Contains('groupBy 只支持'))"


# v5.29：PC 任务页（CareView）也放这块小结，用的是「不带 mine 的默认维度」这条路径
$hDef = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today" -Token $admin.data.token)).data
$hSlot = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=slot" -Token $admin.data.token)).data
$defRows = @($hDef.rows | ForEach-Object { "$($_.slot)|$($_.total)|$($_.done)|$($_.pending)|$($_.skipped)" }) -join ','
$slotRows = @($hSlot.rows | ForEach-Object { "$($_.slot)|$($_.total)|$($_.done)|$($_.pending)|$($_.skipped)" }) -join ','
Check '交接班默认维度：不传 groupBy 回显 slot，且与显式 groupBy=slot 逐行相同' (($hDef.groupBy -eq 'slot') -and ($hSlot.groupBy -eq 'slot') -and ($defRows -eq $slotRows) -and ($hDef.mine -eq $false)) "groupBy=$($hDef.groupBy)/$($hSlot.groupBy) mine=$($hDef.mine) 行同=$($defRows -eq $slotRows)"

# v5.29 修的：以前 ?shiftDate=bad-date 会落到 500「服务内部错误」，前端只拿到 traceId
$r = Req -Path '/api/v1/care-tasks/handover?shiftDate=bad-date' -Token $admin.data.token
$body = [string]$r.Content
Check '交接班坏日期 → 400（指出参数与期望格式），不再 500' (($r.StatusCode -eq 400) -and $body.Contains('shiftDate') -and $body.Contains('2026-12-27 这样')) "HTTP $($r.StatusCode) 含参数名=$($body.Contains('shiftDate'))"

# T2 租户：按院区摊开只认自己那份目录，合计对得上自己的清单（跨租户不串）
$t2h = Login 'T2' 't2admin'
$t2Org = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=org" -Token $t2h.data.token)).data
$t2Sum = ($t2Org.rows | Measure-Object -Property total -Sum).Sum
$t2ListTotal = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1" -Token $t2h.data.token)).data.total
$t2Cat = @((J (Req -Path '/api/v1/care-tasks/orgs' -Token $t2h.data.token)).data | ForEach-Object { $_.id })
$t2Ids = @($t2Org.rows | ForEach-Object { $_.orgId })
Check '交接班按院区（T2 租户）：合计 = 自己同日清单 total，院区只取自己目录（不串租户）' (($t2Sum -eq $t2ListTotal) -and (($t2Ids | Where-Object { $t2Cat -notcontains $_ }).Count -eq 0)) "sum=$t2Sum/$t2ListTotal orgs=$($t2Ids -join ',') cat=$($t2Cat -join ',')"

# 院区名与 /care-tasks/orgs 目录逐个对齐（公共池行 orgName 允许空）
$catNames = @{}
(J (Req -Path '/api/v1/care-tasks/orgs' -Token $admin.data.token)).data | ForEach-Object { $catNames[[string]$_.id] = $_.name }
$nameBad = @($hOrg.rows | Where-Object { $_.orgId -ne 0 -and $_.orgName -ne $catNames[[string]$_.orgId] }).Count
Check '交接班按院区：orgName 与 /care-tasks/orgs 目录逐个一致' ($nameBad -eq 0) "不一致行=$nameBad"


# v5.30：前端把「上次看哪个维度」记在本地存储，重进页面就按记下的维度拉——矩阵补最后一格，外加空值归一
$hS1Slot = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&mine=true&groupBy=slot" -Token $s1.data.token)).data
$hS1SlotSum = ($hS1Slot.rows | Measure-Object -Property total -Sum).Sum
Check '交接班显式 groupBy=slot + mine：合计 = 我名下同日清单 total' (($hS1Slot.groupBy -eq 'slot') -and ($hS1SlotSum -eq $hS1MineTotal)) "sum=$hS1SlotSum/$hS1MineTotal"

$hBlank = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=" -Token $admin.data.token)).data
$hBlankRows = @($hBlank.rows | ForEach-Object { "$($_.slot)|$($_.total)" }) -join ','
$hBlankOk = ($hBlank.groupBy -eq 'slot') -and ($hBlankRows -eq (@($hSlot.rows | ForEach-Object { "$($_.slot)|$($_.total)" }) -join ','))
Check '交接班 groupBy 传空串 → 归一为 slot（按班次），不当成非法值' $hBlankOk "groupBy=$($hBlank.groupBy) 行同=$($hBlankRows -eq (@($hSlot.rows | ForEach-Object { "$($_.slot)|$($_.total)" }) -join ','))"

# v5.31：交接班第三维「按班组」——班组挂在 users.team_name（V10 加列）。多出来的两行兜底桶是为了让行合计
# 仍然等于清单 total：这两类任务（没派给人的、派给了没编班组的人）不属于任何班组，不单列就会「少一块」。
$adminTotal = [int](J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1" -Token $admin.data.token)).data.total
$hTeam = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=team" -Token $admin.data.token)).data
$hTeamSum = ($hTeam.rows | Measure-Object -Property total -Sum).Sum
$teamLabelBad = @($hTeam.rows | Where-Object { [string]::IsNullOrWhiteSpace([string]$_.teamLabel) }).Count
Check '交接班按班组：行合计 = 同日清单 total，且每行都带 teamLabel' (($hTeam.groupBy -eq 'team') -and ($hTeamSum -eq $adminTotal) -and ($teamLabelBad -eq 0)) "groupBy=$($hTeam.groupBy) sum=$hTeamSum/$adminTotal 空标签行=$teamLabelBad"

$teamLastTwo = @($hTeam.rows | Select-Object -Last 2 | ForEach-Object { [string]$_.teamLabel })
$teamTailNull = @($hTeam.rows | Select-Object -Last 2 | Where-Object { $null -ne $_.team }).Count
$fallbackOk = ($teamLastTwo.Count -eq 2) -and ($teamLastTwo[0] -eq '未派单（人还没派）') -and ($teamLastTwo[1] -eq '执行人未编班组') -and ($teamTailNull -eq 0)
Check '交接班按班组：末尾固定两行兜底桶（未派单 / 执行人未编班组），team 为 null' $fallbackOk "末两行=$($teamLastTwo -join ' | ') 有team的行=$teamTailNull"

$slotSum = ($hSlot.rows | Measure-Object -Property total -Sum).Sum
$orgSum = ($hOrg.rows | Measure-Object -Property total -Sum).Sum
Check '交接班三个维度（班次 / 院区 / 班组）行合计相等：同一批任务换个切法不该变数' (($hTeamSum -eq $slotSum) -and ($hTeamSum -eq $orgSum)) "team=$hTeamSum slot=$slotSum org=$orgSum"

$hS1Team = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&mine=true&groupBy=team" -Token $s1.data.token)).data
$hS1TeamSum = ($hS1Team.rows | Measure-Object -Property total -Sum).Sum
$s1NoneTotal = [int](@($hS1Team.rows | Where-Object { [string]$_.teamLabel -eq '未派单（人还没派）' })[0].total)
Check '交接班按班组 + mine：合计 = 我名下清单 total，「未派单」桶必为 0（我名下不可能有没派给人的）' (($hS1TeamSum -eq $hS1MineTotal) -and ($s1NoneTotal -eq 0)) "sum=$hS1TeamSum/$hS1MineTotal 未派单=$s1NoneTotal"

$t2Team = (J (Req -Path "/api/v1/care-tasks/handover?shiftDate=$today&groupBy=team" -Token $t2h.data.token)).data
$t2TeamSum = ($t2Team.rows | Measure-Object -Property total -Sum).Sum
$t2RealTeams = @($t2Team.rows | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_.team) }).Count
$t2TeamRows = @($t2Team.rows).Count
Check '交接班按班组（T2 租户）：不串租户——自己那边没人编班组时只有两行兜底桶，合计仍等于自己清单 total' (($t2TeamSum -eq $t2ListTotal) -and ($t2RealTeams -eq 0) -and ($t2TeamRows -eq 2)) "sum=$t2TeamSum/$t2ListTotal 真实班组行=$t2RealTeams 行数=$t2TeamRows"

# v5.33：班组筛选——交接班按班组那几行以前只是「看」，现在点行就能把筛选带进清单。
# 清单 / 导出各加一个 teamName，语义是「执行人 ∈ 这个班组的人」；「未派单」「执行人未编班组」
# 两行不在班组目录里，所以天然不是合法筛选值（给了就 400，而不是给一张空清单）。
$teams = (J (Req -Path '/api/v1/care-tasks/teams' -Token $admin.data.token)).data
$teamNames = @($teams | ForEach-Object { [string]$_ })
# 顺序不靠 PowerShell 的 Sort-Object 判（.NET 的中文排序与 MySQL collation 不同），改判「与交接班按班组的真实班组行顺序一致」
$hTeamRealTeams = @($hTeam.rows | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_.team) } | ForEach-Object { [string]$_.team })
$teamsMatchHandover = (($teamNames -join ',') -eq ($hTeamRealTeams -join ','))
$teamsUniq = (@($teamNames | Select-Object -Unique).Count -eq $teamNames.Count)
Check 'GET /care-tasks/teams 返回本租户执行侧班组名（去重、与交接班真实班组行同序、不含 null）' (($teamNames.Count -ge 3) -and $teamsMatchHandover -and $teamsUniq -and ($teamNames -contains '早班组')) "班组=$($teamNames -join ',') 与交接班一致=$teamsMatchHandover 去重=$teamsUniq"

$earlyRow = @($hTeam.rows | Where-Object { [string]$_.team -eq '早班组' })[0]
$qEarly = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84" -Token $admin.data.token)).data.total
Check 'teamName=早班组 的清单 total = 交接班里早班组那一行的 total' ($qEarly -eq [int]$earlyRow.total) "清单=$qEarly 交接班=$($earlyRow.total)"

$qBlankTeam = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&teamName=" -Token $admin.data.token)).data.total
Check 'teamName 传空串 → 当没给（total 回到同日全量，不 400）' ($qBlankTeam -eq $adminTotal) "空串=$qBlankTeam 全量=$adminTotal"

$badTeam = Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&teamName=%E6%B2%A1%E8%BF%99%E4%B8%AA%E7%8F%AD%E7%BB%84" -Token $admin.data.token
Check 'teamName 不在班组目录 → 400 且文案点出「没有叫」（不给空清单）' ($badTeam.StatusCode -eq 400 -and ([string]$badTeam.Content).Contains('没有叫')) "HTTP $($badTeam.StatusCode) $($badTeam.Content)"

$longTeam = ('班' * 33)
$longTeamResp = Req -Path ("/api/v1/care-tasks?shiftDate=$today&size=1&teamName=" + [uri]::EscapeDataString($longTeam)) -Token $admin.data.token
Check 'teamName 超过 32 字 → 400（与账号接口同一句文案）' ($longTeamResp.StatusCode -eq 400 -and ([string]$longTeamResp.Content).Contains('teamName 最多 32 个字')) "HTTP $($longTeamResp.StatusCode) $($longTeamResp.Content)"

$qEarlyOrg = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84&orgId=1" -Token $admin.data.token)).data.total
Check 'teamName + orgId 叠乘：条数不超过单独筛班组（范围在班组之上再收一层）' (($qEarlyOrg -le $qEarly) -and ($qEarlyOrg -ge 0)) "班组+院区=$qEarlyOrg 只班组=$qEarly"

$qEarlyMine = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84&mine=true" -Token $admin.data.token)).data.total
Check 'teamName + mine：admin 未编班组 → 0 条（两个条件同轴 AND，不是互相覆盖）' ($qEarlyMine -eq 0) "条数=$qEarlyMine"

$expEarly = Req -Path "/api/v1/care-tasks/export?shiftDate=$today&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84" -Token $admin.data.token
Check '导出带 teamName：行数与清单 total 同一份口径' ($expEarly.StatusCode -eq 200 -and [int](@($expEarly.Headers['X-Report-Rows'])[0]) -eq $qEarly) "HTTP $($expEarly.StatusCode) rows=$($expEarly.Headers['X-Report-Rows']) 清单=$qEarly"

$t2TeamFilter = Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84" -Token $t2h.data.token
Check '跨租户：T2 用租户 1 的班组名筛 → 400（目录按租户取，不串）' ($t2TeamFilter.StatusCode -eq 400) "HTTP $($t2TeamFilter.StatusCode) $($t2TeamFilter.Content)"

# --- v5.43 派单维度筛选：交班那两行兜底桶从「看得见」变成「点得动」 ---
$bucketRows = @($hTeam.rows | Where-Object { -not [string]::IsNullOrWhiteSpace([string]$_.bucket) })
$noneRow = @($bucketRows | Where-Object { [string]$_.bucket -eq 'none' })
$teamlessRow = @($bucketRows | Where-Object { [string]$_.bucket -eq 'teamless' })
$bucketLabels = (@($bucketRows | ForEach-Object { [string]$_.teamLabel }) -join '|')
Check '交接班按班组：两行兜底桶带稳定 bucket（none=未派单、teamless=未编班组），真实班组行没有这个字段' `
    (($bucketRows.Count -eq 2) -and ($noneRow.Count -eq 1) -and ($teamlessRow.Count -eq 1) -and ($bucketLabels -eq '未派单（人还没派）|执行人未编班组')) `
    "带 bucket 行=$($bucketRows.Count) 标签=$bucketLabels"

$qNone = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=200&assignee=none" -Token $admin.data.token)).data
$noneRecords = @($qNone.records)
$noneNonNull = @($noneRecords | Where-Object { $null -ne $_.executorId }).Count
Check 'assignee=none：清单条数 = 交班「未派单」行，且每条 executorId 都是 null' `
    (($qNone.total -eq [int]$noneRow[0].total) -and ($noneNonNull -eq 0)) `
    "清单=$($qNone.total) 交班=$($noneRow[0].total) 非空执行人=$noneNonNull"

$knownIds = @()
foreach ($tn in $teamNames) {
    $tr = (J (Req -Path ("/api/v1/care-tasks?shiftDate=$today&size=200&teamName=" + [uri]::EscapeDataString($tn)) -Token $admin.data.token)).data
    $knownIds += @($tr.records | ForEach-Object { $_.executorId })
}
$qTeamless = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=200&assignee=teamless" -Token $admin.data.token)).data
$tlRecords = @($qTeamless.records)
$tlNullCount = @($tlRecords | Where-Object { $null -eq $_.executorId }).Count
$tlInTeamCount = @($tlRecords | Where-Object { $knownIds -contains $_.executorId }).Count
Check 'assignee=teamless：条数 = 交班「执行人未编班组」行，每条都有执行人、且这个执行人不在任何班组目录里' `
    (($qTeamless.total -eq [int]$teamlessRow[0].total) -and ($tlNullCount -eq 0) -and ($tlInTeamCount -eq 0)) `
    "清单=$($qTeamless.total) 交班=$($teamlessRow[0].total) 空执行人=$tlNullCount 目录内=$tlInTeamCount"

$realTeamSum = (@($hTeam.rows | Where-Object { [string]::IsNullOrWhiteSpace([string]$_.bucket) } | Measure-Object -Property total -Sum).Sum)
$bucketSum = [int]$noneRow[0].total + [int]$teamlessRow[0].total
Check '派单维度三分（真实班组 + 未派单 + 未编班组）合计 = 当天清单 total（同一批任务不丢不重）' `
    (($bucketSum + $realTeamSum) -eq $adminTotal) `
    "三分=$bucketSum+$realTeamSum/$adminTotal"

$badAssignee = Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=nope" -Token $admin.data.token
Check 'assignee 非法取值 → 400 且文案点名只支持两个值（不给空清单）' `
    ($badAssignee.StatusCode -eq 400 -and ([string]$badAssignee.Content).Contains('只支持 none')) `
    "HTTP $($badAssignee.StatusCode) $($badAssignee.Content)"

$noneMine = Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=none&mine=true" -Token $admin.data.token
Check 'assignee=none + mine=true → 400（「没有执行人」与「执行人是我」同给是空集，直接拒绝）' `
    ($noneMine.StatusCode -eq 400 -and ([string]$noneMine.Content).Contains('不能同时传')) `
    "HTTP $($noneMine.StatusCode) $($noneMine.Content)"

$tlTeam = Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=teamless&teamName=%E6%97%A9%E7%8F%AD%E7%BB%84" -Token $admin.data.token
Check 'assignee=teamless + teamName → 400（「不在任何班组」与「在某班组」互斥）' `
    ($tlTeam.StatusCode -eq 400 -and ([string]$tlTeam.Content).Contains('不能同时传')) `
    "HTTP $($tlTeam.StatusCode) $($tlTeam.Content)"

$qNoneOrg = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=none&orgId=1" -Token $admin.data.token)).data.total
Check 'assignee=none + orgId 叠乘：条数不超过单独筛「未派单」（院区在派单维度之上再收一层）' `
    (($qNoneOrg -le $qNone.total) -and ($qNoneOrg -ge 0)) `
    "未派单+院区=$qNoneOrg 未派单=$($qNone.total)"

$expNone = Req -Path "/api/v1/care-tasks/export?shiftDate=$today&assignee=none" -Token $admin.data.token
Check '导出带 assignee：行数与清单 total 同一份口径' `
    ($expNone.StatusCode -eq 200 -and [int](@($expNone.Headers['X-Report-Rows'])[0]) -eq $qNone.total) `
    "HTTP $($expNone.StatusCode) rows=$($expNone.Headers['X-Report-Rows']) 清单=$($qNone.total)"

$t2None = Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=none" -Token $t2h.data.token
$t2NoneBody = J $t2None
Check '跨租户：T2 也能按「未派单」筛，且不串租户（条数 ≤ 自己清单 total）' `
    ($t2None.StatusCode -eq 200 -and [int]$t2NoneBody.data.total -le $t2ListTotal) `
    "HTTP $($t2None.StatusCode) total=$($t2NoneBody.data.total)/$t2ListTotal"


# --- v5.44 批量派单：把「未派单」的待执行任务整批派给一个人（整批全或无） ---
$s1h = Login 'DEMO' 'staff1'
$s2h = Login 'DEMO' 'staff2'
$staff1Id = [int]$s1h.data.userId
$staff2Id = [int]$s2h.data.userId

function NewBaTask {
    param([string]$Slot, [string]$Content, $ExecId)
    $b = @{ elderId = $elderId; shiftDate = $today; timeSlot = $Slot; content = $Content; orgId = 1 }
    if ($null -ne $ExecId) { $b['executorId'] = $ExecId }
    $resp = Req -Method POST -Path '/api/v1/care-tasks' -Token $admin.data.token -Body $b
    if ($resp.StatusCode -ne 200) { return 0 }
    return [long](J $resp).data.id
}

$ba1 = NewBaTask -Slot '晚' -Content "批量派单 A $rand"
$ba2 = NewBaTask -Slot '夜间' -Content "批量派单 B $rand"
$ba3 = NewBaTask -Slot '晚' -Content "批量派单 C $rand"
$baDone = NewBaTask -Slot '晚' -Content "批量派单 D 已完成 $rand" -ExecId $staff1Id
Check '批量派单前置：4 条测试任务建好（3 条未派单 + 1 条派给王护理、待做完）' `
    (($ba1 -gt 0) -and ($ba2 -gt 0) -and ($ba3 -gt 0) -and ($baDone -gt 0)) "ids=$ba1,$ba2,$ba3,$baDone"

$r = Req -Method POST -Path "/api/v1/care-tasks/$baDone/done" -Token $s1h.data.token -Body @{ note = '批量派单前置' }
Check '前置任务被王护理做完（后面验「已完成不能派」）' `
    ($r.StatusCode -eq 200 -and (J $r).data.status -eq 'DONE') "HTTP $($r.StatusCode)"

$noneAfterCreate = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=none" -Token $admin.data.token)).data.total
Check '新建 3 条未派单后，交班「未派单」同源计数 +3（页面那个数和清单同一份口径）' `
    ($noneAfterCreate -eq ($qNone.total + 3)) "现在=$noneAfterCreate 原来=$($qNone.total)"

$baBody = @{ ids = @($ba1, $ba2); executorId = $staff1Id }
$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body $baBody
$j = J $r
Check '批量派单 2 条给王护理 → 200，requested=assigned=2、orgMoved=0、executorId 回显' `
    ($r.StatusCode -eq 200 -and $j.data.requested -eq 2 -and $j.data.assigned -eq 2 -and [int]$j.data.orgMoved -eq 0 -and [int]$j.data.executorId -eq $staff1Id) `
    "HTTP $($r.StatusCode) $($r.Content)"

$lst = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&elderId=$elderId&size=200" -Token $admin.data.token)).data
$hit = @($lst.records | Where-Object { $_.id -eq $ba1 -or $_.id -eq $ba2 })
$hitBad = @($hit | Where-Object { [int]$_.executorId -ne $staff1Id }).Count
Check '派出去的 2 条在清单里执行人就是王护理（真写进库，不只是响应体）' `
    (($hit.Count -eq 2) -and ($hitBad -eq 0)) "命中=$($hit.Count) 执行人不符=$hitBad"

$noneAfterAssign = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=none" -Token $admin.data.token)).data.total
Check '派出 2 条后「未派单」-2：点进去的清单与页面上那个数字同源' `
    ($noneAfterAssign -eq ($noneAfterCreate - 2)) "派出后=$noneAfterAssign 派出前=$noneAfterCreate"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body $baBody
Check '同一批再派一次 → 400「已经有执行人」（不静默跳过、不覆盖别人）' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('已经有执行人')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @($baDone); executorId = $staff1Id }
Check '已完成的任务不能派 → 400 点名「只有「待执行」的能派」' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('只有「待执行」的能派')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @(); executorId = $staff1Id }
Check 'ids 空 → 400「ids 不能为空」（空批不算成功）' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('ids 不能为空')) "HTTP $($r.StatusCode) $($r.Content)"

$ids201 = @(1..201 | ForEach-Object { $ba3 })
$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = $ids201; executorId = $staff1Id }
Check '一次 201 条 → 400「一次最多派 200 条」（上限存在是为了整批事务可控）' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('一次最多派')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @(0); executorId = $staff1Id }
Check 'ids 含 0 → 400「ids 含非法值」' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('非法值')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @($ba3) }
Check '没给 executorId → 400「要派给谁先说清」（不默认派给操作人）' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('executorId 不能为空')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @($ba3); executorId = 2 }
Check '执行人不在派单目录（管理员自己没有执行权限）→ 400「不在你的派单范围」' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('不在你的派单范围')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @($ba3); executorId = $staff2Id }
Check '跨院区派单（任务在院区 1、执行人在院区 4）→ 400「跨院区不能直接派」' `
    ($r.StatusCode -eq 400 -and ([string]$r.Content).Contains('跨院区')) "HTTP $($r.StatusCode) $($r.Content)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $s1h.data.token -Body @{ ids = @($ba3); executorId = $staff1Id }
Check '护理员调批量派单 → 403（派活是管理侧的事）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Body @{ ids = @($ba3); executorId = $staff1Id }
Check '无 token → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$ba4 = NewBaTask -Slot '夜间' -Content "批量派单 E 去重 $rand"
$r = Req -Method POST -Path '/api/v1/care-tasks/bulk-assign' -Token $admin.data.token -Body @{ ids = @($ba4, $ba4); executorId = $staff1Id }
$j = J $r
Check '同一个 id 传两遍 → 去重后 requested=assigned=1（不重复派、不报错）' `
    ($r.StatusCode -eq 200 -and $j.data.requested -eq 1 -and $j.data.assigned -eq 1) "HTTP $($r.StatusCode) $($r.Content)"

foreach ($tid in @($ba1, $ba2, $ba3, $ba4, $baDone)) {
    Req -Method DELETE -Path "/api/v1/care-tasks/$tid" -Token $admin.data.token | Out-Null
}
$noneEnd = (J (Req -Path "/api/v1/care-tasks?shiftDate=$today&size=1&assignee=none" -Token $admin.data.token)).data.total
Check '收尾删掉 5 条测试任务后，「未派单」回到原值（不给别的组留脏数据）' `
    ($noneEnd -eq $qNone.total) "收尾=$noneEnd 原值=$($qNone.total)"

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
