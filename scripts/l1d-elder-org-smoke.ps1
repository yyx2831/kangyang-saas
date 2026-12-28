#!/usr/bin/env pwsh
# v3.8 档案归属（elderly_profiles.org_id / V5）端到端冒烟。
# 前置：V5__l1d_elder_org.sql 已在库上跑过（dev-up / CI 会跑）、应用在 $BaseUrl（且是 v3.8 代码）。
# 口径：org_id 是归属真相；为空时按 current_bed_id 推导兜底；都空 = 租户公共池。
#       建档显式 orgId 需存在且在本人范围；入住/转床把 org_id 跟随到目标床位院区；退院保留归属。
# 注意：会在两个院区各建一张床、若干档案并真实走一次入住 + 退院（会推高累计入住/退院），
#       跑完把档案逻辑删除、床位删除；中途异常时用手工 SQL 复原 org_id。
param(
    [string]$BaseUrl = 'http://127.0.0.1:38080',
    [string]$Password = 'Kangyang@123',
    [string]$Container = 'kangyang-mysql',
    [string]$Db = 'kangyang_poc',
    [string]$DbPass = 'root'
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

function J($resp) {
    if ($null -eq $resp -or [string]::IsNullOrWhiteSpace([string]$resp.Content)) {
        throw "响应体为空（第 $($MyInvocation.ScriptLineNumber) 行调用点）"
    }
    $resp.Content | ConvertFrom-Json
}

function D($resp) { (J $resp).data }

function Login([string]$user, [string]$pwd = $Password) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $user; password = $pwd }
    J $r
}

function Sql([string]$q) {
    $o = & docker exec $Container mysql -uroot "-p$DbPass" --default-character-set=utf8mb4 -N $Db -e $q 2>&1
    $rows = @($o | Where-Object { "$_" -notmatch 'Warning' } | ForEach-Object { "$_".Trim() })
    if ($rows.Count -gt 0 -and $rows[0] -match '^(ERROR|E\b)') { throw "SQL 失败：$($rows -join ' / ')`n$q" }
    $rows
}

function SqlOne([string]$q) {
    $rows = Sql $q
    if ($rows.Count -eq 0) { return $null }
    $rows[0]
}

$today = Get-Date -Format 'yyyy-MM-dd'
$rand = Get-Random -Maximum 99999
$tokA = (Login 'admin').data.token
$tokS1 = (Login 'staff1').data.token
$tokS2 = (Login 'staff2').data.token
Check 'admin / staff1 / staff2 三个 token 都拿到' ($tokA -and $tokS1 -and $tokS2) '三账号登录'

# --- 组织与院区 id 现取，不硬编码 ---
function OrgIdOf([string]$user) {
    $u = @((D (Req -Path "/api/v1/users?keyword=$user&size=50" -Token $tokA)).records | Where-Object { $_.username -eq $user }) | Select-Object -First 1
    if (-not $u) { throw "找不到用户 $user" }
    $role = @(D (Req -Path "/api/v1/users/$($u.id)/roles" -Token $tokA)) | Select-Object -First 1
    if (-not $role) { throw "$user 没有角色绑定" }
    [long]$role.org_id
}
$org1 = OrgIdOf 'staff1'
$org2 = OrgIdOf 'staff2'
Check 'staff1/staff2 分属两个院区（前提就绪）' (($org1 -gt 0) -and ($org2 -gt 0) -and ($org1 -ne $org2)) "org1=$org1 org2=$org2"

# --- Part 0：迁移与回填一致性（直查库） ---
$hasCol = SqlOne "select count(*) from information_schema.columns where table_schema='$Db' and table_name='elderly_profiles' and column_name='org_id'"
Check 'V5 已加列 elderly_profiles.org_id' ($hasCol -eq '1') "count=$hasCol"

$miss = SqlOne 'select count(*) from elderly_profiles where tenant_id=1 and deleted_at is null and current_bed_id is not null and org_id is null'
Check '有床位的档案 org_id 无遗漏（回填完整）' ($miss -eq '0') "missing=$miss"

$mismatch = SqlOne @'
select count(*) from elderly_profiles p
join beds b on b.tenant_id = p.tenant_id and b.id = p.current_bed_id and b.deleted_at is null
join organizations ob on ob.tenant_id = b.tenant_id and ob.id = b.org_id
where p.tenant_id = 1 and p.deleted_at is null and p.org_id is not null
  and p.org_id <> (select o2.id from organizations o2 where o2.tenant_id = b.tenant_id and o2.deleted_at is null
                   and o2.type in ('ORG','CAMPUS') and ob.path like concat(o2.path,'%')
                   order by length(o2.path) desc limit 1)
'@
Check '回填后的 org_id 与床位院区完全一致（0 冲突）' ($mismatch -eq '0') "mismatch=$mismatch"

$badType = SqlOne 'select count(*) from elderly_profiles p where p.tenant_id=1 and p.deleted_at is null and p.org_id is not null and not exists (select 1 from organizations o where o.id=p.org_id and o.tenant_id=p.tenant_id and o.deleted_at is null and o.type in (''ORG'',''CAMPUS''))'
Check 'org_id 全部落在 ORG/CAMPUS 节点上（无楼层/房间值）' ($badType -eq '0') "bad=$badType"

# --- 造床：两院区各一张 ---
$r = Req -Method POST -Path '/api/v1/beds' -Token $tokA -Body @{ orgId = $org1; roomNo = "OR-$rand"; bedNo = "O1-$rand"; bedType = '护理床' }
$bed1 = D $r
$r2 = Req -Method POST -Path '/api/v1/beds' -Token $tokA -Body @{ orgId = $org2; roomNo = "OR-$rand"; bedNo = "O2-$rand"; bedType = '护理床' }
$bed2 = D $r2
Check '两院区各建一张床' ($bed1.id -and $bed2.id) "bed1=$($bed1.id)@$org1 bed2=$($bed2.id)@$org2"

function NewElder([string]$no, [string]$name, [long]$orgId) {
    $body = @{ elderNo = $no; name = $name; gender = 'MALE'; birthDate = '1943-03-02'; careLevel = '半失能' }
    if ($orgId -gt 0) { $body['orgId'] = $orgId }
    $r = Req -Method POST -Path '/api/v1/elders' -Token $tokA -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body $body
    [pscustomobject]@{ Status = $r.StatusCode; Data = (D $r); Message = (J $r).message }
}

# --- Part 1：建档归属 ---
$noO1 = "ORG-A-$rand"
$c1 = NewElder $noO1 '归属甲' $org1
Check 'admin 建档指定一院区 → 200 且 orgId 落库' ($c1.Status -eq 200 -and $c1.Data.orgId -eq $org1) "HTTP $($c1.Status) orgId=$($c1.Data.orgId)"
Check '无床位档案也能下发院区名（不再只能落公共池）' ((-not [string]::IsNullOrWhiteSpace($c1.Data.orgName)) -and ($c1.Data.currentBedId -eq $null)) "orgName=$($c1.Data.orgName) bed=$($c1.Data.currentBedId)"
$e1 = $c1.Data.id

$r = Req -Path "/api/v1/elders/$e1" -Token $tokS1
Check 'staff1 读「本院区 + 无床位」档案 → 200（v3.8 核心价值）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$e1" -Token $tokS2
Check 'staff2 读该档案 → 403（不再因无床位而当公共池放行）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$l = D (Req -Path "/api/v1/elders?size=50&keyword=$noO1" -Token $tokS1)
Check 'staff1 列表能查到本院区无床位档案' ($l.total -eq 1) "total=$($l.total)"
$l = D (Req -Path "/api/v1/elders?size=50&keyword=$noO1" -Token $tokS2)
Check 'staff2 列表查不到该档案' ($l.total -eq 0) "total=$($l.total)"

$noO2 = "ORG-B-$rand"
$c2 = NewElder $noO2 '归属乙' $org2
$e2 = $c2.Data.id
Check 'admin 建档指定二院区 → orgId 落库' ($c2.Data.orgId -eq $org2) "orgId=$($c2.Data.orgId)"
$r = Req -Path "/api/v1/elders/$e2" -Token $tokS1
Check 'staff1 读二院区档案 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$e2" -Token $tokS2
Check 'staff2 读二院区档案 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$bad = NewElder "ORG-X-$rand" '归属不存在' 999999
Check '建档指定不存在组织 → 400 且文案命中「不存在或已停用」' ($bad.Status -eq 400 -and $bad.Message -like '*不存在或已停用*') "HTTP $($bad.Status) msg=$($bad.Message)"

$noPub = "ORG-P-$rand"
$c3 = NewElder $noPub '归属空' 0
$e3 = $c3.Data.id
Check '显式 orgId=0 建档 → 公共池（orgId 为 null）' ($c3.Status -eq 200 -and $null -eq $c3.Data.orgId) "orgId=$($c3.Data.orgId)"
$r = Req -Path "/api/v1/elders/$e3" -Token $tokS1
$r2 = Req -Path "/api/v1/elders/$e3" -Token $tokS2
Check '公共池档案两个院区都可见（旧语义保留）' (($r.StatusCode -eq 200) -and ($r2.StatusCode -eq 200)) "staff1=$($r.StatusCode) staff2=$($r2.StatusCode)"

# admin 看全租户（tenantWide），「不传 orgId」不猜院区，仍落公共池——保住 v3.7 前既有语义
$noAuto = "ORG-N-$rand"
$c4 = NewElder $noAuto '归属缺省' -1
Check 'admin 不传 orgId 建档 → 公共池（tenantWide 账号不自动归属）' ($c4.Status -eq 200 -and $null -eq $c4.Data.orgId) "orgId=$($c4.Data.orgId)"
$e4 = $c4.Data.id

# --- Part 2：入住跟随 / 退院保留 ---
$r = Req -Method POST -Path "/api/v1/elders/$e2/admissions" -Token $tokA -Body @{ type = 'ADMISSION'; toBedId = $bed1.id; reason = 'v3.8 归属跟随' }
Check '二院区档案入住到一院区床 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$j = D (Req -Path "/api/v1/elders/$e2" -Token $tokA)
Check '入住后 orgId 跟随床位变成一院区' ($j.orgId -eq $org1) "orgId=$($j.orgId) 期望=$org1"
Check '入住后 orgName 也跟随' ($j.orgName -eq $c1.Data.orgName) "orgName=$($j.orgName) 期望=$($c1.Data.orgName)"
$r = Req -Path "/api/v1/elders/$e2" -Token $tokS1
$r2 = Req -Path "/api/v1/elders/$e2" -Token $tokS2
Check '入住后可见性翻转：staff1 → 200 / staff2 → 403' (($r.StatusCode -eq 200) -and ($r2.StatusCode -eq 403)) "staff1=$($r.StatusCode) staff2=$($r2.StatusCode)"

$r = Req -Method POST -Path "/api/v1/elders/$e2/admissions" -Token $tokA -Body @{ type = 'DISCHARGE'; reason = 'v3.8 退院保留归属' }
Check '办理退院 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$j = D (Req -Path "/api/v1/elders/$e2" -Token $tokA)
Check '退院后 orgId 保留（不清空成公共池）' ($j.orgId -eq $org1 -and $j.currentBedId -eq $null) "orgId=$($j.orgId) bed=$($j.currentBedId)"
$r = Req -Path "/api/v1/elders/$e2" -Token $tokS1
$r2 = Req -Path "/api/v1/elders/$e2" -Token $tokS2
Check '退院后档案仍归原院区：staff1 → 200 / staff2 → 403' (($r.StatusCode -eq 200) -and ($r2.StatusCode -eq 403)) "staff1=$($r.StatusCode) staff2=$($r2.StatusCode)"
$l = D (Req -Path "/api/v1/elders?size=50&keyword=$noO2" -Token $tokS2)
Check '退院后 staff2 列表查不到（已收回给原院区）' ($l.total -eq 0) "total=$($l.total)"

# --- Part 3：改归属的校验（在住档案归属随床位走） ---
$r = Req -Method POST -Path "/api/v1/elders/$e3/admissions" -Token $tokA -Body @{ type = 'ADMISSION'; toBedId = $bed1.id; reason = 'v3.8 改归属前置' }
Check '公共池档案入住一院区床 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method PATCH -Path "/api/v1/elders/$e3" -Token $tokA -Body @{ orgId = $org2 }
Check '在住档案把归属改成他院区 → 400（归属随床位走）' ($r.StatusCode -eq 400 -and (J $r).message -like '*归属随床位走*') "HTTP $($r.StatusCode) msg=$((J $r).message)"
$r = Req -Method PATCH -Path "/api/v1/elders/$e3" -Token $tokA -Body @{ orgId = $org1 }
Check '在住档案改成与床位同院区 → 200（幂等允许）' ($r.StatusCode -eq 200 -and (D $r).orgId -eq $org1) "HTTP $($r.StatusCode) orgId=$((D $r).orgId)"
$r = Req -Method PATCH -Path "/api/v1/elders/$e3" -Token $tokA -Body @{ orgId = 999999 }
Check '改归属到不存在组织 → 400' ($r.StatusCode -eq 400) "HTTP $($r.StatusCode)"

$r = Req -Method POST -Path "/api/v1/elders/$e3/admissions" -Token $tokA -Body @{ type = 'DISCHARGE'; reason = 'v3.8 改归属前置退院' }
Check '退院（释放床位，供后续改归属用例）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Method PATCH -Path "/api/v1/elders/$e3" -Token $tokA -Body @{ orgId = $org2 }
Check '无床位档案改归属到二院区 → 200' ($r.StatusCode -eq 200 -and (D $r).orgId -eq $org2) "HTTP $($r.StatusCode) orgId=$((D $r).orgId)"
$r = Req -Path "/api/v1/elders/$e3" -Token $tokS1
$r2 = Req -Path "/api/v1/elders/$e3" -Token $tokS2
Check '改归属后立即生效：staff1 → 403 / staff2 → 200' (($r.StatusCode -eq 403) -and ($r2.StatusCode -eq 200)) "staff1=$($r.StatusCode) staff2=$($r2.StatusCode)"

# --- Part 4：org_id 优先于床位（直改库造矛盾值，验证判定顺序） ---
$null = Sql "update elderly_profiles set org_id = $org2 where tenant_id=1 and id=$e1"
$j = D (Req -Path "/api/v1/elders/$e1" -Token $tokA)
Check '直改库把一院区无床档案归属改成二院区（前置）' ($j.orgId -eq $org2) "orgId=$($j.orgId)"
$r = Req -Path "/api/v1/elders/$e1" -Token $tokS1
$r2 = Req -Path "/api/v1/elders/$e1" -Token $tokS2
Check '判定按 org_id：staff1 → 403 / staff2 → 200' (($r.StatusCode -eq 403) -and ($r2.StatusCode -eq 200)) "staff1=$($r.StatusCode) staff2=$($r2.StatusCode)"
$null = Sql "update elderly_profiles set org_id = $org1 where tenant_id=1 and id=$e1"
$r = Req -Path "/api/v1/elders/$e1" -Token $tokS1
Check '复原 org_id 后 staff1 恢复可见' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 收尾：删档案、删床位，并复核库内仍 0 冲突 ---
foreach ($id in @($e1, $e2, $e3, $e4)) {
    $null = Req -Method DELETE -Path "/api/v1/elders/$id" -Token $tokA
}
$delBed1 = Req -Method DELETE -Path "/api/v1/beds/$($bed1.id)" -Token $tokA
$delBed2 = Req -Method DELETE -Path "/api/v1/beds/$($bed2.id)" -Token $tokA
Check '收尾：档案逻辑删除、床位删除' (($delBed1.StatusCode -eq 200) -and ($delBed2.StatusCode -eq 200)) "bed1=$($delBed1.StatusCode) bed2=$($delBed2.StatusCode)"
$mismatch = SqlOne @'
select count(*) from elderly_profiles p
join beds b on b.tenant_id = p.tenant_id and b.id = p.current_bed_id and b.deleted_at is null
join organizations ob on ob.tenant_id = b.tenant_id and ob.id = b.org_id
where p.tenant_id = 1 and p.deleted_at is null and p.org_id is not null
  and p.org_id <> (select o2.id from organizations o2 where o2.tenant_id = b.tenant_id and o2.deleted_at is null
                   and o2.type in ('ORG','CAMPUS') and ob.path like concat(o2.path,'%')
                   order by length(o2.path) desc limit 1)
'@
Check '收尾复核：全库 org_id 与床位院区仍 0 冲突' ($mismatch -eq '0') "mismatch=$mismatch"

# --- 汇总 ---
$script:rows | Format-Table -AutoSize -Wrap | Out-String -Width 240 | Write-Host
$f = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' }).Count
$p = @($script:rows | Where-Object { $_.结果 -eq 'PASS' }).Count
Write-Host ("L1d 档案归属冒烟（v3.8）：{0} 条" -f $script:rows.Count)
Write-Host ("PASS={0} FAIL={1}" -f $p, $f)
if ($f -eq 0) {
    Write-Host 'ALL GREEN'
    exit 0
} else {
    $script:rows | Where-Object { $_.结果 -eq 'FAIL' } | Format-Table -AutoSize -Wrap | Out-String -Width 240 | Write-Host
    exit 1
}
