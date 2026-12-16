<script setup>
import { computed, onMounted, reactive, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Search } from '@element-plus/icons-vue'

import { tenantApi } from '@/api/tenants'
import { TENANT_STATUS_LABELS, TENANT_STATUS_OPTIONS } from '@/utils/dict'
import { formatShortDateTime } from '@/utils/format'

/** 分页默认每页条数，与后端上限 100 保持一致。 */
const DEFAULT_SIZE = 10

/** 密码规则：8-32 位且同时包含字母与数字。 */
const PASSWORD_PATTERN = /^(?=.*[A-Za-z])(?=.*\d)[A-Za-z\d\S]{8,32}$/

const loading = ref(false)
const rows = ref([])
const page = reactive({ page: 1, size: DEFAULT_SIZE, total: 0 })
const keyword = ref('')
const statusFilter = ref('')

const createVisible = ref(false)
const creating = ref(false)
const createFormRef = ref(null)
const createForm = reactive({
  name: '',
  contactName: '',
  contactEmail: '',
  remark: '',
  adminUsername: '',
  adminPassword: '',
  adminDisplayName: ''
})

/** 开通成功后的编码与管理员登录名，用于结果弹窗。 */
const successVisible = ref(false)
const createdTenant = ref(null)
const createdAdminUsername = ref('')

const detailVisible = ref(false)
const detailLoading = ref(false)
const detail = ref(null)

/** 当前筛选结果的区间文案。 */
const rangeText = computed(() => {
  if (page.total === 0) {
    return '暂无租户'
  }
  const start = (page.page - 1) * page.size + 1
  const end = Math.min(page.page * page.size, page.total)
  return `显示 ${start}-${end} 条，共 ${page.total} 条`
})

/** 开通表单校验，口径与接口文档 10.2 一致；企业编码由服务端生成，不在表单中填写。 */
const createRules = {
  name: [
    { required: true, message: '请输入企业名称', trigger: 'blur' },
    { max: 64, message: '企业名称不能超过 64 位', trigger: 'blur' }
  ],
  contactName: [{ max: 32, message: '联系人不能超过 32 位', trigger: 'blur' }],
  contactEmail: [
    { type: 'email', message: '联系邮箱格式不正确', trigger: 'blur' },
    { max: 64, message: '联系邮箱不能超过 64 位', trigger: 'blur' }
  ],
  remark: [{ max: 255, message: '备注不能超过 255 位', trigger: 'blur' }],
  adminUsername: [
    { required: true, message: '请输入管理员登录名', trigger: 'blur' },
    { min: 3, max: 32, message: '登录名长度需在 3-32 位', trigger: 'blur' }
  ],
  adminPassword: [
    { required: true, message: '请输入管理员密码', trigger: 'blur' },
    { pattern: PASSWORD_PATTERN, message: '8-32 位且需同时包含字母与数字', trigger: 'blur' }
  ],
  adminDisplayName: [
    { required: true, message: '请输入管理员姓名', trigger: 'blur' },
    { max: 32, message: '姓名不能超过 32 位', trigger: 'blur' }
  ]
}

/** 加载租户分页。 */
async function loadTenants() {
  loading.value = true
  try {
    const data = await tenantApi.page({
      keyword: keyword.value.trim() || undefined,
      status: statusFilter.value || undefined,
      page: page.page,
      size: page.size
    })
    rows.value = data?.records || []
    page.total = data?.total || 0
  } catch {
    rows.value = []
    page.total = 0
  } finally {
    loading.value = false
  }
}

/** 条件变化后回到第一页查询。 */
function searchTenants() {
  page.page = 1
  loadTenants()
}

/** 重置筛选条件。 */
function resetSearch() {
  keyword.value = ''
  statusFilter.value = ''
  page.page = 1
  loadTenants()
}

/**
 * 切换页码或每页条数。
 *
 * @param {number} nextPage 目标页码
 * @param {number} nextSize 目标每页条数
 */
function changePage(nextPage, nextSize) {
  page.page = nextSize !== page.size ? 1 : nextPage
  page.size = nextSize
  loadTenants()
}

/** 打开开通租户对话框并重置表单。 */
function openCreate() {
  Object.assign(createForm, {
    name: '',
    contactName: '',
    contactEmail: '',
    remark: '',
    adminUsername: '',
    adminPassword: '',
    adminDisplayName: ''
  })
  createVisible.value = true
}

/** 提交开通租户。 */
async function submitCreate() {
  if (creating.value) {
    return
  }
  const valid = await createFormRef.value?.validate().catch(() => false)
  if (!valid) {
    return
  }

  const adminUsername = createForm.adminUsername.trim()
  creating.value = true
  try {
    // 企业编码由服务端生成，前端不传；生成的编码随响应返回并在结果弹窗展示
    const created = await tenantApi.create({
      name: createForm.name.trim(),
      contactName: createForm.contactName.trim() || undefined,
      contactEmail: createForm.contactEmail.trim() || undefined,
      remark: createForm.remark.trim() || undefined,
      adminUsername,
      adminPassword: createForm.adminPassword,
      adminDisplayName: createForm.adminDisplayName.trim()
    })
    createVisible.value = false
    createdTenant.value = created
    createdAdminUsername.value = adminUsername
    successVisible.value = true
    page.page = 1
    await loadTenants()
  } finally {
    creating.value = false
  }
}

/** 关闭开通结果弹窗并清空临时数据。 */
function closeCreated() {
  successVisible.value = false
  createdTenant.value = null
  createdAdminUsername.value = ''
}

/**
 * 查看租户详情。
 *
 * @param {object} row 当前行
 */
async function openDetail(row) {
  detailVisible.value = true
  detailLoading.value = true
  detail.value = row
  try {
    detail.value = await tenantApi.detail(row.id)
  } catch {
    // 失败时保留列表行数据，提示已由 HTTP 层统一给出
  } finally {
    detailLoading.value = false
  }
}

/**
 * 启用 / 停用租户。
 *
 * @param {object} row 当前行
 */
async function toggleStatus(row) {
  const nextStatus = row.status === 'ACTIVE' ? 'SUSPENDED' : 'ACTIVE'
  const actionText = nextStatus === 'SUSPENDED' ? '停用' : '启用'
  const tip = nextStatus === 'SUSPENDED'
    ? `停用后 ${row.code} 的所有账号将无法登录，已签发的 token 下一次请求即失效。只改状态，不删除任何数据。`
    : `启用后 ${row.code} 的账号可立即恢复登录。`
  try {
    await ElMessageBox.confirm(tip, `${actionText}租户 ${row.code}`, {
      confirmButtonText: `${actionText}`,
      cancelButtonText: '取消',
      type: 'warning'
    })
  } catch {
    return
  }

  await tenantApi.updateStatus(row.id, nextStatus)
  ElMessage.success(`${row.name} 已${actionText}`)
  await loadTenants()
}

onMounted(loadTenants)
</script>

<template>
  <section class="sd-card tenants">
    <div class="toolbar">
      <div class="toolbar__left">
        <el-input
          v-model="keyword"
          class="toolbar__keyword"
          placeholder="搜索企业编码 / 名称"
          clearable
          @keyup.enter="searchTenants"
          @clear="searchTenants"
        >
          <template #prefix>
            <el-icon><Search /></el-icon>
          </template>
        </el-input>
        <el-select
          v-model="statusFilter"
          class="toolbar__select"
          placeholder="全部状态"
          clearable
          @change="searchTenants"
        >
          <el-option
            v-for="item in TENANT_STATUS_OPTIONS"
            :key="item.value"
            :label="item.label"
            :value="item.value"
          />
        </el-select>
        <el-button type="primary" @click="searchTenants">查询</el-button>
        <el-button @click="resetSearch">重置</el-button>
      </div>
      <el-button type="primary" plain @click="openCreate">
        <el-icon><Plus /></el-icon>
        <span>开通租户</span>
      </el-button>
    </div>

    <el-table v-loading="loading" :data="rows" style="width: 100%">
      <el-table-column prop="code" label="企业编码" width="150">
        <template #default="{ row }">
          <span class="mono cell-strong">{{ row.code }}</span>
        </template>
      </el-table-column>
      <el-table-column prop="name" label="企业名称" min-width="180" show-overflow-tooltip />
      <el-table-column label="状态" width="92">
        <template #default="{ row }">
          <span class="status-tag" :class="`status-tag--${row.status.toLowerCase()}`">
            {{ TENANT_STATUS_LABELS[row.status] || row.status }}
          </span>
        </template>
      </el-table-column>
      <el-table-column prop="userCount" label="账号数" width="88" align="right" />
      <el-table-column prop="contactName" label="联系人" width="110">
        <template #default="{ row }">{{ row.contactName || '—' }}</template>
      </el-table-column>
      <el-table-column prop="contactEmail" label="联系邮箱" min-width="220" class-name="cell-email">
        <template #default="{ row }">{{ row.contactEmail || '—' }}</template>
      </el-table-column>
      <el-table-column label="开通时间" width="150">
        <template #default="{ row }">
          <span class="mono text-muted">{{ formatShortDateTime(row.createdAt) || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="140" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDetail(row)">详情</el-button>
          <el-button
            link
            :type="row.status === 'ACTIVE' ? 'danger' : 'success'"
            @click="toggleStatus(row)"
          >
            {{ row.status === 'ACTIVE' ? '停用' : '启用' }}
          </el-button>
        </template>
      </el-table-column>
      <template #empty>
        <div class="table-empty">{{ loading ? '加载中…' : '还没有租户，先开通一个' }}</div>
      </template>
    </el-table>

    <div class="table-footer">
      <span class="table-footer__range">{{ rangeText }}</span>
      <el-pagination
        :current-page="page.page"
        :page-size="page.size"
        :page-sizes="[10, 20, 50]"
        :total="page.total"
        layout="sizes, prev, pager, next"
        background
        size="small"
        @current-change="(value) => changePage(value, page.size)"
        @size-change="(value) => changePage(page.page, value)"
      />
    </div>

    <!-- 开通租户 -->
    <el-dialog
      v-model="createVisible"
      title="开通租户"
      width="640px"
      :close-on-click-modal="false"
    >
      <el-form ref="createFormRef" :model="createForm" :rules="createRules" label-width="96px">
        <div class="dialog-section">企业信息</div>
        <p class="dialog-hint">企业编码由系统自动生成并在开通后展示，创建后不可修改。</p>
        <el-form-item label="企业名称" prop="name">
          <el-input v-model="createForm.name" maxlength="64" placeholder="如 Acme 售后" />
        </el-form-item>
        <el-form-item label="联系人" prop="contactName">
          <el-input v-model="createForm.contactName" maxlength="32" placeholder="选填" />
        </el-form-item>
        <el-form-item label="联系邮箱" prop="contactEmail">
          <el-input v-model="createForm.contactEmail" maxlength="64" placeholder="选填" />
        </el-form-item>
        <el-form-item label="备注" prop="remark">
          <el-input
            v-model="createForm.remark"
            type="textarea"
            :rows="2"
            maxlength="255"
            show-word-limit
            placeholder="选填"
          />
        </el-form-item>

        <div class="dialog-section">首个管理员</div>
        <el-form-item label="登录名" prop="adminUsername">
          <el-input v-model="createForm.adminUsername" maxlength="32" placeholder="3-32 位" />
        </el-form-item>
        <el-form-item label="初始密码" prop="adminPassword">
          <el-input
            v-model="createForm.adminPassword"
            type="password"
            maxlength="32"
            show-password
            placeholder="8-32 位，需同时包含字母与数字"
          />
        </el-form-item>
        <el-form-item label="姓名" prop="adminDisplayName">
          <el-input v-model="createForm.adminDisplayName" maxlength="32" placeholder="用于工单与通知展示" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="createVisible = false">取消</el-button>
        <el-button type="primary" :loading="creating" @click="submitCreate">开通</el-button>
      </template>
    </el-dialog>

    <!-- 开通结果：企业编码由服务端生成，必须让操作人明确看到 -->
    <el-dialog
      v-model="successVisible"
      title="租户已开通"
      width="480px"
      :close-on-click-modal="false"
      @closed="closeCreated"
    >
      <div class="created">
        <p class="created__tip">企业编码由系统生成，请连同管理员账号一并告知租户：</p>
        <div class="created__code mono">{{ createdTenant?.code }}</div>
        <dl class="created__meta">
          <div>
            <dt>企业名称</dt>
            <dd>{{ createdTenant?.name || '—' }}</dd>
          </div>
          <div>
            <dt>管理员登录名</dt>
            <dd class="mono">{{ createdAdminUsername || '—' }}</dd>
          </div>
        </dl>
        <p class="created__hint">登录时需同时填写企业编码、管理员登录名与密码；编码创建后不可修改。</p>
      </div>
      <template #footer>
        <el-button type="primary" @click="successVisible = false">我已记录</el-button>
      </template>
    </el-dialog>

    <!-- 租户详情 -->
    <el-dialog v-model="detailVisible" title="租户详情" width="560px">
      <div v-loading="detailLoading" class="detail">
        <div class="detail__head">
          <div>
            <h3 class="detail__name">{{ detail?.name || '—' }}</h3>
            <span class="mono text-muted">{{ detail?.code }}</span>
          </div>
          <span
            v-if="detail"
            class="status-tag"
            :class="`status-tag--${detail.status.toLowerCase()}`"
          >
            {{ TENANT_STATUS_LABELS[detail.status] || detail.status }}
          </span>
        </div>
        <dl class="detail__grid">
          <div>
            <dt>账号数</dt>
            <dd>{{ detail?.userCount ?? '—' }}</dd>
          </div>
          <div>
            <dt>联系人</dt>
            <dd>{{ detail?.contactName || '—' }}</dd>
          </div>
          <div class="detail__wide">
            <dt>联系邮箱</dt>
            <dd class="detail__email">{{ detail?.contactEmail || '—' }}</dd>
          </div>
          <div>
            <dt>开通时间</dt>
            <dd class="mono">{{ formatShortDateTime(detail?.createdAt) || '—' }}</dd>
          </div>
          <div class="detail__wide">
            <dt>备注</dt>
            <dd>{{ detail?.remark || '—' }}</dd>
          </div>
        </dl>
        <p class="detail__hint">
          停用只改状态，不删除任何业务数据；停用后该租户登录返回 403，已签发 token 下一次请求返回 401。
        </p>
      </div>
      <template #footer>
        <el-button @click="detailVisible = false">关闭</el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.tenants {
  padding: 8px 20px 16px;
}

.toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 4px 0 14px;
  flex-wrap: wrap;
}

.toolbar__left {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.toolbar__keyword {
  width: 240px;
}

.toolbar__select {
  width: 132px;
}

.cell-strong {
  font-weight: 500;
  color: var(--sd-text);
}

.status-tag {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 8px;
  border-radius: 5px;
  font-size: 11px;
}

.status-tag--active {
  background: var(--sd-green-soft);
  color: var(--sd-green);
}

.status-tag--suspended {
  background: var(--sd-red-soft);
  color: var(--sd-red);
}

.dialog-section {
  margin: 4px 0 12px;
  padding-left: 10px;
  border-left: 2px solid var(--sd-teal);
  font-size: 12px;
  font-weight: 600;
  color: var(--sd-text-secondary);
  letter-spacing: 0.5px;
}

.dialog-hint {
  margin: -4px 0 14px;
  padding-left: 12px;
  font-size: 11px;
  line-height: 1.6;
  color: var(--sd-text-muted);
}

.created__tip {
  margin: 0 0 12px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--sd-text-secondary);
}

.created__code {
  padding: 14px 16px;
  border-radius: 10px;
  background: var(--sd-primary-soft);
  color: var(--sd-primary);
  font-size: 22px;
  font-weight: 600;
  letter-spacing: 1px;
  text-align: center;
  user-select: all;
}

.created__meta {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 12px 24px;
  margin: 16px 0 0;
}

.created__meta dt {
  margin-bottom: 4px;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.created__meta dd {
  margin: 0;
  font-size: 13px;
  color: var(--sd-text);
}

.created__hint {
  margin: 16px 0 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: #f7f9fc;
  font-size: 12px;
  line-height: 1.7;
  color: var(--sd-text-muted);
}

.detail__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--sd-line);
}

.detail__name {
  margin: 0 0 4px;
  font-size: 18px;
  font-weight: 600;
}

.detail__grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 14px 24px;
  margin: 16px 0 0;
}

.detail__grid dt {
  font-size: 11px;
  color: var(--sd-text-muted);
  margin-bottom: 4px;
}

.detail__grid dd {
  margin: 0;
  font-size: 13px;
  color: var(--sd-text);
}

.detail__wide {
  grid-column: 1 / -1;
}

.detail__email {
  word-break: break-all;
}

.cell-email :deep(.cell) {
  white-space: normal;
  word-break: break-all;
  line-height: 1.5;
}

.detail__hint {
  margin: 18px 0 0;
  padding: 10px 12px;
  border-radius: 8px;
  background: #f7f9fc;
  font-size: 12px;
  line-height: 1.7;
  color: var(--sd-text-muted);
}

.table-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding-top: 14px;
}

.table-footer__range {
  font-size: 12px;
  color: var(--sd-text-muted);
}

.table-empty {
  padding: 28px 0;
  color: var(--sd-text-muted);
  font-size: 12px;
}
</style>
