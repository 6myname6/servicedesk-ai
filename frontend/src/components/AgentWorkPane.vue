<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'

import { agentChat, agentConfirm, getAgentRun } from '@/api/ai'
import { TIMEOUT_CODE } from '@/api/http'
import AgentPendingActionCard from '@/components/AgentPendingActionCard.vue'
import RobotAvatar from '@/components/RobotAvatar.vue'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime, formatShortDateTime } from '@/utils/format'

/**
 * 抽屉「工作」页签主体（接口文档 7.4 / 7.5 / 7.6）。
 *
 * <p>承载有界 ReAct 运行的提交、待确认卡片的确认 / 取消、失败重试与运行轨迹回放。
 * 展现形式与对话页签一致：每次提问追加一轮用户目标与助手回复气泡，保留历史轮次，
 * 不因新提问清空已有内容；引用、轨迹与重试跟随对应助手消息。
 * 关键约束：</p>
 * <ul>
 *   <li>发送中禁止重复提交；写操作确认与取消执行期间按钮禁用；</li>
 *   <li>超过 5 秒未返回时展示阶段性提示，失败展示可读原因与「重试」入口；</li>
 *   <li>按当前登录用户持久化工作轮次（运行 ID、目标、待确认动作与令牌），
 *       抽屉重新打开时恢复并用 7.6 刷新进行中与待确认的运行；</li>
 *   <li>关闭抽屉不中止进行中的请求：本组件常驻挂载，请求完成后照常回填并落盘。</li>
 * </ul>
 */
const props = defineProps({
  /** 抽屉是否打开；打开时恢复并刷新未结束的运行 */
  visible: {
    type: Boolean,
    default: false
  }
})

/** 目标长度上限，与接口 7.4 的 message 校验一致。 */
const MAX_GOAL_LENGTH = 2000

/** 阶段性提示阈值（毫秒）：超过 5 秒未返回时提示仍在分析并调用工具。 */
const STAGE_HINT_DELAY = 5000

/** 确认凭证有效期（毫秒），与后端 ai.agent.confirm-ttl=5m 对齐。 */
const CONFIRM_TTL = 5 * 60 * 1000

/** 最近工作轮次的本地存储键前缀，按用户 ID 隔离，避免不同账号串档。 */
const STORAGE_PREFIX = 'sd_agent_work_last_'

/** 最多保留并持久化的轮次数，避免本地存储无限增长。 */
const MAX_PERSISTED_TURNS = 30

/** 工作模式示例目标，仅在无内容时展示。 */
const EXAMPLES = ['查一下 SN-2024-001 过保没', 'P1 工单的响应时限是多少？', '帮我给设备报修的客户建一张工单']

/** 首次打开时的欢迎语，与对话页签保持同一气泡样式。 */
const WELCOME =
  '你好，我是工作模式坐席。直接告诉我目标，我会自动选择只读工具查询设备、工单与知识库；建单、派单、升级等写操作会先请你确认后再执行。'

/** 步骤状态中文名。 */
const STEP_STATUS_LABELS = {
  OK: '成功',
  FAILED: '失败',
  BLOCKED: '已拦截'
}

/** 登录态 store，用于按当前用户隔离本地工作轮次存档。 */
const authStore = useAuthStore()

/** 当前用户的工作轮次存储键。 */
const storageKey = computed(() => `${STORAGE_PREFIX}${authStore.user?.id ?? 'anon'}`)

/** 输入框内容。 */
const draft = ref('')

/** 提交中，禁止重复发送。 */
const sending = ref(false)

/** 阶段性提示定时器。 */
let stageHintTimer = null

/** 主体滚动容器。 */
const bodyRef = ref(null)

/** 输入框组件引用，用于重新发起时聚焦。 */
const inputRef = ref(null)

/** 工作轮次自增序号，用于生成稳定的渲染 key。 */
let turnSeq = 0

/** 工作模式的提问轮次列表，每轮包含一条用户目标与一条助手回复。 */
const turns = ref([])

/** 是否有任一待确认卡片正在确认或取消，执行期间禁止发起新提问。 */
const confirmingAny = computed(() => turns.value.some((turn) => Boolean(turn.confirming)))

/** 当前是否有进行中或已展示的内容（用于隐藏空态引导）。 */
const hasActivity = computed(() => sending.value || turns.value.length > 0)

/**
 * 构造一轮工作提问的初始状态。
 *
 * @param {string} goal 目标原文
 * @param {object} [init] 恢复归档时覆盖的字段
 * @returns {object} 响应式轮次对象
 */
function createTurn(goal, init = {}) {
  turnSeq += 1
  return reactive({
    key: `turn-${turnSeq}`,
    runId: null,
    goal: goal || '',
    at: '',
    sending: false,
    showStageHint: false,
    requestError: '',
    status: '',
    answer: '',
    citations: [],
    citesOpen: false,
    pendingAction: null,
    confirmToken: '',
    receivedAt: 0,
    expired: false,
    confirming: '',
    pendingMessage: '',
    steps: [],
    stepsLoaded: false,
    stepsOpen: false,
    stepsLoading: false,
    stepsError: '',
    ...init
  })
}

/** 清空阶段性提示定时器。 */
function clearStageHintTimer() {
  if (stageHintTimer) {
    clearTimeout(stageHintTimer)
    stageHintTimer = null
  }
}

/** 启动阶段性提示计时：超过 5 秒仍在提交时给当前轮次展示提示。 */
function startStageHintTimer() {
  clearStageHintTimer()
  stageHintTimer = setTimeout(() => {
    if (!sending.value) {
      return
    }
    const active = turns.value.find((turn) => turn.sending)
    if (active) {
      active.showStageHint = true
    }
  }, STAGE_HINT_DELAY)
}

/** 滚动主体容器到底部。 */
async function scrollToBottom() {
  await nextTick()
  const el = bodyRef.value
  if (el) {
    el.scrollTop = el.scrollHeight
  }
}

/**
 * 判断确认凭证是否已超过本地有效期。
 *
 * @param {number} issuedAt 凭证签发时间戳（毫秒）
 * @returns {boolean} true 表示已过期或缺少签发时间
 */
function isTokenExpired(issuedAt) {
  return !issuedAt || Date.now() - issuedAt > CONFIRM_TTL
}

/**
 * 把请求错误转为可直接展示的中文提示。
 *
 * @param {Error & {code?: number}} error 请求异常
 * @returns {string} 可读提示
 */
function describeError(error) {
  if (error?.message) {
    return error.message
  }
  if (error?.code === TIMEOUT_CODE) {
    return 'AI 响应超时，请点击重试。'
  }
  if (error?.code === 503) {
    return 'AI 服务暂不可用，请稍后重试。'
  }
  return '处理失败，请稍后重试。'
}

/**
 * 步骤状态中文名。
 *
 * @param {string} value 步骤状态 OK / FAILED / BLOCKED
 * @returns {string} 中文名
 */
function stepStatusLabel(value) {
  return STEP_STATUS_LABELS[value] || value || '-'
}

/**
 * 格式化步骤入参对象为紧凑 JSON 文本。
 *
 * @param {object} value 入参对象
 * @returns {string} JSON 文本
 */
function formatJson(value) {
  try {
    return JSON.stringify(value)
  } catch {
    return String(value)
  }
}

/**
 * 把当前工作轮次写入本地存储，供抽屉重新打开时恢复。
 *
 * <p>只保存已拿到运行 ID 的轮次，最多保留最近 {@link MAX_PERSISTED_TURNS} 轮。</p>
 */
function persistTurns() {
  const snapshot = turns.value
    .filter((turn) => turn.runId)
    .slice(-MAX_PERSISTED_TURNS)
    .map((turn) => ({
      runId: turn.runId,
      goal: turn.goal,
      at: turn.at,
      status: turn.status,
      answer: turn.answer,
      citations: turn.citations,
      pendingAction: turn.pendingAction,
      confirmToken: turn.confirmToken,
      receivedAt: turn.receivedAt
    }))
  try {
    if (snapshot.length) {
      localStorage.setItem(storageKey.value, JSON.stringify({ turns: snapshot }))
    } else {
      localStorage.removeItem(storageKey.value)
    }
  } catch {
    // 本地存储不可用（隐私模式或配额满）不影响本次页面内使用
  }
}

/**
 * 清空某轮运行结果，保留目标，用于原地重试。
 *
 * @param {object} turn 工作轮次
 */
function resetTurnResult(turn) {
  turn.runId = null
  turn.requestError = ''
  turn.status = ''
  turn.answer = ''
  turn.citations = []
  turn.citesOpen = false
  turn.pendingAction = null
  turn.confirmToken = ''
  turn.receivedAt = 0
  turn.expired = false
  turn.confirming = ''
  turn.pendingMessage = ''
  turn.steps = []
  turn.stepsLoaded = false
  turn.stepsOpen = false
  turn.stepsLoading = false
  turn.stepsError = ''
}

/**
 * 从本地存储恢复当前用户的工作轮次。
 *
 * <p>兼容旧版单次运行存档；待确认动作的凭证按本地签发时间判断是否过期，
 * 过期时仍保留动作摘要用于展示，由卡片提供「重新发起」入口。</p>
 */
function restoreTurns() {
  let raw = null
  try {
    raw = JSON.parse(localStorage.getItem(storageKey.value) || 'null')
  } catch {
    raw = null
  }
  if (!raw) {
    return
  }
  let items = []
  if (Array.isArray(raw)) {
    items = raw
  } else if (Array.isArray(raw.turns)) {
    items = raw.turns
  } else if (raw.runId) {
    items = [raw]
  }
  for (const item of items) {
    if (!item?.runId) {
      continue
    }
    turns.value.push(
      createTurn(item.goal || '', {
        runId: item.runId,
        at: item.at || '',
        status: item.status || '',
        answer: item.answer || '',
        citations: Array.isArray(item.citations) ? item.citations : [],
        pendingAction: item.pendingAction || null,
        confirmToken: item.confirmToken || '',
        receivedAt: item.receivedAt || 0,
        expired: item.status === 'NEED_CONFIRM' && (!item.confirmToken || isTokenExpired(item.receivedAt || 0))
      })
    )
  }
}

/**
 * 把 7.6 返回的运行详情应用到对应轮次并落盘。
 *
 * @param {object} turn 工作轮次
 * @param {object} data 运行详情，见接口文档附录 A.16
 */
function applyRunDetail(turn, data) {
  if (!data) {
    return
  }
  turn.status = data.status || turn.status
  turn.answer = data.answer ?? turn.answer
  turn.citations = Array.isArray(data.citations) ? data.citations : []
  turn.goal = data.goal || turn.goal
  if (Array.isArray(data.steps)) {
    turn.steps = data.steps
    turn.stepsLoaded = true
  }
  if (turn.status !== 'NEED_CONFIRM') {
    turn.pendingAction = null
    turn.confirmToken = ''
    turn.expired = false
    turn.pendingMessage = ''
  } else if (isTokenExpired(turn.receivedAt)) {
    turn.expired = true
  }
  persistTurns()
}

/**
 * 调用 7.6 刷新指定轮次的最新状态；运行不存在时从列表移除。
 *
 * @param {object} turn 工作轮次
 */
async function refreshRun(turn) {
  if (!turn.runId || turn.sending) {
    return
  }
  const targetId = turn.runId
  try {
    const data = await getAgentRun(targetId)
    if (turn.runId !== targetId) {
      return
    }
    applyRunDetail(turn, data)
  } catch (error) {
    if (turn.runId !== targetId) {
      return
    }
    if (error?.code === 404) {
      // 存档里的运行不存在或不属于当前账号（例如切换账号），移除该轮以免反复提示
      const index = turns.value.findIndex((item) => item.key === turn.key)
      if (index >= 0) {
        turns.value.splice(index, 1)
      }
      persistTurns()
    }
  }
}

/**
 * 刷新需要同步的轮次：最后一轮，以及仍处于进行中或待确认的轮次。
 */
async function refreshActiveRuns() {
  if (sending.value) {
    return
  }
  const latest = turns.value[turns.value.length - 1]
  const targets = turns.value.filter(
    (turn) => turn.runId && (turn === latest || turn.status === 'RUNNING' || turn.status === 'NEED_CONFIRM')
  )
  for (const turn of targets) {
    await refreshRun(turn)
  }
}

/**
 * 加载指定轮次的步骤轨迹。
 *
 * @param {object} turn 工作轮次
 */
async function loadSteps(turn) {
  if (!turn.runId || turn.stepsLoading) {
    return
  }
  const targetId = turn.runId
  turn.stepsLoading = true
  turn.stepsError = ''
  try {
    const data = await getAgentRun(targetId)
    if (turn.runId !== targetId) {
      return
    }
    applyRunDetail(turn, data)
  } catch (error) {
    if (turn.runId !== targetId) {
      return
    }
    turn.stepsError = error?.message || '运行轨迹加载失败，请重试'
  } finally {
    turn.stepsLoading = false
  }
}

/**
 * 展开或收起指定轮次的运行轨迹；首次展开时拉取 7.6。
 *
 * @param {object} turn 工作轮次
 */
async function toggleTrace(turn) {
  if (turn.stepsOpen) {
    turn.stepsOpen = false
    return
  }
  turn.stepsOpen = true
  if (!turn.stepsLoaded) {
    await loadSteps(turn)
  }
}

/**
 * 对指定轮次执行一次工作模式运行。
 *
 * @param {object} turn 工作轮次
 */
async function runTurn(turn) {
  sending.value = true
  turn.sending = true
  turn.showStageHint = false
  turn.at = formatDateTime(new Date())
  startStageHintTimer()
  await scrollToBottom()
  try {
    const data = await agentChat({ message: turn.goal })
    turn.runId = data?.runId ?? null
    turn.status = data?.status || ''
    turn.answer = data?.answer || ''
    turn.citations = Array.isArray(data?.citations) ? data.citations : []
    turn.pendingAction = data?.pendingAction || null
    turn.confirmToken = data?.confirmToken || ''
    turn.receivedAt = Date.now()
    turn.expired = false
    persistTurns()
  } catch (error) {
    turn.requestError = describeError(error)
  } finally {
    turn.sending = false
    turn.showStageHint = false
    sending.value = false
    clearStageHintTimer()
    await scrollToBottom()
  }
}

/**
 * 发送目标并追加一轮新的工作模式提问。
 *
 * @param {string} [text] 指定目标（示例按钮），为空时取输入框
 */
async function send(text) {
  const content = (text ?? draft.value).trim()
  if (!content || sending.value || confirmingAny.value) {
    return
  }
  if (content.length > MAX_GOAL_LENGTH) {
    ElMessage.warning(`目标不能超过 ${MAX_GOAL_LENGTH} 字`)
    return
  }
  if (text === undefined) {
    draft.value = ''
  }
  const turn = createTurn(content)
  turns.value.push(turn)
  await runTurn(turn)
}

/**
 * 重试失败的轮次：保留原用户气泡并原地重新提交，不新增重复消息。
 *
 * @param {object} turn 失败的工作轮次
 */
async function retry(turn) {
  if (!turn?.goal || sending.value || confirmingAny.value) {
    return
  }
  resetTurnResult(turn)
  await runTurn(turn)
}

/**
 * 确认或取消指定轮次的待执行写操作。
 *
 * @param {object} turn 工作轮次
 * @param {boolean} approved true 确认执行 / false 取消
 */
async function submitConfirm(turn, approved) {
  if (turn.confirming || sending.value || !turn.runId || !turn.confirmToken) {
    return
  }
  turn.confirming = approved ? 'confirm' : 'cancel'
  turn.pendingMessage = ''
  try {
    const data = await agentConfirm({
      runId: turn.runId,
      confirmToken: turn.confirmToken,
      approved
    })
    turn.status = data?.status || (approved ? 'SUCCESS' : 'FAILED')
    turn.answer = data?.answer || ''
    turn.pendingAction = null
    turn.confirmToken = ''
    turn.expired = false
    turn.pendingMessage = ''
    persistTurns()
    ElMessage.success(approved ? '操作已执行' : '已取消执行')
    // 确认执行会追加一条 TOOL 步骤，轨迹已加载时同步刷新
    if (turn.stepsLoaded) {
      await loadSteps(turn)
    }
  } catch (error) {
    const message = error?.message || '操作失败，请稍后重试'
    turn.pendingMessage = message
    if (error?.code === 409 || error?.code === 404) {
      // 凭证过期/已使用/参数不匹配或运行不存在：保留动作摘要，给出重新发起入口
      turn.expired = true
      await refreshRun(turn)
    }
  } finally {
    turn.confirming = ''
  }
}

/**
 * 凭证失效后重新发起：移除该轮并把原目标填回输入框，由用户确认后重新发送。
 *
 * @param {object} turn 待确认凭证已失效的轮次
 */
function handleReinitiate(turn) {
  const target = turn.goal
  const index = turns.value.findIndex((item) => item.key === turn.key)
  if (index >= 0) {
    turns.value.splice(index, 1)
  }
  persistTurns()
  draft.value = target
  ElMessage.info('已填入原目标，请确认后重新发送')
  nextTick(() => {
    inputRef.value?.focus?.()
  })
}

/**
 * 输入框回车发送：Shift+Enter 换行，输入法组合期间不发送。
 *
 * @param {KeyboardEvent} event 键盘事件
 */
function handleEnter(event) {
  if (event.shiftKey || event.isComposing) {
    return
  }
  event.preventDefault()
  send()
}

/** 当前用户切换时重新恢复对应账号的保存记录。 */
watch(storageKey, () => {
  turns.value = []
  draft.value = ''
  restoreTurns()
  if (props.visible) {
    refreshActiveRuns()
  }
})

/** 抽屉打开时刷新未结束轮次的状态。 */
watch(
  () => props.visible,
  (open) => {
    if (open) {
      refreshActiveRuns()
      scrollToBottom()
    }
  }
)

onMounted(() => {
  restoreTurns()
  if (props.visible) {
    refreshActiveRuns()
  }
})

onBeforeUnmount(() => {
  clearStageHintTimer()
})
</script>

<template>
  <div class="work-pane">
    <div ref="bodyRef" class="work-pane__body">
      <!-- 欢迎消息：与对话页签的坐席欢迎气泡一致 -->
      <div class="msg msg--assistant">
        <span class="msg__avatar">
          <RobotAvatar :size="15" />
        </span>
        <div class="msg__main">
          <p class="msg__bubble">{{ WELCOME }}</p>
        </div>
      </div>

      <!-- 快捷示例：仅在没有任何运行内容时展示，样式同对话页签快捷问题 -->
      <div v-if="!hasActivity" class="quick">
        <span class="quick__label">可以这样说</span>
        <button
          v-for="item in EXAMPLES"
          :key="item"
          type="button"
          class="quick__item"
          @click="send(item)"
        >
          {{ item }}
        </button>
      </div>

      <!-- 按提问顺序保留每一轮：用户气泡靠右，助手回复气泡靠左 -->
      <template v-for="turn in turns" :key="turn.key">
        <div class="msg msg--user">
          <div class="msg__main">
            <p class="msg__bubble">{{ turn.goal }}</p>
            <span v-if="!turn.sending && turn.at" class="msg__time mono">{{ formatShortDateTime(turn.at) }}</span>
          </div>
        </div>

        <div class="msg msg--assistant">
          <span class="msg__avatar">
            <RobotAvatar :size="15" />
          </span>
          <div class="msg__main">
            <!-- 提交中 -->
            <template v-if="turn.sending">
              <p class="msg__bubble msg__bubble--typing">
                <i></i><i></i><i></i>
              </p>
              <p v-if="turn.showStageHint" class="msg__stage">正在分析目标并调用工具…</p>
            </template>

            <!-- 请求级失败：尚未创建运行 -->
            <template v-else-if="turn.requestError">
              <p class="msg__bubble msg__bubble--failed">{{ turn.requestError }}</p>
              <el-button
                v-if="!sending && !confirmingAny"
                size="small"
                plain
                class="msg__retry"
                @click="retry(turn)"
              >
                <el-icon><Refresh /></el-icon>
                重试
              </el-button>
              <span v-if="turn.at" class="msg__time mono">{{ formatShortDateTime(turn.at) }}</span>
            </template>

            <!-- 运行结果 -->
            <template v-else-if="turn.runId">
              <!-- 待确认卡片 -->
              <AgentPendingActionCard
                v-if="turn.status === 'NEED_CONFIRM' && turn.pendingAction"
                :action="turn.pendingAction"
                :expired="turn.expired"
                :loading="turn.confirming"
                :message="turn.pendingMessage"
                @confirm="submitConfirm(turn, true)"
                @cancel="submitConfirm(turn, false)"
                @reinitiate="handleReinitiate(turn)"
              />

              <!-- 成功回答 -->
              <p v-else-if="turn.status === 'SUCCESS'" class="msg__bubble">{{ turn.answer || '操作已完成。' }}</p>

              <!-- 运行失败 -->
              <template v-else-if="turn.status === 'FAILED'">
                <p class="msg__bubble msg__bubble--failed">{{ turn.answer || '本次运行未成功，请重试。' }}</p>
                <el-button
                  v-if="!sending && !confirmingAny"
                  size="small"
                  plain
                  class="msg__retry"
                  @click="retry(turn)"
                >
                  <el-icon><Refresh /></el-icon>
                  重试
                </el-button>
              </template>

              <!-- 运行中（例如抽屉关闭期间提交，重新打开后状态仍为进行中） -->
              <p v-else-if="turn.status === 'RUNNING'" class="msg__bubble">
                运行仍在进行中，稍后可重新打开抽屉查看最新结果。
              </p>

              <!-- 知识引用：结构同对话页签 A.14，默认折叠 -->
              <div v-if="turn.status === 'SUCCESS' && turn.citations.length" class="cites">
                <button
                  type="button"
                  class="cites__toggle"
                  :aria-expanded="turn.citesOpen"
                  @click="turn.citesOpen = !turn.citesOpen"
                >
                  <el-icon class="cites__caret" :class="{ 'is-open': turn.citesOpen }">
                    <ArrowRight />
                  </el-icon>
                  <span>知识库引用 {{ turn.citations.length }} 条</span>
                </button>
                <div v-show="turn.citesOpen" class="cites__list">
                  <div v-for="item in turn.citations" :key="item.chunkId" class="cite">
                    <div class="cite__head">
                      <strong class="cite__title">{{ item.title }}</strong>
                      <span class="cite__score mono">{{ ((item.score || 0) * 100).toFixed(0) }}%</span>
                    </div>
                    <p v-if="item.heading" class="cite__heading">{{ item.heading }}</p>
                    <p class="cite__snippet">{{ item.snippet }}</p>
                  </div>
                </div>
              </div>

              <!-- 运行步骤轨迹 -->
              <div class="trace">
                <button type="button" class="trace__toggle" :aria-expanded="turn.stepsOpen" @click="toggleTrace(turn)">
                  <el-icon class="cites__caret" :class="{ 'is-open': turn.stepsOpen }">
                    <ArrowRight />
                  </el-icon>
                  <span>运行轨迹{{ turn.stepsLoaded ? `（${turn.steps.length} 步）` : '' }}</span>
                </button>
                <div v-show="turn.stepsOpen" class="trace__body">
                  <p v-if="turn.stepsLoading" class="trace__tip">轨迹加载中…</p>
                  <div v-else-if="turn.stepsError" class="trace__error">
                    <p>{{ turn.stepsError }}</p>
                    <el-button size="small" @click="loadSteps(turn)">重新加载</el-button>
                  </div>
                  <p v-else-if="!turn.steps.length" class="trace__tip">本次运行没有步骤记录。</p>
                  <ol v-else class="steps">
                    <li v-for="step in turn.steps" :key="step.stepNo" class="step">
                      <div class="step__head">
                        <span class="step__no mono">#{{ step.stepNo }}</span>
                        <span class="step__type">{{ step.type === 'LLM' ? '模型思考' : '工具调用' }}</span>
                        <span v-if="step.toolName" class="step__tool mono">{{ step.toolName }}</span>
                        <span
                          class="step__status"
                          :class="`step__status--${(step.status || '').toLowerCase()}`"
                        >
                          {{ stepStatusLabel(step.status) }}
                        </span>
                        <span class="step__latency mono">{{ step.latencyMs ?? 0 }}ms</span>
                      </div>
                      <p v-if="step.arguments && Object.keys(step.arguments).length" class="step__args mono">
                        {{ formatJson(step.arguments) }}
                      </p>
                      <p v-if="step.resultSummary" class="step__summary">{{ step.resultSummary }}</p>
                    </li>
                  </ol>
                </div>
              </div>

              <span v-if="turn.at" class="msg__time mono">{{ formatShortDateTime(turn.at) }}</span>
            </template>
          </div>
        </div>
      </template>
    </div>

    <footer class="work-pane__footer">
      <el-input
        ref="inputRef"
        v-model="draft"
        type="textarea"
        :rows="2"
        resize="none"
        :maxlength="MAX_GOAL_LENGTH"
        placeholder="输入目标，Enter 发送，Shift+Enter 换行"
        @keydown.enter="handleEnter"
      />
      <div class="work-pane__bar">
        <span class="work-pane__hint">
          {{ sending ? '处理中，请稍候…' : '写操作会先展示影响说明，确认后才会执行' }}
        </span>
        <el-button type="primary" size="small" :loading="sending" :disabled="sending" @click="send()">发送</el-button>
      </div>
    </footer>
  </div>
</template>

<style scoped>
.work-pane {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

/* 消息区：与对话页签保持相同间距与滚动方式 */
.work-pane__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 14px 2px;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.msg {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.msg--user {
  flex-direction: row-reverse;
}

.msg__avatar {
  width: 26px;
  height: 26px;
  border-radius: 9px;
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: #eaf7f5;
  color: #0f8f86;
  font-size: 14px;
}

.msg__main {
  display: flex;
  flex-direction: column;
  max-width: 82%;
  min-width: 0;
}

.msg--user .msg__main {
  align-items: flex-end;
}

.msg__bubble {
  margin: 0;
  padding: 9px 12px;
  border-radius: 2px 12px 12px 12px;
  background: #f4f7fb;
  color: var(--sd-text);
  font-size: 12px;
  line-height: 1.8;
  white-space: pre-wrap;
  word-break: break-word;
}

.msg__bubble--failed {
  background: #fff6f6;
  border: 1px solid #ffe0e0;
}

.msg--user .msg__bubble {
  border-radius: 12px 2px 12px 12px;
  background: var(--sd-primary);
  color: #fff;
}

.msg__stage {
  margin: 5px 0 0;
  font-size: 10px;
  color: var(--sd-primary);
}

.msg__time {
  margin-top: 3px;
  font-size: 10px;
  color: var(--sd-text-muted);
}

.msg__retry {
  align-self: flex-start;
  margin-top: 8px;
}

/* 输入中 */
.msg__bubble--typing {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 12px 14px;
}

.msg__bubble--typing i {
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: #9fb0c6;
  animation: work-blink 1.2s infinite ease-in-out;
}

.msg__bubble--typing i:nth-child(2) {
  animation-delay: 0.2s;
}

.msg__bubble--typing i:nth-child(3) {
  animation-delay: 0.4s;
}

@keyframes work-blink {
  0%,
  80%,
  100% {
    opacity: 0.3;
  }
  40% {
    opacity: 1;
  }
}

/* 快捷示例：与对话页签快捷问题一致 */
.quick {
  display: flex;
  flex-direction: column;
  gap: 7px;
  margin-top: 2px;
}

.quick__label {
  font-size: 10px;
  color: var(--sd-text-muted);
}

.quick__item {
  text-align: left;
  padding: 7px 11px;
  border-radius: 8px;
  border: 1px dashed #d7dfec;
  background: #fff;
  color: var(--sd-text-secondary);
  font-family: inherit;
  font-size: 12px;
  cursor: pointer;
  transition: border-color 0.16s ease, color 0.16s ease;
}

.quick__item:hover {
  border-color: var(--sd-primary);
  color: var(--sd-primary);
}

/* 引用与轨迹折叠入口 */
.cites {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 8px;
}

.cites__toggle,
.trace__toggle {
  align-self: flex-start;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 3px 9px 3px 7px;
  border: 1px solid #e3ebf6;
  border-radius: 999px;
  background: #f7fafd;
  color: var(--sd-text-muted);
  font-family: inherit;
  font-size: 10px;
  cursor: pointer;
  transition: color 0.16s ease, border-color 0.16s ease, background 0.16s ease;
}

.cites__toggle:hover,
.trace__toggle:hover {
  color: var(--sd-primary);
  border-color: var(--sd-primary);
  background: #fff;
}

.cites__caret {
  font-size: 10px;
  transition: transform 0.18s ease;
}

.cites__caret.is-open {
  transform: rotate(90deg);
}

.cites__list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.cite {
  padding: 9px 11px;
  border-radius: 9px;
  border: 1px solid #eef2f8;
  background: #fbfcfe;
}

.cite__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 8px;
}

.cite__title {
  font-size: 11.5px;
  font-weight: 600;
  line-height: 1.5;
}

.cite__score {
  flex-shrink: 0;
  padding: 0 5px;
  border-radius: 4px;
  background: var(--sd-green-soft);
  color: var(--sd-green);
  font-size: 10px;
}

.cite__heading {
  margin: 4px 0 0;
  font-size: 10px;
  color: var(--sd-primary);
}

.cite__snippet {
  margin: 5px 0 0;
  font-size: 10.5px;
  line-height: 1.7;
  color: var(--sd-text-secondary);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

/* 运行轨迹 */
.trace {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 8px;
}

.trace__body {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.trace__tip {
  margin: 0;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.trace__error {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 6px;
  font-size: 11px;
  color: #d03050;
}

.trace__error p {
  margin: 0;
}

.steps {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.step {
  padding: 8px 10px;
  border-radius: 8px;
  border: 1px solid #eef2f8;
  background: #fff;
}

.step__head {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
  font-size: 10.5px;
  line-height: 1.5;
}

.step__no {
  color: var(--sd-text-muted);
}

.step__type {
  font-weight: 600;
  color: var(--sd-text);
}

.step__tool {
  padding: 0 5px;
  border-radius: 4px;
  background: #eef4fb;
  color: var(--sd-primary);
  font-size: 10px;
}

.step__status {
  margin-left: auto;
  padding: 0 5px;
  border-radius: 4px;
  font-size: 10px;
}

.step__status--ok {
  background: var(--sd-green-soft);
  color: var(--sd-green);
}

.step__status--failed {
  background: #fff0f0;
  color: #d03050;
}

.step__status--blocked {
  background: #fff5e6;
  color: #b45309;
}

.step__latency {
  color: var(--sd-text-muted);
  font-size: 10px;
}

.step__args {
  margin: 5px 0 0;
  font-size: 10px;
  line-height: 1.6;
  color: var(--sd-text-secondary);
  word-break: break-all;
}

.step__summary {
  margin: 4px 0 0;
  font-size: 10.5px;
  line-height: 1.7;
  color: var(--sd-text-secondary);
  white-space: pre-wrap;
  word-break: break-word;
}

/* 底部输入：与对话页签一致 */
.work-pane__footer {
  padding-top: 12px;
  border-top: 1px solid var(--sd-line);
}

.work-pane__bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
  gap: 10px;
}

.work-pane__hint {
  font-size: 10px;
  color: var(--sd-text-muted);
}
</style>
