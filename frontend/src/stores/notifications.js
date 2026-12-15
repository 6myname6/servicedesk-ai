import { defineStore } from 'pinia'

import { conversationApi } from '@/api/conversations'

/**
 * 私信未读状态 store。
 *
 * <p>只保存「哪些会话存在未读」与当前打开的会话 ID，不保存未读条数；
 * 侧栏红点与会话项红点都从这里派生，服务端 3.13 是唯一事实来源。</p>
 */
export const useNotificationsStore = defineStore('notifications', {
  state: () => ({
    /** 存在未读的会话 ID 列表。 */
    unreadConversationIds: [],
    /** 当前正在查看的会话 ID，用于新消息到达时立即标记已读。 */
    activeConversationId: null
  }),

  getters: {
    /** 是否存在任意未读，侧栏「消息」红点依据。 */
    hasUnread: (state) => state.unreadConversationIds.length > 0,
    /**
     * 判断指定会话是否存在未读。
     *
     * @param {number} conversationId 会话 ID
     * @returns {boolean} true 表示需要展示会话项红点
     */
    isUnread: (state) => (conversationId) =>
      state.unreadConversationIds.includes(conversationId)
  },

  actions: {
    /**
     * 拉取未读汇总并覆盖本地状态。
     *
     * <p>失败时保留现有红点，等待 WebSocket 事件或下一轮轮询修正，
     * 避免一次网络抖动把所有红点误清空。</p>
     *
     * @param {object} [config] 额外 axios 配置，轮询时传 `{ silent: true }`
     * @returns {Promise<void>}
     */
    async refreshSummary(config = {}) {
      try {
        const data = await conversationApi.unreadSummary(config)
        this.unreadConversationIds = data?.conversationIds || []
      } catch {
        // 保留现有状态，等待下一次同步
      }
    },

    /**
     * 应用新消息事件：把会话加入未读集合。
     *
     * @param {{conversationId: number}} event WebSocket MESSAGE 事件
     */
    applyMessage(event) {
      const conversationId = event?.conversationId
      if (!conversationId || this.unreadConversationIds.includes(conversationId)) {
        return
      }
      this.unreadConversationIds = [...this.unreadConversationIds, conversationId]
    },

    /**
     * 应用已读事件：把会话移出未读集合，重复事件幂等。
     *
     * @param {{conversationId: number}} event WebSocket READ 事件
     */
    applyRead(event) {
      const conversationId = event?.conversationId
      if (!conversationId) {
        return
      }
      this.markReadLocal(conversationId)
    },

    /**
     * 本机已读后立即移除红点，不等待服务端事件。
     *
     * @param {number} conversationId 会话 ID
     */
    markReadLocal(conversationId) {
      this.unreadConversationIds = this.unreadConversationIds.filter(
        (item) => item !== conversationId
      )
    },

    /**
     * 记录当前打开的会话，供新消息到达时判断是否需要立即已读。
     *
     * @param {number|null} conversationId 会话 ID，离开时传 null
     */
    setActiveConversation(conversationId) {
      this.activeConversationId = conversationId || null
    },

    /** 清空未读状态，登出或被顶下线时调用。 */
    clear() {
      this.unreadConversationIds = []
      this.activeConversationId = null
    }
  }
})
