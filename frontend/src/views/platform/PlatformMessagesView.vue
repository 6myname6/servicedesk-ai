<script setup>
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'

import ConversationThread from '@/components/ConversationThread.vue'
import { platformConversationApi } from '@/api/conversations'
import { tenantApi } from '@/api/tenants'
import { TENANT_STATUS_LABELS } from '@/utils/dict'
import { formatShortDateTime } from '@/utils/format'

/**
 * 平台消息页（开发文档 7.23.7 / F-08）。
 *
 * <p>平台管理员与企业联系人（各企业首个管理员）一对一会话：左侧按企业展示已有会话，
 * 右上「联系企业」从租户列表发起新会话。会话本体归属企业租户，企业侧在普通消息中心里回复，
 * 本页只负责平台侧入口，不做未读计数（平台侧无未读汇总接口）。</p>
 */

/** 会话列表每页条数，与接口上限 100 内的常用值。 */
const CONVERSATION_PAGE_SIZE = 50

/** 会话列表静默刷新间隔，用于感知企业侧回复。 */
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

/** 选择企业弹窗。 */
const tenantDialog = reactive({
  visible: false,
  loading: false,
  error: '',
  keyword: '',
  records: [],
  startingTenantId: null
})

/** 会话列表刷新定时器。 */
let refreshTimer = null

/** 名称首字，用于头像占位。 */
function initial(name) {
  return (name || '?').slice(0, 1)
}

/** 租户状态中文名。 */
function statusLabel(status) {
  return TENANT_STATUS_LABELS[status] || status || ''
}

/**
 * 会话最后一条消息摘要，无消息时提示未开始。
 *
 * @param {object} conversation 会话
 * @returns {string} 摘要
 */
function summary(conversation) {
  if (!conversation.lastMessage) {
    return '还没有消息'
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
    key: `p:${conversation.id}`,
    conversationId: conversation.id,
    tenantId: conversation.tenantId,
    tenantName: conversation.tenantName,
    tenantCode: conversation.tenantCode,
    peerId: conversation.peerId,
    peerName: conversation.peerName || conversation.tenantName,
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
}

/** 首次加载会话列表；无选中会话时默认打开第一条。 */
async function loadConversations() {
  conversationLoading.value = true
  conversationError.value = ''
  conversationPage.value = 1
  try {
    const data = await platformConversationApi.page({ page: 1, size: CONVERSATION_PAGE_SIZE })
    conversations.value = data?.records || []
    conversationTotal.value = data?.total || 0
    sortConversations()
    if (!active.value && conversations.value.length) {
      selectConversation(conversations.value[0])
    }
  } catch {
    conversations.value = []
    conversationTotal.value = 0
    conversationError.value = '会话加载失败，请稍后重试'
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
    const data = await platformConversationApi.page({ page: nextPage, size: CONVERSATION_PAGE_SIZE })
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
    const data = await platformConversationApi.page(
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

/** 打开选择企业弹窗，每次打开都重新拉取，避免状态过期。 */
async function openTenantDialog() {
  tenantDialog.visible = true
  tenantDialog.keyword = ''
  await loadTenants()
}

/** 按关键字加载可发起会话的企业。 */
async function loadTenants() {
  tenantDialog.loading = true
  tenantDialog.error = ''
  try {
    const data = await tenantApi.page({
      keyword: tenantDialog.keyword.trim() || undefined,
      page: 1,
      size: 50
    })
    tenantDialog.records = data?.records || []
  } catch {
    tenantDialog.records = []
    tenantDialog.error = '企业列表加载失败，请稍后重试'
  } finally {
    tenantDialog.loading = false
  }
}

/** 已存在的会话按租户反查，用于按钮文案切换。 */
const conversationByTenant = computed(() => {
  const map = {}
  conversations.value.forEach((item) => {
    if (item.tenantId) {
      map[item.tenantId] = item
    }
  })
  return map
})

/**
 * 发起或进入与某企业的会话。
 *
 * @param {object} tenant 租户
 */
async function openTenant(tenant) {
  if (tenantDialog.startingTenantId) {
    return
  }
  const existing = conversationByTenant.value[tenant.id]
  if (existing) {
    active.value = toActive(existing)
    tenantDialog.visible = false
    return
  }
  tenantDialog.startingTenantId = tenant.id
  try {
    const created = await platformConversationApi.start(tenant.id)
    if (created?.id) {
      const index = conversations.value.findIndex((item) => item.id === created.id)
      if (index >= 0) {
        conversations.value.splice(index, 1, created)
      } else {
        conversations.value.push(created)
      }
      conversationTotal.value = Math.max(conversationTotal.value, conversations.value.length)
      sortConversations()
      active.value = toActive(created)
    }
    tenantDialog.visible = false
  } catch {
    // 失败提示由 HTTP 层统一展示
  } finally {
    tenantDialog.startingTenantId = null
  }
}

/**
 * 发送成功后的回调：更新会话摘要并置顶。
 *
 * @param {object} message 已落库的消息
 */
function handleSent(message) {
  if (!active.value || !message) {
    return
  }
  const conversation = conversations.value.find(
    (item) => item.id === active.value.conversationId
  )
  if (!conversation) {
    return
  }
  conversation.lastMessage = {
    content: message.content,
    senderId: message.senderId,
    createdAt: message.createdAt
  }
  conversation.lastMessageAt = message.createdAt
  sortConversations()
}

onMounted(() => {
  loadConversations()
  refreshTimer = window.setInterval(refreshConversations, LIST_REFRESH_INTERVAL)
})

onBeforeUnmount(() => {
  if (refreshTimer) {
    window.clearInterval(refreshTimer)
    refreshTimer = null
  }
})
</script>

<template>
  <div class="messages-page">
    <section class="sd-card messages-card">
      <aside class="conv-side">
        <header class="conv-side__head">
          <div>
            <h1 class="conv-side__title">平台消息</h1>
            <p class="conv-side__sub">与企业联系人一对一会话</p>
          </div>
          <el-button type="primary" plain size="small" @click="openTenantDialog">
            <el-icon><Plus /></el-icon>
            <span>联系企业</span>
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
            <p>还没有会话</p>
            <span>点右上角「联系企业」开始沟通</span>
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
              <span class="conv__avatar">{{ initial(conversation.tenantName) }}</span>
              <span class="conv__main">
                <span class="conv__top">
                  <span class="conv__title">
                    <strong class="conv__name">{{ conversation.tenantName }}</strong>
                  </span>
                  <em class="conv__time">{{ formatShortDateTime(conversation.lastMessageAt) }}</em>
                </span>
                <span class="conv__bottom">
                  <span class="conv__summary">{{ summary(conversation) }}</span>
                  <span v-if="conversation.readonly" class="conv__closed">已关闭</span>
                </span>
                <span class="conv__context">
                  {{ conversation.tenantCode }} · 联系人 {{ conversation.peerName || '—' }}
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
              <span class="chat__avatar">{{ initial(active.tenantName) }}</span>
              <span class="chat__peer-text">
                <strong>{{ active.tenantName }}</strong>
                <span class="chat__meta">
                  企业编码 {{ active.tenantCode }} · 联系人 {{ active.peerName || '—' }}
                </span>
              </span>
            </div>
            <el-tag v-if="active.readonly" type="info" size="small">已关闭</el-tag>
          </header>

          <ConversationThread
            :key="active.key"
            :conversation-id="active.conversationId"
            platform
            :readonly="active.readonly"
            readonly-text="企业已停用或联系人不可用，仅可查看历史消息"
            @sent="handleSent"
          />
        </template>

        <div v-else class="chat__empty">
          <el-icon class="chat__empty-icon"><ChatDotRound /></el-icon>
          <p>选择左侧会话开始沟通</p>
          <el-button plain size="small" @click="openTenantDialog">联系企业</el-button>
        </div>
      </main>
    </section>

    <!-- 选择企业 -->
    <el-dialog v-model="tenantDialog.visible" title="联系企业" width="520px">
      <el-input
        v-model="tenantDialog.keyword"
        placeholder="搜索企业名称或编码"
        clearable
        class="tenant-search"
        @change="loadTenants"
      >
        <template #prefix>
          <el-icon><Search /></el-icon>
        </template>
      </el-input>

      <div class="tenant-body">
        <p v-if="tenantDialog.loading" class="contact-state">正在加载企业…</p>

        <div v-else-if="tenantDialog.error" class="contact-state">
          <p>{{ tenantDialog.error }}</p>
          <el-button size="small" @click="loadTenants">重试</el-button>
        </div>

        <p v-else-if="tenantDialog.records.length === 0" class="contact-state">
          没有匹配的企业
        </p>

        <template v-else>
          <button
            v-for="tenant in tenantDialog.records"
            :key="tenant.id"
            type="button"
            class="tenant"
            :disabled="Boolean(tenantDialog.startingTenantId) || tenant.status !== 'ACTIVE'"
            @click="openTenant(tenant)"
          >
            <span class="tenant__avatar">{{ initial(tenant.name) }}</span>
            <span class="tenant__main">
              <strong>{{ tenant.name }}</strong>
              <em>
                {{ tenant.code }} · {{ statusLabel(tenant.status) }}
                <template v-if="tenant.contactName"> · {{ tenant.contactName }}</template>
              </em>
            </span>
            <span class="tenant__action">
              <template v-if="tenantDialog.startingTenantId === tenant.id">创建中…</template>
              <template v-else-if="tenant.status !== 'ACTIVE'">已停用</template>
              <template v-else>{{ conversationByTenant[tenant.id] ? '继续会话' : '发起会话' }}</template>
              <el-icon><ArrowRight /></el-icon>
            </span>
          </button>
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

.conv__title {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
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

.chat__meta {
  font-size: 11px;
  color: var(--sd-text-muted);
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

/* 长消息输入区右侧让位给全局 AI 坐席按钮，平台侧没有该按钮，保持默认内边距 */
.chat :deep(.composer__footer) {
  padding-right: 16px;
}

/* 选择企业弹窗 */
.tenant-search {
  margin-bottom: 12px;
}

.tenant-body {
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

.tenant {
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

.tenant:hover {
  background: #f5f8fd;
}

.tenant:disabled {
  cursor: not-allowed;
  opacity: 0.7;
}

.tenant__avatar {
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

.tenant__main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  line-height: 1.4;
}

.tenant__main strong {
  font-size: 13px;
  color: var(--sd-text);
}

.tenant__main em {
  font-style: normal;
  font-size: 11px;
  color: var(--sd-text-muted);
}

.tenant__action {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  flex-shrink: 0;
  font-size: 11px;
  color: var(--sd-primary);
}
</style>
