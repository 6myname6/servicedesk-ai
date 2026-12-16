<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage } from 'element-plus'

import { conversationApi, platformConversationApi } from '@/api/conversations'
import { uploadFile } from '@/api/files'
import { useAuthStore } from '@/stores/auth'
import { useNotificationsStore } from '@/stores/notifications'
import { formatShortDateTime } from '@/utils/format'

/**
 * 私信消息面板。
 *
 * <p>消息中心与会话窗口共用本组件：传 {@code conversationId} 时走会话接口，
 * 只传 {@code ticketId} 时走工单私信入口，传 {@code platform} 时改走平台会话接口。
 * 窗口打开期间每 15 秒轮询一次最新消息，组件销毁即停止（开发文档 P-15 / 7.23.2）。</p>
 */
const props = defineProps({
  /** 会话 ID；与 ticketId 二选一，优先使用。 */
  conversationId: { type: Number, default: null },
  /** 工单 ID；工单详情入口未拿到会话 ID 时使用。 */
  ticketId: { type: Number, default: null },
  /** 平台会话：改走 `/platform/conversations`，消息结构与能力与企业侧一致。 */
  platform: { type: Boolean, default: false },
  /** 是否只读：只读时保留历史，禁用输入框。 */
  readonly: { type: Boolean, default: false },
  /** 只读原因，展示在输入框位置。 */
  readonlyText: { type: String, default: '会话已关闭，仅可查看历史消息' }
})

/** 消息发送成功后通知父组件，用于刷新会话列表摘要。 */
const emit = defineEmits(['sent', 'read'])

/** 每次加载的消息条数，与接口默认值一致。 */
const PAGE_SIZE = 20

/** 轮询间隔，按开发文档 P-15 固定 15 秒。 */
const POLL_INTERVAL = 15000

/** 文本消息长度上限，与接口校验一致。 */
const MAX_TEXT_LENGTH = 1000

/** 图片大小上限 10MB，与接口文档 4.1 一致。 */
const MAX_IMAGE_BYTES = 10 * 1024 * 1024

/** 允许的图片 MIME，与开发文档 7.23.2 一致。 */
const IMAGE_TYPES = ['image/jpeg', 'image/png', 'image/webp']

const auth = useAuthStore()

/** 未读 store，用于已读后清除红点。 */
const notifications = useNotificationsStore()

/** 消息列表，按时间正序。 */
const messages = ref([])
/** 输入框草稿；发送失败时保留。 */
const draft = ref('')
/** 首次加载态。 */
const loading = ref(false)
/** 向上加载更早消息的加载态。 */
const loadingMore = ref(false)
/** 文本发送中。 */
const sending = ref(false)
/** 图片上传中。 */
const uploading = ref(false)
/** 是否还有更早消息。 */
const hasMore = ref(false)
/** 首次加载失败文案。 */
const loadError = ref('')

/** 消息滚动容器。 */
const bodyRef = ref(null)
/** 隐藏的图片选择框。 */
const fileInputRef = ref(null)

/** 当前已加载到的页码，初始为第一页。 */
let page = 1
/** 轮询定时器。 */
let pollTimer = null
/** 轮询请求进行中标记，避免上一轮未返回时重复发起。 */
let polling = false

/** 已读请求进行中标记，避免轮询与实时事件重复提交。 */
let markingRead = false

/** 本组件最近一次成功提交的已读消息 ID，用于去重。 */
let lastMarkedMessageId = null

/** 当前用户 ID，用于判断消息左右气泡。 */
const selfId = computed(() => auth.user?.id)

/** 发送 / 上传进行中，统一禁用交互。 */
const busy = computed(() => sending.value || uploading.value)

/** 是否处于空消息状态。 */
const isEmpty = computed(() => !loading.value && !loadError.value && messages.value.length === 0)

/**
 * 比较两条消息的先后，时间相同按 ID 兜底。
 *
 * @param {object} left 消息 A
 * @param {object} right 消息 B
 * @returns {number} 负数表示 A 在前
 */
function compareMessage(left, right) {
  const leftAt = String(left.createdAt || '')
  const rightAt = String(right.createdAt || '')
  if (leftAt !== rightAt) {
    return leftAt < rightAt ? -1 : 1
  }
  return (left.id || 0) - (right.id || 0)
}

/**
 * 按入口选择消息分页接口。
 *
 * @param {number} targetPage 页码
 * @param {object} [config] 额外 axios 配置
 * @returns {Promise<object>} 消息分页
 */
function requestPage(targetPage, config = {}) {
  const params = { page: targetPage, size: PAGE_SIZE }
  if (props.platform) {
    return platformConversationApi.pageMessages(props.conversationId, params, config)
  }
  return props.conversationId
    ? conversationApi.pageMessages(props.conversationId, params, config)
    : conversationApi.pageTicketMessages(props.ticketId, params, config)
}

/**
 * 按入口选择发送接口。
 *
 * @param {{type: string, content?: string, imageUrl?: string}} payload 发送入参
 * @returns {Promise<object>} 已落库的消息
 */
function requestSend(payload) {
  if (props.platform) {
    return platformConversationApi.sendMessage(props.conversationId, payload)
  }
  return props.conversationId
    ? conversationApi.sendMessage(props.conversationId, payload)
    : conversationApi.sendTicketMessage(props.ticketId, payload)
}

/**
 * 滚动到消息底部。
 *
 * @param {boolean} smooth 是否使用平滑滚动
 */
async function scrollToBottom(smooth = false) {
  await nextTick()
  const el = bodyRef.value
  if (el) {
    el.scrollTo({ top: el.scrollHeight, behavior: smooth ? 'smooth' : 'auto' })
  }
}

/** 首次加载最近一页消息，并翻转成正序。 */
async function loadInitial() {
  if (!props.conversationId && !props.ticketId) {
    return
  }
  loading.value = true
  loadError.value = ''
  page = 1
  try {
    const data = await requestPage(1)
    messages.value = (data?.records || []).slice().reverse()
    hasMore.value = messages.value.length < (data?.total || 0)
    // 先结束加载态，消息列表才会渲染；否则 scrollToBottom 滚动的仍是占位节点
    loading.value = false
    await scrollToBottom()
    syncActiveConversation()
    markVisibleRead()
  } catch (error) {
    messages.value = []
    hasMore.value = false
    loadError.value = error?.code === 404 ? '会话不存在或无权访问' : '消息加载失败，请稍后重试'
  } finally {
    loading.value = false
  }
}

/** 向上加载更早一页，加载后保持当前阅读位置。 */
async function loadEarlier() {
  if (!hasMore.value || loading.value || loadingMore.value) {
    return
  }
  loadingMore.value = true
  const el = bodyRef.value
  const beforeHeight = el?.scrollHeight || 0
  const beforeTop = el?.scrollTop || 0
  try {
    const data = await requestPage(page + 1)
    page += 1
    const known = new Set(messages.value.map((item) => item.id))
    const older = (data?.records || []).slice().reverse().filter((item) => !known.has(item.id))
    messages.value = [...older, ...messages.value]
    hasMore.value = messages.value.length < (data?.total || 0)
    await nextTick()
    if (el) {
      el.scrollTop = el.scrollHeight - beforeHeight + beforeTop
    }
  } catch {
    // 加载更早消息失败不打断当前阅读，保留已加载内容
  } finally {
    loadingMore.value = false
  }
}

/** 滚动到顶部附近时自动加载更早消息。 */
function handleScroll() {
  const el = bodyRef.value
  if (el && el.scrollTop <= 24) {
    loadEarlier()
  }
}

/** 轮询最新消息；用户停留在底部附近时自动跟随。 */
async function pollMessages() {
  if (polling || loading.value || loadingMore.value || (!props.conversationId && !props.ticketId)) {
    return
  }
  polling = true
  try {
    const data = await requestPage(1, { silent: true })
    const records = (data?.records || []).slice().reverse()
    const known = new Set(messages.value.map((item) => item.id))
    const fresh = records.filter((item) => !known.has(item.id))
    if (fresh.length) {
      const el = bodyRef.value
      const nearBottom = !el || el.scrollHeight - el.scrollTop - el.clientHeight < 100
      messages.value = [...messages.value, ...fresh].sort(compareMessage)
      if (nearBottom) {
        await scrollToBottom(true)
      }
    }
    hasMore.value = messages.value.length < (data?.total || 0)
    syncActiveConversation()
    markVisibleRead()
  } catch {
    // 轮询失败静默处理，等待下一轮；不打断当前输入
  } finally {
    polling = false
  }
}

/**
 * 追加一条已落库消息，按 ID 去重。
 *
 * @param {object} message 消息视图
 */
function appendMessage(message) {
  if (!message || messages.value.some((item) => item.id === message.id)) {
    return
  }
  messages.value = [...messages.value, message].sort(compareMessage)
}

/** 发送文本消息；失败保留输入内容。 */
async function sendText() {
  const content = draft.value.trim()
  if (!content || busy.value) {
    return
  }
  if (content.length > MAX_TEXT_LENGTH) {
    ElMessage.warning(`消息不能超过 ${MAX_TEXT_LENGTH} 字`)
    return
  }
  sending.value = true
  try {
    const message = await requestSend({ type: 'TEXT', content })
    appendMessage(message)
    draft.value = ''
    emit('sent', message)
    await scrollToBottom(true)
    markVisibleRead()
  } catch {
    // 发送失败保留草稿；404 / 409 等提示由 HTTP 层统一展示
  } finally {
    sending.value = false
  }
}

/**
 * 处理输入框回车：Enter 发送，Shift + Enter 换行，输入法组合中不发送。
 *
 * @param {KeyboardEvent} event 键盘事件
 */
function handleEnter(event) {
  if (event.isComposing) {
    return
  }
  event.preventDefault()
  sendText()
}

/** 打开图片选择框。 */
function chooseImage() {
  if (props.readonly || busy.value) {
    return
  }
  fileInputRef.value?.click()
}

/**
 * 选择图片后先上传到 COS，再发送 IMAGE 消息。
 *
 * @param {Event} event 文件选择事件
 */
async function handleFileChange(event) {
  const file = event.target.files?.[0]
  event.target.value = ''
  if (!file) {
    return
  }
  if (!IMAGE_TYPES.includes(file.type)) {
    ElMessage.warning('仅支持 jpg / jpeg / png / webp 图片')
    return
  }
  if (file.size > MAX_IMAGE_BYTES) {
    ElMessage.warning('图片不能超过 10MB')
    return
  }
  uploading.value = true
  try {
    const fileInfo = await uploadFile(file, 'MESSAGE')
    const message = await requestSend({ type: 'IMAGE', imageUrl: fileInfo.fileUrl })
    appendMessage(message)
    emit('sent', message)
    await scrollToBottom(true)
    markVisibleRead()
  } catch {
    // 上传或发送失败时提示由 HTTP 层负责，用户可重新选择图片
  } finally {
    uploading.value = false
  }
}

/**
 * 取当前会话 ID：优先使用显式传入的会话 ID，工单入口首条消息后从消息中取。
 *
 * @returns {number|null} 会话 ID，尚未建立会话时为 null
 */
function currentConversationId() {
  return (
    props.conversationId ||
    messages.value[messages.value.length - 1]?.conversationId ||
    null
  )
}

/** 记录当前打开的会话，供实时消息判断是否需要立即已读。 */
function syncActiveConversation() {
  const conversationId = currentConversationId()
  if (conversationId) {
    notifications.setActiveConversation(conversationId)
  }
}

/**
 * 页面可见时把已读游标推进到实际看到的最后一条消息。
 *
 * <p>只读会话同样调用：只读限制发送，不影响清除红点。</p>
 *
 * @returns {Promise<void>}
 */
async function markVisibleRead() {
  if (document.visibilityState !== 'visible' || markingRead) {
    return
  }
  const last = messages.value[messages.value.length - 1]
  const conversationId = currentConversationId()
  if (!last || !conversationId || last.id === lastMarkedMessageId) {
    return
  }
  markingRead = true
  try {
    if (props.platform) {
      await platformConversationApi.markRead(conversationId, last.id)
    } else {
      await conversationApi.markRead(conversationId, last.id)
    }
    lastMarkedMessageId = last.id
    notifications.markReadLocal(conversationId)
    emit('read', { conversationId, lastMessageId: last.id })
  } catch {
    // 标记失败保留红点，下一轮轮询或重新打开时重试
  } finally {
    markingRead = false
  }
}

/**
 * 实时消息到达且属于当前会话时立即刷新并标记已读。
 *
 * @returns {Promise<void>}
 */
async function refreshLatest() {
  await pollMessages()
  await markVisibleRead()
}

/**
 * 处理实时消息事件：只响应当前会话。
 *
 * @param {CustomEvent} event 实时消息事件
 */
function handleIncomingMessage(event) {
  const conversationId = event?.detail?.conversationId
  if (conversationId && conversationId === currentConversationId()) {
    refreshLatest()
  }
}

onMounted(() => {
  loadInitial()
  window.addEventListener('sd:chat-message', handleIncomingMessage)
  pollTimer = window.setInterval(pollMessages, POLL_INTERVAL)
})

onBeforeUnmount(() => {
  if (pollTimer) {
    window.clearInterval(pollTimer)
    pollTimer = null
  }
  window.removeEventListener('sd:chat-message', handleIncomingMessage)
  if (notifications.activeConversationId === currentConversationId()) {
    notifications.setActiveConversation(null)
  }
})

defineExpose({ refreshLatest })
</script>

<template>
  <div class="thread">
    <div ref="bodyRef" class="thread__body" @scroll="handleScroll">
      <div v-if="loading" class="thread__state">正在加载消息…</div>

      <div v-else-if="loadError" class="thread__state">
        <p>{{ loadError }}</p>
        <el-button size="small" @click="loadInitial">重试</el-button>
      </div>

      <template v-else>
        <div class="thread__more">
          <el-button v-if="hasMore" text size="small" :loading="loadingMore" @click="loadEarlier">
            查看更早消息
          </el-button>
          <span v-else class="thread__start">没有更早的消息了</span>
        </div>

        <p v-if="isEmpty" class="thread__state">还没有消息，发一条开始沟通吧</p>

        <div
          v-for="message in messages"
          :key="message.id"
          class="msg"
          :class="message.senderId === selfId ? 'msg--self' : 'msg--peer'"
        >
          <span class="msg__avatar">{{ (message.senderName || '?').slice(0, 1) }}</span>
          <div class="msg__main">
            <div class="msg__meta">
              <span class="msg__sender">
                {{ message.senderId === selfId ? '我' : message.senderName || '已停用用户' }}
              </span>
              <span class="msg__time mono">{{ formatShortDateTime(message.createdAt) }}</span>
            </div>
            <el-image
              v-if="message.type === 'IMAGE'"
              class="msg__image"
              :src="message.imageUrl"
              :preview-src-list="[message.imageUrl]"
              fit="cover"
              preview-teleported
            />
            <p v-else class="msg__text">{{ message.content }}</p>
          </div>
        </div>
      </template>
    </div>

    <div v-if="readonly" class="thread__closed">
      <el-icon><Lock /></el-icon>
      <span>{{ readonlyText }}</span>
    </div>

    <div v-else class="composer">
      <div class="composer__tools">
        <el-button text :disabled="busy" @click="chooseImage">
          <el-icon><Picture /></el-icon>
          <span>图片</span>
        </el-button>
        <span class="composer__hint">Enter 发送，Shift + Enter 换行</span>
      </div>
      <el-input
        v-model="draft"
        type="textarea"
        :rows="2"
        resize="none"
        maxlength="1000"
        show-word-limit
        :disabled="busy"
        placeholder="输入消息…"
        @keydown.enter.exact="handleEnter"
      />
      <div class="composer__footer">
        <span class="composer__hint">图片单张 ≤10MB</span>
        <el-button type="primary" :loading="busy" @click="sendText">发送</el-button>
      </div>
      <input
        ref="fileInputRef"
        class="composer__file"
        type="file"
        accept="image/jpeg,image/png,image/webp"
        @change="handleFileChange"
      />
    </div>
  </div>
</template>

<style scoped>
.thread {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  background: #fff;
}

.thread__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 20px 20px;
  display: flex;
  flex-direction: column;
  gap: 14px;
  background: #f7f9fc;
}

.thread__more {
  text-align: center;
}

.thread__start {
  font-size: 11px;
  color: var(--sd-text-muted);
}

.thread__state {
  margin: auto;
  padding: 40px 20px;
  text-align: center;
  color: var(--sd-text-muted);
}

.thread__state p {
  margin: 0 0 10px;
}

/* 消息气泡 */
.msg {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  max-width: 78%;
}

.msg--self {
  flex-direction: row-reverse;
  align-self: flex-end;
}

.msg__avatar {
  width: 30px;
  height: 30px;
  flex-shrink: 0;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: #e3ebf7;
  color: var(--sd-text-secondary);
  font-size: 12px;
  font-weight: 600;
}

.msg--self .msg__avatar {
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
}

.msg__main {
  min-width: 0;
}

.msg__meta {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 4px;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.msg--self .msg__meta {
  justify-content: flex-end;
}

.msg__sender {
  color: var(--sd-text-secondary);
}

.msg__text {
  margin: 0;
  padding: 9px 13px;
  border-radius: 4px 12px 12px 12px;
  background: #fff;
  box-shadow: 0 1px 2px rgba(16, 24, 40, 0.06);
  color: var(--sd-text);
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
  word-break: break-word;
}

.msg--self .msg__text {
  border-radius: 12px 4px 12px 12px;
  background: var(--sd-primary);
  color: #fff;
}

.msg__image {
  display: block;
  width: 200px;
  max-width: 100%;
  max-height: 220px;
  border-radius: 10px;
  overflow: hidden;
  cursor: zoom-in;
  background: #eef1f7;
}

.msg--self .msg__image {
  margin-left: auto;
}

/* 只读提示 */
.thread__closed {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  padding: 16px 20px;
  border-top: 1px solid var(--sd-line);
  background: #fbfcfe;
  color: var(--sd-text-muted);
  font-size: 12px;
}

/* 输入区 */
.composer {
  border-top: 1px solid var(--sd-line);
  padding: 10px 16px 12px;
  background: #fff;
}

.composer__tools,
.composer__footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.composer__tools {
  margin-bottom: 4px;
}

.composer__hint {
  font-size: 11px;
  color: var(--sd-text-muted);
}

.composer__footer {
  margin-top: 8px;
}

.composer__file {
  display: none;
}
</style>
