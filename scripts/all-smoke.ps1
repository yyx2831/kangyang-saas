# v5.62 全链回归：16 组（末组 brand-smoke 是 T1 白标纵切：匿名 bootstrap / 租户 GET / 平台 GET+PUT+preview /
#   对比度回退 / 跨租户负向 / 直改库等价；B7 打 80 次 burst 后要等一次 60s 限流窗口，所以这组比别组长约 1 分钟）。
# v5.60 的末组 bills-smoke 是 L2 月度账单纵切，跨实例幂等用例在 38081 不在线时自动跳过。
# v5.3 全链回归：14 组。本版 account-org 组新增 C114–C126「跨实例等价证明」——直接改库绕过所有 API，
# 分别验证 perm / entitlement / version 三个代际号：不 bump 时代理进程照旧吃缓存，一 bump 就立刻重算
# （等价于「另一个实例改完库、本实例没收到通知」）；并顺手把 A8 的床位统计改成分页拉全
# （冒烟数据随轮次增长，单页 200 条已装不下，旧写法会把期望值算小）。双实例真机验证走独立的
# scripts/multi-instance-smoke.ps1（需要 38081 同时在线，不进本链）。前置：后端 38080 在跑（含 V9 迁移）。
# 坑 44：后台跑（Start-Process，无控制台）时控制台编码是 936，日志里的中文会全成乱码。
#        外层进程自己也钉死 UTF-8，保证 chain 日志本身可读、可 grep。
# v5.85：每组输出本来就落盘成 work\tmp\chain_v53_<组>.log（注意目录是项目根的 work\tmp，不是
#        kangyang-saas\work\tmp）；这一版补一件事——某组跑红时把该组的 FAIL 行和日志路径直接回显到
#        主输出，不用再翻文件猜是哪一条。回显逻辑在 _smoke-common.ps1，单独可测。
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

$base = 'D:\codes\wxxiaogame\Personal-OS\kangyang-saas\scripts'
$logDir = 'D:\codes\wxxiaogame\Personal-OS\work\tmp'
. (Join-Path $base '_smoke-common.ps1')
$groups = @(
    'auth-smoke.ps1',
    'account-smoke.ps1',
    'account-org-smoke.ps1',
    'l1a-smoke.ps1',
    'l1b-smoke.ps1',
    'l1c-smoke.ps1',
    'l1d-scope-smoke.ps1',
    'l1d-elder-scope-smoke.ps1',
    'report-scope-smoke.ps1',
    'report-trend-smoke.ps1',
    'admission-scope-smoke.ps1',
    'l1d-elder-org-smoke.ps1',
    'scope-detail-smoke.ps1',
    'platform-smoke.ps1',
    'bills-smoke.ps1',
    'audit-dropped-smoke.ps1',
    'brand-smoke.ps1'
)
$total = 0
$bad = 0
$failLog = $null
# v6.1：全链与逐组耗时（不猜「哪组慢」，直接量）
$swAll = [System.Diagnostics.Stopwatch]::StartNew()
foreach ($g in $groups) {
    $log = Join-Path $logDir ("chain_v53_" + ($g -replace '\.ps1$', '') + ".log")
    $swG = [System.Diagnostics.Stopwatch]::StartNew()
    # 坑 44：无控制台（Start-Process 后台跑 / 系统 936 代码页）时，子 pwsh 会把 docker 输出里的 UTF-8
    #        中文按 GBK 解码，中文断言（如审计 digest「账号不存在」）会假红。子进程内先钉死 UTF-8。
    $cmd = "[Console]::OutputEncoding=[System.Text.Encoding]::UTF8; `$OutputEncoding=[System.Text.Encoding]::UTF8; & '" + (Join-Path $base $g) + "'"
    & pwsh -NoProfile -Command $cmd *> $log
    $swG.Stop()
    $gsec = [math]::Round($swG.Elapsed.TotalSeconds, 1)
    $code = $LASTEXITCODE
    $line = (Get-Content $log -Encoding utf8 | Where-Object { $_ -match '^PASS=\d+ FAIL=\d+' } | Select-Object -Last 1)
    if (-not $line) { $line = (Get-Content $log -Encoding utf8 | Where-Object { $_ -match '\d+\s*条，FAIL\s*\d+\s*条' } | Select-Object -Last 1) }
    if (-not $line) { $line = (Get-Content $log -Encoding utf8 | Where-Object { $_ -match '全部通过' } | Select-Object -Last 1) }
    if ($line -match 'PASS=(\d+) FAIL=(\d+)') {
        $p = [int]$Matches[1]; $f = [int]$Matches[2]
        $total += $p
        if ($f -gt 0 -or $code -ne 0) { $bad++; if (-not $failLog) { $script:failLog = $log } }
        "== {0,-28} exit={1} PASS={2} FAIL={3}  累计={4} t={5}s" -f $g, $code, $p, $f, $total, $gsec
    } elseif ($line -match '(\d+)\s*条[，,]\s*FAIL\s*(\d+)\s*条') {
        # 两种汇总行都要认：`X 条，FAIL 0 条` 与 `全部通过（N 条）`，否则尾部组的条数不进合计
        $p = [int]$Matches[1]; $f = [int]$Matches[2]
        $total += $p
        if ($f -gt 0 -or $code -ne 0) { $bad++; if (-not $failLog) { $script:failLog = $log } }
        "== {0,-28} exit={1} PASS={2} FAIL={3}  累计={4} t={5}s" -f $g, $code, $p, $f, $total, $gsec
    } elseif ($line -match '全部通过（(\d+)\s*条）') {
        $p = [int]$Matches[1]; $f = 0
        $total += $p
        if ($code -ne 0) { $bad++; if (-not $failLog) { $script:failLog = $log } }
        "== {0,-28} exit={1} PASS={2} FAIL={3}  累计={4} t={5}s" -f $g, $code, $p, $f, $total, $gsec
    } else {
        # auth / account 两个老脚本只打印「全部通过。」不给条数，退回按 PASS 行计数
        $p = @(Get-Content $log -Encoding utf8 | Where-Object { $_ -match 'PASS ' }).Count
        if ($p -gt 0) {
            $total += $p
            if ($code -ne 0) { $bad++; if (-not $failLog) { $script:failLog = $log } }
            "== {0,-28} exit={1} PASS={2}（按 PASS 行计数）  累计={3}" -f $g, $code, $p, $total
        } else {
            if ($code -ne 0) { $bad++; if (-not $failLog) { $script:failLog = $log } }
            "== {0,-28} exit={1} 无汇总行（看日志）" -f $g, $code
        }
    }
}
$swAll.Stop()
"GROUPS=$($groups.Count) TOTAL_BY_SUMMARY=$total FAIL_GROUPS=$bad"
"TOTAL_MS={0}" -f [int]$swAll.ElapsedMilliseconds
if ($failLog) { Show-GroupFails -LogPath $failLog }
if ($bad -gt 0) { exit 1 }
