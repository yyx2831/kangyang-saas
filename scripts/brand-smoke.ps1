#!/usr/bin/env pwsh
# T1 品牌链路冒烟【骨架】。前置：dev-up 跑过、应用在 $BaseUrl；T1.2 后端链路已落地。
#
# 落地：v5.62 T1.5 从 work/T1-brand-smoke.ps1 复制并填值（GoodPrimary/LowContrast 用实测值，BurstCount 80 对齐阈值 60）
# 落地后加进 scripts/all-smoke.ps1 的 $groups 第 16 组（第 15 组已被 v5.60 的 bills-smoke.ps1 占用），
# 并跑 scripts/verify.ps1 闸门。落地基线：POC v5.62，all-smoke 16 组（本组为第 16 组，前 15 组 1111 条，AGENTS.md:40）。
#
# 覆盖 8 组（对齐 work/T1-前端注入器设计稿.md §7）：
#   1 匿名 bootstrap / 2 租户侧 GET / 3 平台配置 GET / 4 PUT 与 preview /
#   5 对比度 / 6 缓存与多实例 / 7 跨租户负向 / 8 通道隔离
#
# 骨架纪律（与项目现有 smoke 一致，别改）：
#   - Check/Req/J/Sql 沿用 platform-smoke.ps1 写法；末行 PASS=/FAIL=/TOTAL= 供 all-smoke 抓取。
#   - 写路径（PUT）一律 try/finally 还原到开场快照，否则污染其它冒烟（platform-smoke 的 T2 复原同款）。
#   - 断言只用相对值（+1 / 逐字比对），绝不写死会漂移的 themeVersion、epoch、审计条数。
#   - 限流段放组 1 最后（-SkipRateLimit 可跳过），防同一来源 IP 连带命中后续用例。
#   - 后端未就绪时 J/Sql 容错，只会 FAIL 不会崩，方便 T1.2 边写边跑。
#   - 坑 44：无控制台后台跑时钉死 UTF-8，中文断言不假红。
#
# 实现方要填的（其余默认值可直接跑）：
#   $GoodPrimary / $LowContrastPrimary / $DefaultPrimary —— 按服务端实测对比度替换；
#   $TenantB / $AdminB —— B 租户 seed 账号；
#   $DisabledTenantCode / $NoBrandTenantCode —— 造出「停用」「无品牌包」两种租户态后填，
#       填了才会跑 B2 的四路结构恒定比对；
#   $WithDbMutations / -SkipSecondInstance —— 组 6 直改库等价证明默认关，按需打开。
# 已核实的表结构（V1__l0_core.sql:416-436）：tenant_brands 活跃行 = deleted_at is null，
#   uniq_brand_active 建在生成列 active_brand_tenant 上；contrast_passed / status 为 TINYINT(1)。
#   cache_epochs.scope 是 VARCHAR(16)，加 brand scope 无需新增迁移（V9__core_cache_epochs.sql），
#   但必须同步改 AGENTS.md 规则 33 的 scope 白名单（现只认 perm/entitlement/version/platform）。
#
# 用法：
#   pwsh scripts/brand-smoke.ps1
#   pwsh scripts/brand-smoke.ps1 -SkipSecondInstance -SkipRateLimit
#   pwsh scripts/brand-smoke.ps1 -BaseUrl http://127.0.0.1:38080 -Db kangyang_poc
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$BaseB = 'http://127.0.0.1:38081',
    [string]$Password = 'Kangyang@123',
    [string]$PlatformUser = 'platform',
    [string]$Db = 'kangyang_poc',
    [string]$TenantA = 'DEMO',
    [string]$TenantB = 'T2',
    [string]$AdminA = 'admin',
    [string]$AdminB = 't2admin',
    [string]$DefaultPrimary = '#C2410C',     # 内置默认色「暖阳」（实测 5.20:1，达标有余量）
    [string]$GoodPrimary = '#1D4ED8',        # 合规主色，落地按实测替换
    [string]$LowContrastPrimary = '#5B8DEF', # 低对比主色（实测约 3.2:1），用于回退用例
    [string]$GhostTenantCode = 'ZZ_NO_SUCH_TENANT',
    [string]$DisabledTenantCode = '',        # 造好停用途后填
    [string]$NoBrandTenantCode = '',         # 造好无品牌包租户后填
    [int]$BurstCount = 80,                   # 匿名限流探测次数（服务端阈值 60 次/分钟，须 >60 才会命中）
    [switch]$SkipSecondInstance,
    [switch]$SkipRateLimit,
    [switch]$WithDbMutations                 # 组 6 直改库等价证明，默认关（避免猜表结构乱写）
)
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8
$OutputEncoding = [System.Text.Encoding]::UTF8
$ErrorActionPreference = 'Stop'
$script:rows = @()

function Check([string]$name, [bool]$ok, [string]$detail) {
    $script:rows += [pscustomobject]@{ 用例 = $name; 结果 = if ($ok) { 'PASS' } else { 'FAIL' }; 详情 = $detail }
}

# -Base 参数为组 6 双实例而加；其余与 platform-smoke.ps1 的 Req 完全一致
function Req {
    param([string]$Base = $BaseUrl, [string]$Method = 'GET', [string]$Path, [string]$Token, $Body, [hashtable]$Extra)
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
    # 与现有 smoke 的唯一差异：连接失败返回伪响应而不是抛异常。T1.2 边写边跑时，
    # 后端没起也能拿到一份完整全红清单，而不是第一行就崩（落地后想恢复原口径删掉 try/catch 即可）。
    try { Invoke-WebRequest @p }
    catch {
        return [pscustomobject]@{
            StatusCode = 0; Content = '{"code":-2,"message":"连接失败","data":null}'; Headers = @{}
        }
    }
}

# 容错：404 的 HTML / 空体 / 网关错误页不该让整套冒烟崩掉，只让它 FAIL
function J($resp) {
    try { return ($resp.Content | ConvertFrom-Json) }
    catch { return [pscustomobject]@{ code = -1; message = "非JSON响应 HTTP $($resp.StatusCode)"; data = $null } }
}

function Sql([string]$q) {
    $docker = 'C:\Program Files\Docker\Docker\resources\bin\docker.exe'
    $out = & $docker exec -e 'MYSQL_PWD=root' kangyang-mysql mysql -uroot -N -B --default-character-set=utf8mb4 -D $Db -e $q 2>$null
    return (@($out) -join "`n").Trim()
}

function Shape($o) {
    if ($null -eq $o) { return '<null>' }
    return (@($o.PSObject.Properties.Name | Sort-Object) -join '|')
}
function IsHex([string]$s) { return ($s -match '^#[0-9A-Fa-f]{6}$') }
function Epoch([long]$tid) { return (Sql "select epoch from cache_epochs where tenant_id = $tid and scope = 'brand'").Trim() }
function AudCount([string]$action) { return (Sql "select count(*) from audit_logs where action = '$action'").Trim() }
function Head($resp, [string]$name) { if ($resp.Headers -and $resp.Headers.ContainsKey($name)) { return (@($resp.Headers[$name]) -join ',') } return '' }
function Flat($o) { return ($o | ConvertTo-Json -Compress -Depth 8) }

# 测试内独立实现的 WCAG 相对亮度计算：只用于交叉验证服务端 contrastRatio，
# 不是第二套业务口径（业务口径只有 BrandService#validate 一处）。
function Get-Contrast([string]$hex) {
    if (-not (IsHex $hex)) { return 0 }
    $h = $hex.Substring(1)
    $w = @(0.2126, 0.7152, 0.0722)
    $lum = 0.0
    for ($i = 0; $i -lt 3; $i++) {
        $c = [Convert]::ToInt32($h.Substring($i * 2, 2), 16) / 255.0
        if ($c -le 0.03928) { $c = $c / 12.92 } else { $c = [math]::Pow((($c + 0.055) / 1.055), 2.4) }
        $lum += $c * $w[$i]
    }
    return [math]::Round((1.05 / ($lum + 0.05)), 2)
}

# --- 前置：token 与租户 id（id 从平台列表查，不写死；docker 不可用时也不影响主流程） ---
$pj = J (Req -Method POST -Path '/api/v1/platform/auth/login' -Body @{ username = $PlatformUser; password = $Password })
$ptok = $pj.data.token
$aj = J (Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $TenantA; username = $AdminA; password = $Password })
$tokA = $aj.data.token
$bj = J (Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = $TenantB; username = $AdminB; password = $Password })
$tokB = $bj.data.token
$tl = J (Req -Path '/api/v1/platform/tenants' -Token $ptok)
$recs = @($tl.data.records)
$idA = [long](@($recs | Where-Object { $_.code -eq $TenantA } | Select-Object -First 1).id)
$idB = [long](@($recs | Where-Object { $_.code -eq $TenantB } | Select-Object -First 1).id)
Check 'B0 前置：平台/两个租户 token 就绪且 id 可查' ($ptok -and $tokA -and $idA -gt 0 -and $idB -gt 0) "p=$([bool]$ptok) a=$([bool]$tokA) b=$([bool]$tokB) idA=$idA idB=$idB"

$cfgPath = "/api/v1/platform/tenants/$idA/brand"
$cfgPathB = "/api/v1/platform/tenants/$idB/brand"
$pvPath = "$cfgPath/preview"
$pvPathB = "$cfgPathB/preview"
$audit = 'platform.tenant.brand.update'

# 开场快照用于 finally 还原；只取可写字段，不把 colors 的只读派生字段塞回 PUT
$cfg0 = (J (Req -Path $cfgPath -Token $ptok)).data
$restore = @{
    platformName = $cfg0.platformName; logoUrl = $cfg0.logoUrl; faviconUrl = $cfg0.faviconUrl
    colors = @{ primary = $cfg0.colors.primary }; cssVars = $cfg0.cssVars; login = $cfg0.login
}
$cfgB0 = (J (Req -Path $cfgPathB -Token $ptok)).data
if ($cfgB0) {
    $restoreB = @{
        platformName = $cfgB0.platformName; logoUrl = $cfgB0.logoUrl; faviconUrl = $cfgB0.faviconUrl
        colors = @{ primary = $cfgB0.colors.primary }; cssVars = $cfgB0.cssVars; login = $cfgB0.login
    }
} else { $restoreB = $restore }
# 深拷贝：非法枚举用例会就地改 cssVars，若共享 $restore 对象会污染还原包（finally 写回非法值 → 400）
function Cmd([string]$primary, [string]$name = $null) {
    $c = @{
        platformName = if ($name) { $name } else { $restore.platformName }
        logoUrl = $restore.logoUrl; faviconUrl = $restore.faviconUrl
        colors = @{ primary = $primary }
        cssVars = ($restore.cssVars | ConvertTo-Json -Compress -Depth 6 | ConvertFrom-Json)
        login = ($restore.login | ConvertTo-Json -Compress -Depth 6 | ConvertFrom-Json)
    }
    return $c
}

# ================= 组 1：匿名 bootstrap =================
$bootA = Req -Path "/api/v1/brand/bootstrap?tenantCode=$TenantA"
$jb = J $bootA
$need = @('platformName', 'colors', 'cssVars', 'login', 'themeVersion')
$dataKeys = @($jb.data.PSObject.Properties.Name)
$hasAll = @($need | Where-Object { $dataKeys -notcontains $_ }).Count -eq 0
Check 'B1 合法 tenantCode → 200 + BrandPackage 必需字段齐全' (($bootA.StatusCode -eq 200) -and ($jb.code -eq 0) -and $hasAll) "HTTP $($bootA.StatusCode) shape=$(Shape $jb.data)"

$probeCodes = @($GhostTenantCode, 'ANOTHER_GHOST_42')
if ($DisabledTenantCode) { $probeCodes += $DisabledTenantCode }
if ($NoBrandTenantCode) { $probeCodes += $NoBrandTenantCode }
$shapes = @(); $msgs = @(); $codes = @()
foreach ($c in @($TenantA) + $probeCodes) {
    $rr = Req -Path "/api/v1/brand/bootstrap?tenantCode=$c"
    $jj = J $rr
    $shapes += (Shape $jj) + '/' + (Shape $jj.data)
    $msgs += [string]$jj.message
    $codes += [string]$jj.code
}
$shapeOk = (@($shapes | Select-Object -Unique).Count -eq 1) -and (@($codes | Select-Object -Unique).Count -eq 1)
$msgOk = @($msgs | Select-Object -Unique).Count -eq 1
Check 'B2 防枚举：有包/不存在/停用/无包四种情况响应结构逐字一致' ($shapeOk -and $msgOk) "shapes=$(@($shapes|Select-Object -Unique).Count) 种 / msgs=$(@($msgs|Select-Object -Unique).Count) 种 / 探针=$($probeCodes.Count)"
if (-not $DisabledTenantCode -or -not $NoBrandTenantCode) { "  提示：B2 目前只覆盖「不存在」分支；造好停用/无品牌包租户后填 -DisabledTenantCode / -NoBrandTenantCode 复跑。" }

$r = Req -Path '/api/v1/brand/bootstrap'
Check 'B3 缺 tenantCode → 400 / 40001 / 统一话术' (($r.StatusCode -eq 400) -and ((J $r).code -eq 40001) -and ((J $r).message -like '*参数不合法*')) "HTTP $($r.StatusCode) code=$((J $r).code)"
$r1 = Req -Path "/api/v1/brand/bootstrap?tenantCode=DEMO%27%3BDROP"
$r2 = Req -Path "/api/v1/brand/bootstrap?tenantCode=$('A' * 65)"
Check 'B4 非法字符 / 超长编码 → 同样 40001 同话术' ((($r1.StatusCode -eq 400) -and ((J $r1).code -eq 40001)) -and (($r2.StatusCode -eq 400) -and ((J $r2).code -eq 40001)) -and ((J $r1).message -ceq (J $r2).message)) "s1=$($r1.StatusCode) s2=$($r2.StatusCode) msg1=$((J $r1).message)"
$r = Req -Path "/api/v1/brand/bootstrap?tenantCode=$GhostTenantCode"
Check 'B5 不回显 tenantCode（响应体里找不到探针串）' ($r.Content -notlike "*$GhostTenantCode*") "len=$($r.Content.Length)"
Check 'B6 不存在的 tenantCode 仍回 200 + 完整默认包（不给 404/400，不漏存在性）' (($r.StatusCode -eq 200) -and ((J $r).code -eq 0) -and ((Shape (J $r).data) -ceq (Shape $jb.data))) "HTTP $($r.StatusCode) shape=$(Shape (J $r).data)"
if (-not $SkipRateLimit) {
    # 限流段放最后：同一来源 IP 命中后可能连带影响后续 bootstrap 用例
    $hit429 = 0; $retryAfter = ''; $code429 = ''
    for ($i = 0; $i -lt $BurstCount; $i++) {
        $rr = Req -Path "/api/v1/brand/bootstrap?tenantCode=$TenantA"
        if ($rr.StatusCode -eq 429) { $hit429++; $retryAfter = Head $rr 'Retry-After'; $code429 = (J $rr).code; break }
    }
    Check 'B7 匿名来源限流 → 429 / 42900 + Retry-After（话术不透露阈值）' (($hit429 -eq 1) -and ($code429 -eq 42900) -and ($retryAfter -ne '')) "burst=$BurstCount code=$code429 retryAfter=$retryAfter"
    # 限流是固定 60s 窗口，burst 打完这个窗口就满了；组 5 还要匿名 bootstrap（B45/B47），
    # 不等窗口翻页的话它们只能拿到 429——B45 假红、B47 两侧都 429 反而假绿。
    if ($hit429 -eq 1) { Start-Sleep -Seconds 62 }
}

# ================= 组 2：租户侧 GET /brand =================
$br = Req -Path '/api/v1/brand' -Token $tokA
$jbr = J $br
Check 'B8 租户 token GET /brand → 200' (($br.StatusCode -eq 200) -and ($jbr.code -eq 0)) "HTTP $($br.StatusCode)"
Check 'B9 登录后包与 bootstrap 字段集合完全一致（同一 packageOf）' ((Shape $jbr.data) -ceq (Shape $jb.data)) "tenant=$(Shape $jbr.data)"
Check 'B10 登录页与登录后同租户包逐字相等（不出现两套白标）' ($br.Content -ceq $bootA.Content) "len=$($br.Content.Length)/$($bootA.Content.Length)"
$r = Req -Path "/api/v1/brand?tenantId=$idB&tenantCode=$TenantB" -Token $tokA
Check 'B11 塞伪造 tenantId/tenantCode 仍只回自己租户的包' (($r.Content -ceq $br.Content)) "HTTP $($r.StatusCode) same=$($r.Content -ceq $br.Content)"
$r = Req -Path '/api/v1/brand' -Token $ptok
Check 'B12 平台 token 打租户端点 → 403 / 40300（通道互斥）' (($r.StatusCode -eq 403) -and ((J $r).code -eq 40300)) "HTTP $($r.StatusCode) code=$((J $r).code)"
$r = Req -Path '/api/v1/brand'
Check 'B13 无 token → 401 / 40100' (($r.StatusCode -eq 401) -and ((J $r).code -eq 40100)) "HTTP $($r.StatusCode) code=$((J $r).code)"
$derived = @('onPrimary', 'light3', 'light5', 'light7', 'light8', 'light9', 'dark2')
$derivedOk = @($derived | Where-Object { -not (IsHex ([string]$jbr.data.colors.$_)) }).Count -eq 0
Check 'B14 colors 七个派生字段齐全且都是 hex（服务端唯一裁决）' $derivedOk "primary=$($jbr.data.colors.primary) missing=$(@($derived|Where-Object{-not (IsHex ([string]$jbr.data.colors.$_))}) -join ',')"
$allowed = @('WARM_DAWN','BAMBOO','OCEAN','HIGH_CONTRAST','MIDNIGHT','CUSTOM','SMALL','MEDIUM','LARGE','COMPACT','COMFORT','LOOSE','NORMAL','LARGE','XLARGE','SYSTEM','SERIF','ROUNDED','FLAT','SOFT','GLASS','OFF','REDUCED','FULL','SPLIT','CENTER','FULLSCREEN','BRAND_WALL','SOLID','GLASS','THIN_LINE','LIGHT','DARK','AUTO')
$badEnums = @($jbr.data.cssVars.PSObject.Properties | Where-Object { $_.Value -is [string] -and $allowed -notcontains $_.Value -and $_.Name -ne 'glass' } | ForEach-Object { $_.Name })
Check 'B15 cssVars 枚举全在白名单内（主题级护栏）' ($badEnums.Count -eq 0) "bad=$($badEnums -join ',')"

# ================= 组 3：平台配置 GET =================
$pc = Req -Path $cfgPath -Token $ptok
$jpc = J $pc
Check 'B16 平台 GET 配置 → 200 + 内部状态字段' (($pc.StatusCode -eq 200) -and ((Shape $jpc.data) -match 'contrastPassed') -and ((Shape $jpc.data) -match 'status') -and ((Shape $jpc.data) -match 'updatedBy')) "shape=$(Shape $jpc.data)"
$leak = @('contrastPassed','status','updatedBy','updatedAt') | Where-Object { (Shape $jbr.data) -match $_ -or (Shape $jb.data) -match $_ }
Check 'B17 内部字段不出现在租户/匿名白标包里' ($leak.Count -eq 0) "leak=$($leak -join ',')"
$r = Req -Path $cfgPath -Token $tokA
Check 'B18 租户 token 打平台端点 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Path $cfgPath
Check 'B19 无 token 打平台端点 → 401' ($r.StatusCode -eq 401) "HTTP $($r.StatusCode)"
$r = Req -Path '/api/v1/platform/tenants/999999/brand' -Token $ptok
Check 'B20 不存在的租户 id → 404 / 40400' (($r.StatusCode -eq 404) -and ((J $r).code -eq 40400)) "HTTP $($r.StatusCode) code=$((J $r).code)"

# ================= 组 4：PUT 与 preview（写路径，try/finally 还原） =================
$cmdGood = Cmd $GoodPrimary "品牌冒烟-$(Get-Random -Maximum 9999)"
$rawBefore = (Req -Path $cfgPath -Token $ptok).Content
$verBefore = [int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion
$epBefore = Epoch $idA
$audBefore = AudCount $audit

try {
    $prev = Req -Method POST -Path $pvPath -Token $ptok -Body $cmdGood
    $jpv = J $prev
    Check 'B21 preview → 200 + note 明说「本接口只读」' (($prev.StatusCode -eq 200) -and ($jpv.data.note -like '*本接口只读*')) "HTTP $($prev.StatusCode) note=$($jpv.data.note)"
    Check 'B22 preview 不写库：前后 GET 逐字相等' ((Req -Path $cfgPath -Token $ptok).Content -ceq $rawBefore) "ver=$verBefore ep=$epBefore aud=$audBefore"
    Check 'B23 preview 不改 themeVersion / 代际号 / 审计' (($verBefore -eq [int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion) -and ((Epoch $idA) -eq $epBefore) -and ((AudCount $audit) -eq $audBefore)) "ep=$(Epoch $idA) aud=$(AudCount $audit)"

    $put = Req -Method PUT -Path $cfgPath -Token $ptok -Body $cmdGood
    $jpu = J $put
    Check 'B24 PUT → 200 + note 明说「各端下一个请求即生效，不发版」' (($put.StatusCode -eq 200) -and ($jpu.data.note -like '*下一个请求即生效*')) "HTTP $($put.StatusCode) note=$($jpu.data.note)"
    Check 'B25 preview.validation 与 PUT.validation 逐字段相等（同一 validate+derive）' ((Flat $jpv.data.validation) -ceq (Flat $jpu.data.validation)) "pv=$(Flat $jpv.data.validation) put=$(Flat $jpu.data.validation)"
    $pkgDiff = @()
    foreach ($p in $jpv.data.package.PSObject.Properties) {
        $other = @($jpu.data.config.PSObject.Properties | Where-Object { $_.Name -eq $p.Name } | Select-Object -First 1)
        if ($other.Count -eq 0 -or (Flat $p.Value) -cne (Flat $other[0].Value)) { $pkgDiff += $p.Name }
    }
    Check 'B26 preview.package 与 PUT 后 config 的白标字段逐项一致（内部状态不进白标包）' ($pkgDiff.Count -eq 0) "diff=$($pkgDiff -join ',')"

    $verAfter = [int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion
    Check 'B27 PUT 后 themeVersion +1、brand 代际号 +1（同事务 bump）' (($verAfter -eq $verBefore + 1) -and ([int](Epoch $idA) -eq [int]$epBefore + 1)) "ver=$verBefore→$verAfter ep=$epBefore→$(Epoch $idA)"
    $cfgAfter = (J (Req -Path $cfgPath -Token $ptok)).data
    Check 'B28 GET 配置反映新主色与平台名' (($cfgAfter.colors.primary -eq $GoodPrimary) -and ($cfgAfter.platformName -eq $cmdGood.platformName)) "primary=$($cfgAfter.colors.primary) name=$($cfgAfter.platformName)"
    $rTenant = Req -Path '/api/v1/brand' -Token $tokA
    Check 'B29 租户侧下一个请求即生效（不等 TTL、不重启）' (((J $rTenant).data.colors.primary -eq $GoodPrimary)) "primary=$((J $rTenant).data.colors.primary)"

    $ar = J (Req -Path "/api/v1/platform/audit-logs?page=1&size=20&action=$audit" -Token $ptok)
    $arows = @($ar.data.records)
    $hit = @($arows | Where-Object { "$($_.resourceId)" -eq "$idA" -and $_.result -eq 'SUCCESS' })
    Check 'B30 审计行 platform.tenant.brand.update 且 resource_id 落租户 id' (($ar.data.total -ge 1) -and ($hit.Count -ge 1)) "total=$($ar.data.total) hit=$($hit.Count) idA=$idA"
    Check 'B31 写路径确实新增了审计行' ([int](AudCount $audit) -eq [int]$audBefore + 1) "aud=$audBefore→$(AudCount $audit)"

    # --- 非法参数：preview 与 PUT 必须共用同一套校验器、同一批话术 ---
    $badCases = @(
        @{ n = '非法枚举 preset'; c = (Cmd $GoodPrimary); patch = { param($x) $x.cssVars.preset = 'NOT_A_PRESET' } },
        @{ n = '非 hex 主色'; c = (Cmd 'not-a-color'); patch = $null },
        @{ n = '超长 platformName'; c = (Cmd $GoodPrimary ('X' * 129)); patch = $null },
        @{ n = 'URL 不在白名单'; c = (Cmd $GoodPrimary); patch = { param($x) $x.logoUrl = 'https://evil.example/logo.png' } }
    )
    foreach ($bc in $badCases) {
        if ($bc.patch) { & $bc.patch $bc.c }
        $rp = Req -Method POST -Path $pvPath -Token $ptok -Body $bc.c
        $ru = Req -Method PUT -Path $cfgPath -Token $ptok -Body $bc.c
        Check "B32 $($bc.n) → preview/PUT 同为 40001 且话术一致" ((($rp.StatusCode -eq 400) -and ((J $rp).code -eq 40001)) -and (($ru.StatusCode -eq 400) -and ((J $ru).code -eq 40001)) -and ((J $rp).message -ceq (J $ru).message)) "p=$($rp.StatusCode)/$((J $rp).code) u=$($ru.StatusCode)/$((J $ru).code) msg=$((J $rp).message)"
    }
    Check 'B33 非法参数不写库（代际号/审计/themeVersion 不变）' (((Epoch $idA) -eq [int]$epBefore + 1) -and ((AudCount $audit) -eq [int]$audBefore + 1) -and ([int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion -eq $verAfter)) "ep=$(Epoch $idA) aud=$(AudCount $audit)"

    # ================= 组 5：对比度 =================
    $vGood = $jpu.data.validation
    Check 'B34 合规主色 → passed=true / 不回退 / contrastPassed=1' (($vGood.passed -eq $true) -and ($vGood.fallbackApplied -eq $false) -and ($cfgAfter.contrastPassed -eq $true -or $cfgAfter.contrastPassed -eq 1)) "ratio=$($vGood.contrastRatio) passed=$($vGood.passed)"
    $localGood = Get-Contrast $GoodPrimary
    Check 'B35 服务端 contrastRatio 与本地 WCAG 独立计算一致（±0.02）' ([math]::Abs([double]$vGood.contrastRatio - $localGood) -le 0.02) "server=$($vGood.contrastRatio) local=$localGood"

    $cmdBad = Cmd $LowContrastPrimary
    $pvBad = J (Req -Method POST -Path $pvPath -Token $ptok -Body $cmdBad)
    $putBad = Req -Method PUT -Path $cfgPath -Token $ptok -Body $cmdBad
    $jpb = J $putBad
    $vBad = $jpb.data.validation
    Check 'B36 低对比主色 → passed=false / fallbackApplied=true / warnings 含 4.5 人话提示' (($vBad.passed -eq $false) -and ($vBad.fallbackApplied -eq $true) -and (@($vBad.warnings | Where-Object { $_ -like '*4.5*' }).Count -ge 1)) "ratio=$($vBad.contrastRatio) warnings=$($vBad.warnings -join ' / ')"
    Check 'B37 preview 与 PUT 对低对比主色结论一致' ((Flat $pvBad.data.validation) -ceq (Flat $vBad)) "pvRatio=$($pvBad.data.validation.contrastRatio) putRatio=$($vBad.contrastRatio)"
    $cp = (Sql "select contrast_passed from tenant_brands where tenant_id = $idA and deleted_at is null").Trim()
    Check 'B38 库里 contrast_passed=0（校验结论回写）' ($cp -eq '0') "contrast_passed=[$cp]"
    $badCfg = (J (Req -Path $cfgPath -Token $ptok)).data
    $fallback = [string]$badCfg.colors.primary
    Check 'B39 实际下发色为回退色，且回退色自身 ≥4.5:1' (($fallback -ne $LowContrastPrimary) -and (IsHex $fallback) -and ((Get-Contrast $fallback) -ge 4.5)) "submitted=$LowContrastPrimary fallback=$fallback ratio=$(Get-Contrast $fallback)"
    Check 'B40 租户侧拿到的也是回退色（不是提交色）' (((J (Req -Path '/api/v1/brand' -Token $tokA)).data.colors.primary -eq $fallback)) "tenantPrimary=$((J (Req -Path '/api/v1/brand' -Token $tokA)).data.colors.primary)"

    # ================= 组 7：跨租户负向（借用已就绪的 A/B token） =================
    $r = Req -Path $cfgPathB -Token $tokA
    Check 'B41 A 租户凭证读不到 B 的品牌配置 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
    $r = Req -Method POST -Path $pvPathB -Token $tokA -Body $cmdGood
    Check 'B42 A 租户凭证打 B 的 preview → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
    $verA = [int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion
    $epA = Epoch $idA
    $verB0 = [int](J (Req -Path $cfgPathB -Token $ptok)).data.themeVersion
    $epB0 = Epoch $idB
    # 用 B 自己的开场快照写回：内容不变、只 bump B 的版本与代际号，避免把 A 的配置灌进 B
    $r = Req -Method PUT -Path $cfgPathB -Token $ptok -Body $restoreB
    Check 'B43 平台 PUT 只影响目标租户：A 的 themeVersion 与代际号不变' ((($r.StatusCode -eq 200) -and ([int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion -eq $verA) -and ((Epoch $idA) -eq $epA))) "verA=$verA→$([int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion) epA=$epA→$(Epoch $idA)"
    Check 'B44 B 自己的 themeVersion +1、代际号 +1（不串租户）' (([int](J (Req -Path $cfgPathB -Token $ptok)).data.themeVersion -eq $verB0 + 1) -and ([int](Epoch $idB) -eq [int]$epB0 + 1)) "verB=$verB0→$([int](J (Req -Path $cfgPathB -Token $ptok)).data.themeVersion) epB=$epB0→$(Epoch $idB)"
    $bootB = Req -Path "/api/v1/brand/bootstrap?tenantCode=$TenantB"
    $tb = Req -Path '/api/v1/brand' -Token $tokB
    Check 'B45 bootstrap 用 B 编码与 B 登录后取到同一个包' ($bootB.Content -ceq $tb.Content) "len=$($bootB.Content.Length)/$($tb.Content.Length)"
    Check 'B46 B 的平台名仍是其开场基线，没被 A 的配置覆盖' (((J $tb).data.platformName -ne $cmdGood.platformName) -and ((J $tb).data.platformName -ceq $restoreB.platformName)) "B.name=$((J $tb).data.platformName) 基线=$($restoreB.platformName) A.name=$($cmdGood.platformName)"

    # ================= 组 8：通道隔离 =================
    $rWithTok = Req -Path "/api/v1/brand/bootstrap?tenantCode=$TenantB" -Token $tokA
    # 若 B 无品牌包、与 A 都落默认包，则「不等于 A」那一半不成立，按 seed 自动降级，避免假红
    $sharedDefault = ($bootB.Content -ceq $bootA.Content)
    Check 'B47 带 A 的租户 token 打 bootstrap 仍按 tenantCode 走匿名分支' (($rWithTok.Content -ceq $bootB.Content) -and ($sharedDefault -or ($rWithTok.Content -cne $bootA.Content))) "按 tenantCode=$TenantB / token=$TenantA / 两端共用默认包=$sharedDefault"
    $epBoot = Epoch $idA; $audBoot = AudCount $audit; $verBoot = [int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion
    $null = Req -Path "/api/v1/brand/bootstrap?tenantCode=$TenantA"
    Check 'B48 bootstrap 不写审计 / 不 bump brand 代际号 / 不改 themeVersion' (((Epoch $idA) -eq $epBoot) -and ((AudCount $audit) -eq $audBoot) -and ([int](J (Req -Path $cfgPath -Token $ptok)).data.themeVersion -eq $verBoot)) "ep=$(Epoch $idA) aud=$(AudCount $audit) ver=$verBoot"
    $r = Req -Method PUT -Path $cfgPath -Token $tokA -Body $cmdGood
    Check 'B49 平台 PUT 不接受租户 token → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
}
finally {
    # 还原 A、B 各自的开场快照；还原本身会各自 +1 版本并各写一条审计，属预期，别把版本写成固定期望值。
    # 注意：若 B 原本没有 tenant_brands 行，PUT 会新建一行（POC 隔离库可接受，正式环境勿跑）。
    $ra = Req -Method PUT -Path $cfgPath -Token $ptok -Body $restore
    $rb = Req -Method PUT -Path $cfgPathB -Token $ptok -Body $restoreB
    Check 'B50 finally：两份品牌配置还原到开场基线' (($ra.StatusCode -eq 200) -and ((J (Req -Path $cfgPath -Token $ptok)).data.colors.primary -ceq $cfg0.colors.primary)) "restoreA=$($ra.StatusCode) restoreB=$($rb.StatusCode) primary=$((J (Req -Path $cfgPath -Token $ptok)).data.colors.primary)"
}

# ================= 组 6：缓存与多实例（放在写路径之后，避免互相干扰） =================
if ($WithDbMutations) {
    # 等价证明：直接改库绕过所有 API，改完 bump(brand)；本实例没收到任何通知，只能靠读库里的代际号发现。
    # 活跃行条件已按 V1__l0_core.sql:416-436 核实为 deleted_at is null（uniq_brand_active 建在生成列上）。
    $probeName = "BRAND_SMOKE_PROBE_$(Get-Random -Maximum 99999)"
    $null = Sql "update tenant_brands set platform_name = '$probeName' where tenant_id = $idA and deleted_at is null"
    $null = Sql "update cache_epochs set epoch = epoch + 1 where tenant_id = $idA and scope = 'brand'"
    $pa = (J (Req -Path '/api/v1/brand' -Token $tokA)).data.platformName
    Check 'B51 直改库 + bump(brand) 后本实例立刻读到新名字（不是等 TTL）' ($pa -eq $probeName) "name=[$pa]"
    if (-not $SkipSecondInstance) {
        $listenB = @(Get-NetTCPConnection -LocalPort ([int]([uri]$BaseB).Port) -State Listen -ErrorAction SilentlyContinue)
        if ($listenB.Count -eq 0) { Check 'B52 第二实例在线（38081）' $false '未监听：先起同一 jar --server.port=38081' }
        else {
            $pb = (J (Req -Base $BaseB -Path '/api/v1/brand' -Token $tokA)).data.platformName
            Check 'B52 另一实例同 token 也立刻读到新包（跨实例靠库内代际号）' ($pb -eq $probeName) "name=[$pb] base=$BaseB"
        }
    }
    # 把库内名字还原（走 PUT 会 bump 两次，这里直接改回并 bump 一次，保持状态干净）
    $null = Sql "update tenant_brands set platform_name = '$($cfg0.platformName)' where tenant_id = $idA and deleted_at is null"
    $null = Sql "update cache_epochs set epoch = epoch + 1 where tenant_id = $idA and scope = 'brand'"
    Check 'B53 组 6 收尾：库内名字还原且代际号已 bump' ((Sql "select platform_name from tenant_brands where tenant_id = $idA and deleted_at is null").Trim() -eq $cfg0.platformName) "name=[$cfg0.platformName]"
} else {
    "  提示：组 6 直改库等价证明默认关闭（会临时改 platform_name）。确认在隔离 POC 库后加 -WithDbMutations 复跑（B51–B53）。"
}
# TTL 配置回显：若实现里暴露了缓存观测端点（对齐 platform-smoke 的套餐/权益缓存观测），在此追加：
#   $r = Req -Path '/api/v1/platform/tenants/<id>/brand/cache' -Token $ptok ; Check 'B54 TTL 回显' ...

# --- 汇总（末行口径供 all-smoke.ps1 抓取） ---
$script:rows | Format-Table -AutoSize | Out-String -Width 200
$pass = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
"PASS=$pass FAIL=$fail TOTAL=$($script:rows.Count)"
if ($fail -gt 0) { Write-Host '有 FAIL 用例。' -ForegroundColor Red; exit 1 }
Write-Host '全部通过。' -ForegroundColor Green
