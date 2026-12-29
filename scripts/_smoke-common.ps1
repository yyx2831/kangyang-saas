# 冒烟组失败回显（v5.85）：全链里一个组跑红时，主输出原来只有一行「exit=1 PASS=28」，
# 得自己猜是哪个脚本、再去翻 work\tmp\chain_v53_<组>.log。这个函数把该组的 FAIL 行和日志路径直接打出来。
# 单独成文件是为了能被测试脚本点源后单独验证——「为了能测」把逻辑复制一份到测试里，测的就不是真代码了。
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8

function Show-GroupFails {
    param(
        [Parameter(Mandatory = $true)][string]$LogPath,
        [int]$MaxLines = 8
    )
    if (-not (Test-Path -LiteralPath $LogPath)) {
        "   ↳ 日志不存在：$LogPath"
        return
    }
    $fails = @(Select-String -LiteralPath $LogPath -Pattern 'FAIL ' -Encoding utf8)
    if ($fails.Count -eq 0) {
        "   ↳ 没有 FAIL 行可回显，日志末三行（$LogPath）："
        @(Get-Content -LiteralPath $LogPath -Encoding utf8 | Where-Object { $_.Trim() -ne '' } |
            Select-Object -Last 3) | ForEach-Object { "      " + $_.Trim() }
    } else {
        "   ↳ 失败 $($fails.Count) 行（日志 $LogPath）："
        $fails | Select-Object -First $MaxLines | ForEach-Object { "      " + $_.Line.Trim() }
        if ($fails.Count -gt $MaxLines) { "      …还有 $($fails.Count - $MaxLines) 行，见日志" }
    }
}
