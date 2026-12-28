#Requires -Version 7
<#
  从《养老康养SaaS全栈技术方案.md》重新生成 Flyway V1/V2。
  用途：文档升版后重跑，不要在生成的 .sql 上手改。
  用法：pwsh -File gen_from_doc.ps1 [-Doc <md路径>] [-Out <migration目录>]
#>
param(
  [string]$Doc = 'D:\codes\wxxiaogame\Personal-OS\docs\养老康养SaaS全栈技术方案.md',
  [string]$Out = 'D:\codes\wxxiaogame\Personal-OS\kangyang-saas\db\migration'
)

$t = [IO.File]::ReadAllText($Doc, [Text.UTF8Encoding]::new($false))

$tb = @{}; $order = @()
foreach ($m in [regex]::Matches($t, '(?s)CREATE TABLE (\w+) \(.*?\n\) ENGINE=InnoDB( COMMENT=''[^'']*'')?;')) {
  $tb[$m.Groups[1].Value] = $m.Value
  $order += $m.Groups[1].Value
}
if ($tb.Count -ne 53) { throw "期望 53 张表，实际 $($tb.Count)：文档结构已变，先核对 §3.2" }

$l0 = @('tenants','tenant_domains','plans','feature_catalog','plan_features','tenant_subscriptions',
        'tenant_feature_overrides','usage_records','organizations','users','roles','permissions',
        'user_roles','role_permissions','data_scope_details','field_auth_overrides','platform_subjects',
        'platform_tenant_grants','modules','module_versions','tenant_modules','feature_flags',
        'context_policies','menu_nodes','menu_grants','ui_pages','ui_schemas','tenant_brands',
        'tenant_terms','audit_logs','idempotency_keys')
$l1a = @('elderly_profiles','elder_contacts','consent_records','elder_family_authorizations',
         'family_auth_scopes','beds','admissions','assessments')
$l1b = @('care_plans','care_tasks','care_records','attachments')

# 表名 | 生成列 | 类型 | 源列 | 唯一键名 | 唯一键列
$ruleLines = @(
 'tenants|active_code|single|code|uniq_tenant_active|active_code',
 'tenant_domains|active_domain|single|domain|uniq_domain_active|active_domain',
 'plans|active_code|single|code|uniq_plan_active|active_code',
 'feature_catalog|active_feature_code|single|code|uniq_feature_active|active_feature_code',
 'tenant_subscriptions|active_sub_key|status|tenant_id|uniq_sub_active|active_sub_key',
 'tenant_feature_overrides|active_feature_code|single|feature_code|uniq_override_active|tenant_id,active_feature_code',
 'users|active_username|single|username|uniq_user_active|tenant_id,active_username',
 'roles|active_role_code|single|code|uniq_role_active|tenant_id,active_role_code',
 'permissions|active_perm_code|single|code|uniq_perm_active|active_perm_code',
 'modules|active_module_code|single|code|uniq_module_active|active_module_code',
 'tenant_modules|active_module_id|single|module_id|uniq_tm_active|tenant_id,active_module_id',
 'menu_nodes|active_menu_key|single|menu_key|uniq_menu_active|active_menu_key',
 'ui_pages|active_page_key|single|page_key|uniq_page_active|tenant_id,active_page_key',
 'tenant_brands|active_brand_tenant|single|tenant_id|uniq_brand_active|active_brand_tenant',
 'tenant_terms|active_term_ref|concat|namespace,term_key|uniq_term_active|tenant_id,active_term_ref',
 'field_auth_overrides|is_active|ia||uniq_field_override_act|tenant_id,subject_type,subject_id,resource_type,field_code,priority,is_active',
 'feature_flags|is_active|ia||uniq_flag_act|tenant_id,module_code,flag_key,target_type,target_value,is_active',
 'context_policies|is_active|ia||uniq_ctx_pol_act|tenant_id,module_code,permission_code,dimension,priority,is_active',
 'elderly_profiles|active_elder_no|single|elder_no|uniq_elder_active|tenant_id,active_elder_no',
 'beds|active_bed_ref|concat|org_id,bed_no|uniq_bed_active|tenant_id,active_bed_ref',
 'elder_family_authorizations|is_active|ia_status||uniq_eauth_act|tenant_id,elder_id,user_id,is_active',
 'platform_tenant_grants|is_active|ia_revoked||uniq_ptg_act|subject_id,target_tenant_id,scope_type,is_active'
)
$rules = @{}
foreach ($l in $ruleLines) {
  $a = $l -split '\|'
  $rules[$a[0]] = @{ gen = $a[1]; kind = $a[2]; src = $a[3]; idx = $a[4]; cols = $a[5] }
}

function Transform([string]$name, [string]$body, $rules) {
  $warn = @(); $r = $rules[$name]
  if ($null -eq $r) { return @{ sql = $body; warn = $warn } }

  $typ = ''; $expr = ''
  switch ($r.kind) {
    'single' {
      $mm = [regex]::Match($body, "(?m)^\s*$($r.src)\s{2,}([A-Za-z]+(\(\d+(,\d+)?\))?)")
      $typ = if ($mm.Success) { $mm.Groups[1].Value } else { 'VARCHAR(64)' }
      $expr = "IF(deleted_at IS NULL, $($r.src), NULL)"
    }
    'status'      { $typ = 'BIGINT';     $expr = "IF(status IN ('ACTIVE','GRACE'), tenant_id, NULL)" }
    'concat'      { $typ = 'VARCHAR(160)'; $expr = "IF(deleted_at IS NULL, CONCAT_WS(0x1f, $($r.src -replace ',', ', ')), NULL)" }
    'ia'          { $typ = 'TINYINT(1)'; $expr = 'IF(deleted_at IS NULL, 1, NULL)' }
    'ia_status'   { $typ = 'TINYINT(1)'; $expr = "IF(deleted_at IS NULL AND status = 'ACTIVE', 1, NULL)" }
    'ia_revoked'  { $typ = 'TINYINT(1)'; $expr = 'IF(revoked_at IS NULL, 1, NULL)' }
  }

  $genLine  = "  $($r.gen) $typ GENERATED ALWAYS AS ($expr) STORED COMMENT '活跃分支标记(仅用于唯一约束)',"
  $anchor   = if ($r.kind -eq 'ia_revoked') { 'revoked_by' } else { 'deleted_at' }
  if ($body -notmatch "(?m)^\s*$anchor\s") { $warn += "$name : 锚点列 $anchor 缺失" }
  if (([regex]::Matches($body, '(?m)^  UNIQUE KEY ')).Count -ne 1) { $warn += "$name : 唯一键数量不是 1" }

  $body = [regex]::Replace($body, "(?m)^(\s*$anchor\s+[^\n]*\n)",
    { param($m) $m.Value + $genLine + "`n" }, 1)

  $used = $false
  $body = [regex]::Replace($body, '(?m)^  UNIQUE KEY [^\n]*\n', {
    param($m)
    if (-not $used) {
      $used = $true
      $orig = $m.Value.TrimEnd("`r", "`n")
      $tail = if ($orig.EndsWith(',')) { ',' } else { '' }
      "  UNIQUE KEY $($r.idx) ($($r.cols -replace ',', ', '))$tail`n"
    } else { $m.Value }
  }, 1)

  return @{ sql = $body; warn = $warn }
}

$v1 = @(); $v2 = @(); $v3 = @(); $warn = @()
foreach ($n in $order) {
  if ($l0 -contains $n) {
    $res = Transform $n $tb[$n] $rules; $v1 += $res.sql; $warn += $res.warn
  } elseif ($l1a -contains $n) {
    $res = Transform $n $tb[$n] $rules; $v2 += $res.sql; $warn += $res.warn
  } elseif ($l1b -contains $n) {
    $res = Transform $n $tb[$n] $rules; $v3 += $res.sql; $warn += $res.warn
  }
}
if ($warn.Count) { $warn | ForEach-Object { Write-Warning $_ } }
if ($v1.Count -ne 31 -or $v2.Count -ne 8 -or $v3.Count -ne 4) { throw "表数不符：V1=$($v1.Count) V2=$($v2.Count) V3=$($v3.Count)" }

New-Item -ItemType Directory -Force -Path $Out > $null
$h1 = "-- V1__l0_core.sql : L0 内核（31 表）`n-- 来源：docs/养老康养SaaS全栈技术方案.md §3.2 / §3.4 / §3.2.1（v1.5）`n-- 已按 §3.2.1 变换清单内联生成列与活跃唯一键；禁止回填裸键。`n`n"
$h2 = "-- V2__l1a_profile.sql : L1a 档案+评估纵切（8 表）`n-- 约定同 V1：含 deleted_at 的表，唯一键一律引用生成列活跃分支。`n`n"
$h3 = "-- V3__l1b_care.sql : L1b 照护执行纵切（4 表：照护计划 / 照护任务 / 护理记录 / 附件）`n-- care_plans.plan_no 与 care_tasks.idempotency_key 属 §3.2.1 永久唯一白名单：保持裸键，不加生成列。`n-- care_records 是禁删表（无 deleted_at，纠错走新增记录）。`n`n"
$enc = [Text.UTF8Encoding]::new($false)
[IO.File]::WriteAllText((Join-Path $Out 'V1__l0_core.sql'), $h1 + ($v1 -join "`n"), $enc)
[IO.File]::WriteAllText((Join-Path $Out 'V2__l1a_profile.sql'), $h2 + ($v2 -join "`n"), $enc)
[IO.File]::WriteAllText((Join-Path $Out 'V3__l1b_care.sql'), $h3 + ($v3 -join "`n"), $enc)
"OK: V1=$($v1.Count) V2=$($v2.Count) V3=$($v3.Count) -> $Out"
