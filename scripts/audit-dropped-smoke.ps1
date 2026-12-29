#!/usr/bin/env pwsh
# 审计落盘兜底冒烟（v5.71）：audit_logs 写不进去时，那一条要进 logs/audit-dropped.jsonl，而不是只打日志。
# 手法：把 audit_logs 表临时改名 → 触发一次带 @Audit 的业务请求（POST /elders）→ 看落盘行数与内容 → 改回来。
# 前置：应用在 $BaseUrl；Docker 容器 kangyang-mysql 可 exec；库 $Db。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Db = 'kangyang_poc',
    [string]$PlatformUser = 'platform',
    [string]$Password = 'Kangyang@123'
)
$ErrorActionPreference = 'Stop'
$script:rows = @()

function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:rows += [pscustomobject]@{ 用例 = $name; 结果 = if ($ok) { 'PASS' } else { 'FAIL' }; 详情 = $detail }
}

function Req {
    param([string]$Method = 'GET', [string]$Path, [string]$Token, $Body)
    $p = @{ Method = $Method; Uri = "$BaseUrl$Path"; SkipHttpErrorCheck = $true; TimeoutSec = 60 }
    $h = @{}
    if ($Token) { $h['Authorization'] = "Bearer $Token" }
    if ($null -ne $Body) {
        $json = if ($Body -is [string]) { $Body } else { $Body | ConvertTo-Json -Compress -Depth 6 }
        $p.Body = [Text.Encoding]::UTF8.GetBytes($json)
        $h['Content-Type'] = 'application/json; charset=utf-8'
    }
    if ($h.Count -gt 0) { $p.Headers = $h }
    Invoke-WebRequest @p
}

# actuator 端点回 application/vnd.spring-boot.actuator.v3+json 不带 charset，Content 会是 byte[]
function J($resp) {
    $c = $resp.Content
    if ($c -is [byte[]]) { $c = [Text.Encoding]::UTF8.GetString($c) }
    $c | ConvertFrom-Json
}

# 直接给 mysql 传 -e（不走 stdin 管道）
function Sql([string]$q) {
    & docker exec -e MYSQL_PWD=root kangyang-mysql mysql -uroot -N -B --default-character-set=utf8mb4 -D $Db -e $q 2>$null
}

function TableExists([string]$name) {
    $n = Sql "select count(*) from information_schema.tables where table_schema='$Db' and table_name='$name'"
    return ([int]($n | Select-Object -First 1)) -gt 0
}

# --- 0. 自愈：上一次跑到一半崩掉时表名会停在 audit_logs_dropx ---
if (TableExists 'audit_logs_dropx') {
    Sql 'RENAME TABLE audit_logs_dropx TO audit_logs' | Out-Null
}
Check '起点：audit_logs 表在、无残留的 audit_logs_dropx' ((TableExists 'audit_logs') -and -not (TableExists 'audit_logs_dropx')) 'pre-flight'

# --- 1. 登录（此时库正常，审计能进库） ---
$r = Req -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = $PlatformUser; password = $Password }
$ptok = (J $r).data.token
Check '平台登录 → 200 且拿到 token' ($r.StatusCode -eq 200 -and $ptok) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = 'admin'; password = $Password }
$ttok = (J $r).data.token
Check '租户 admin 登录 → 200 且拿到 token' ($r.StatusCode -eq 200 -and $ttok) "HTTP $($r.StatusCode)"

# --- 2. 端点本身 ---
$r = Req -Path '/api/v1/platform/audit-dropped'
Check '落盘统计未登录 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/platform/audit-dropped?recent=0' -Token $ttok
Check '落盘统计用租户 token → 403（平台通道专用）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$st0 = (J (Req -Path '/api/v1/platform/audit-dropped?recent=0' -Token $ptok)).data
Check '落盘统计 → 200，返回 file/lines/appendedInThisProcess' ($st0.file -and $null -ne $st0.lines -and $null -ne $st0.appendedInThisProcess) "file=$($st0.file) lines=$($st0.lines) appended=$($st0.appendedInThisProcess)"
$baseLines = [long]$st0.lines
$baseAppended = [long]$st0.appendedInThisProcess

# --- 3. 把 audit_logs 藏起来，触发一次带审计的写请求 ---
$rand = Get-Random -Maximum 99999
Sql 'RENAME TABLE audit_logs TO audit_logs_dropx' | Out-Null
$elderId = 0
try {
    $r = Req -Method POST -Path '/api/v1/elders' -Token $ttok -Body @{
        elderNo = "AUDROP-$rand"; name = '落盘老人'; gender = 'FEMALE'; birthDate = '1942-01-01'; careLevel = '半失能'
    }
    $j = J $r
    $elderId = [long]$j.data.id
    Check 'audit_logs 不可写时建档仍 200（审计失败不阻断业务）' ($r.StatusCode -eq 200 -and $elderId -gt 0) "HTTP $($r.StatusCode) id=$($j.data.id)"

    $st1 = (J (Req -Path '/api/v1/platform/audit-dropped?recent=3' -Token $ptok)).data
    Check '落盘文件行数 +1' ([long]$st1.lines -eq ($baseLines + 1)) "before=$baseLines after=$($st1.lines)"
    Check '本进程内落盘计数 +1' ([long]$st1.appendedInThisProcess -eq ($baseAppended + 1)) "before=$baseAppended after=$($st1.appendedInThisProcess)"
    Check '最近一行含 action=elder.create 与 dbError' (($st1.recent[-1] -like '*"elder.create"*') -and ($st1.recent[-1] -like '*"dbError"*')) "line=$($st1.recent[-1])"
    Check '落盘行带 traceId / operatorId / ip 字段' (($st1.recent[-1] -like '*"traceId"*') -and ($st1.recent[-1] -like '*"operatorId"*') -and ($st1.recent[-1] -like '*"ip"*')) 'fields'
    # §4c 回灌要用「刚掉的这条」当锚：它的库写入确实失败了，所以库里没有它的 (trace_id, action)
    if ($st1.recent[-1] -match '"traceId":"([^"]+)"') { $script:pinTrace = $matches[1] } else { $script:pinTrace = '' }
} finally {
    Sql 'RENAME TABLE audit_logs_dropx TO audit_logs' | Out-Null
}
Check '表已恢复（audit_logs 在、dropx 无）' ((TableExists 'audit_logs') -and -not (TableExists 'audit_logs_dropx')) 'restored'

# --- 4. 恢复后写审计正常进库，落盘文件不再增长 ---
$before = [long](Sql "select count(*) from audit_logs where action='elder.delete'")
$r = Req -Method DELETE -Path "/api/v1/elders/$elderId" -Token $ttok
Check '恢复后删除同一档案 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$after = [long](Sql "select count(*) from audit_logs where action='elder.delete'")
Check '恢复后 elder.delete 审计进了库（计数 +1）' ($after -eq ($before + 1)) "before=$before after=$after"
$st2 = (J (Req -Path '/api/v1/platform/audit-dropped?recent=0' -Token $ptok)).data
Check '恢复后落盘文件行数不变（没有再丢）' ([long]$st2.lines -eq ($baseLines + 1)) "lines=$($st2.lines)"
$r = Req -Path '/api/v1/platform/audit-logs?size=1' -Token $ptok
Check '恢复后平台审计台可读 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 4b. actuator 只读告警出口（v5.75）---
# 为什么不走 health group：Boot 4 默认组是所有指标的并集，让指标 DOWN 会连带 /actuator/health 503。
$r = Req -Path '/actuator/health'
Check 'actuator/health 仍 200 UP（落盘有记录也不拖累整体健康）' ($r.StatusCode -eq 200 -and (J $r).status -eq 'UP') "HTTP $($r.StatusCode) status=$((J $r).status)"
$r = Req -Path '/actuator/audit-dropped'
$aj = J $r
Check 'actuator/audit-dropped 已暴露（不是 404，免登录可读）' ($r.StatusCode -ne 404 -and $null -ne $aj.alert) "HTTP $($r.StatusCode) alert=$($aj.alert)"
$fileLines = [long]$st2.lines
Check '有落盘记录时 → 503 且 alert=true' ($r.StatusCode -eq 503 -and $aj.alert -eq $true) "HTTP $($r.StatusCode) alert=$($aj.alert) lines=$($aj.lines)"
Check 'actuator 与平台通道报的 lines 一致' ([long]$aj.lines -eq $fileLines) "actuator=$($aj.lines) platform=$fileLines"
# v5.76：这个端点免登录，不回绝对路径（只回文件名），并给出最近一条的时间
Check 'actuator 只回文件名（fileName 无路径分隔、也不再回 file 字段）' ($aj.fileName -eq 'audit-dropped.jsonl' -and ($null -eq $aj.file)) "fileName=$($aj.fileName) file=$($aj.file)"
# v5.85：这条原来直接拿 $aj.lastAt 去 -match，会偶发红。根因是 ConvertFrom-Json 的日期自动转换：
# at 的小数位是 3/6/9 位不定的（Instant.toString 去掉尾部 0）——9 位的 .NET 解析不了、留成字符串，
# 断言绿；6 位/3 位的能解析、被转成 DateTime，字符串化成本地时间（12/28/2026 12:50:23），断言红。
# 跟并发、RENAME、几个实例在线都无关，是纯宿主解析行为（v5.84 归因成「对并发敏感」是错的）。
# 取回 ISO 形状再判，不依赖宿主有没有转。
$laRaw = $aj.lastAt
$laStr = if ($laRaw -is [datetime]) { $laRaw.ToString('yyyy-MM-ddTHH:mm') } else { [string]$laRaw }
Check 'actuator 带 lastAt（有记录时是 ISO 时间，取不到不猜）' ($laStr -match '^\d{4}-\d{2}-\d{2}T\d{2}:') "lastAt=$laStr（原始类型 $($laRaw.GetType().Name)）"

# --- 4c. 人工回灌（v5.77）：把落盘行补回 audit_logs，成功/已存在的移入 .replayed.jsonl ---
# 幂等判据是 (trace_id, action)：trace 追不到的行不回灌、留在文件里等人工看。
# 因为回灌会把告警行数降到 0，所以这组断言放在 §4b 之后（§4b 里的「有记录 → 503」依赖文件里还有货）。
$r = Req -Method POST -Path '/api/v1/platform/audit-dropped/replay?dryRun=false'
Check '回灌未登录 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"

$beforeLines = [long](J (Req -Path '/api/v1/platform/audit-dropped?recent=0' -Token $ptok)).data.lines
$r = Req -Method POST -Path '/api/v1/platform/audit-dropped/replay?dryRun=true' -Token $ptok
$dry = J $r
$afterLines = [long](J (Req -Path '/api/v1/platform/audit-dropped?recent=0' -Token $ptok)).data.lines
Check 'dryRun 预演 → 200，算得出会补几条，且不动文件' `
    (($r.StatusCode -eq 200) -and ([long]$dry.data.scanned -ge 1) -and ([long]$dry.data.inserted -ge 1) -and ($afterLines -eq $beforeLines)) `
    "scanned=$($dry.data.scanned) inserted=$($dry.data.inserted) lines=$beforeLines→$afterLines"

$r = Req -Method POST -Path '/api/v1/platform/audit-dropped/replay?dryRun=false' -Token $ptok
$rp = J $r
Check '真回灌 → 200，inserted ≥ 1 且没有失败行' `
    (($r.StatusCode -eq 200) -and ([long]$rp.data.inserted -ge 1) -and ([long]$rp.data.failed -eq 0)) `
    "scanned=$($rp.data.scanned) inserted=$($rp.data.inserted) skippedExisting=$($rp.data.skippedExisting) failed=$($rp.data.failed)"

$pinInDb = [long](Sql "select count(*) from audit_logs where trace_id='$($script:pinTrace)' and action='elder.create'")
Check '本次掉的 elder.create（trace 已补进库）' ($script:pinTrace -and $pinInDb -ge 1) "trace=$($script:pinTrace) rows=$pinInDb"

$mainLines = [long](J (Req -Path '/api/v1/platform/audit-dropped?recent=0' -Token $ptok)).data.lines
Check '回灌后 remainingLines == 落盘剩余行数（处理掉的不再占告警）' `
    ([long]$rp.data.remainingLines -eq $mainLines) "remainingLines=$($rp.data.remainingLines) fileLines=$mainLines"

$r = Req -Method POST -Path '/api/v1/platform/audit-dropped/replay?dryRun=false' -Token $ptok
$again = J $r
Check '再回灌一次 → inserted=0（幂等，不会重复入库）' `
    (($r.StatusCode -eq 200) -and ([long]$again.data.inserted -eq 0) -and ([long]$again.data.remainingLines -eq [long]$rp.data.remainingLines)) `
    "scanned=$($again.data.scanned) inserted=$($again.data.inserted) skippedExisting=$($again.data.skippedExisting) remaining=$($again.data.remainingLines)"

$r = Req -Path '/actuator/audit-dropped'
$aj2 = J $r
Check '回灌后告警出口跟着剩余行数走（剩余 0 → 200/alert=false）' `
    ((($mainLines -eq 0) -and ($r.StatusCode -eq 200) -and ($aj2.alert -eq $false)) -or
     (($mainLines -gt 0) -and ($r.StatusCode -eq 503) -and ($aj2.alert -eq $true))) `
    "HTTP $($r.StatusCode) alert=$($aj2.alert) lines=$($aj2.lines)"

# --- 4d. 读路径去重（v5.88）：同一账号 + 同一读动作 + 同一天，只写一条 ---
# 手法：先清掉这个动作今天的「记过」标记，再连点两次 GET /beds（bed.list 是带 dedupeDaily 的读端点），
# 看审计行数只 +1；换第二个账号再点一次，看它能再记一条——去重按账号，不按接口。
$da = 'bed.list'
Sql "delete from audit_read_day where action='$da'" | Out-Null
$d0 = [long](Sql "select count(*) from audit_logs where action='$da'")
$r = Req -Path '/api/v1/beds?page=1&size=5' -Token $ttok
$d1 = [long](Sql "select count(*) from audit_logs where action='$da'")
Check '当天第一次读 → 记一条审计' ($r.StatusCode -eq 200 -and ($d1 -eq $d0 + 1)) "HTTP $($r.StatusCode) rows=$d0→$d1"

$r = Req -Path '/api/v1/beds?page=1&size=5' -Token $ttok
$d2 = [long](Sql "select count(*) from audit_logs where action='$da'")
Check '同账号同天再读 → 一条也不加' ($r.StatusCode -eq 200 -and ($d2 -eq $d1)) "HTTP $($r.StatusCode) rows=$d1→$d2"

$flagOne = [long](Sql "select count(*) from audit_read_day where action='$da'")
Check '去重表对这一个账号只有一行标记' ($flagOne -eq 1) "rows=$flagOne"

$r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = 'campus2'; password = $Password }
$ctok = (J $r).data.token
$r = Req -Path '/api/v1/beds?page=1&size=5' -Token $ctok
$d3 = [long](Sql "select count(*) from audit_logs where action='$da'")
$flagTwo = [long](Sql "select count(*) from audit_read_day where action='$da'")
Check '换个账号看同一清单 → 再记一条（去重按账号，不按接口）' `
    ($r.StatusCode -eq 200 -and ($d3 -eq $d2 + 1) -and ($flagTwo -eq 2)) "HTTP $($r.StatusCode) rows=$d2→$d3 flags=$flagTwo"

# --- 5. 汇总 ---
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' })
$script:rows | ForEach-Object { "{0,-56} {1} {2}" -f $_.用例, $_.结果, $_.详情 }
""
if ($fail.Count -eq 0) {
    "全部通过（$($script:rows.Count) 条）。"
    exit 0
} else {
    "失败 $($fail.Count) 条（共 $($script:rows.Count) 条）。"
    exit 1
}
