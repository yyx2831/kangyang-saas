<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  createRole,
  deleteRole,
  getRoleScope,
  listPermissions,
  listRolePermissions,
  listRoles,
  setRolePermissions,
  setRoleScope,
  updateRole,
} from '../api'
import type { ApiError } from '../api/http'
import type { Permission, Role, ScopeCandidate } from '../api/types'

const SCOPES = [
  { value: 'ALL', label: '全部' },
  { value: 'UPWARD', label: '本级及下级' },
  { value: 'ORG', label: '本机构' },
  { value: 'CUSTOM', label: '自定义' },
  { value: 'SELF', label: '本人' },
]

const loading = ref(false)
const rows = ref<Role[]>([])

async function load() {
  loading.value = true
  try {
    rows.value = await listRoles()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    loading.value = false
  }
}

// --- 新建 ---
const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ code: '', name: '', dataScopeType: 'SELF' })

function openCreate() {
  Object.assign(createForm, { code: '', name: '', dataScopeType: 'SELF' })
  createVisible.value = true
}

async function submitCreate() {
  if (!/^[A-Z][A-Z0-9_]{1,63}$/.test(createForm.code)) {
    ElMessage.warning('角色编码：大写字母开头，只含大写/数字/下划线，2–64 位')
    return
  }
  if (!createForm.name.trim()) {
    ElMessage.warning('角色名称不能为空')
    return
  }
  creating.value = true
  try {
    await createRole({ code: createForm.code, name: createForm.name.trim(), dataScopeType: createForm.dataScopeType })
    ElMessage.success('角色已创建')
    createVisible.value = false
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    creating.value = false
  }
}

// --- 编辑 ---
const editVisible = ref(false)
const saving = ref(false)
const editForm = reactive({ id: 0, name: '', dataScopeType: 'SELF', status: 1 })

function openEdit(row: Role) {
  Object.assign(editForm, { id: row.id, name: row.name, dataScopeType: row.dataScopeType, status: row.status })
  editVisible.value = true
}

async function submitEdit() {
  saving.value = true
  try {
    await updateRole(editForm.id, {
      name: editForm.name.trim(),
      dataScopeType: editForm.dataScopeType,
      status: editForm.status,
    })
    ElMessage.success('已保存')
    editVisible.value = false
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    saving.value = false
  }
}

// --- 权限点 ---
const permVisible = ref(false)
const permLoading = ref(false)
const permSaving = ref(false)
const allPerms = ref<Permission[]>([])
const checkedPermIds = ref<number[]>([])
const permTarget = ref<Role | null>(null)

async function openPerms(row: Role) {
  permTarget.value = row
  permVisible.value = true
  permLoading.value = true
  checkedPermIds.value = []
  try {
    const [perms, granted] = await Promise.all([listPermissions(), listRolePermissions(row.id)])
    allPerms.value = perms
    checkedPermIds.value = granted.map((p) => p.id)
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    permLoading.value = false
  }
}

async function savePerms() {
  if (!permTarget.value) return
  permSaving.value = true
  try {
    await setRolePermissions(permTarget.value.id, checkedPermIds.value)
    ElMessage.success('权限点已更新（成员需重新登录才拿到新权限点）')
    permVisible.value = false
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    permSaving.value = false
  }
}

// --- 数据范围（v3.7）---
const scopeVisible = ref(false)
const scopeLoading = ref(false)
const scopeSaving = ref(false)
const scopeTarget = ref<Role | null>(null)
const scopeCandidates = ref<ScopeCandidate[]>([])
const scopeForm = reactive<{ dataScopeType: string; orgIds: number[] }>({ dataScopeType: 'SELF', orgIds: [] })

const SCOPE_HINTS: Record<string, string> = {
  ALL: '整租户可见：所有院区的数据都看得到（一个角色配 ALL，成员就拿到全量）。',
  UPWARD: '账号绑定的组织，加上它的全部下级节点。',
  ORG: '账号绑定的那一个组织（一般是院区）。',
  SELF: '账号绑定的那一个组织，与「本机构」同口径（这里不放宽到个人明细）。',
  CUSTOM: '只看下面勾选的组织集合，不并入账号绑定组织；一个组织都不勾等于这个角色什么都看不到（只剩租户公共池）。',
}

async function openScope(row: Role) {
  scopeTarget.value = row
  scopeVisible.value = true
  scopeLoading.value = true
  scopeCandidates.value = []
  scopeForm.dataScopeType = row.dataScopeType
  scopeForm.orgIds = []
  try {
    const s = await getRoleScope(row.id)
    scopeForm.dataScopeType = s.dataScopeType
    scopeForm.orgIds = [...(s.orgIds ?? [])]
    scopeCandidates.value = s.candidates ?? []
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    scopeLoading.value = false
  }
}

async function saveScope() {
  if (!scopeTarget.value) return
  if (scopeForm.dataScopeType === 'CUSTOM' && scopeForm.orgIds.length === 0) {
    ElMessage.warning('CUSTOM 至少要勾一个组织；漏配明细等于这个角色什么都看不到')
    return
  }
  scopeSaving.value = true
  try {
    await setRoleScope(scopeTarget.value.id, {
      dataScopeType: scopeForm.dataScopeType,
      orgIds: scopeForm.dataScopeType === 'CUSTOM' ? scopeForm.orgIds : [],
    })
    ElMessage.success('数据范围已保存（对已有会话即时生效，不需要重新登录）')
    scopeVisible.value = false
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  } finally {
    scopeSaving.value = false
  }
}

// --- 删除 ---
async function remove(row: Role) {
  try {
    await ElMessageBox.confirm(`确定删除角色「${row.name}」？会同时清掉它的权限点与成员授权。`, '确认', { type: 'warning' })
  } catch {
    return
  }
  try {
    await deleteRole(row.id)
    ElMessage.success('已删除')
    load()
  } catch (e) {
    ElMessage.error((e as ApiError).message)
  }
}

onMounted(load)
</script>

<template>
  <div class="ky-page">
    <div class="ky-toolbar">
      <h2 class="ky-title" style="margin: 0">角色管理</h2>
      <el-button type="primary" @click="openCreate">新建角色</el-button>
      <span class="ky-muted">数据范围决定后续数据权限层怎么拼 WHERE；本轮只做存储，不做裁决。</span>
    </div>

    <div class="ky-card">
      <el-table v-loading="loading" :data="rows" row-key="id" stripe>
        <el-table-column prop="id" label="ID" width="70" />
        <el-table-column prop="code" label="编码" min-width="150" />
        <el-table-column prop="name" label="名称" min-width="130" />
        <el-table-column label="数据范围" width="120">
          <template #default="{ row }">
            {{ SCOPES.find((s) => s.value === row.dataScopeType)?.label ?? row.dataScopeType }}
          </template>
        </el-table-column>
        <el-table-column label="状态" width="90">
          <template #default="{ row }">
            <el-tag :type="row.status === 1 ? 'success' : 'info'" effect="plain">
              {{ row.status === 1 ? '启用' : '停用' }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="300" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="openEdit(row)">编辑</el-button>
            <el-button link type="primary" @click="openScope(row)">数据范围</el-button>
            <el-button link type="primary" @click="openPerms(row)">权限点</el-button>
            <el-button link type="danger" @click="remove(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 新建 -->
    <el-dialog v-model="createVisible" title="新建角色" width="460px">
      <el-form label-width="88px">
        <el-form-item label="编码" required>
          <el-input v-model="createForm.code" placeholder="如 CARE_LEAD" />
        </el-form-item>
        <el-form-item label="名称" required>
          <el-input v-model="createForm.name" placeholder="如 照护组长" />
        </el-form-item>
        <el-form-item label="数据范围">
          <el-select v-model="createForm.dataScopeType" style="width: 100%">
            <el-option v-for="s in SCOPES" :key="s.value" :label="s.label" :value="s.value" />
          </el-select>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">创建</el-button>
      </template>
    </el-dialog>

    <!-- 编辑 -->
    <el-dialog v-model="editVisible" title="编辑角色" width="460px">
      <el-form label-width="88px">
        <el-form-item label="名称">
          <el-input v-model="editForm.name" />
        </el-form-item>
        <el-form-item label="数据范围">
          <el-select v-model="editForm.dataScopeType" style="width: 100%">
            <el-option v-for="s in SCOPES" :key="s.value" :label="s.label" :value="s.value" />
          </el-select>
          <div v-if="editForm.dataScopeType === 'CUSTOM'" class="ky-muted" style="margin-top: 6px">
            CUSTOM 要靠明细组织定范围：关掉这里，改用下面列表里的「数据范围」按钮配置。直接在这改成 CUSTOM 会被后端挡下（空明细等于这个角色什么都看不到）。
          </div>
        </el-form-item>
        <el-form-item label="状态">
          <el-radio-group v-model="editForm.status">
            <el-radio :value="1">启用</el-radio>
            <el-radio :value="0">停用</el-radio>
          </el-radio-group>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editVisible = false">取消</el-button>
        <el-button type="primary" :loading="saving" @click="submitEdit">保存</el-button>
      </template>
    </el-dialog>

    <!-- 数据范围（v3.7） -->
    <el-dialog v-model="scopeVisible" title="数据范围（决定这个角色能看到哪些院区）" width="560px">
      <div v-loading="scopeLoading">
        <el-form label-width="88px">
          <el-form-item label="类型">
            <el-select v-model="scopeForm.dataScopeType" style="width: 100%">
              <el-option v-for="s in SCOPES" :key="s.value" :label="s.label" :value="s.value" />
            </el-select>
          </el-form-item>
        </el-form>
        <div class="ky-muted" style="margin: 0 0 12px">{{ SCOPE_HINTS[scopeForm.dataScopeType] ?? '' }}</div>
        <div v-if="scopeForm.dataScopeType === 'CUSTOM'">
          <div class="ky-muted" style="margin-bottom: 8px">
            勾选这个角色可见的组织（只列机构与院区；楼层/房间节点在数据范围里匹配不上，不列）：
          </div>
          <el-checkbox-group v-model="scopeForm.orgIds">
            <div v-for="o in scopeCandidates" :key="o.id" class="ky-perm-line">
              <el-checkbox :value="o.id">
                <span>{{ o.name }}</span>
                <span class="ky-muted ky-perm-code">{{ o.type }} {{ o.path }}（#{{ o.id }}）</span>
              </el-checkbox>
            </div>
          </el-checkbox-group>
          <div v-if="!scopeLoading && scopeCandidates.length === 0" class="ky-muted">组织目录为空。</div>
          <div class="ky-muted" style="margin-top: 8px">已勾 {{ scopeForm.orgIds.length }} 个组织。</div>
        </div>
      </div>
      <template #footer>
        <el-button @click="scopeVisible = false">取消</el-button>
        <el-button type="primary" :loading="scopeSaving" @click="saveScope">保存</el-button>
      </template>
    </el-dialog>

    <!-- 权限点 -->
    <el-dialog v-model="permVisible" title="分配权限点（覆盖式）" width="520px">
      <div v-loading="permLoading">
        <div class="ky-muted" style="margin-bottom: 12px">撤销就是取消勾选后保存；不做"少传算撤销"的隐式合并。</div>
        <el-checkbox-group v-model="checkedPermIds">
          <div v-for="p in allPerms" :key="p.id" class="ky-perm-line">
            <el-checkbox :value="p.id">
              <span>{{ p.name }}</span>
              <span class="ky-muted ky-perm-code">{{ p.code }}</span>
            </el-checkbox>
          </div>
        </el-checkbox-group>
        <div v-if="!permLoading && allPerms.length === 0" class="ky-muted">权限点目录为空。</div>
      </div>
      <template #footer>
        <el-button @click="permVisible = false">取消</el-button>
        <el-button type="primary" :loading="permSaving" @click="savePerms">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.ky-perm-line {
  padding: 4px 0;
}

.ky-perm-code {
  margin-left: 8px;
  font-family: ui-monospace, 'Cascadia Code', Consolas, monospace;
  font-size: 13px;
}
</style>
