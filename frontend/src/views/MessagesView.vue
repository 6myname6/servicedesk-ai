<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'

import ConversationThread from '@/components/ConversationThread.vue'
import { conversationApi } from '@/api/conversations'
import { useNotificationsStore } from '@/stores/notifications'
import { ROLE_LABELS } from '@/utils/dict'
import { formatShortDateTime } from '@/utils/format'

/**
 * 消息中心（开发文档 P-15）。
 *
 * <p>左侧展示本人参与的会话，右侧渲染会话窗口；「发起私聊」按关系白名单拉取可联系人。
 * 本期不做未读计数、已读回执与消息撤回，窗口打开期间由消息面板每 15 秒轮询。</p>
 */

/** 会话列表每页条数，与接口上限 100 内的常用值。 */
const CONVERSATION_PAGE_SIZE = 50

/** 会话列表静默刷新间隔，用于感知其他会话的新消息。 */
const LIST_REFRESH_INTERVAL = 20000

/** 会话列表。 */
const conversations = ref([])
/** 会话列表首次加载态。 */
const conversationLoading = ref(true)
/** 会话列表加载失败文案。 */
const conversationError = ref('')
/** 会话总数，用于判断是否还有下一页。 */
const conversationTotal = ref(0)
/** 已加载的会话页码。 */
const conversationPage = ref(1)
/** 加载更多会话中。 */
const loadingMore = ref(false)

/** 当前打开的会话窗口，null 表示未选择。 */
const active = ref(null)

/** 可联系人弹窗状态。 */
const contactsDialog = reactive({
  visible: false,
  loading: false,
  error: '',
  records: [],
  startingKey: ''
})

/** 可联系人搜索关键词。 */
const contactKeyword = ref('')

/** 用户 ID → 团队名，仅用于 DIRECT 会话的副标题展示。 */
const teamByUser = ref({})

/** 会话列表刷新定时器。 */
let refreshTimer = null

/** 未读状态 store。 */
const notifications = useNotificationsStore()

/** 对方姓名首字。 */
function initial(name) {
  return (name || '?').slice(0, 1)
}

/** 角色中文名。 */
function roleLabel(role) {
  return ROLE_LABELS[role] || role || ''
}

/**
 * DIRECT 会话的副标题：团队名缺失时回退角色名。
 *
 * @param {number} userId 对方用户 ID
 * @param {string} role 对方角色
 * @returns {string} 副标题
 */
function teamLabel(userId, role) {
  return teamByUser.value[userId] || roleLabel(role) || '组织直聊'
}

/**
 * 会话最后一条消息摘要，图片消息没有正文。
 *
 * @param {object} conversation 会话
 * @returns {string} 摘要
 */
function summary(conversation) {
  if (!conversation.lastMessage) {
    return '暂无消息'
  }
  return conversation.lastMessage.content || '[图片]'
}

/** 按最后消息时间倒序排列会话。 */
function sortConversations() {
  conversations.value.sort((left, right) => {
    const leftAt = String(left.lastMessageAt || '')
    const rightAt = String(right.lastMessageAt || '')
    if (leftAt === rightAt) {
      return (right.id || 0) - (left.id || 0)
    }
    return rightAt.localeCompare(leftAt)
  })
}

/**
 * 把会话对象转换为右侧窗口的展示模型。
 *
 * @param {object} conversation 会话视图
 * @returns {object} 窗口模型
 */
function toActive(conversation) {
  return {
    key: `c:${conversation.id}`,
    conversationId: conversation.id,
    ticketId: conversation.ticketId || null,
    peerId: conversation.peerId,
    peerName: conversation.peerName,
    peerRole: conversation.peerRole,
    ticketNo: conversation.ticketNo,
    type: conversation.type,
    readonly: Boolean(conversation.readonly)
  }
}

/**
 * 打开一个会话。
 *
 * @param {object} conversation 会话视图
 */
function selectConversation(conversation) {
  if (!conversation?.id) {
    return
  }
  active.value = toActive(conversation)
  notifications.setActiveConversation(conversation.id)
}

/** 首次加载会话列表；无选中会话时默认打开第一条。 */
async function loadConversations() {
  conversationLoading.value = true
  conversationError.value = ''
  conversationPage.value = 1
  try {
    const data = await conversationApi.page({ page: 1, size: CONVERSATION_PAGE_SIZE })
    conversations.value = data?.records || []
    conversationTotal.value = data?.total || 0
    sortConversations()
    if (!active.value && conversations.value.length) {
      selectConversation(conversations.value[0])
    }
  } catch (error) {
    conversations.value = []
    conversationTotal.value = 0
    conversationError.value = error?.code === 404 ? '会话不存在或无权访问' : '会话加载失败，请稍后重试'
  } finally {
    conversationLoading.value = false
  }
}

/** 加载下一页会话。 */
async function loadMoreConversations() {
  if (loadingMore.value || conversations.value.length >= conversationTotal.value) {
    return
  }
  loadingMore.value = true
  try {
    const nextPage = conversationPage.value + 1
    const data = await conversationApi.page({ page: nextPage, size: CONVERSATION_PAGE_SIZE })
    conversationPage.value = nextPage
    conversations.value = [...conversations.value, ...(data?.records || [])]
    conversationTotal.value = data?.total || conversationTotal.value
    sortConversations()
  } catch {
    // 失败保留已加载会话，用户可再次点击加载
  } finally {
    loadingMore.value = false
  }
}

/** 静默刷新第一页会话，合并摘要与只读状态。 */
async function refreshConversations() {
  try {
    const data = await conversationApi.page(
      { page: 1, size: CONVERSATION_PAGE_SIZE },
      { silent: true }
    )
    const records = data?.records || []
    const known = new Map(conversations.value.map((item) => [item.id, item]))
    records.forEach((record) => {
      const existing = known.get(record.id)
      if (existing) {
        Object.assign(existing, record)
      } else {
        conversations.value.push(record)
      }
    })
    conversationTotal.value = Math.max(conversationTotal.value, data?.total || 0)
    sortConversations()

    if (active.value?.conversationId) {
      const current = records.find((item) => item.id === active.value.conversationId)
      if (current) {
        active.value = { ...active.value, readonly: Boolean(current.readonly) }
      }
    }
  } catch {
    // 列表静默刷新失败不影响当前会话
  }
}

/** 拉取可联系人并缓存团队关系，供会话副标题展示。 */
async function loadTeamCache() {
  try {
    const records = (await conversationApi.contacts({ silent: true })) || []
    const map = {}
    records.forEach((item) => {
      if (item.teamName) {
        map[item.userId] = item.teamName
      }
    })
    teamByUser.value = map
  } catch {
    // 团队名仅用于展示，失败时回退角色名
  }
}

/** 打开可联系人弹窗，每次打开都刷新，避免关系变化后列表过期。 */
async function openContacts() {
  contactsDialog.visible = true
  contactsDialog.loading = true
  contactsDialog.error = ''
  contactKeyword.value = ''
  try {
    const records = (await conversationApi.contacts()) || []
    contactsDialog.records = records
    const map = { ...teamByUser.value }
    records.forEach((item) => {
      if (item.teamName) {
        map[item.userId] = item.teamName
      }
    })
    teamByUser.value = map
  } catch {
    contactsDialog.records = []
    contactsDialog.error = '可联系人加载失败，请稍后重试'
  } finally {
    contactsDialog.loading = false
  }
}

/** 过滤后的可联系人。 */
const filteredContacts = computed(() => {
  const keyword = contactKeyword.value.trim().toLowerCase()
  if (!keyword) {
    return contactsDialog.records
  }
  return contactsDialog.records.filter((item) =>
    [item.displayName, item.ticketNo, item.teamName, roleLabel(item.role)]
      .filter(Boolean)
      .some((value) => String(value).toLowerCase().includes(keyword))
  )
})

/** 工单相关联系人。 */
const ticketContacts = computed(() => filteredContacts.value.filter((item) => item.kind === 'TICKET'))

/** 组织直聊联系人。 */
const directContacts = computed(() => filteredContacts.value.filter((item) => item.kind === 'DIRECT'))

/** 平台联系人：只有企业联系人才会出现。 */
const platformContacts = computed(() =>
  filteredContacts.value.filter((item) => item.kind === 'PLATFORM')
)

/**
 * 可联系人的唯一键，用于按钮级 loading。
 *
 * @param {object} contact 可联系人
 * @returns {string} 唯一键
 */
function contactKey(contact) {
  return `${contact.kind}:${contact.ticketId || 0}:${contact.userId}`
}

/**
 * 点击可联系人：已有会话直接进入，DIRECT 未建会话时先创建。
 *
 * <p>TICKET 未建会话时沿用未派单前的懒创建规则，以工单入口打开，
 * 首次发送由后端补建会话（开发文档 7.23.2）。</p>
 *
 * @param {object} contact 可联系人
 */
async function openContact(contact) {
  if (contactsDialog.startingKey) {
    return
  }
  try {
    if (contact.kind === 'PLATFORM' && !contact.conversationId) {
      contactsDialog.startingKey = contactKey(contact)
      const created = await conversationApi.startPlatform()
      selectConversation(created)
    } else if (contact.kind === 'DIRECT' && !contact.conversationId) {
      contactsDialog.startingKey = contactKey(contact)
      const created = await conversationApi.startDirect(contact.userId)
      selectConversation(created)
    } else {
      const existing = contact.conversationId
        ? conversations.value.find((item) => item.id === contact.conversationId)
        : null
      if (existing) {
        selectConversation(existing)
      } else if (contact.kind === 'TICKET') {
        active.value = {
          key: `t:${contact.ticketId}`,
          conversationId: null,
          ticketId: contact.ticketId,
          peerId: contact.userId,
          peerName: contact.displayName,
          peerRole: contact.role,
          ticketNo: contact.ticketNo,
          type: 'TICKET',
          readonly: false
        }
      } else {
        active.value = {
          key: `c:${contact.conversationId}`,
          conversationId: contact.conversationId,
          ticketId: null,
          peerId: contact.userId,
          peerName: contact.displayName,
          peerRole: contact.role,
          ticketNo: null,
          type: contact.kind,
          readonly: false
        }
      }
    }
    contactsDialog.visible = false
  } catch {
    // 创建会话失败提示由 HTTP 层统一展示
  } finally {
    contactsDialog.startingKey = ''
  }
}

/**
 * 消息面板发送成功后的回调：更新会话摘要并置顶。
 *
 * @param {object} message 已落库的消息
 */
function handleSent(message) {
  if (!active.value || !message) {
    return
  }
  const conversationId = message.conversationId || active.value.conversationId
  if (!conversationId) {
    return
  }
  let conversation = conversations.value.find((item) => item.id === conversationId)
  if (!conversation) {
    conversation = {
      id: conversationId,
      type: active.value.type,
      peerId: active.value.peerId,
      peerName: active.value.peerName,
      peerRole: active.value.peerRole,
      ticketId: message.ticketId || active.value.ticketId,
      ticketNo: active.value.ticketNo,
      lastMessage: null,
      readonly: false,
      lastMessageAt: null
    }
    conversations.value.push(conversation)
  }
  conversation.lastMessage = {
    content: message.content,
    senderId: message.senderId,
    createdAt: message.createdAt
  }
  conversation.lastMessageAt = message.createdAt
  conversationTotal.value = Math.max(conversationTotal.value, conversations.value.length)
  // 工单入口首次发送后已拿到会话 ID：后续轮询改走会话接口，并让左侧列表高亮当前会话
  if (!active.value.conversationId) {
    active.value = { ...active.value, conversationId }
  }
  sortConversations()
}

/**
 * 收到实时消息事件：列表里还没有该会话时刷新一次。
 *
 * <p>红点由未读 store 处理；这里只负责让新会话出现在左侧列表。</p>
 *
 * @param {CustomEvent} event 实时消息事件
 */
function handleIncomingMessage(event) {
  const conversationId = event?.detail?.conversationId
  if (!conversationId) {
    return
  }
  if (!conversations.value.some((item) => item.id === conversationId)) {
    refreshConversations()
  }
}

onMounted(() => {
  loadConversations()
  loadTeamCache()
  notifications.refreshSummary({ silent: true })
  window.addEventListener('sd:chat-message', handleIncomingMessage)
  refreshTimer = window.setInterval(refreshConversations, LIST_REFRESH_INTERVAL)
})

onBeforeUnmount(() => {
  if (refreshTimer) {
    window.clearInterval(refreshTimer)
    refreshTimer = null
  }
  window.removeEventListener('sd:chat-message', handleIncomingMessage)
  notifications.setActiveConversation(null)
})
</script>

<template>
  <div class="messages-page">
    <section class="sd-card messages-card">
      <aside class="conv-side">
        <header class="conv-side__head">
          <div>
            <h1 class="conv-side__title">消息</h1>
            <p class="conv-side__sub">仅展示本人参与的会话</p>
          </div>
          <el-button type="primary" plain size="small" @click="openContacts">
            <el-icon><Plus /></el-icon>
            <span>发起私聊</span>
          </el-button>
        </header>

        <div class="conv-list">
          <p v-if="conversationLoading" class="conv-list__state">正在加载会话…</p>

          <div v-else-if="conversationError" class="conv-list__state">
            <p>{{ conversationError }}</p>
            <el-button size="small" @click="loadConversations">重试</el-button>
          </div>

          <div v-else-if="conversations.length === 0" class="conv-list__state">
            <el-icon class="conv-list__icon"><ChatDotRound /></el-icon>
            <p>还没有消息</p>
            <span>从右上角「发起私聊」开始沟通</span>
          </div>

          <template v-else>
            <button
              v-for="conversation in conversations"
              :key="conversation.id"
              type="button"
              class="conv"
              :class="{ 'is-active': active?.conversationId === conversation.id }"
              @click="selectConversation(conversation)"
            >
              <span class="conv__avatar">{{ initial(conversation.peerName) }}</span>
              <span class="conv__main">
                <span class="conv__top">
                  <span class="conv__title">
                    <strong class="conv__name">{{ conversation.peerName }}</strong>
                    <span
                      v-if="notifications.isUnread(conversation.id)"
                      class="conv__dot"
                    />
                  </span>
                  <em class="conv__time">{{ formatShortDateTime(conversation.lastMessageAt) }}</em>
                </span>
                <span class="conv__bottom">
                  <span class="conv__summary">{{ summary(conversation) }}</span>
                  <span v-if="conversation.readonly" class="conv__closed">已关闭</span>
                </span>
                <span class="conv__context">
                  <template v-if="conversation.type === 'TICKET'">
                    工单 {{ conversation.ticketNo || '—' }} · {{ roleLabel(conversation.peerRole) }}
                  </template>
                  <template v-else-if="conversation.type === 'PLATFORM'">
                    平台管理员 · 官方会话
                  </template>
                  <template v-else>
                    {{ teamLabel(conversation.peerId, conversation.peerRole) }}
                  </template>
                </span>
              </span>
            </button>

            <div v-if="conversations.length < conversationTotal" class="conv-list__more">
              <el-button text size="small" :loading="loadingMore" @click="loadMoreConversations">
                加载更多会话
              </el-button>
            </div>
          </template>
        </div>
      </aside>

      <main class="chat">
        <template v-if="active">
          <header class="chat__head">
            <div class="chat__peer">
              <span class="chat__avatar">{{ initial(active.peerName) }}</span>
              <span class="chat__peer-text">
                <strong>
                  {{ active.peerName }}
                  <em class="chat__role">{{ roleLabel(active.peerRole) }}</em>
                </strong>
                <span class="chat__meta">
                  <template v-if="active.type === 'TICKET'">
                    工单
                    <router-link
                      v-if="active.ticketId"
                      :to="`/tickets/${active.ticketId}`"
                      class="mono chat__link"
                    >
                      {{ active.ticketNo || active.ticketId }}
                    </router-link>
                    <span v-else>—</span>
                  </template>
                  <template v-else-if="active.type === 'PLATFORM'">
                    平台官方会话
                  </template>
                  <template v-else>
                    {{ teamLabel(active.peerId, active.peerRole) }}
                  </template>
                </span>
              </span>
            </div>
            <el-tag v-if="active.readonly" type="info" size="small">已关闭</el-tag>
          </header>

          <ConversationThread
            :key="active.key"
            :conversation-id="active.conversationId"
            :ticket-id="active.ticketId"
            :readonly="active.readonly"
            readonly-text="会话已关闭，仅可查看历史消息"
            @sent="handleSent"
          />
        </template>

        <div v-else class="chat__empty">
          <el-icon class="chat__empty-icon"><ChatDotRound /></el-icon>
          <p>选择左侧会话开始沟通</p>
          <el-button plain size="small" @click="openContacts">发起私聊</el-button>
        </div>
      </main>
    </section>

    <!-- 可联系人 -->
    <el-dialog v-model="contactsDialog.visible" title="发起私聊" width="540px">
      <el-input
        v-model="contactKeyword"
        placeholder="搜索姓名、工单号或团队"
        clearable
        class="contact-search"
      >
        <template #prefix>
          <el-icon><Search /></el-icon>
        </template>
      </el-input>

      <div class="contact-body">
        <p v-if="contactsDialog.loading" class="contact-state">正在加载可联系人…</p>

        <div v-else-if="contactsDialog.error" class="contact-state">
          <p>{{ contactsDialog.error }}</p>
          <el-button size="small" @click="openContacts">重试</el-button>
        </div>

        <p v-else-if="filteredContacts.length === 0" class="contact-state">
          当前没有可联系的人
        </p>

        <template v-else>
          <section v-if="ticketContacts.length" class="contact-group">
            <h4 class="contact-group__title">工单相关</h4>
            <button
              v-for="contact in ticketContacts"
              :key="contactKey(contact)"
              type="button"
              class="contact"
              :disabled="Boolean(contactsDialog.startingKey)"
              @click="openContact(contact)"
            >
              <span class="contact__avatar">{{ initial(contact.displayName) }}</span>
              <span class="contact__main">
                <strong>{{ contact.displayName }}</strong>
                <em>工单 {{ contact.ticketNo || '—' }} · {{ roleLabel(contact.role) }}</em>
              </span>
              <span class="contact__action">
                {{ contact.conversationId ? '继续会话' : '发起私信' }}
                <el-icon><ArrowRight /></el-icon>
              </span>
            </button>
          </section>

          <section v-if="directContacts.length" class="contact-group">
            <h4 class="contact-group__title">组织直聊</h4>
            <button
              v-for="contact in directContacts"
              :key="contactKey(contact)"
              type="button"
              class="contact"
              :disabled="Boolean(contactsDialog.startingKey)"
              @click="openContact(contact)"
            >
              <span class="contact__avatar contact__avatar--direct">
                {{ initial(contact.displayName) }}
              </span>
              <span class="contact__main">
                <strong>{{ contact.displayName }}</strong>
                <em>{{ roleLabel(contact.role) }}<template v-if="contact.teamName"> · {{ contact.teamName }}</template></em>
              </span>
              <span class="contact__action">
                <template v-if="contactsDialog.startingKey === contactKey(contact)">创建中…</template>
                <template v-else>{{ contact.conversationId ? '继续会话' : '发起私信' }}</template>
                <el-icon><ArrowRight /></el-icon>
              </span>
            </button>
          </section>

          <section v-if="platformContacts.length" class="contact-group">
            <h4 class="contact-group__title">平台</h4>
            <button
              v-for="contact in platformContacts"
              :key="contactKey(contact)"
              type="button"
              class="contact"
              :disabled="Boolean(contactsDialog.startingKey)"
              @click="openContact(contact)"
            >
              <span class="contact__avatar contact__avatar--platform">
                {{ initial(contact.displayName) }}
              </span>
              <span class="contact__main">
                <strong>{{ contact.displayName }}</strong>
                <em>{{ roleLabel(contact.role) }} · 开通与续约问题可直接联系</em>
              </span>
              <span class="contact__action">
                <template v-if="contactsDialog.startingKey === contactKey(contact)">创建中…</template>
                <template v-else>{{ contact.conversationId ? '继续会话' : '发起会话' }}</template>
                <el-icon><ArrowRight /></el-icon>
              </span>
            </button>
          </section>
        </template>
      </div>
    </el-dialog>
  </div>
</template>

<style scoped>
/* 页面高度扣掉顶栏与内容区内边距，让会话区独立滚动 */
.messages-page {
  height: calc(100vh - var(--sd-topbar-height) - 54px);
  min-height: 540px;
}

.messages-card {
  display: flex;
  height: 100%;
  padding: 0;
  overflow: hidden;
}

/* 左侧会话列表 */
.conv-side {
  width: 308px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  min-height: 0;
  border-right: 1px solid var(--sd-line);
}

.conv-side__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 18px 16px 14px;
  border-bottom: 1px solid var(--sd-line);
}

.conv-side__title {
  margin: 0;
  font-size: 17px;
  font-weight: 600;
  color: var(--sd-text);
}

.conv-side__sub {
  margin: 2px 0 0;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.conv-list {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  padding: 8px;
}

.conv-list__state {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  padding: 56px 20px;
  text-align: center;
  color: var(--sd-text-muted);
  font-size: 12px;
}

.conv-list__state p {
  margin: 0;
}

.conv-list__icon {
  font-size: 28px;
  color: #c4cddb;
}

.conv-list__more {
  padding: 8px 0 4px;
  text-align: center;
}

/* 会话项 */
.conv {
  width: 100%;
  display: flex;
  gap: 10px;
  align-items: flex-start;
  padding: 11px 12px;
  margin-bottom: 2px;
  border: 0;
  border-radius: 10px;
  background: transparent;
  text-align: left;
  cursor: pointer;
  transition: background 0.16s ease;
}

.conv:hover {
  background: #f5f8fd;
}

.conv.is-active {
  background: var(--sd-primary-soft);
}

.conv__avatar {
  width: 36px;
  height: 36px;
  flex-shrink: 0;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: #e3ebf7;
  color: var(--sd-text-secondary);
  font-size: 13px;
  font-weight: 600;
}

.conv.is-active .conv__avatar {
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
}

.conv__main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.conv__top,
.conv__bottom {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.conv__name {
  font-size: 13px;
  color: var(--sd-text);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 会话标题与未读红点：红点只表达存在未读，不展示数字 */
.conv__title {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.conv__dot {
  width: 6px;
  height: 6px;
  flex-shrink: 0;
  border-radius: 50%;
  background: #f56c6c;
}

.conv__time {
  flex-shrink: 0;
  font-style: normal;
  font-size: 10px;
  color: var(--sd-text-muted);
}

.conv__summary {
  font-size: 12px;
  color: var(--sd-text-secondary);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.conv__closed {
  flex-shrink: 0;
  padding: 0 6px;
  border-radius: 4px;
  background: #eef1f7;
  color: var(--sd-text-muted);
  font-size: 10px;
  line-height: 17px;
}

.conv__context {
  font-size: 10px;
  color: var(--sd-text-muted);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* 右侧会话窗口 */
.chat {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
}

.chat__head {
  flex-shrink: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 13px 20px;
  border-bottom: 1px solid var(--sd-line);
}

.chat__peer {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.chat__avatar {
  width: 36px;
  height: 36px;
  flex-shrink: 0;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
  font-size: 13px;
  font-weight: 600;
}

.chat__peer-text {
  display: flex;
  flex-direction: column;
  line-height: 1.35;
  min-width: 0;
}

.chat__peer-text strong {
  font-size: 14px;
  color: var(--sd-text);
}

.chat__role {
  margin-left: 4px;
  font-style: normal;
  font-size: 11px;
  font-weight: 400;
  color: var(--sd-text-muted);
}

.chat__meta {
  font-size: 11px;
  color: var(--sd-text-muted);
}

.chat__link {
  color: var(--sd-primary);
}

.chat__empty {
  flex: 1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  color: var(--sd-text-muted);
  font-size: 13px;
}

.chat__empty p {
  margin: 0;
}

.chat__empty-icon {
  font-size: 40px;
  color: #c4cddb;
}

/* 右下角有全局 AI 坐席浮动按钮，输入区右侧留出让位，避免遮挡发送按钮 */
.chat :deep(.composer__footer) {
  padding-right: 72px;
}

/* 可联系人弹窗 */
.contact-search {
  margin-bottom: 12px;
}

.contact-body {
  max-height: 420px;
  overflow-y: auto;
  margin: 0 -4px;
  padding: 0 4px;
}

.contact-state {
  padding: 40px 0;
  text-align: center;
  color: var(--sd-text-muted);
  font-size: 12px;
}

.contact-group + .contact-group {
  margin-top: 14px;
}

.contact-group__title {
  margin: 0 0 6px;
  padding: 0 8px;
  font-size: 11px;
  font-weight: 500;
  color: var(--sd-text-muted);
}

.contact {
  width: 100%;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 10px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  text-align: left;
  cursor: pointer;
}

.contact:hover {
  background: #f5f8fd;
}

.contact:disabled {
  cursor: not-allowed;
  opacity: 0.7;
}

.contact__avatar {
  width: 34px;
  height: 34px;
  flex-shrink: 0;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  background: #e3ebf7;
  color: var(--sd-text-secondary);
  font-size: 13px;
  font-weight: 600;
}

.contact__avatar--direct {
  background: linear-gradient(135deg, #19c6b4, #0f8f86);
  color: #fff;
}

.contact__avatar--platform {
  background: linear-gradient(135deg, #5b7cfa, #3f5ee0);
  color: #fff;
}

.contact__main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  line-height: 1.4;
}

.contact__main strong {
  font-size: 13px;
  color: var(--sd-text);
}

.contact__main em {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.contact__action {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
  font-size: 11px;
  color: var(--sd-primary);
}
</style>
