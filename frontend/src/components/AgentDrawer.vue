<script setup>
import { computed, nextTick, ref } from 'vue'
import { ElMessage } from 'element-plus'

import { ragChat } from '@/api/ai'
import { TIMEOUT_CODE } from '@/api/http'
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

/** 单条问题长度上限，与接口 7.3 的 question 校验一致。 */
const MAX_QUESTION_LENGTH = 2000

/** 抽屉是否打开。 */
const visible = ref(false)

/** 输入框内容。 */
const draft = ref('')

/** 回答中，禁止重复发送。 */
const sending = ref(false)

/** 会话消息；assistant 消息可带引用，citesOpen 控制引用是否展开。 */
const messages = ref([{ id: 0, role: 'assistant', content: WELCOME, citations: [], citesOpen: false, at: new Date() }])

/** 会话 ID：首轮由服务端生成，后续追问原样回传。 */
const conversationId = ref('')

/** 消息滚动容器。 */
const bodyRef = ref(null)

/** 消息自增 ID。 */
let messageId = 0

/** 会话是否已开始（用于隐藏快捷问题）。 */
const hasConversation = computed(() => Boolean(conversationId.value))

/** 滚动到消息底部。 */
async function scrollToBottom() {
  await nextTick()
  const el = bodyRef.value
  if (el) {
    el.scrollTo({ top: el.scrollHeight, behavior: 'smooth' })
  }
}

/**
 * 追加一条消息。
 *
 * @param {'user'|'assistant'} role 角色
 * @param {string} content 正文
 * @param {object[]} [citations] 引用列表，仅助手消息有
 * @param {string} [retryQuestion] 失败时保留原问题，用于一键重试
 */
function pushMessage(role, content, citations = [], retryQuestion = '') {
  messageId += 1
  messages.value.push({ id: messageId, role, content, citations, citesOpen: false, retryQuestion, at: new Date() })
}

/**
 * 展开或收起某条消息的知识库引用。
 *
 * <p>默认折叠：引用通常有 3-5 条，全部铺开会挤占对话框高度；
 * 折叠标题保留条数，用户需要核对依据时再点开。</p>
 *
 * @param {object} message 助手消息
 */
function toggleCitations(message) {
  message.citesOpen = !message.citesOpen
}

/**
 * 发起一次问答请求。
 *
 * @param {string} question 问题
 * @returns {Promise<object>} 接口 7.3 的响应
 */
function ask(question) {
  return ragChat({
    question,
    ...(conversationId.value ? { conversationId: conversationId.value } : {})
  })
}

/**
 * 发送问题并渲染答案与引用。
 *
 * <p>会话过期（404）时自动清空会话并重发一次，避免用户重输；
 * 超时或 503 时保留原问题并给出重试按钮，不暴露原始错误。</p>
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
    pushMessage('user', content)
  }
  draft.value = ''
  sending.value = true
  await scrollToBottom()

  try {
    let data
    try {
      data = await ask(content)
    } catch (error) {
      // 会话不存在、已过期或不属于本人统一 404：清空会话后用新会话重发
      if (error?.code !== 404 || !conversationId.value) {
        throw error
      }
      conversationId.value = ''
      ElMessage.info('原会话已过期，已自动开启新会话')
      data = await ask(content)
    }

    conversationId.value = data?.conversationId || conversationId.value
    pushMessage('assistant', data?.answer || '本次没有返回答案，请换个问法再试。', data?.citations || [])
  } catch (error) {
    const timeout = error?.code === TIMEOUT_CODE
    const message = timeout
      ? 'AI 响应超时，模型可能正忙，请点击重试。'
      : error?.code === 503
        ? 'AI 服务暂不可用（模型或知识库依赖异常），请点击重试。'
        : error?.code === 400
          ? error.message || '问题格式不正确，请调整后重试。'
          : '抱歉，本次回答失败，请点击重试。'
    // 超时与依赖异常可原样重发；400 需要用户改问题，不提供重试
    const retryable = timeout || error?.code === 503 || error?.code === -1
    pushMessage('assistant', message, [], retryable ? content : '')
  } finally {
    sending.value = false
    await scrollToBottom()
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
  conversationId.value = ''
  messageId = 0
  messages.value = [{ id: 0, role: 'assistant', content: WELCOME, citations: [], citesOpen: false, at: new Date() }]
  draft.value = ''
  ElMessage.success('已开启新会话')
}

/** 打开抽屉并滚到底部。 */
function open() {
  visible.value = true
  scrollToBottom()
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
            <em><i class="agent__online"></i>知识库问答 · 回答附带引用</em>
          </div>
          <el-button v-if="hasConversation" text size="small" @click="newConversation">
            <el-icon><Refresh /></el-icon>
            新会话
          </el-button>
          <el-button text class="agent__close" @click="visible = false">
            <el-icon><Close /></el-icon>
          </el-button>
        </header>

        <div ref="bodyRef" class="agent__body">
          <div v-for="message in messages" :key="message.id" class="msg" :class="`msg--${message.role}`">
            <span v-if="message.role === 'assistant'" class="msg__avatar">
              <RobotAvatar :size="15" />
            </span>
            <div class="msg__main">
              <p class="msg__bubble">{{ message.content }}</p>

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
                v-if="message.retryQuestion"
                size="small"
                plain
                class="msg__retry"
                :loading="sending"
                @click="retry(message)"
              >
                <el-icon><Refresh /></el-icon>
                重试
              </el-button>

              <span class="msg__time mono">{{ formatShortDateTime(message.at) }}</span>
            </div>
          </div>

          <div v-if="sending" class="msg msg--assistant">
            <span class="msg__avatar"><RobotAvatar :size="15" /></span>
            <div class="msg__main">
              <p class="msg__bubble msg__bubble--typing">
                <i></i><i></i><i></i>
              </p>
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
  padding-bottom: 14px;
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

/* 消息区 */
.agent__body {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 16px 2px;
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

.msg--user .msg__bubble {
  border-radius: 12px 2px 12px 12px;
  background: var(--sd-primary);
  color: #fff;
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
</style>

<style>
/* 抽屉是 teleport 到 body 的，需用全局样式控制内边距 */
.agent-drawer .el-drawer__body {
  padding: 16px 20px;
  overflow: hidden;
}
</style>
