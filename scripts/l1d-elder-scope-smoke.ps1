#!/usr/bin/env pwsh
# L1d 档案读路径院区范围冒烟。前置：dev-up 跑过（含 seed_l1d_org_scope）、应用在 $BaseUrl。
# 口径：elderly_profiles.current_bed_id → beds.org_id → organizations.path 前缀判定；
#       无床位档案按租户公共池放行；仅无 data.elder.manage 的执行侧收窄，管理侧全量。
# 组织 id 全部从 /users/{id}/roles 现取，不硬编码。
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

function Login([string]$user) {
    $r = Req -Method POST -Path '/api/v1/auth/login' -Body @{ tenantCode = 'DEMO'; username = $user; password = $Password }
    J $r
}

$rand = Get-Random -Maximum 99999
$tokAdmin = (Login 'admin').data.token
$tokStaff1 = (Login 'staff1').data.token
$tokStaff2 = (Login 'staff2').data.token
Check 'admin / staff1 / staff2 三个 token 都拿到' ($tokAdmin -and $tokStaff1 -and $tokStaff2) '三账号登录'

# 权限点：staff 只有 data.care.execute，没有 data.elder.manage
$have = @((Login 'staff1').data.perms)
Check 'staff1 无 data.elder.manage（属执行侧，应收窄）' ($have -notcontains 'data.elder.manage') "perms=$($have -join ',')"
$have = @((Login 'admin').data.perms)
Check 'admin 有 data.elder.manage（属管理侧，应全量）' ($have -contains 'data.elder.manage') "perms=$($have -join ',')"

# --- 从 user_roles 现取两个护理员所属院区，不硬编码 orgId ---
function OrgIdOf([string]$user) {
    $r = Req -Path "/api/v1/users?keyword=$user&size=50" -Token $tokAdmin
    $u = @((J $r).data.records | Where-Object { $_.username -eq $user }) | Select-Object -First 1
    if (-not $u) { throw "找不到用户 $user" }
    $r2 = Req -Path "/api/v1/users/$($u.id)/roles" -Token $tokAdmin
    $role = @((J $r2).data) | Select-Object -First 1
    if (-not $role) { throw "$user 没有角色绑定" }
    [long]$role.org_id
}
$org1 = OrgIdOf 'staff1'
$org2 = OrgIdOf 'staff2'
Check 'staff1/staff2 分属不同院区（前提数据就绪）' (($org1 -gt 0) -and ($org2 -gt 0) -and ($org1 -ne $org2)) "org1=$org1 org2=$org2"

# --- 造数据：两个院区各一张床位，各建一份档案入住，再建一份无床位档案 ---
$r = Req -Method POST -Path '/api/v1/beds' -Token $tokAdmin -Body @{ orgId = $org1; roomNo = "SR-$rand"; bedNo = "S1-$rand"; bedType = '护理床' }
$bed1 = (J $r).data.id
Check "建一院区床位 S1-$rand" ($r.StatusCode -eq 200 -and $bed1) "id=$bed1 orgId=$org1"

$r = Req -Method POST -Path '/api/v1/beds' -Token $tokAdmin -Body @{ orgId = $org2; roomNo = "SR-$rand"; bedNo = "S2-$rand"; bedType = '护理床' }
$bed2 = (J $r).data.id
Check "建二院区床位 S2-$rand" ($r.StatusCode -eq 200 -and $bed2) "id=$bed2 orgId=$org2"

# 转床目标必须是空床，单开一张二院区备用床
$r = Req -Method POST -Path '/api/v1/beds' -Token $tokAdmin -Body @{ orgId = $org2; roomNo = "SR-$rand"; bedNo = "S3-$rand"; bedType = '护理床' }
$bed3 = (J $r).data.id
Check "建二院区备用床位 S3-$rand" ($r.StatusCode -eq 200 -and $bed3) "id=$bed3 orgId=$org2"

function NewElder([string]$no, [string]$name) {
    $r = Req -Method POST -Path '/api/v1/elders' -Token $tokAdmin -Extra @{ 'X-Idempotency-Key' = [guid]::NewGuid().ToString() } -Body @{
        elderNo = $no; name = $name; gender = 'MALE'; birthDate = '1942-05-01'; careLevel = '半失能'
    }
    (J $r).data.id
}
$noE1 = "SCOPE-A-$rand"; $noE2 = "SCOPE-B-$rand"; $noE3 = "SCOPE-N-$rand"
$e1 = NewElder $noE1 '范围甲'
$e2 = NewElder $noE2 '范围乙'
$e3 = NewElder $noE3 '范围无床'
Check '建三份档案（一院区 / 二院区 / 无床位）' ($e1 -and $e2 -and $e3) "e1=$e1 e2=$e2 e3=$e3"

$null = Req -Method POST -Path "/api/v1/elders/$e1/admissions" -Token $tokAdmin -Body @{ type = 'ADMISSION'; toBedId = $bed1; reason = '范围冒烟' }
$null = Req -Method POST -Path "/api/v1/elders/$e2/admissions" -Token $tokAdmin -Body @{ type = 'ADMISSION'; toBedId = $bed2; reason = '范围冒烟' }
$j1 = J (Req -Path "/api/v1/elders/$e1" -Token $tokAdmin)
$j2 = J (Req -Path "/api/v1/elders/$e2" -Token $tokAdmin)
Check '两份档案已各自入住到位' (($j1.data.currentBedId -eq $bed1) -and ($j2.data.currentBedId -eq $bed2)) "e1.bed=$($j1.data.currentBedId) e2.bed=$($j2.data.currentBedId)"
Check '管理侧下发 orgName（一院区名非空）' (-not [string]::IsNullOrWhiteSpace($j1.data.orgName)) "orgName=$($j1.data.orgName)"
Check '管理侧下发 orgName（二院区名非空且与一院区不同）' ((-not [string]::IsNullOrWhiteSpace($j2.data.orgName)) -and ($j2.data.orgName -ne $j1.data.orgName)) "e1=$($j1.data.orgName) e2=$($j2.data.orgName)"

# --- 单测读路径：本域放行、跨域 403 ---
$r = Req -Path "/api/v1/elders/$e1" -Token $tokStaff1
Check 'staff1 读本院区档案 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/elders/$e2" -Token $tokStaff1
Check 'staff1 读他院区档案 → 403' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode) $((J $r).message)"
Check '跨院区提示文案命中「其他院区」' ((J $r).message -like '*其他院区*') "msg=$((J $r).message)"

$r = Req -Path "/api/v1/elders/$e1" -Token $tokStaff2
Check 'staff2 读一院区档案 → 403（反向同样收窄）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/elders/$e2" -Token $tokStaff2
Check 'staff2 读本二院区档案 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/elders/$e2/contacts" -Token $tokStaff1
Check 'staff1 读他院区档案联系人 → 403（联络路径同样堵）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

# --- 无床位档案：按租户公共池放行 ---
$r = Req -Path "/api/v1/elders/$e3" -Token $tokStaff1
Check 'staff1 读无床位档案 → 200（公共池）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
$r = Req -Path "/api/v1/elders/$e3" -Token $tokStaff2
Check 'staff2 读无床位档案 → 200（公共池）' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"

# --- 列表页：范围在 SQL 层就生效，不是前端过滤 ---
function ListIds([string]$tok, [string]$kw) {
    $r = Req -Path "/api/v1/elders?size=50&keyword=$kw" -Token $tok
    $d = (J $r).data
    [pscustomobject]@{ Status = $r.StatusCode; Total = $d.total; Ids = @($d.records | ForEach-Object { $_.id }) }
}
$l = ListIds $tokStaff1 $noE1
Check 'staff1 列表能查到自己院区档案' ($l.Total -eq 1 -and $l.Ids -contains $e1) "total=$($l.Total) ids=$($l.Ids -join ',')"
$l = ListIds $tokStaff1 $noE2
Check 'staff1 列表查不到他院区档案' ($l.Total -eq 0) "total=$($l.Total) ids=$($l.Ids -join ',')"
$l = ListIds $tokStaff2 $noE2
Check 'staff2 列表能查到二院区档案' ($l.Total -eq 1 -and $l.Ids -contains $e2) "total=$($l.Total)"
$l = ListIds $tokAdmin $noE2
Check '管理侧列表不受范围限制（admin 能查到二院区档案）' ($l.Total -eq 1 -and $l.Ids -contains $e2) "total=$($l.Total)"

# --- 转床后范围跟随：一院区档案转到二院区床位，可见性应立即翻转 ---
$r = Req -Method POST -Path "/api/v1/elders/$e1/admissions" -Token $tokAdmin -Body @{ type = 'TRANSFER'; toBedId = $bed3; reason = '跨院区转床' }
Check '跨院区转床成功' ($r.StatusCode -eq 200 -and (J $r).data.toBedId -eq $bed3) "HTTP $($r.StatusCode) to=$((J $r).data.toBedId)"

$r = Req -Path "/api/v1/elders/$e1" -Token $tokStaff1
Check '转床后原院区 staff1 读 → 403（范围立刻收回）' ($r.StatusCode -eq 403) "HTTP $($r.StatusCode)"

$r = Req -Path "/api/v1/elders/$e1" -Token $tokStaff2
$jj = J $r
Check '转床后新院区 staff2 读 → 200' ($r.StatusCode -eq 200) "HTTP $($r.StatusCode)"
Check '转床后 orgName 跟随到二院区' ($jj.data.orgName -eq $j2.data.orgName) "orgName=$($jj.data.orgName) 期望=$($j2.data.orgName)"

$l = ListIds $tokStaff1 $noE1
Check '转床后 staff1 列表也不再出现该档案' ($l.Total -eq 0) "total=$($l.Total)"
$l = ListIds $tokStaff2 $noE1
Check '转床后 staff2 列表出现该档案' ($l.Total -eq 1 -and $l.Ids -contains $e1) "total=$($l.Total)"

# --- 复原：转回一院区，避免污染后续手工验证 ---
$r = Req -Method POST -Path "/api/v1/elders/$e1/admissions" -Token $tokAdmin -Body @{ type = 'TRANSFER'; toBedId = $bed1; reason = '冒烟复原' }
$r2 = Req -Path "/api/v1/elders/$e1" -Token $tokStaff1
Check '转回一院区后 staff1 恢复可见' (($r.StatusCode -eq 200) -and ($r2.StatusCode -eq 200)) "transfer=$($r.StatusCode) get=$($r2.StatusCode)"

# --- 汇总 ---
$script:rows | Format-Table -AutoSize -Wrap | Out-String -Width 240 | Write-Host
$fail = @($script:rows | Where-Object { $_.结果 -eq 'FAIL' })
Write-Host ("L1d 档案范围冒烟：{0} 条，FAIL {1} 条" -f $script:rows.Count, $fail.Count)
if ($fail.Count -eq 0) {
    Write-Host 'ALL GREEN'
    exit 0
} else {
    $fail | Format-Table -AutoSize -Wrap | Out-String -Width 240 | Write-Host
    exit 1
}
