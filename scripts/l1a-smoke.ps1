#!/usr/bin/env pwsh
# L1a 长者档案组端到端冒烟。前置：dev-up 跑过（含 seed_l1a_perms）、应用在 $BaseUrl。
# 覆盖 8 张表：档案 / 联系人 / 床位 / 入住流水 / 评估 / 同意台账 / 家属授权（+ family_auth_scopes）
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Password = 'Kangyang@123'
)
$ErrorPolicy = 'Stop'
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

$ID_CARD = '510101194001011234'
$PHONE   = '13800001234'
$ID_MASK = '510101********1234'
$PH_MASK = '138****1234'
$rand = Get-Random -Maximum 99999
$elderNo = "SMK-$rand"

# --- 登录与权限点 ---
$admin = Login 'DEMO' 'admin'
$tok = $admin.data.token
$need = @('data.elder.manage', 'data.bed.manage', 'data.assess.manage', 'data.consent.manage')
$have = @($admin.data.perms)
Check 'admin 登录且含 4 个 data 权限点' ((($need | Where-Object { $have -notcontains $_ }).Count) -eq 0) "perms=$($have -join ',')"

$staff = Login 'DEMO' 't1staff'
$tokStaff = $staff.data.token

$r = Req -Path '/api/v1/elders' -Token $tokStaff
Check 't1staff 访问 /elders → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 建档 ---
$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderNo = $elderNo; name = '冒烟老人'; gender = 'FEMALE'; birthDate = '1940-01-01'
    idCard = $ID_CARD; phone = $PHONE; address = '成都市金牛区测试路 1 号'; bloodType = 'A'
    allergies = @('青霉素'); medicalHistory = @('高血压 10 年'); chronicDiseases = @('高血压'); careLevel = '半失能'
}
$j = J $r
$elderId = $j.data.id
$noPlain = ($r.Content -notmatch $ID_CARD) -and ($r.Content -notmatch $PHONE)
Check "POST /elders 建档 $elderNo" ($r.StatusCode -eq 200 -and $elderId) "id=$elderId 无明文=$noPlain"
Check '身份证/手机只回脱敏值' (($j.data.idCardMask -eq $ID_MASK) -and ($j.data.phoneMask -eq $PH_MASK)) "idCardMask=$($j.data.idCardMask) phoneMask=$($j.data.phoneMask)"
Check '过敏史按 JSON 数组回读' (@($j.data.allergies).Count -eq 1) "allergies=$($j.data.allergies | ConvertTo-Json -Compress)"

$r = Req -Path "/api/v1/elders/$elderId" -Token $tok
$j = J $r
Check 'GET /elders/{id} 年龄按生日算' ($r.StatusCode -eq 200 -and $j.data.age -gt 80) "age=$($j.data.age) status=$($j.data.status)"
Check '默认状态 IN_CARE' ($j.data.status -eq 'IN_CARE') "status=$($j.data.status)"

$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{ elderNo = $elderNo; name = '重复编号' }
Check '重复院内编号 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode) $($j.message)"

$r = Req -Method PATCH -Path "/api/v1/elders/$elderId" -Token $tok -Body @{ careLevel = '失能'; remark = '冒烟备注' }
$j = J $r
Check 'PATCH 档案改护理等级' ($r.StatusCode -eq 200 -and $j.data.careLevel -eq '失能') "careLevel=$($j.data.careLevel)"

$r = Req -Method PATCH -Path "/api/v1/elders/$elderId" -Token $tok -Body @{ idCard = $ID_MASK }
Check 'PATCH 提交掩码身份证 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 联系人 ---
$r = Req -Method POST -Path "/api/v1/elders/$elderId/contacts" -Token $tok -Body @{ name = '张亲属'; relation = '女儿'; phone = $PHONE; isEmergency = 1; priority = 1 }
$j = J $r
$contactId = $j.data.id
Check 'POST 联系人（手机脱敏）' ($r.StatusCode -eq 200 -and $j.data.phoneMask -eq $PH_MASK) "id=$contactId phoneMask=$($j.data.phoneMask)"

$r = Req -Path "/api/v1/elders/$elderId/contacts" -Token $tok
$j = J $r
Check 'GET 联系人列表' ($r.StatusCode -eq 200 -and @($j.data).Count -eq 1) "count=$(@($j.data).Count)"

$r = Req -Method PATCH -Path "/api/v1/elders/$elderId/contacts/$contactId" -Token $tok -Body @{ priority = 9 }
$j = J $r
Check 'PATCH 联系人优先级' ($r.StatusCode -eq 200 -and $j.data.priority -eq 9) "priority=$($j.data.priority)"

$r = Req -Method DELETE -Path "/api/v1/elders/$elderId/contacts/$contactId" -Token $tok
$r2 = Req -Path "/api/v1/elders/$elderId/contacts" -Token $tok
$c2 = (J $r2).data
Check 'DELETE 联系人后列表为 0' ($r.StatusCode -eq 200 -and @($c2).Count -eq 0) "count=$(@($c2).Count)"

# --- 床位 ---
$r = Req -Method POST -Path '/api/v1/beds' -Token $tok -Body @{ orgId = 1; roomNo = 'R-' + $rand; bedNo = "A-$rand"; bedType = '护理床' }
$j = J $r
$bedA = $j.data.id
Check "POST 床位 A-$rand" ($r.StatusCode -eq 200 -and $j.data.status -eq 'IDLE') "id=$bedA status=$($j.data.status)"

$r = Req -Method POST -Path '/api/v1/beds' -Token $tok -Body @{ orgId = 1; roomNo = 'R-' + $rand; bedNo = "A-$rand"; bedType = '护理床' }
Check '同组织同床位号 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method PATCH -Path "/api/v1/beds/$bedA" -Token $tok -Body @{ status = 'OCCUPIED' }
Check '手工改床位为 OCCUPIED → 400（只能由入住流程写）' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method PATCH -Path "/api/v1/beds/$bedA" -Token $tok -Body @{ status = 'MAINTENANCE' }
Check '手工改床位为 MAINTENANCE → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$null = Req -Method PATCH -Path "/api/v1/beds/$bedA" -Token $tok -Body @{ status = 'IDLE' }

$r = Req -Method POST -Path '/api/v1/beds' -Token $tok -Body @{ orgId = 1; roomNo = 'R-' + $rand; bedNo = "B-$rand" }
$j = J $r
$bedB = $j.data.id
Check "POST 床位 B-$rand" ($r.StatusCode -eq 200 -and $bedB) "id=$bedB"

# --- 入住 / 转床 / 暂离 / 退院 ---
$r = Req -Method POST -Path "/api/v1/elders/$elderId/admissions" -Token $tok -Body @{ type = 'ADMISSION'; toBedId = $bedA; reason = '首次入住' }
$j = J $r
Check 'POST 入住（ADMISSION）' ($r.StatusCode -eq 200 -and $j.data.type -eq 'ADMISSION') "id=$($j.data.id)"

$e = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data
$b = (J (Req -Path "/api/v1/beds/$bedA" -Token $tok)).data
Check '入住后档案指向床位且状态 IN_CARE' (($e.currentBedId -eq $bedA) -and ($e.status -eq 'IN_CARE') -and ($null -ne $e.admittedAt)) "bed=$($e.currentBedId) status=$($e.status) admittedAt=$($e.admittedAt)"
Check '入住后床位变成 OCCUPIED' ($b.status -eq 'OCCUPIED') "status=$($b.status)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/admissions" -Token $tok -Body @{ type = 'ADMISSION'; toBedId = $bedB }
Check '在住再入住 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/admissions" -Token $tok -Body @{ type = 'TRANSFER'; toBedId = $bedB; reason = '换房' }
$j = J $r
Check 'POST 转床（TRANSFER）' ($r.StatusCode -eq 200 -and $j.data.fromBedId -eq $bedA -and $j.data.toBedId -eq $bedB) "from=$($j.data.fromBedId) to=$($j.data.toBedId)"

$e = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data
$bA = (J (Req -Path "/api/v1/beds/$bedA" -Token $tok)).data
$bB = (J (Req -Path "/api/v1/beds/$bedB" -Token $tok)).data
Check '转床后：旧床 IDLE / 新床 OCCUPIED / 档案指向新床' (($bA.status -eq 'IDLE') -and ($bB.status -eq 'OCCUPIED') -and ($e.currentBedId -eq $bedB)) "old=$($bA.status) new=$($bB.status) elder.bed=$($e.currentBedId)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/admissions" -Token $tok -Body @{ type = 'LEAVE'; reason = '外出就医' }
$e = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data
$bB = (J (Req -Path "/api/v1/beds/$bedB" -Token $tok)).data
Check 'POST 暂离后床位仍占用（保留床位）' ($r.StatusCode -eq 200 -and $bB.status -eq 'OCCUPIED') "status=$($bB.status)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/admissions" -Token $tok -Body @{ type = 'DISCHARGE'; reason = '退院' }
$e = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data
$bB = (J (Req -Path "/api/v1/beds/$bedB" -Token $tok)).data
Check '退院后：档案 LEFT + 清床位 + 退院时间' (($r.StatusCode -eq 200) -and ($e.status -eq 'LEFT') -and ($null -eq $e.currentBedId) -and ($null -ne $e.dischargedAt)) "status=$($e.status) bed=$($e.currentBedId) dischargedAt=$($e.dischargedAt)"
Check '退院后床位回到 IDLE' ($bB.status -eq 'IDLE') "status=$($bB.status)"

$r = Req -Path "/api/v1/elders/$elderId/admissions" -Token $tok
$j = J $r
Check 'GET 入住流水 4 条且含四种类型' (@($j.data).Count -eq 4 -and (@($j.data | ForEach-Object { $_.type }) -join ',' -eq 'DISCHARGE,LEAVE,TRANSFER,ADMISSION')) "count=$(@($j.data).Count) types=$(@($j.data | ForEach-Object { $_.type }) -join ',')"

# --- 评估（版本化）---
$r = Req -Method POST -Path "/api/v1/elders/$elderId/assessments" -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    assessmentType = 'ABILITY'; scaleCode = 'MZ_42195'; scaleVersion = 'V1.0'; purpose = 'ASSESSMENT'
    score = '72.5'; level = '半失能'; conclusion = '部分自理'; riskItems = @{ fall = '低'; choke = '中' }
}
$j = J $r
Check 'POST 评估第 1 版' ($r.StatusCode -eq 200 -and $j.data.versionNo -eq 1) "versionNo=$($j.data.versionNo) score=$($j.data.score)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/assessments" -Token $tok -Body @{
    assessmentType = 'ABILITY'; scaleCode = 'MZ_42195'; scaleVersion = 'V1.0'; purpose = 'REVIEW'
    score = '68'; level = '失能'; conclusion = '复评下降'
}
$j = J $r
Check '同量表再评 → versionNo=2' ($r.StatusCode -eq 200 -and $j.data.versionNo -eq 2) "versionNo=$($j.data.versionNo)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/assessments" -Token $tok -Body @{
    assessmentType = 'SAFETY'; scaleCode = 'GB38600_RISK'; scaleVersion = 'V2.0'; purpose = 'ASSESSMENT'
    level = '低风险'; validUntil = '2027-06-30'
}
$j = J $r
Check '换量表 → 独立版本从 1 起' ($r.StatusCode -eq 200 -and $j.data.versionNo -eq 1) "versionNo=$($j.data.versionNo)"

$r = Req -Path "/api/v1/elders/$elderId/assessments" -Token $tok
$j = J $r
Check 'GET 评估列表 3 条' (@($j.data).Count -eq 3) "count=$(@($j.data).Count)"

# --- v5.59：等级留空按总分自动分档（MZ_42195 演示口径），人工填的不动 ---
$r = Req -Method POST -Path "/api/v1/elders/$elderId/assessments" -Token $tok -Body @{
    assessmentType = 'ABILITY'; scaleCode = 'MZ_42195'; scaleVersion = 'V1.0'; purpose = 'REVIEW'
    score = '85'; conclusion = '自动分档用例'
}
$j = J $r
Check 'v5.59 等级留空 + 85 分 → 自动 轻度失能' ($r.StatusCode -eq 200 -and $j.data.level -eq '轻度失能' -and $j.data.levelAuto -eq $true -and $j.data.levelSource -eq 'AUTO') "level=$($j.data.level) auto=$($j.data.levelAuto) src=$($j.data.levelSource)"
Check 'v5.59 自动分档带出规则原文（标注演示口径）' ($j.data.levelRule -like '*MZ_42195 演示分档*' -and $j.data.levelRule -like '*待机构确认*') "rule=$($j.data.levelRule)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/assessments" -Token $tok -Body @{
    assessmentType = 'ABILITY'; scaleCode = 'MZ_42195'; scaleVersion = 'V1.0'; purpose = 'REVIEW'
    score = '72.5'; level = '半失能'
}
$j = J $r
Check 'v5.59 人工填了等级 → 不被自动覆盖（72.5 本会算轻度失能）' ($r.StatusCode -eq 200 -and $j.data.level -eq '半失能' -and $null -eq $j.data.levelAuto -and $j.data.levelSource -eq 'MANUAL') "level=$($j.data.level) auto=$($j.data.levelAuto) src=$($j.data.levelSource)"

$r = Req -Method POST -Path "/api/v1/elders/$elderId/assessments" -Token $tok -Body @{
    assessmentType = 'SAFETY'; scaleCode = 'GB38600_RISK'; scaleVersion = 'V2.0'; purpose = 'REVIEW'
    score = '12'
}
$j = J $r
Check 'v5.59 没有分档规则的量表 + 留空等级 → 不瞎猜、提示人工填' ($r.StatusCode -eq 200 -and $null -eq $j.data.level -and $j.data.levelRule -like '*未定义自动分档*') "level=$($j.data.level) rule=$($j.data.levelRule)"

$r = Req -Path "/api/v1/elders/$elderId/assessments" -Token $tok
$j = J $r
Check 'v5.59 GET 评估列表 6 条（原 3 + 自动分档用例 3）' (@($j.data).Count -eq 6) "count=$(@($j.data).Count)"

$r = Req -Path "/api/v1/elders/$elderId/assessments" -Token $tokStaff
Check 't1staff 访问评估 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 同意台账 ---
$r = Req -Method POST -Path '/api/v1/consents' -Token $tok -Body @{
    subjectType = 'ELDER'; subjectId = $elderId; elderId = $elderId; consentType = 'HEALTH_INFO'
    purpose = '健康信息处理'; consentVersion = 'v2026.01'; channel = 'E_SIGN'
    consentTextSnapshot = '本人同意为照护目的处理健康信息（冒烟文本）'
}
$j = J $r
$consentId = $j.data.id
Check 'POST 同意台账（自动算 SHA-256）' ($r.StatusCode -eq 200 -and $j.data.consentTextHash.Length -eq 64) "hashLen=$($j.data.consentTextHash.Length)"

$r = Req -Method POST -Path '/api/v1/consents' -Token $tok -Body @{
    subjectType = 'AGENT'; subjectId = 1; consentType = 'SENSITIVE'; purpose = '代理人处理'; consentVersion = 'v2026.01'
}
Check 'AGENT 缺 elderId → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/consents/$consentId/revoke" -Token $tok
$j = J $r
Check '同意撤销写 revokedAt' ($r.StatusCode -eq 200 -and $null -ne $j.data.revokedAt) "revokedAt=$($j.data.revokedAt)"

$r = Req -Method POST -Path "/api/v1/consents/$consentId/revoke" -Token $tok
Check '二次撤销 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/consents?elderId=$elderId" -Token $tok
$j = J $r
Check 'GET 同意台账（按老人过滤）' ($r.StatusCode -eq 200 -and @($j.data).Count -eq 1) "count=$(@($j.data).Count)"

# --- 家属授权 ---
$famUser = "fam$rand"
$null = Req -Method POST -Path '/api/v1/users' -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    username = $famUser; password = 'Family@12345'; realName = '冒烟家属'; userType = 'FAMILY'; status = 1
}
$r = Req -Path ('/api/v1/users?keyword=' + $famUser) -Token $tok
$j = J $r
$famId = (@($j.data.records) | Where-Object { $_.username -eq $famUser }).id
Check "建 FAMILY 账号 $famUser" ($null -ne $famId) "id=$famId"

$r = Req -Method POST -Path '/api/v1/family-auths' -Token $tok -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
    elderId = $elderId; userId = $famId; relation = '女儿'; validFrom = '2026-12-01'
    authScope = @{ modules = @('profile', 'assessment') }
    scopes = @(
        @{ scopeType = 'MODULE'; scopeKey = 'profile'; permission = 'READ' },
        @{ scopeType = 'MODULE'; scopeKey = 'assessment'; permission = 'READ' }
    )
}
$j = J $r
$authId = $j.data.authorizationId
Check 'POST 家属授权（含 2 条明细）' ($r.StatusCode -eq 200 -and @($j.data.scopeIds).Count -eq 2) "authId=$authId scopes=$(@($j.data.scopeIds).Count)"

$r = Req -Path "/api/v1/family-auths/$authId/scopes" -Token $tok
$j = J $r
Check 'GET 授权明细 2 条' (@($j.data).Count -eq 2) "count=$(@($j.data).Count) keys=$(@($j.data | ForEach-Object { $_.scopeKey }) -join ',')"

$r = Req -Method POST -Path '/api/v1/family-auths' -Token $tok -Body @{ elderId = $elderId; userId = $famId; relation = '女儿' }
Check '同一家属重复授权（ACTIVE 唯一键）→ 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/family-auths/$authId/revoke" -Token $tok
$j = J $r
Check '撤销家属授权 → REVOKED' ($r.StatusCode -eq 200 -and $j.data.status -eq 'REVOKED') "status=$($j.data.status)"

$r = Req -Method POST -Path '/api/v1/family-auths' -Token $tok -Body @{ elderId = $elderId; userId = $famId; relation = '女儿'; validFrom = '2026-12-26'; scopes = @(@{ scopeType = 'MODULE'; scopeKey = 'profile'; permission = 'READ' }) }
Check '撤销后再授予成功（生成列释放唯一键）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/family-auths?elderId=$elderId" -Token $tok
$j = J $r
$activeCount = @($j.data | Where-Object { $_.status -eq 'ACTIVE' }).Count
$revokedCount = @($j.data | Where-Object { $_.status -eq 'REVOKED' }).Count
Check '授权历史留痕：1 条生效 + 1 条已撤销' (($activeCount -eq 1) -and ($revokedCount -eq 1)) "active=$activeCount revoked=$revokedCount"

$r = Req -Method POST -Path '/api/v1/family-auths' -Token $tok -Body @{ elderId = $elderId; userId = 1; relation = '测试' }
Check '非 FAMILY 账号授权 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

# --- 档案批量导出 CSV（v4.9）---
# 导出与列表共用同一份筛选条件，这里用 keyword 精确锁定本档案，避免依赖库里其他行
function CsvDataRows([string]$text) {
    @((($text.TrimStart([char]0xFEFF) -split "`r?`n")) | Where-Object { $_ -ne '' -and -not $_.StartsWith('#') })
}

$r = Req -Path ("/api/v1/elders/export?keyword=" + $elderNo) -Token $tok
$csv = [string]$r.Content
Check 'GET /elders/export → 200 + text/csv' ($r.StatusCode -eq 200 -and (($r.Headers['Content-Type'] -join '') -like 'text/csv*')) "HTTP $($r.StatusCode) type=$($r.Headers['Content-Type'])"
Check '导出正文首字符是 BOM' ($csv.StartsWith([string][char]0xFEFF)) "first=$($csv.Substring(0,1))"

$lines = CsvDataRows $csv
$head = $lines[0]
Check '导出表头 12 列逐字' ($head -eq 'ID,院内编号,姓名,性别,出生日期,年龄,状态,护理等级,归属院区,当前床位ID,入住时间,建档时间') "head=$head"
$reportRows = [int](($r.Headers['X-Report-Rows'] -join ''))
Check 'X-Report-Rows 与数据行自洽' ($reportRows -eq ($lines.Count - 1)) "hdr=$reportRows dataRows=$($lines.Count - 1)"

$listSame = J (Req -Path ("/api/v1/elders?keyword=" + $elderNo) -Token $tok)
Check '导出行数与列表 total 对账' ($reportRows -eq [int]$listSame.data.total) "export=$reportRows list=$($listSame.data.total)"

# 只查表头与数据行：尾注里本身写着"不含身份证与手机号"这句说明，不能连说明一起排除
$csvBody = (@(($csv -split "`r?`n") | Where-Object { -not $_.StartsWith('#') }) -join "`n")
Check '导出表头与数据行不含身份证/手机号' ((-not $csvBody.Contains('身份证')) -and (-not $csvBody.Contains('手机')) -and (-not $csvBody.Contains($ID_CARD)) -and (-not $csvBody.Contains($PHONE))) '表头与数据行均无敏感字段'
Check '导出文件名带租户与状态档' ((($r.Headers['Content-Disposition'] -join '') -match 'attachment; filename="elders-\d+-all-\d{12}\.csv"')) "cd=$($r.Headers['Content-Disposition'])"
$tail = @(($csv -split "`r?`n") | Where-Object { $_.StartsWith('#') })
Check '导出尾注 4 条（筛选/条数/状态口径/敏感字段）' ($tail.Count -eq 4) "tail=$($tail.Count)"

$r = Req -Path ("/api/v1/elders/export?keyword=" + $elderNo + '&status=DECEASED') -Token $tok
$csv2 = [string]$r.Content
Check 'status 过滤后只剩表头（0 数据行）' ($r.StatusCode -eq 200 -and ((CsvDataRows $csv2).Count - 1) -eq 0) "HTTP $($r.StatusCode) rows=$((CsvDataRows $csv2).Count - 1)"

$r = Req -Path '/api/v1/elders/export' -Token $tokStaff
Check '无 data.elder.manage 的账号导出 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 档案批量置回公共池（v4.9）---
# 造一条"在住"档案用来验整批退回：$bedA 退院后是 IDLE，可以再住人
$elderNoB = "$elderNo-B"
$null = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{ elderNo = $elderNoB; name = '冒烟在住老人'; gender = 'MALE'; birthDate = '1945-06-01'; orgId = 1 }
$elderIdB = (@((J (Req -Path ('/api/v1/elders?keyword=' + $elderNoB) -Token $tok)).data.records))[0].id
$r = Req -Method POST -Path "/api/v1/elders/$elderIdB/admissions" -Token $tok -Body @{ type = 'ADMISSION'; toBedId = $bedA; reason = '批量用例' }
Check "造在住档案 $elderNoB 入住 $bedA" ($r.StatusCode -eq 200 -and $null -ne $elderIdB) "HTTP $($r.StatusCode) id=$elderIdB"

$r = Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tok -Body @{ ids = @() }
Check '批量置公共池：空 ids → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tok -Body @{ ids = @(999999) }
Check '批量置公共池：不存在 id → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tok -Body @{ ids = @(1..201 | ForEach-Object { 1 }) }
Check '批量置公共池：超 200 条 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"
$r = Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tokStaff -Body @{ ids = @($elderId) }
Check '批量置公共池：无 data.elder.manage → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# 整批全或无：退院档案（有归属）+ 在住档案 → 整批 400，可清那条的归属一个字都不能动
$null = Req -Method PATCH -Path "/api/v1/elders/$elderId" -Token $tok -Body @{ orgId = 1 }
$before = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data.orgId
$r = Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tok -Body @{ ids = @($elderId, $elderIdB) }
$after = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data.orgId
Check '整批含在住档案 → 400 且整批回滚' ($r.StatusCode -eq 400 -and $null -ne $before -and $before -eq $after) "HTTP $($r.StatusCode) before=$before after=$after"

$j = J (Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tok -Body @{ ids = @($elderId) })
Check '置回公共池 1 条 → cleared=1' ($j.data.requested -eq 1 -and $j.data.cleared -eq 1 -and $j.data.skipped -eq 0) "req=$($j.data.requested) cleared=$($j.data.cleared)"
$e = (J (Req -Path "/api/v1/elders/$elderId" -Token $tok)).data
Check '置回后档案归属为空（公共池）' ($null -eq $e.orgId) "orgId=$($e.orgId)"

$j = J (Req -Method POST -Path '/api/v1/elders/bulk-public-pool' -Token $tok -Body @{ ids = @($elderId) })
Check '重复置回 → skipped=1 且仍 200' ($j.data.requested -eq 1 -and $j.data.cleared -eq 0 -and $j.data.skipped -eq 1) "cleared=$($j.data.cleared) skipped=$($j.data.skipped)"

# 收尾：退院 + 删档，床位回到 IDLE，不给后面留脏数据
$null = Req -Method POST -Path "/api/v1/elders/$elderIdB/admissions" -Token $tok -Body @{ type = 'DISCHARGE'; reason = '批量用例收尾' }
$r = Req -Method DELETE -Path "/api/v1/elders/$elderIdB" -Token $tok
Check "清理在住档案 $elderNoB" ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 逻辑删除与同编号重建 ---
$r = Req -Method DELETE -Path "/api/v1/elders/$elderId" -Token $tok
Check 'DELETE 档案（逻辑删除）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/elders/$elderId" -Token $tok
Check '删后 GET → 404' ($r.StatusCode -eq 404) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/elders' -Token $tok -Body @{ elderNo = $elderNo; name = '同编号重建' }
Check '删后同编号可重建（active_elder_no 生成列）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode) $($r.Content)"

# --- 跨租户隔离 ---
$t2 = Login 'T2' 't2admin'
$tokT2 = $t2.data.token
$r = Req -Path "/api/v1/elders?page=1&size=20" -Token $tokT2
$j = J $r
$leak = @($j.data.records | Where-Object { $_.elderNo -eq $elderNo }).Count
Check 't2admin 看不到租户1 档案' ($leak -eq 0) "leak=$leak total=$($j.data.total)"

$script:rows | Format-Table -AutoSize
if ($script:rows.Where({ $_.结果 -eq 'FAIL' }).Count -gt 0) {
    Write-Host '有 FAIL 用例。' -ForegroundColor Red
    exit 1
}
Write-Host "全部通过（$($script:rows.Count) 条）。" -ForegroundColor Green
