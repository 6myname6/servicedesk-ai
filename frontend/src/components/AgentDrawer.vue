<script setup>
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'

import { clearRagMemory, listRagMessages, listRagSessions, ragChatStream } from '@/api/ai'
import { TIMEOUT_CODE } from '@/api/http'
import PrototypeBadge from '@/components/PrototypeBadge.vue'
import RobotAvatar from '@/components/RobotAvatar.vue'
import { formatShortDateTime } from '@/utils/format'

/** 快捷提问，仅在会话为空时展示。 */
const QUICK_QUESTIONS = [
  'P1 工单的响应时限是多少？',
  '扫码枪连不上 MES 怎么排查？',
  '设备过保后的报修流程是什么？'
]

/** 首次打开时的欢迎语。 */
const WELCOME = '你好，我是知识库坐席。可以直接问我设备手册、处理流程与 SLA 规则，回答会附带知识库引用。'

/** 单条问题长度上限，与接口 7.7 的 question 校验一致。 */
const MAX_QUESTION_LENGTH = 2000

/** 首帧等待提示阈值（毫秒）：超过该时间未收到任何事件时展示阶段提示。 */
const STAGE_HINT_DELAY = 3000

/** 历史会话每页条数，接口 7.8 上限为 100。 */
const HISTORY_PAGE_SIZE = 10

/** 抽屉是否打开。 */
const visible = ref(false)

/** 当前页签：chat 对话 / work 工作；切换只切显示，不重建 DOM、不重复请求。 */
const activeTab = ref('chat')

/** 输入框内容。 */
const draft = ref('')

/** 回答中，禁止重复发送与切换会话。 */
const sending = ref(false)

/** 首帧等待超过 3 秒时展示「正在检索知识库」。 */
const showStageHint = ref(false)

/** 首帧等待提示定时器。 */
let stageTimer = null

/** 会话消息；assistant 消息可带引用，citesOpen 控制引用是否展开。 */
const messages = ref([])

/** 会话 ID：首轮由服务端生成，后续追问原样回传。 */
const conversationId = ref('')

/** 消息滚动容器。 */
const bodyRef = ref(null)

/** 消息自增 ID。 */
let messageId = 0

/** 历史会话面板是否打开。 */
const historyOpen = ref(false)

/** 历史会话首次加载中。 */
const historyLoading = ref(false)

/** 历史会话加载更多中。 */
const historyLoadingMore = ref(false)

/** 历史会话列表。 */
const historySessions = ref([])

/** 历史会话总数。 */
const historyTotal = ref(0)

/** 历史会话当前页码。 */
const historyPage = ref(1)

/** 历史会话加载失败提示。 */
const historyError = ref('')

/** 正在加载某个历史会话的消息。 */
const sessionLoading = ref(false)

/** 清空长期记忆中。 */
const clearingMemory = ref(false)

/** 会话是否已开始（用于隐藏快捷问题与展示新会话按钮）。 */
const hasConversation = computed(() => Boolean(conversationId.value))

/**
 * 构造欢迎消息。
 *
 * @returns {object} 助手欢迎消息
 */
function createWelcomeMessage() {
  messageId += 1
  return {
    id: messageId,
    role: 'assistant',
    content: WELCOME,
    citations: [],
    citesOpen: false,
    retryQuestion: '',
    streaming: false,
    failed: false,
    errorText: '',
    noAnswer: false,
    at: new Date()
  }
}

messages.value = [createWelcomeMessage()]

/**
 * 滚动到消息底部。
 *
 * @param {boolean} [smooth] 是否平滑滚动；流式追加时用即时滚动避免抖动
 */
async function scrollToBottom(smooth = true) {
  await nextTick()
  const el = bodyRef.value
  if (!el) {
    return
  }
  if (smooth) {
    el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
  } else {
    el.scrollTop = el.scrollHeight
  }
}

/**
 * 追加一条用户消息。
 *
 * @param {string} content 问题正文
 */
function pushUserMessage(content) {
  messageId += 1
  messages.value.push({
    id: messageId,
    role: 'user',
    content,
    citations: [],
    citesOpen: false,
    retryQuestion: '',
    streaming: false,
    failed: false,
    errorText: '',
    noAnswer: false,
    at: new Date()
  })
}

/**
 * 追加一条流式助手占位消息，后续由 citations / delta / done 事件增量填充。
 *
 * @returns {object} 响应式的助手消息对象
 */
function pushAssistantPlaceholder() {
  messageId += 1
  messages.value.push({
    id: messageId,
    role: 'assistant',
    content: '',
    citations: [],
    citesOpen: false,
    retryQuestion: '',
    streaming: true,
    failed: false,
    errorText: '',
    noAnswer: false,
    at: new Date()
  })
  return messages.value[messages.value.length - 1]
}

/**
 * 展开或收起某条消息的知识库引用。
 *
 * @param {object} message 助手消息
 */
function toggleCitations(message) {
  message.citesOpen = !message.citesOpen
}

/** 清理首帧等待提示定时器。 */
function clearStageTimer() {
  if (stageTimer) {
    clearTimeout(stageTimer)
    stageTimer = null
  }
}

/** 启动首帧等待提示：超过 3 秒仍无事件时展示阶段提示。 */
function startStageTimer() {
  clearStageTimer()
  showStageHint.value = false
  stageTimer = setTimeout(() => {
    if (sending.value) {
      showStageHint.value = true
    }
  }, STAGE_HINT_DELAY)
}

/** 收到首个事件后收起阶段提示并停止计时。 */
function markFirstFrame() {
  clearStageTimer()
  showStageHint.value = false
}

/**
 * 把流式失败转换成用户可读提示并保留已收内容。
 *
 * @param {Error} error 流式请求抛出的错误，附带 code
 * @param {string} content 本次问题原文，可重试时用于一键重试
 * @param {object} assistant 本次助手消息对象
 */
function handleStreamFailure(error, content, assistant) {
  const timeout = error?.code === TIMEOUT_CODE
  const message = timeout
    ? 'AI 响应超时，模型可能正忙，请点击重试。'
    : error?.code === 503
      ? 'AI 服务暂不可用（模型或知识库依赖异常），请点击重试。'
      : error?.code === 400
        ? error.message || '问题格式不正确，请调整后重试。'
        : error?.code === 401
          ? '登录已失效，请重新登录。'
          : error?.code === 404
            ? '会话不存在或已过期，请开启新会话。'
            : '回答未完成，请点击重试。'
  const retryable = timeout || error?.code === 503 || error?.code === -1 || error?.code === -2
  if (assistant.content) {
    // 断流保留已收内容，只在下方补一行失败原因
    assistant.errorText = message
  } else {
    assistant.content = message
  }
  assistant.failed = true
  assistant.retryQuestion = retryable ? content : ''
}

/**
 * 发起一次流式问答，把事件增量写入助手消息。
 *
 * @param {string} content 问题原文
 * @param {object} assistant 助手消息对象
 * @returns {Promise<{conversationId: string, noAnswer: boolean}>} 流结束后的汇总结果
 */
function requestStream(content, assistant) {
  return ragChatStream(
    {
      question: content,
      ...(conversationId.value ? { conversationId: conversationId.value } : {})
    },
    {
      onCitations: (data) => {
        markFirstFrame()
        assistant.citations = data?.citations || []
        assistant.noAnswer = Boolean(data?.noAnswer)
      },
      onDelta: (text) => {
        markFirstFrame()
        assistant.content += text || ''
        scrollToBottom(false)
      },
      onDone: () => {
        markFirstFrame()
      }
    }
  )
}

/**
 * 发送问题并以流式方式渲染回答与引用。
 *
 * <p>会话过期（404）时自动清空会话并重发一次；超时、503 或断流时保留已收内容并给出重试按钮；
 * 首帧超过 3 秒展示「正在检索知识库」阶段提示。</p>
 *
 * @param {string} [text] 指定文本（快捷提问），为空时取输入框
 * @param {{echo?: boolean}} [options] echo=false 表示重试，不再追加重复的用户气泡
 */
async function send(text, options = {}) {
  const content = (text ?? draft.value).trim()
  if (!content || sending.value) {
    return
  }
  if (content.length > MAX_QUESTION_LENGTH) {
    ElMessage.warning(`问题不能超过 ${MAX_QUESTION_LENGTH} 字`)
    return
  }

  if (options.echo !== false) {
    pushUserMessage(content)
  }
  draft.value = ''
  sending.value = true
  const assistant = pushAssistantPlaceholder()
  startStageTimer()
  await scrollToBottom(false)

  try {
    try {
      const result = await requestStream(content, assistant)
      if (result?.conversationId) {
        conversationId.value = result.conversationId
      }
      if (typeof result?.noAnswer === 'boolean') {
        assistant.noAnswer = result.noAnswer
      }
    } catch (error) {
      // 会话不存在、已过期或不属于本人统一 404：清空会话后用新会话重发一次
      if (error?.code !== 404 || !conversationId.value) {
        throw error
      }
      conversationId.value = ''
      assistant.content = ''
      assistant.citations = []
      assistant.noAnswer = false
      ElMessage.info('原会话已过期，已自动开启新会话')
      const result = await requestStream(content, assistant)
      if (result?.conversationId) {
        conversationId.value = result.conversationId
      }
      if (typeof result?.noAnswer === 'boolean') {
        assistant.noAnswer = result.noAnswer
      }
    }
    if (!assistant.content) {
      assistant.content = '本次没有返回答案，请换个问法再试。'
    }
  } catch (error) {
    handleStreamFailure(error, content, assistant)
  } finally {
    assistant.streaming = false
    clearStageTimer()
    showStageHint.value = false
    sending.value = false
    await scrollToBottom(false)
  }
}

/**
 * 重试失败的问题：移除失败气泡后原样重发，不重复追加用户消息。
 *
 * @param {object} message 失败的助手消息
 */
function retry(message) {
  const question = message?.retryQuestion
  if (!question || sending.value) {
    return
  }
  const index = messages.value.findIndex((item) => item.id === message.id)
  if (index >= 0) {
    messages.value.splice(index, 1)
  }
  send(question, { echo: false })
}

/** 开启新会话：清空会话 ID 与消息，下一轮由服务端重新生成。 */
function newConversation() {
  if (sending.value) {
    return
  }
  conversationId.value = ''
  messageId = 0
  messages.value = [createWelcomeMessage()]
  draft.value = ''
  historyOpen.value = false
  ElMessage.success('已开启新会话')
}

/**
 * 加载历史会话分页。
 *
 * @param {number} page 页码
 * @param {boolean} replace true 覆盖列表，false 追加下一页
 */
async function loadHistory(page, replace) {
  if (replace) {
    historyLoading.value = true
  } else {
    historyLoadingMore.value = true
  }
  historyError.value = ''
  try {
    const data = await listRagSessions({ page, size: HISTORY_PAGE_SIZE })
    const records = data?.records || []
    historySessions.value = replace ? records : [...historySessions.value, ...records]
    historyTotal.value = data?.total ?? historySessions.value.length
    historyPage.value = page
  } catch (error) {
    historyError.value = error?.message || '历史会话加载失败，请重试'
  } finally {
    historyLoading.value = false
    historyLoadingMore.value = false
  }
}

/** 打开历史会话面板并刷新第一页。 */
function openHistory() {
  if (sending.value) {
    return
  }
  historyOpen.value = true
  loadHistory(1, true)
}

/** 历史会话是否还有下一页。 */
function hasMoreHistory() {
  return historySessions.value.length < historyTotal.value
}

/** 加载更多历史会话。 */
function loadMoreHistory() {
  if (historyLoadingMore.value || !hasMoreHistory()) {
    return
  }
  loadHistory(historyPage.value + 1, false)
}

/**
 * 打开某次历史会话：拉取消息回看并绑定会话 ID，可继续提问。
 *
 * @param {object} session 历史会话项
 */
async function openSession(session) {
  if (sending.value || sessionLoading.value) {
    return
  }
  sessionLoading.value = true
  try {
    const items = await listRagMessages(session.conversationId)
    conversationId.value = session.conversationId
    messageId = 0
    const mapped = (items || []).map((item) => {
      messageId += 1
      return {
        id: messageId,
        role: item.role === 'USER' ? 'user' : 'assistant',
        content: item.content || '',
        citations: item.citations || [],
        citesOpen: false,
        retryQuestion: '',
        streaming: false,
        failed: false,
        errorText: '',
        noAnswer: Boolean(item.noAnswer),
        at: item.createdAt
      }
    })
    messages.value = mapped.length ? mapped : [createWelcomeMessage()]
    historyOpen.value = false
    await scrollToBottom(false)
  } catch (error) {
    ElMessage.error(error?.message || '会话消息加载失败，请重试')
  } finally {
    sessionLoading.value = false
  }
}

/** 清空当前用户长期记忆：二次确认，仅清记忆不影响历史会话列表。 */
async function handleClearMemory() {
  if (clearingMemory.value || sending.value) {
    return
  }
  try {
    await ElMessageBox.confirm(
      '清空后历史问答将不再参与记忆召回，历史会话与消息记录仍会保留。确定清空吗？',
      '清空长期记忆',
      { type: 'warning', confirmButtonText: '确定清空', cancelButtonText: '取消' }
    )
  } catch {
    return
  }
  clearingMemory.value = true
  try {
    await clearRagMemory()
    ElMessage.success('已清空长期记忆')
  } catch (error) {
    ElMessage.error(error?.message || '清空失败，请稍后重试')
  } finally {
    clearingMemory.value = false
  }
}

/** 打开抽屉并滚到底部。 */
function open() {
  visible.value = true
  if (activeTab.value === 'chat') {
    scrollToBottom(false)
  }
}

/**
 * 输入框回车发送：Shift+Enter 换行。
 *
 * @param {KeyboardEvent} event 键盘事件
 */
function handleEnter(event) {
  if (event.shiftKey) {
    return
  }
  event.preventDefault()
  send()
}

onBeforeUnmount(() => {
  clearStageTimer()
})
</script>

<template>
  <div class="agent">
    <button type="button" class="agent__fab" title="打开 AI 坐席" @click="open">
      <RobotAvatar :size="26" />
      <span class="agent__fab-dot"></span>
    </button>

    <el-drawer
      v-model="visible"
      direction="rtl"
      size="440px"
      :with-header="false"
      class="agent-drawer"
    >
      <div class="agent__panel">
        <header class="agent__head">
          <span class="agent__avatar">
            <RobotAvatar :size="20" />
          </span>
          <div class="agent__head-text">
            <strong>AI 坐席</strong>
            <em><i class="agent__online"></i>对话模式 · 流式知识库问答</em>
          </div>
          <el-button text class="agent__close" @click="visible = false">
            <el-icon><Close /></el-icon>
          </el-button>
        </header>

        <!-- 页签与操作：切换页签仅切显示，保留各自内容与滚动位置，不重复请求 -->
        <div class="agent__toolbar">
          <div class="agent__tabs" role="tablist">
            <button
              type="button"
              role="tab"
              class="agent__tab"
              :class="{ 'is-active': activeTab === 'chat' }"
              :aria-selected="activeTab === 'chat'"
              @click="activeTab = 'chat'"
            >
              对话
            </button>
            <button
              type="button"
              role="tab"
              class="agent__tab"
              :class="{ 'is-active': activeTab === 'work' }"
              :aria-selected="activeTab === 'work'"
              @click="activeTab = 'work'"
            >
              工作
            </button>
          </div>
          <div v-if="activeTab === 'chat'" class="agent__actions">
            <el-button text size="small" :disabled="sending" @click="openHistory">
              <el-icon><Clock /></el-icon>
              历史
            </el-button>
            <el-button text size="small" :loading="clearingMemory" :disabled="sending" @click="handleClearMemory">
              <el-icon><Delete /></el-icon>
              清空记忆
            </el-button>
            <el-button v-if="hasConversation" text size="small" :disabled="sending" @click="newConversation">
              <el-icon><Refresh /></el-icon>
              新会话
            </el-button>
          </div>
        </div>

        <!-- 对话页签 -->
        <div v-show="activeTab === 'chat'" class="agent__pane agent__chat-pane">
          <div ref="bodyRef" class="agent__body">
            <div v-for="message in messages" :key="message.id" class="msg" :class="`msg--${message.role}`">
              <span v-if="message.role === 'assistant'" class="msg__avatar">
                <RobotAvatar :size="15" />
              </span>
              <div class="msg__main">
                <p v-if="message.streaming && !message.content" class="msg__bubble msg__bubble--typing">
                  <i></i><i></i><i></i>
                </p>
                <p v-else-if="message.content" class="msg__bubble" :class="{ 'msg__bubble--failed': message.failed }">
                  {{ message.content }}
                </p>

                <!-- 超过 3 秒未收到首帧时的阶段提示 -->
                <p v-if="message.streaming && showStageHint" class="msg__stage">正在检索知识库…</p>
                <p v-if="message.errorText" class="msg__error">{{ message.errorText }}</p>

                <!-- 引用：全部来自检索结果，无命中时为空；默认折叠，点击标题展开 -->
                <div v-if="message.citations?.length" class="cites">
                  <button
                    type="button"
                    class="cites__toggle"
                    :aria-expanded="message.citesOpen"
                    @click="toggleCitations(message)"
                  >
                    <el-icon class="cites__caret" :class="{ 'is-open': message.citesOpen }">
                      <ArrowRight />
                    </el-icon>
                    <span>知识库引用 {{ message.citations.length }} 条</span>
                  </button>
                  <div v-show="message.citesOpen" class="cites__list">
                    <div v-for="item in message.citations" :key="item.chunkId" class="cite">
                      <div class="cite__head">
                        <strong class="cite__title">{{ item.title }}</strong>
                        <span class="cite__score mono">{{ ((item.score || 0) * 100).toFixed(0) }}%</span>
                      </div>
                      <p v-if="item.heading" class="cite__heading">{{ item.heading }}</p>
                      <p class="cite__snippet">{{ item.snippet }}</p>
                    </div>
                  </div>
                </div>

                <el-button
                  v-if="message.retryQuestion && !sending"
                  size="small"
                  plain
                  class="msg__retry"
                  @click="retry(message)"
                >
                  <el-icon><Refresh /></el-icon>
                  重试
                </el-button>

                <span v-if="!message.streaming" class="msg__time mono">{{ formatShortDateTime(message.at) }}</span>
              </div>
            </div>

            <div v-if="messages.length <= 1" class="quick">
              <span class="quick__label">可以这样问</span>
              <button
                v-for="item in QUICK_QUESTIONS"
                :key="item"
                type="button"
                class="quick__item"
                @click="send(item)"
              >
                {{ item }}
              </button>
            </div>
          </div>

          <footer class="agent__footer">
            <el-input
              v-model="draft"
              type="textarea"
              :rows="2"
              resize="none"
              :maxlength="MAX_QUESTION_LENGTH"
              placeholder="输入问题，Enter 发送，Shift+Enter 换行"
              @keydown.enter="handleEnter"
            />
            <div class="agent__footer-bar">
              <span class="agent__hint">回答只依据知识库检索结果，无命中时会明确告知</span>
              <el-button type="primary" size="small" :loading="sending" @click="send()">发送</el-button>
            </div>
          </footer>

          <!-- 历史会话覆盖层：打开不销毁对话 DOM，关闭后滚动位置保留 -->
          <div v-if="historyOpen" class="history">
            <div class="history__head">
              <strong>历史会话</strong>
              <el-button text size="small" @click="historyOpen = false">返回对话</el-button>
            </div>
            <div class="history__list">
              <p v-if="historyLoading" class="history__tip">加载中…</p>
              <div v-else-if="historyError" class="history__error">
                <p>{{ historyError }}</p>
                <el-button size="small" @click="loadHistory(1, true)">重新加载</el-button>
              </div>
              <p v-else-if="!historySessions.length" class="history__tip">暂无历史会话，先提一个问题试试</p>
              <button
                v-for="session in historySessions"
                :key="session.conversationId"
                type="button"
                class="history__item"
                :class="{ 'is-active': session.conversationId === conversationId }"
                :disabled="sessionLoading"
                @click="openSession(session)"
              >
                <span class="history__title">{{ session.title || '未命名会话' }}</span>
                <span class="history__meta">
                  <span>{{ session.messageCount || 0 }} 条消息</span>
                  <span class="mono">{{ formatShortDateTime(session.lastActiveAt) }}</span>
                </span>
              </button>
              <div v-if="historySessions.length && hasMoreHistory()" class="history__more">
                <el-button size="small" :loading="historyLoadingMore" @click="loadMoreHistory">加载更多</el-button>
              </div>
              <p v-if="historySessions.length" class="history__count">共 {{ historyTotal }} 条会话</p>
            </div>
          </div>
        </div>

        <!-- 工作页签：后端 7.4 ~ 7.6 尚未接入，占位保留页签结构与状态隔离 -->
        <div v-show="activeTab === 'work'" class="agent__pane agent__work">
          <div class="work-placeholder">
            <PrototypeBadge text="待接入" />
            <strong>工作模式尚未接入</strong>
            <p>工具调用（查工单、查知识、建工单）依赖接口 7.4 ~ 7.6，将在工作模式后端完成后接入；当前请使用「对话」页签进行知识库问答。</p>
          </div>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<style scoped>
/* 浮动按钮 */
.agent__fab {
  position: fixed;
  right: 26px;
  bottom: 32px;
  width: 54px;
  height: 54px;
  border: none;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
  font-size: 24px;
  cursor: pointer;
  box-shadow: 0 10px 24px rgba(15, 143, 134, 0.32);
  z-index: 1500;
  transition: transform 0.16s ease, box-shadow 0.16s ease;
}

.agent__fab:hover {
  transform: translateY(-2px);
  box-shadow: 0 14px 28px rgba(15, 143, 134, 0.4);
}

.agent__fab-dot {
  position: absolute;
  right: 6px;
  top: 6px;
  width: 9px;
  height: 9px;
  border-radius: 50%;
  background: #ff4d4f;
  border: 2px solid #fff;
}

/* 面板 */
.agent__panel {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
}

.agent__head {
  display: flex;
  align-items: center;
  gap: 10px;
  padding-bottom: 12px;
  border-bottom: 1px solid var(--sd-line);
}

.agent__avatar {
  width: 34px;
  height: 34px;
  border-radius: 11px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
  font-size: 17px;
}

.agent__head-text {
  flex: 1;
  display: flex;
  flex-direction: column;
  line-height: 1.4;
}

.agent__head-text strong {
  font-size: 14px;
}

.agent__head-text em {
  font-style: normal;
  font-size: 10px;
  color: var(--sd-text-muted);
  display: flex;
  align-items: center;
  gap: 4px;
}

.agent__online {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #22c55e;
  display: inline-block;
}

.agent__close {
  color: var(--sd-text-muted);
}

/* 页签与操作 */
.agent__toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 10px 0 8px;
  border-bottom: 1px solid var(--sd-line);
}

.agent__tabs {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  padding: 3px;
  border-radius: 9px;
  background: #f2f5fa;
}

.agent__tab {
  border: none;
  background: transparent;
  padding: 4px 14px;
  border-radius: 7px;
  font-family: inherit;
  font-size: 12px;
  color: var(--sd-text-secondary);
  cursor: pointer;
  transition: background 0.16s ease, color 0.16s ease, box-shadow 0.16s ease;
}

.agent__tab.is-active {
  background: #fff;
  color: var(--sd-primary);
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(15, 40, 80, 0.08);
}

.agent__actions {
  display: flex;
  align-items: center;
  gap: 2px;
  flex-wrap: wrap;
  justify-content: flex-end;
}

.agent__actions :deep(.el-button) {
  margin-left: 0;
  padding: 4px 6px;
  font-size: 11px;
}

/* 页签内容区：v-show 切换，保留 DOM 与滚动位置 */
.agent__pane {
  flex: 1;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.agent__chat-pane {
  position: relative;
}

/* 消息区 */
.agent__body {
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

.msg__error {
  margin: 5px 0 0;
  font-size: 10.5px;
  line-height: 1.6;
  color: #d03050;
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

/* 引用 */
.cites {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin-top: 8px;
}

.cites__toggle {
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

.cites__toggle:hover {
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
  animation: blink 1.2s infinite ease-in-out;
}

.msg__bubble--typing i:nth-child(2) {
  animation-delay: 0.2s;
}

.msg__bubble--typing i:nth-child(3) {
  animation-delay: 0.4s;
}

@keyframes blink {
  0%,
  80%,
  100% {
    opacity: 0.3;
  }
  40% {
    opacity: 1;
  }
}

/* 快捷问题 */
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

/* 底部输入 */
.agent__footer {
  padding-top: 12px;
  border-top: 1px solid var(--sd-line);
}

.agent__footer-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-top: 8px;
  gap: 10px;
}

.agent__hint {
  font-size: 10px;
  color: var(--sd-text-muted);
}

/* 历史会话覆盖层 */
.history {
  position: absolute;
  inset: 0;
  z-index: 3;
  display: flex;
  flex-direction: column;
  background: #fff;
}

.history__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 4px 0 10px;
  border-bottom: 1px solid var(--sd-line);
  font-size: 13px;
}

.history__list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 10px 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.history__tip {
  margin: 18px 0;
  text-align: center;
  font-size: 11.5px;
  color: var(--sd-text-muted);
}

.history__error {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
  margin: 18px 0;
  font-size: 11.5px;
  color: #d03050;
}

.history__item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  width: 100%;
  padding: 9px 11px;
  border-radius: 9px;
  border: 1px solid #eef2f8;
  background: #fbfcfe;
  text-align: left;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.16s ease, background 0.16s ease;
}

.history__item:hover,
.history__item.is-active {
  border-color: var(--sd-primary);
  background: #f3fbfa;
}

.history__item:disabled {
  opacity: 0.6;
  cursor: wait;
}

.history__title {
  font-size: 12px;
  font-weight: 600;
  color: var(--sd-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.history__meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  font-size: 10px;
  color: var(--sd-text-muted);
}

.history__more {
  display: flex;
  justify-content: center;
  padding-top: 2px;
}

.history__count {
  margin: 4px 0 0;
  text-align: center;
  font-size: 10px;
  color: var(--sd-text-muted);
}

/* 工作页签占位 */
.agent__work {
  align-items: center;
  justify-content: center;
}

.work-placeholder {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 10px;
  padding: 24px 18px;
  text-align: center;
  color: var(--sd-text-secondary);
}

.work-placeholder strong {
  font-size: 13px;
  color: var(--sd-text);
}

.work-placeholder p {
  margin: 0;
  font-size: 11.5px;
  line-height: 1.8;
  color: var(--sd-text-muted);
}
</style>

<style>
/* 抽屉是 teleport 到 body 的，需用全局样式控制内边距 */
.agent-drawer .el-drawer__body {
  padding: 16px 20px;
  overflow: hidden;
}
</style>
