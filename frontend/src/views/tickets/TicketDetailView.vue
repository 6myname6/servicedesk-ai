<script setup>
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'

import StatusTag from '@/components/StatusTag.vue'
import TicketMessageDrawer from '@/components/TicketMessageDrawer.vue'
import UrgencyTag from '@/components/UrgencyTag.vue'
import {
  addTicketComment,
  assignTicket,
  cancelTicket,
  getTicketDetail,
  getTicketEvents,
  getTicketFeedback,
  listAssignableEngineers,
  submitTicketFeedback,
  transitionTicket,
  updateTicket
} from '@/api/tickets'
import { deviceApi } from '@/api/admin'
import { slaApi } from '@/api/sla'
import { suggestForTicket } from '@/api/ai'
import { TIMEOUT_CODE } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import {
  CATEGORY_LABELS,
  CATEGORY_OPTIONS,
  EVENT_LABELS,
  LEVEL_LABELS,
  ROLE_LABELS,
  STATUS_LABELS,
  TERMINAL_STATUSES,
  URGENCY_OPTIONS
} from '@/utils/dict'
import {
  formatDate,
  formatDateTime,
  formatFileSize,
  formatMinutes,
  maskPhone,
  parseDateTime
} from '@/utils/format'

/**
 * 状态操作定义：角色限制与后端开发文档 7.11 / 7.12 / 7.13 一致。
 *
 * <p>前端只负责隐藏不可用入口，最终权限与状态可达性仍由后端判定。</p>
 */
const ACTIONS = {
  dispatch: { label: '派单', target: 'ASSIGNED', type: 'primary', roles: ['SUPERVISOR', 'ADMIN'] },
  accept: { label: '接单', target: 'ACCEPTED', type: 'primary', roles: ['ENGINEER'] },
  start: { label: '开始处理', target: 'IN_PROGRESS', type: 'primary', roles: ['ENGINEER'] },
  resolve: { label: '解决', target: 'RESOLVED', type: 'success', roles: ['ENGINEER'] },
  close: {
    label: '验收通过',
    target: 'CLOSED',
    type: 'success',
    roles: ['REPORTER', 'SUPERVISOR', 'ADMIN']
  },
  reject: {
    label: '验收不通过',
    target: 'REJECTED',
    type: 'danger',
    roles: ['REPORTER', 'SUPERVISOR', 'ADMIN']
  },
  cancel: {
    label: '取消工单',
    target: 'CANCELLED',
    type: 'danger',
    roles: ['REPORTER', 'SUPERVISOR', 'ADMIN']
  }
}

/** 各状态可执行的动作，顺序即按钮顺序。 */
const STATUS_ACTIONS = {
  NEW: ['dispatch', 'cancel'],
  ASSIGNED: ['accept', 'cancel'],
  ACCEPTED: ['start', 'cancel'],
  IN_PROGRESS: ['resolve', 'cancel'],
  RESOLVED: ['close', 'reject'],
  CLOSED: [],
  REJECTED: [],
  CANCELLED: []
}

/** 取消原因预置文案，取自开发文档 7.11.1，不属于接口契约。 */
const CANCEL_REASONS = [
  '客户自行恢复，无需上门',
  '问题重复提交',
  '信息填写有误，重新建单',
  '客户取消服务',
  '其他（自定义填写）'
]

/** 内部备注可写角色。 */
const INTERNAL_ROLES = ['ENGINEER', 'SUPERVISOR', 'ADMIN']

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

/** 工单详情，加载完成前为 null。 */
const ticket = ref(null)
/** 时间线事件。 */
const events = ref([])
/** 工单评价，未评价为 null。 */
const feedback = ref(null)
/** 页面加载态。 */
const loading = ref(true)
/** 404 或加载失败时的空态文案。 */
const loadError = ref('')

/** AI 知识建议：接口 7.2 返回的建议正文与引用。 */
const aiSuggest = ref(null)
/** AI 建议加载中。 */
const aiLoading = ref(false)
/** AI 建议失败提示，用于空态与重试。 */
const aiError = ref('')
/** AI 建议处理结果：chunkId → adopted / ignored。 */
const suggestionState = reactive({})
/** 是否展开全部引用。 */
const showAllSuggestions = ref(false)

/** SLA 策略缓存，用于计算解决时钟进度条总时长。 */
const slaPolicies = ref([])
/** 策略是否已拉取，避免重复请求。 */
let policiesLoaded = false

/** 处理记录输入。 */
const draft = reactive({ content: '', internal: false })
/** 提交中的按钮状态。 */
const submitting = reactive({ comment: false, feedback: false })
/** 报修人评价表单。 */
const rating = reactive({ score: 5, comment: '' })

/** 派单弹窗。 */
const dispatchDialog = reactive({
  visible: false,
  loading: false,
  engineers: [],
  assigneeId: null,
  comment: '',
  submitting: false
})

/** 状态迁移弹窗。 */
const transitionDialog = reactive({
  visible: false,
  action: null,
  comment: '',
  submitting: false
})

/** 取消工单弹窗。 */
const cancelDialog = reactive({ visible: false, preset: '', custom: '', submitting: false })

/** 私信抽屉显隐。 */
const messageVisible = ref(false)

/**
 * 编辑工单弹窗。
 *
 * <p>报修人仅 NEW 可改，主管与管理员在工单结束前可改，与后端
 * {@code TicketAccessGuard.assertEditable} 一致；最终仍由后端判定。</p>
 */
const editDialog = reactive({
  visible: false,
  submitting: false,
  deviceLoading: false,
  devices: [],
  form: { title: '', description: '', category: '', urgency: '', deviceId: null }
})

/** 当前状态。 */
const status = computed(() => ticket.value?.status || '')

/** 是否终态。 */
const isTerminal = computed(() => TERMINAL_STATUSES.includes(status.value))

/** 是否报修人：报修人不展示 SLA 双时钟与 AI 知识建议。 */
const isReporter = computed(() => auth.role === 'REPORTER')

/** 当前分类中文名。 */
const categoryLabel = computed(
  () => CATEGORY_LABELS[ticket.value?.category] || ticket.value?.category || '—'
)

/** 客户等级中文名，缺失按普通客户展示。 */
const levelLabel = computed(() => LEVEL_LABELS[ticket.value?.customer?.level] || '普通客户')

/** 设备保修状态：由 warrantyEnd 推导，不新增后端字段。 */
const warranty = computed(() => {
  const end = parseDateTime(ticket.value?.device?.warrantyEnd)
  if (!end) {
    return { label: '未登记', warn: false }
  }
  const today = new Date()
  today.setHours(0, 0, 0, 0)
  return end < today ? { label: '已过保', warn: true } : { label: '保修中', warn: false }
})

/** 响应耗时（分钟），未响应时为 null。 */
const responseUsedMinutes = computed(() => {
  const start = parseDateTime(ticket.value?.createdAt)
  const end = parseDateTime(ticket.value?.sla?.firstResponseAt)
  if (!start || !end) {
    return null
  }
  return Math.max(0, Math.round((end.getTime() - start.getTime()) / 60000))
})

/** 响应时钟展示。 */
const responseState = computed(() => {
  const sla = ticket.value?.sla
  if (!sla) {
    return { label: '无数据', cls: '', value: '—' }
  }
  if (sla.firstResponseAt) {
    const used = responseUsedMinutes.value
    return {
      label: '已响应',
      cls: 'sla-tag--met',
      value: used === null ? '已响应' : `${used} 分钟响应`
    }
  }
  return sla.responseBreached
    ? { label: '已超时', cls: 'sla-tag--danger', value: formatMinutes(sla.responseRemainingMinutes) }
    : { label: '计时中', cls: 'sla-tag--warning', value: formatMinutes(sla.responseRemainingMinutes) }
})

/** 解决时钟总时长：按 policyId 从策略列表取，取不到时不画进度条。 */
const resolveTotalMinutes = computed(() => {
  const policyId = ticket.value?.sla?.policyId
  const policy = slaPolicies.value.find((item) => item.id === policyId)
  return policy?.resolveMinutes || null
})

/** 解决时钟已消耗比例，取不到总时长时为 null。 */
const resolvePercent = computed(() => {
  const total = resolveTotalMinutes.value
  const remaining = ticket.value?.sla?.resolveRemainingMinutes
  if (!total || remaining === null || remaining === undefined) {
    return null
  }
  return Math.min(100, Math.max(0, ((total - remaining) / total) * 100))
})

/** 当前状态 + 角色可执行的动作。 */
const availableActions = computed(() =>
  (STATUS_ACTIONS[status.value] || [])
    .map((key) => ({ key, ...ACTIONS[key] }))
    .filter((action) => action.roles.includes(auth.role))
)

/** 是否显示处理记录输入框。 */
const canComment = computed(() => !isTerminal.value)

/**
 * 是否显示私信入口。
 *
 * <p>仅本单报修人与当前接单工程师可见；主管、管理员即使能看工单也不展示，
 * 与后端「会话参与方才能读写」一致（开发文档 7.23.4）。未派单时没有对话对象，隐藏入口。</p>
 */
const canMessage = computed(() => {
  if (!ticket.value?.assignee) {
    return false
  }
  const selfId = auth.user?.id
  return selfId === ticket.value.reporter?.id || selfId === ticket.value.assignee?.id
})

/** 是否显示「内部备注」开关。 */
const canWriteInternal = computed(() => INTERNAL_ROLES.includes(auth.role))

/** 是否显示评价表单：仅报修人、已关闭且未评价。 */
const showRatingForm = computed(
  () => status.value === 'CLOSED' && auth.role === 'REPORTER' && !feedback.value
)

/** 时间线展示模型：把后端事件翻译成标题、操作人与正文。 */
const timeline = computed(() =>
  events.value.map((event) => {
    const from = event.fromStatus ? STATUS_LABELS[event.fromStatus] || event.fromStatus : ''
    const to = event.toStatus ? STATUS_LABELS[event.toStatus] || event.toStatus : ''
    let content = event.content
    if (!content && from && to) {
      content = `状态由「${from}」变更为「${to}」`
    }
    return {
      id: event.id,
      kind: event.type === 'COMMENT' ? 'comment' : 'event',
      title: EVENT_LABELS[event.type] || event.type,
      operator: event.operatorName || '系统',
      roleLabel: ROLE_LABELS[event.operatorRole] || '',
      at: event.createdAt,
      content,
      internal: event.internal
    }
  })
)

/** 当前展示的 AI 引用：默认 3 条，可展开。 */
const visibleCitations = computed(() => {
  const citations = aiSuggest.value?.citations || []
  return showAllSuggestions.value ? citations : citations.slice(0, 3)
})

/** 是否可跳转知识文章原文：知识库仅主管与管理员可见。 */
const canOpenKb = computed(() => auth.canManageAssets)

/** 返回工单列表。 */
function backToList() {
  router.push('/tickets')
}

/** 把后端返回的详情写入页面，同时刷新乐观锁版本号。 */
function applyDetail(detail) {
  ticket.value = detail
}

/** 重新拉取详情。 */
async function refreshDetail() {
  applyDetail(await getTicketDetail(route.params.id))
}

/** 重新拉取时间线。 */
async function refreshEvents() {
  events.value = (await getTicketEvents(route.params.id)) || []
}

/** 重新拉取评价。 */
async function loadFeedback() {
  try {
    feedback.value = await getTicketFeedback(route.params.id)
  } catch {
    feedback.value = null
  }
}

/** 拉取 SLA 策略，失败时静默降级为不显示进度条；报修人不展示 SLA，无需请求。 */
async function ensurePolicies() {
  if (policiesLoaded || isReporter.value) {
    return
  }
  policiesLoaded = true
  try {
    slaPolicies.value = (await slaApi.list()) || []
  } catch {
    slaPolicies.value = []
  }
}

/**
 * 拉取工单知识建议（接口 7.2）。
 *
 * <p>报修人不展示 AI 建议，不发起请求；AI 失败只影响建议卡片，不影响工单主信息。</p>
 */
async function loadSuggestions() {
  if (isReporter.value || aiLoading.value || !ticket.value) {
    return
  }
  aiLoading.value = true
  aiError.value = ''
  try {
    aiSuggest.value = await suggestForTicket(ticket.value.id)
  } catch (error) {
    aiSuggest.value = null
    aiError.value =
      error?.code === 404
        ? '工单不存在或无权访问'
        : error?.code === TIMEOUT_CODE
          ? 'AI 响应超时，模型可能正忙，请重试'
          : error?.code === 503
            ? 'AI 服务暂不可用，请稍后重试'
            : 'AI 建议加载失败，请重试'
  } finally {
    aiLoading.value = false
  }
}

/** 加载详情、时间线与评价。 */
async function loadTicket() {
  loading.value = true
  loadError.value = ''
  aiSuggest.value = null
  aiError.value = ''
  Object.keys(suggestionState).forEach((key) => delete suggestionState[key])
  try {
    const id = route.params.id
    const [detail, eventList] = await Promise.all([getTicketDetail(id), getTicketEvents(id)])
    applyDetail(detail)
    events.value = eventList || []
    feedback.value = null
    if (detail.status === 'CLOSED') {
      await loadFeedback()
    }
    ensurePolicies()
    loadSuggestions()
  } catch (error) {
    ticket.value = null
    loadError.value =
      error?.code === 404 ? '工单不存在或无权访问' : '工单加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

/** 写操作失败后的统一处理：404 转空态，409 刷新到最新版本。 */
function handleWriteError(error) {
  if (error?.code === 404) {
    ticket.value = null
    loadError.value = '工单不存在或无权访问'
    return
  }
  if (error?.code === 409) {
    dispatchDialog.visible = false
    transitionDialog.visible = false
    cancelDialog.visible = false
    editDialog.visible = false
    loadTicket()
  }
}

/** 点击操作按钮。 */
function openAction(action) {
  if (action.key === 'dispatch') {
    openDispatch()
    return
  }
  if (action.key === 'cancel') {
    openCancel()
    return
  }
  transitionDialog.action = action
  transitionDialog.comment = ''
  transitionDialog.visible = true
}

/** 打开派单弹窗，首次打开时懒加载候选人。 */
async function openDispatch() {
  dispatchDialog.assigneeId = null
  dispatchDialog.comment = ''
  dispatchDialog.visible = true
  if (dispatchDialog.engineers.length) {
    return
  }
  dispatchDialog.loading = true
  try {
    dispatchDialog.engineers = (await listAssignableEngineers()) || []
  } catch {
    dispatchDialog.engineers = []
  } finally {
    dispatchDialog.loading = false
  }
}

/** 提交派单。 */
async function submitDispatch() {
  if (!dispatchDialog.assigneeId) {
    ElMessage.warning('请选择工程师')
    return
  }
  dispatchDialog.submitting = true
  try {
    const comment = dispatchDialog.comment.trim()
    const detail = await assignTicket(ticket.value.id, {
      assigneeId: dispatchDialog.assigneeId,
      version: ticket.value.version,
      ...(comment ? { comment } : {})
    })
    applyDetail(detail)
    dispatchDialog.visible = false
    ElMessage.success('派单成功')
    await refreshEvents()
  } catch (error) {
    handleWriteError(error)
  } finally {
    dispatchDialog.submitting = false
  }
}

/** 提交状态迁移。 */
async function submitTransition() {
  const action = transitionDialog.action
  if (!action) {
    return
  }
  transitionDialog.submitting = true
  try {
    const comment = transitionDialog.comment.trim()
    const detail = await transitionTicket(ticket.value.id, {
      targetStatus: action.target,
      version: ticket.value.version,
      ...(comment ? { comment } : {})
    })
    applyDetail(detail)
    transitionDialog.visible = false
    ElMessage.success(`已${action.label}`)
    await refreshEvents()
    if (detail.status === 'CLOSED') {
      await loadFeedback()
    }
  } catch (error) {
    handleWriteError(error)
  } finally {
    transitionDialog.submitting = false
  }
}

/** 打开取消弹窗。 */
function openCancel() {
  cancelDialog.preset = ''
  cancelDialog.custom = ''
  cancelDialog.visible = true
}

/** 取消原因：预置项直接使用，自定义项取输入框。 */
const cancelReason = computed(() =>
  cancelDialog.preset === CANCEL_REASONS[CANCEL_REASONS.length - 1]
    ? cancelDialog.custom.trim()
    : cancelDialog.preset
)

/** 提交取消。 */
async function submitCancel() {
  if (!cancelReason.value) {
    ElMessage.warning('请选择或填写取消原因')
    return
  }
  cancelDialog.submitting = true
  try {
    const detail = await cancelTicket(ticket.value.id, {
      reason: cancelReason.value,
      version: ticket.value.version
    })
    applyDetail(detail)
    cancelDialog.visible = false
    ElMessage.success('工单已取消')
    await refreshEvents()
  } catch (error) {
    handleWriteError(error)
  } finally {
    cancelDialog.submitting = false
  }
}

/** 提交处理记录或内部备注。 */
async function submitComment() {
  const content = draft.content.trim()
  if (!content) {
    ElMessage.warning('请输入处理记录内容')
    return
  }
  submitting.comment = true
  try {
    await addTicketComment(ticket.value.id, { content, internal: draft.internal })
    draft.content = ''
    draft.internal = false
    ElMessage.success('处理记录已提交')
    await Promise.all([refreshDetail(), refreshEvents()])
  } catch (error) {
    handleWriteError(error)
  } finally {
    submitting.comment = false
  }
}

/** 是否显示编辑入口：工程师不可编辑；报修人仅待派单；主管与管理员在终态前可编辑。 */
const canEdit = computed(() => {
  if (!ticket.value) {
    return false
  }
  if (auth.role === 'ENGINEER' || isTerminal.value) {
    return false
  }
  if (auth.role === 'REPORTER') {
    return status.value === 'NEW'
  }
  return ['SUPERVISOR', 'ADMIN'].includes(auth.role)
})

/** 打开编辑工单弹窗。 */
function openEdit() {
  if (!ticket.value) {
    return
  }
  editDialog.form.title = ticket.value.title || ''
  editDialog.form.description = ticket.value.description || ''
  editDialog.form.category = ticket.value.category || 'OTHER'
  editDialog.form.urgency = ticket.value.urgency || 'P2'
  editDialog.form.deviceId = ticket.value.device?.id || null
  editDialog.visible = true
  loadEditDevices()
}

/** 加载该客户名下设备，供编辑时更换设备；报修人无档案查询权限，只展示当前设备。 */
async function loadEditDevices() {
  const customerId = ticket.value?.customer?.id
  const currentDevice = ticket.value?.device
  if (!customerId || !auth.canManageAssets) {
    editDialog.devices = currentDevice ? [currentDevice] : []
    return
  }
  editDialog.deviceLoading = true
  try {
    const data = await deviceApi.page({ customerId, page: 1, size: 100 })
    editDialog.devices = data?.records || []
  } catch {
    editDialog.devices = currentDevice ? [currentDevice] : []
  } finally {
    editDialog.deviceLoading = false
  }
}

/** 提交编辑；紧急度变化时后端会重算 SLA，详情随之刷新。 */
async function submitEdit() {
  const form = editDialog.form
  if (!form.title.trim()) {
    ElMessage.warning('请输入标题')
    return
  }
  if (!form.description.trim()) {
    ElMessage.warning('请输入问题描述')
    return
  }

  editDialog.submitting = true
  try {
    const payload = {
      title: form.title.trim(),
      description: form.description.trim(),
      category: form.category,
      urgency: form.urgency,
      version: ticket.value.version
    }
    if (form.deviceId) {
      payload.deviceId = form.deviceId
    }
    const detail = await updateTicket(ticket.value.id, payload)
    applyDetail(detail)
    editDialog.visible = false
    ElMessage.success('工单已更新')
    await refreshEvents()
  } catch (error) {
    handleWriteError(error)
  } finally {
    editDialog.submitting = false
  }
}

/** 提交报修人评价。 */
async function submitRating() {
  submitting.feedback = true
  try {
    const comment = rating.comment.trim()
    await submitTicketFeedback(ticket.value.id, {
      score: rating.score,
      ...(comment ? { comment } : {})
    })
    await loadFeedback()
    ElMessage.success('评价已提交，感谢反馈')
  } catch (error) {
    handleWriteError(error)
  } finally {
    submitting.feedback = false
  }
}

/**
 * 采纳或忽略一条 AI 引用。
 *
 * <p>采纳只把引用片段填入处理记录草稿，不自动提交；忽略仅在本地折叠该条。</p>
 *
 * @param {object} citation 引用
 * @param {'adopted'|'ignored'} state 处理结果
 */
function markSuggestion(citation, state) {
  suggestionState[citation.chunkId] = state
  if (state !== 'adopted') {
    ElMessage.success('已忽略该建议')
    return
  }
  const reference = `参考《${citation.title}》${citation.heading ? ` · ${citation.heading}` : ''}：${citation.snippet}`
  draft.content = draft.content.trim() ? `${draft.content.trim()}\n${reference}` : reference
  ElMessage.success('已采纳，内容已填入处理记录草稿')
}

/**
 * 打开引用对应的知识文章。
 *
 * @param {object} citation 引用
 */
function openCitation(citation) {
  if (!citation?.articleId) {
    return
  }
  router.push(`/kb/${citation.articleId}`)
}

onMounted(loadTicket)
watch(
  () => route.params.id,
  (id) => {
    if (id) {
      loadTicket()
    }
  }
)
</script>

<template>
  <div class="detail-page">
    <div v-if="loading" class="detail__state">正在加载工单…</div>

    <div v-else-if="loadError" class="detail__state">
      <p>{{ loadError }}</p>
      <el-button type="primary" plain @click="backToList">返回工单列表</el-button>
    </div>

    <div v-else-if="ticket" class="detail">
      <!-- 头部 -->
      <div class="detail__head">
        <div class="detail__head-left">
          <el-button text class="back-btn" @click="backToList">
            <el-icon><ArrowLeft /></el-icon>
            返回列表
          </el-button>
          <span class="detail__no mono">{{ ticket.ticketNo }}</span>
          <StatusTag :status="ticket.status" />
          <UrgencyTag :urgency="ticket.urgency" />
        </div>
      </div>

      <!-- 标题与操作区 -->
      <section class="sd-card head-card">
        <div class="head-card__main">
          <h1>{{ ticket.title }}</h1>
          <div class="head-card__meta">
            <span><el-icon><User /></el-icon>{{ ticket.customer?.name || '—' }}</span>
            <span><el-icon><Monitor /></el-icon>{{ ticket.device?.model || '未关联设备' }}</span>
            <span><el-icon><Clock /></el-icon>创建于 {{ formatDateTime(ticket.createdAt) }}</span>
            <span><el-icon><CollectionTag /></el-icon>{{ categoryLabel }}</span>
          </div>
        </div>

        <div class="head-card__actions">
          <el-button v-if="canMessage" plain @click="messageVisible = true">
            <el-icon><ChatDotRound /></el-icon>
            <span>私信</span>
          </el-button>
          <el-button v-if="canEdit" plain @click="openEdit">编辑</el-button>
          <el-button
            v-for="action in availableActions"
            :key="action.key"
            :type="action.type"
            :plain="action.type !== 'primary'"
            size="default"
            @click="openAction(action)"
          >
            {{ action.label }}
          </el-button>
          <span
            v-if="availableActions.length === 0 && !showRatingForm && !canEdit && !canMessage"
            class="head-card__no-action"
          >
            当前状态无可用操作
          </span>
        </div>
      </section>

      <div class="sd-grid-main">
        <!-- 左栏 -->
        <div class="detail__col">
          <section class="sd-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">问题描述</h2>
              <span class="sd-card__tip">{{ categoryLabel }}</span>
            </header>
            <p class="desc">{{ ticket.description }}</p>

            <div v-if="ticket.attachments?.length" class="attachments">
              <span class="attachments__label">附件</span>
              <a
                v-for="file in ticket.attachments"
                :key="file.id"
                class="attachment"
                :href="file.fileUrl"
                target="_blank"
                rel="noopener noreferrer"
              >
                <el-icon><Paperclip /></el-icon>
                <span class="attachment__name">{{ file.fileName }}</span>
                <em class="attachment__size">{{ formatFileSize(file.fileSize) }}</em>
              </a>
            </div>
          </section>

          <section class="sd-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">处理时间线</h2>
              <span class="sd-card__tip">{{ timeline.length }} 条记录</span>
            </header>

            <p v-if="timeline.length === 0" class="text-muted">暂无处理记录</p>

            <ol v-else class="timeline">
              <li v-for="item in timeline" :key="item.id" class="timeline__item">
                <span
                  class="timeline__dot"
                  :class="{
                    'timeline__dot--comment': item.kind === 'comment',
                    'timeline__dot--internal': item.internal
                  }"
                ></span>
                <div class="timeline__body">
                  <div class="timeline__head">
                    <strong>{{ item.title }}</strong>
                    <span class="timeline__operator">
                      {{ item.operator }}<template v-if="item.roleLabel"> · {{ item.roleLabel }}</template>
                    </span>
                    <span v-if="item.internal" class="timeline__internal">内部</span>
                    <span class="timeline__time mono">{{ formatDateTime(item.at) }}</span>
                  </div>
                  <p v-if="item.content" class="timeline__content">{{ item.content }}</p>
                </div>
              </li>
            </ol>

            <div v-if="canComment" class="composer">
              <el-input
                v-model="draft.content"
                type="textarea"
                :rows="3"
                maxlength="2000"
                show-word-limit
                placeholder="填写处理记录，客户可在工单里看到；勾选「内部备注」后仅内部人员可见"
              />
              <div class="composer__footer">
                <el-checkbox v-if="canWriteInternal" v-model="draft.internal">内部备注</el-checkbox>
                <span v-else class="text-muted">报修人只能提交对客记录</span>
                <div class="composer__actions">
                  <el-button type="primary" :loading="submitting.comment" @click="submitComment">
                    提交记录
                  </el-button>
                </div>
              </div>
            </div>
          </section>
        </div>

        <!-- 右栏 -->
        <aside class="detail__side">
          <section class="sd-card side-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">客户与设备</h2>
            </header>

            <div class="entity">
              <div class="entity__head">
                <span class="entity__name">{{ ticket.customer?.name || '—' }}</span>
                <span class="entity__tag">{{ levelLabel }}</span>
              </div>
              <dl class="entity__pairs">
                <div><dt>联系人</dt><dd>{{ ticket.customer?.contact || '—' }}</dd></div>
                <div><dt>联系电话</dt><dd class="mono">{{ maskPhone(ticket.customer?.phone) }}</dd></div>
              </dl>
            </div>

            <div v-if="ticket.device" class="entity entity--device">
              <div class="entity__head">
                <span class="entity__name">{{ ticket.device.model || '未登记型号' }}</span>
                <span class="entity__tag" :class="{ 'entity__tag--warn': warranty.warn }">
                  {{ warranty.label }}
                </span>
              </div>
              <dl class="entity__pairs">
                <div><dt>序列号</dt><dd class="mono">{{ ticket.device.serialNo || '—' }}</dd></div>
                <div><dt>采购日期</dt><dd>{{ formatDate(ticket.device.purchaseDate) }}</dd></div>
                <div><dt>保修到期</dt><dd>{{ formatDate(ticket.device.warrantyEnd) }}</dd></div>
              </dl>
            </div>
            <div v-else class="entity entity--device">
              <div class="entity__head">
                <span class="entity__name">未关联设备</span>
              </div>
            </div>

            <div class="entity__assignee">
              <span class="entity__assignee-label">当前处理人</span>
              <div v-if="ticket.assignee" class="entity__assignee-main">
                <span class="sd-avatar-xs">{{ ticket.assignee.displayName.slice(0, 1) }}</span>
                <span>
                  <strong>{{ ticket.assignee.displayName }}</strong>
                  <em>{{ ticket.team?.name || '未归属团队' }}</em>
                </span>
              </div>
              <p v-else class="text-muted">未派单</p>
            </div>
          </section>

          <section v-if="!isReporter" class="sd-card side-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">SLA 双时钟</h2>
            </header>

            <template v-if="ticket.sla">
              <div class="sla-block">
                <div class="sla-block__head">
                  <span>响应时钟</span>
                  <span class="sla-tag" :class="responseState.cls">{{ responseState.label }}</span>
                </div>
                <p class="sla-block__value">{{ responseState.value }}</p>
                <p class="sla-block__meta">
                  截止 {{ formatDateTime(ticket.sla.responseDeadline) }}
                </p>
              </div>

              <div
                class="sla-block"
                :class="{
                  'sla-block--danger':
                    !isTerminal && ticket.sla.resolveRemainingMinutes !== null &&
                    ticket.sla.resolveRemainingMinutes <= 30
                }"
              >
                <div class="sla-block__head">
                  <span>解决时钟</span>
                  <span
                    class="sla-tag"
                    :class="isTerminal ? 'sla-tag--met' : 'sla-tag--warning'"
                  >
                    {{ isTerminal ? '已停止' : ticket.sla.resolveBreached ? '已超时' : '计时中' }}
                  </span>
                </div>
                <p class="sla-block__value">
                  {{
                    isTerminal
                      ? STATUS_LABELS[ticket.status] || ticket.status
                      : formatMinutes(ticket.sla.resolveRemainingMinutes)
                  }}
                </p>
                <el-progress
                  v-if="!isTerminal && resolvePercent !== null"
                  :percentage="resolvePercent"
                  :show-text="false"
                  :stroke-width="6"
                  :color="resolvePercent > 80 ? '#dc2626' : resolvePercent > 60 ? '#d97706' : '#2f6bff'"
                />
                <p class="sla-block__meta">
                  截止 {{ formatDateTime(ticket.sla.resolveDeadline) }}
                </p>
              </div>
            </template>
            <p v-else class="text-muted">该工单暂无 SLA 数据</p>
          </section>

          <section v-if="!isReporter && ticket.ai" class="sd-card side-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">AI 识别结果</h2>
              <span class="ai-badge">建单时生成</span>
            </header>

            <p class="ai-answer">{{ ticket.ai.summary || '模型未返回摘要' }}</p>

            <dl class="ai-meta">
              <div>
                <dt>分类</dt>
                <dd>{{ CATEGORY_LABELS[ticket.ai.category] || ticket.ai.category || '—' }}</dd>
              </div>
              <div>
                <dt>紧急度</dt>
                <dd>{{ ticket.ai.urgency || '—' }}</dd>
              </div>
              <div v-if="ticket.ai.confidence !== null && ticket.ai.confidence !== undefined">
                <dt>置信度</dt>
                <dd>{{ (ticket.ai.confidence * 100).toFixed(0) }}%</dd>
              </div>
            </dl>

            <p v-if="ticket.ai.needReview" class="ai-tip">
              <el-icon><WarningFilled /></el-icon>
              置信度偏低，建议人工复核分类与紧急度
            </p>
          </section>

          <section v-if="!isReporter" class="sd-card side-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">AI 知识建议</h2>
              <div class="ai-head">
                <span class="ai-badge"><el-icon><MagicStick /></el-icon>知识库</span>
                <el-button text size="small" :loading="aiLoading" @click="loadSuggestions">
                  重新生成
                </el-button>
              </div>
            </header>

            <p v-if="aiLoading && !aiSuggest" class="ai-tip">正在检索知识库…</p>

            <template v-else-if="aiSuggest">
              <p v-if="aiSuggest.noAnswer" class="ai-tip">
                <el-icon><InfoFilled /></el-icon>
                知识库暂无匹配内容，建议补充知识文章后重试。
              </p>

              <template v-else>
                <p class="ai-answer">{{ aiSuggest.answer }}</p>

                <ul class="suggestions">
                  <li
                    v-for="item in visibleCitations"
                    :key="item.chunkId"
                    class="suggestion"
                    :class="{ 'suggestion--adopted': suggestionState[item.chunkId] === 'adopted' }"
                  >
                    <div class="suggestion__head">
                      <strong class="suggestion__title">{{ item.title }}</strong>
                      <span class="suggestion__score mono">{{ ((item.score || 0) * 100).toFixed(0) }}%</span>
                    </div>
                    <p class="suggestion__snippet">{{ item.snippet }}</p>
                    <p class="suggestion__source">
                      <el-icon><Link /></el-icon>{{ item.heading || '全文' }}
                    </p>

                    <div v-if="suggestionState[item.chunkId]" class="suggestion__result">
                      {{ suggestionState[item.chunkId] === 'adopted' ? '已采纳' : '已忽略' }}
                    </div>
                    <div v-else class="suggestion__actions">
                      <el-button size="small" type="primary" plain @click="markSuggestion(item, 'adopted')">
                        采纳
                      </el-button>
                      <el-button size="small" plain @click="markSuggestion(item, 'ignored')">忽略</el-button>
                      <el-button
                        v-if="canOpenKb && item.articleId"
                        size="small"
                        text
                        type="primary"
                        @click="openCitation(item)"
                      >
                        查看原文
                      </el-button>
                    </div>
                  </li>
                </ul>

                <el-button
                  v-if="!showAllSuggestions && (aiSuggest.citations?.length || 0) > 3"
                  text
                  class="suggestions__more"
                  @click="showAllSuggestions = true"
                >
                  展开其余 {{ aiSuggest.citations.length - 3 }} 条
                </el-button>
              </template>
            </template>

            <div v-else class="ai-empty">
              <p>{{ aiError || '尚未生成建议' }}</p>
              <el-button size="small" @click="loadSuggestions">
                {{ aiError ? '重试' : '生成建议' }}
              </el-button>
            </div>
          </section>

          <section v-if="status === 'CLOSED'" class="sd-card side-card">
            <header class="sd-card__header">
              <h2 class="sd-card__title">报修人评价</h2>
            </header>

            <div v-if="feedback" class="rating-result">
              <el-rate :model-value="feedback.score" disabled />
              <p v-if="feedback.comment">{{ feedback.comment }}</p>
              <span class="text-muted">{{ formatDateTime(feedback.createdAt) }}</span>
            </div>

            <div v-else-if="showRatingForm" class="rating-form">
              <el-rate v-model="rating.score" />
              <el-input
                v-model="rating.comment"
                type="textarea"
                :rows="2"
                maxlength="500"
                show-word-limit
                placeholder="服务是否及时？问题是否彻底解决？（选填）"
              />
              <el-button
                type="primary"
                class="rating-form__submit"
                :loading="submitting.feedback"
                @click="submitRating"
              >
                提交评价
              </el-button>
            </div>

            <p v-else class="text-muted">报修人尚未评价</p>
          </section>
        </aside>
      </div>
    </div>

    <!-- 派单弹窗 -->
    <el-dialog v-model="dispatchDialog.visible" title="派单" width="460px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="工程师" required>
          <el-select
            v-model="dispatchDialog.assigneeId"
            filterable
            :loading="dispatchDialog.loading"
            placeholder="选择本团队工程师"
            style="width: 100%"
          >
            <el-option
              v-for="engineer in dispatchDialog.engineers"
              :key="engineer.id"
              :label="`${engineer.displayName}（${engineer.teamName}）`"
              :value="engineer.id"
            />
          </el-select>
          <p v-if="!dispatchDialog.loading && dispatchDialog.engineers.length === 0" class="dialog-hint">
            当前没有可派单的工程师，请先在用户管理中为团队分配工程师
          </p>
        </el-form-item>
        <el-form-item label="备注（选填）">
          <el-input
            v-model="dispatchDialog.comment"
            type="textarea"
            :rows="2"
            maxlength="255"
            show-word-limit
            placeholder="说明为什么派给该工程师"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dispatchDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="dispatchDialog.submitting" @click="submitDispatch">
          确认派单
        </el-button>
      </template>
    </el-dialog>

    <!-- 状态迁移弹窗 -->
    <el-dialog
      v-model="transitionDialog.visible"
      :title="transitionDialog.action?.label || '状态流转'"
      width="460px"
      :close-on-click-modal="false"
    >
      <p class="dialog-hint">
        当前状态「{{ STATUS_LABELS[status] || status }}」→「{{
          STATUS_LABELS[transitionDialog.action?.target] || transitionDialog.action?.target
        }}」，确认执行「{{ transitionDialog.action?.label }}」吗？
      </p>
      <el-input
        v-model="transitionDialog.comment"
        type="textarea"
        :rows="2"
        maxlength="500"
        show-word-limit
        placeholder="备注（选填），会写入时间线"
      />
      <template #footer>
        <el-button @click="transitionDialog.visible = false">取消</el-button>
        <el-button
          type="primary"
          :loading="transitionDialog.submitting"
          @click="submitTransition"
        >
          确认执行
        </el-button>
      </template>
    </el-dialog>

    <!-- 取消工单弹窗 -->
    <el-dialog v-model="cancelDialog.visible" title="取消工单" width="480px" :close-on-click-modal="false">
      <p class="dialog-hint">取消后工单进入终态，不能恢复；如需继续处理请新建工单。</p>
      <el-radio-group v-model="cancelDialog.preset" class="cancel-reasons">
        <el-radio v-for="reason in CANCEL_REASONS" :key="reason" :value="reason">
          {{ reason }}
        </el-radio>
      </el-radio-group>
      <el-input
        v-if="cancelDialog.preset === CANCEL_REASONS[CANCEL_REASONS.length - 1]"
        v-model="cancelDialog.custom"
        type="textarea"
        :rows="2"
        maxlength="255"
        show-word-limit
        placeholder="请填写取消原因"
      />
      <template #footer>
        <el-button @click="cancelDialog.visible = false">返回</el-button>
        <el-button type="danger" :loading="cancelDialog.submitting" @click="submitCancel">
          确认取消
        </el-button>
      </template>
    </el-dialog>

    <!-- 编辑工单弹窗 -->
    <el-dialog v-model="editDialog.visible" title="编辑工单" width="560px" :close-on-click-modal="false">
      <el-form label-position="top">
        <el-form-item label="标题" required>
          <el-input v-model="editDialog.form.title" maxlength="128" show-word-limit />
        </el-form-item>
        <el-form-item label="问题描述" required>
          <el-input
            v-model="editDialog.form.description"
            type="textarea"
            :rows="4"
            maxlength="5000"
            show-word-limit
          />
        </el-form-item>
        <el-form-item label="故障分类">
          <el-radio-group v-model="editDialog.form.category">
            <el-radio-button
              v-for="item in CATEGORY_OPTIONS"
              :key="item.value"
              :value="item.value"
            >
              {{ item.label }}
            </el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="紧急度">
          <el-radio-group v-model="editDialog.form.urgency">
            <el-radio-button
              v-for="item in URGENCY_OPTIONS"
              :key="item.value"
              :value="item.value"
            >
              {{ item.label }}
            </el-radio-button>
          </el-radio-group>
          <p class="dialog-hint dialog-hint--inline">紧急度变化会按新策略重算 SLA 截止时间。</p>
        </el-form-item>
        <el-form-item label="设备">
          <el-select
            v-model="editDialog.form.deviceId"
            clearable
            filterable
            :loading="editDialog.deviceLoading"
            :disabled="!auth.canManageAssets"
            placeholder="选择该客户名下的设备"
            style="width: 100%"
          >
            <el-option
              v-for="item in editDialog.devices"
              :key="item.id"
              :label="`${item.model || '未登记型号'} / ${item.serialNo}`"
              :value="item.id"
            />
          </el-select>
          <p v-if="!auth.canManageAssets" class="dialog-hint dialog-hint--inline">
            报修人无设备档案查询权限，设备保持原值。
          </p>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="editDialog.visible = false">取消</el-button>
        <el-button type="primary" :loading="editDialog.submitting" @click="submitEdit">
          保存
        </el-button>
      </template>
    </el-dialog>

    <!-- 工单私信抽屉：仅本单报修人与当前接单工程师可打开 -->
    <TicketMessageDrawer v-model="messageVisible" :ticket="ticket" />
  </div>
</template>

<style scoped>
.detail {
  display: flex;
  flex-direction: column;
  gap: 14px;
}

/* 头部 */
.detail__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  flex-wrap: wrap;
}

.detail__head-left,
.detail__head-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.back-btn {
  padding-left: 0;
  color: var(--sd-text-secondary);
}

.detail__no {
  font-size: 12px;
  color: var(--sd-text-secondary);
}

.detail__preview-tip {
  font-size: 11px;
  color: var(--sd-text-muted);
}

.detail__preview {
  width: 118px;
}

/* 标题卡 */
.head-card {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 24px;
}

.head-card__main {
  min-width: 0;
}

.head-card__main h1 {
  margin: 0;
  font-size: 18px;
  line-height: 1.5;
  font-weight: 600;
}

.head-card__meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 18px;
  margin-top: 8px;
  font-size: 12px;
  color: var(--sd-text-muted);
}

.head-card__meta span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.head-card__actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  flex-shrink: 0;
}

.head-card__no-action {
  font-size: 12px;
  color: var(--sd-text-muted);
}

/* 左右栏 */
.detail__col,
.detail__side {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

/* 描述 */
.desc {
  margin: 0;
  font-size: 13px;
  line-height: 1.9;
  color: var(--sd-text-secondary);
  white-space: pre-wrap;
}

.attachments {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
  margin-top: 16px;
  padding-top: 14px;
  border-top: 1px dashed var(--sd-line);
}

.attachments__label {
  font-size: 12px;
  color: var(--sd-text-muted);
}

.attachment {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 10px;
  border-radius: 7px;
  background: #f7f9fc;
  border: 1px solid var(--sd-line);
  font-size: 12px;
  color: var(--sd-text-secondary);
}

.attachment:hover {
  border-color: var(--sd-primary);
  color: var(--sd-primary);
}

.attachment__size {
  font-style: normal;
  font-size: 10px;
  color: var(--sd-text-muted);
}

/* 时间线 */
.timeline {
  list-style: none;
  margin: 0;
  padding: 4px 0 0 4px;
}

.timeline__item {
  position: relative;
  padding: 0 0 18px 22px;
  border-left: 1px solid #e8edf5;
}

.timeline__item:last-child {
  border-left-color: transparent;
  padding-bottom: 4px;
}

.timeline__dot {
  position: absolute;
  left: -4px;
  top: 5px;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--sd-primary);
  box-shadow: 0 0 0 3px #eef3ff;
}

.timeline__dot--comment {
  background: #14b8a6;
  box-shadow: 0 0 0 3px #e7f8f5;
}

.timeline__dot--internal {
  background: var(--sd-orange);
  box-shadow: 0 0 0 3px var(--sd-orange-soft);
}

.timeline__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.timeline__head strong {
  font-size: 13px;
  font-weight: 600;
}

.timeline__operator {
  color: var(--sd-text-muted);
}

.timeline__internal {
  padding: 0 6px;
  height: 17px;
  line-height: 17px;
  border-radius: 4px;
  background: var(--sd-orange-soft);
  color: #b45309;
  font-size: 10px;
}

.timeline__time {
  margin-left: auto;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.timeline__content {
  margin: 5px 0 0;
  font-size: 12px;
  line-height: 1.8;
  color: var(--sd-text-secondary);
  white-space: pre-wrap;
}

/* 处理记录 */
.composer {
  margin-top: 10px;
  padding-top: 16px;
  border-top: 1px solid #f0f3f8;
}

.composer__footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 10px;
}

/* 右栏卡片 */
.side-card {
  padding: 18px 20px;
}

.entity {
  padding: 12px 14px;
  border-radius: 10px;
  background: #f9fbfe;
  border: 1px solid #eef2f8;
}

.entity--device {
  margin-top: 10px;
}

.entity__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.entity__name {
  font-size: 13px;
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.entity__tag {
  flex-shrink: 0;
  padding: 0 7px;
  height: 18px;
  line-height: 18px;
  border-radius: 4px;
  background: #eaf0ff;
  color: var(--sd-primary);
  font-size: 10px;
}

.entity__tag--warn {
  background: var(--sd-orange-soft);
  color: #b45309;
}

.entity__pairs {
  margin: 8px 0 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.entity__pairs div {
  display: flex;
  gap: 8px;
  font-size: 12px;
}

.entity__pairs dt {
  width: 58px;
  flex-shrink: 0;
  color: var(--sd-text-muted);
}

.entity__pairs dd {
  margin: 0;
  color: var(--sd-text-secondary);
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

.entity__assignee {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px dashed var(--sd-line);
}

.entity__assignee-label {
  font-size: 11px;
  color: var(--sd-text-muted);
}

.entity__assignee-main {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
}

.sd-avatar-xs {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
  font-size: 12px;
  font-weight: 600;
}

.entity__assignee-main span:last-child {
  display: flex;
  flex-direction: column;
  line-height: 1.35;
}

.entity__assignee-main strong {
  font-size: 13px;
  font-weight: 600;
}

.entity__assignee-main em {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-text-muted);
}

/* SLA */
.sla-block {
  padding: 12px 14px;
  border-radius: 10px;
  border: 1px solid #eef2f8;
  background: #fbfcfe;
}

.sla-block + .sla-block {
  margin-top: 10px;
}

.sla-block--danger {
  background: #fffafa;
  border-color: #f7dede;
}

.sla-block__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--sd-text-secondary);
}

.sla-tag {
  padding: 0 7px;
  height: 18px;
  line-height: 18px;
  border-radius: 4px;
  font-size: 10px;
  background: #eef1f6;
  color: #6b7a90;
}

.sla-tag--met {
  background: var(--sd-green-soft);
  color: var(--sd-green);
}

.sla-tag--warning {
  background: var(--sd-orange-soft);
  color: #b45309;
}

.sla-block__value {
  margin: 6px 0 4px;
  font-size: 18px;
  font-weight: 600;
  letter-spacing: 0.4px;
}

.sla-block--danger .sla-block__value {
  color: var(--sd-red);
}

.sla-block__meta {
  margin: 6px 0 0;
  font-size: 11px;
  color: var(--sd-text-muted);
}

/* AI 建议 */
.ai-badge {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 0 7px;
  height: 20px;
  border-radius: 999px;
  background: var(--sd-purple-soft);
  color: var(--sd-purple);
  font-size: 10px;
}

.suggestions {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.suggestion {
  padding: 11px 12px;
  border-radius: 10px;
  border: 1px solid #eef2f8;
  background: #fbfcfe;
  transition: border-color 0.16s ease, background 0.16s ease;
}

.suggestion--adopted {
  border-color: #bbf0e4;
  background: #f7fdfb;
}

.suggestion__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.suggestion__title {
  font-size: 12px;
  font-weight: 600;
  line-height: 1.5;
}

.suggestion__score {
  flex-shrink: 0;
  font-size: 11px;
  color: var(--sd-green);
  background: var(--sd-green-soft);
  padding: 0 5px;
  border-radius: 4px;
}

.suggestion__snippet {
  margin: 6px 0 0;
  font-size: 11px;
  line-height: 1.7;
  color: var(--sd-text-secondary);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.suggestion__source {
  margin: 7px 0 0;
  display: flex;
  align-items: center;
  gap: 4px;
  font-size: 10px;
  color: var(--sd-text-muted);
}

.suggestion__actions {
  display: flex;
  gap: 6px;
  margin-top: 9px;
}

.suggestion__result {
  margin-top: 9px;
  font-size: 11px;
  color: var(--sd-green);
}

.suggestions__more {
  margin-top: 8px;
  font-size: 12px;
}

/* 评价 */
.rating-result p {
  margin: 8px 0 4px;
  font-size: 12px;
  color: var(--sd-text-secondary);
}

.rating-form {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.rating-form__submit {
  align-self: flex-end;
}

/* 加载与空态 */
.detail-page {
  min-height: 320px;
}

.detail__state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 80px 0;
  color: var(--sd-text-muted);
  font-size: 13px;
}

/* SLA 已超时标签 */
.sla-tag--danger {
  background: #fef2f2;
  color: #dc2626;
}

/* AI 卡片 */
.ai-head {
  display: flex;
  align-items: center;
  gap: 8px;
}

.ai-tip {
  display: flex;
  align-items: center;
  gap: 6px;
  margin: 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--sd-text-muted);
}

.ai-answer {
  margin: 0 0 12px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--sd-purple-soft);
  font-size: 12px;
  line-height: 1.8;
  color: var(--sd-text);
  white-space: pre-wrap;
}

.ai-empty {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 10px;
  font-size: 12px;
  color: var(--sd-text-muted);
}

.ai-empty p {
  margin: 0;
}

.ai-meta {
  margin: 0 0 10px;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.ai-meta > div {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
}

.ai-meta dt {
  font-size: 12px;
  color: var(--sd-text-muted);
}

.ai-meta dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--sd-text);
}

/* 弹窗提示 */
.dialog-hint {
  margin: 0 0 12px;
  font-size: 12px;
  line-height: 1.7;
  color: var(--sd-text-secondary);
}

.dialog-hint--inline {
  margin: 6px 0 0;
  font-size: 11px;
  color: var(--sd-text-muted);
}

/* 取消原因 */
.cancel-reasons {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
  margin-bottom: 12px;
}
</style>
