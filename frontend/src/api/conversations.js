import http from './http'

/**
 * 私信接口，对应接口文档 3.5、3.6、3.8 - 3.12（F-06 / F-07）。
 *
 * <p>工单私信（`/tickets/{id}/messages`）与会话入口（`/conversations`）共用
 * 同一套消息结构；权限、只读与关系白名单全部由后端判定，前端只按只读标记
 * 与参与方身份隐藏入口。</p>
 */
export const conversationApi = {
  /**
   * 分页查询当前用户参与的会话，按最后消息时间倒序。
   *
   * @param {{page?: number, size?: number}} params 分页参数
   * @param {object} [config] 额外的 axios 配置，例如轮询时传 `{ silent: true }`
   * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>} 会话分页
   */
  page(params, config = {}) {
    return http.get('/conversations', { params, ...config })
  },

  /**
   * 查询本人参与会话的未读汇总，对应接口文档 3.13。
   *
   * @param {object} [config] 额外的 axios 配置，轮询时传 `{ silent: true }`
   * @returns {Promise<{hasUnread: boolean, conversationIds: number[]}>} 未读汇总，见附录 A.26
   */
  unreadSummary(config = {}) {
    return http.get('/conversations/unread', config)
  },

  /**
   * 推进会话已读游标，对应接口文档 3.14。
   *
   * @param {number} id 会话 ID
   * @param {number} lastMessageId 实际看到的最后一条消息 ID
   * @returns {Promise<null>} 无返回数据
   */
  markRead(id, lastMessageId) {
    return http.post(`/conversations/${id}/read`, { lastMessageId })
  },

  /**
   * 分页查询会话消息，后端按时间倒序返回，前端翻转后正序展示。
   *
   * @param {number} id 会话 ID
   * @param {{page?: number, size?: number}} params 分页参数
   * @param {object} [config] 额外的 axios 配置
   * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>} 消息分页
   */
  pageMessages(id, params, config = {}) {
    return http.get(`/conversations/${id}/messages`, { params, ...config })
  },

  /**
   * 向会话发送文本或图片消息。
   *
   * @param {number} id 会话 ID
   * @param {{type: string, content?: string, imageUrl?: string}} payload 发送入参
   * @returns {Promise<object>} 已落库的消息，见接口文档附录 A.21
   */
  sendMessage(id, payload) {
    return http.post(`/conversations/${id}/messages`, payload)
  },

  /**
   * 查询可联系人，范围由后端按关系白名单裁剪。
   *
   * @param {object} [config] 额外的 axios 配置
   * @returns {Promise<object[]>} 可联系人列表，见接口文档附录 A.24
   */
  contacts(config = {}) {
    return http.get('/conversations/contacts', config)
  },

  /**
   * 发起或获取组织直聊，同一对用户命中已有会话时直接返回。
   *
   * @param {number} targetUserId 对方用户 ID
   * @returns {Promise<object>} 会话视图，见接口文档附录 A.23
   */
  startDirect(targetUserId) {
    return http.post('/conversations/direct', { targetUserId })
  },

  /**
   * 企业侧发起或获取平台会话，对应接口文档 3.17。
   *
   * <p>只有企业联系人（租户首个管理员）可调用，对方固定为平台管理员，无需入参。</p>
   *
   * @returns {Promise<object>} 会话视图，见接口文档附录 A.23；重复发起返回已有会话
   */
  startPlatform() {
    return http.post('/conversations/platform')
  },

  /**
   * 通过工单入口分页查询私信。
   *
   * @param {number} ticketId 工单 ID
   * @param {{page?: number, size?: number}} params 分页参数
   * @param {object} [config] 额外的 axios 配置
   * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>} 消息分页
   */
  pageTicketMessages(ticketId, params, config = {}) {
    return http.get(`/tickets/${ticketId}/messages`, { params, ...config })
  },

  /**
   * 通过工单入口发送私信，首次发送时后端懒创建会话。
   *
   * @param {number} ticketId 工单 ID
   * @param {{type: string, content?: string, imageUrl?: string}} payload 发送入参
   * @returns {Promise<object>} 已落库的消息
   */
  sendTicketMessage(ticketId, payload) {
    return http.post(`/tickets/${ticketId}/messages`, payload)
  }
}

/**
 * 平台会话接口，对应接口文档 10.5（F-08）。
 *
 * <p>只允许平台管理员调用。会话归属企业租户：企业侧在普通消息中心里读写，
 * 平台侧走本组接口跨租户读写；参与方校验与只读判定仍由后端完成。</p>
 */
export const platformConversationApi = {
  /**
   * 分页查询当前平台管理员参与的平台会话。
   *
   * @param {{page?: number, size?: number}} params 分页参数
   * @param {object} [config] 额外的 axios 配置，例如轮询时传 `{ silent: true }`
   * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>} 会话分页
   */
  page(params, config = {}) {
    return http.get('/platform/conversations', { params, ...config })
  },

  /**
   * 发起或获取与指定企业的会话，同一企业重复发起返回已有会话。
   *
   * @param {number} tenantId 企业租户 ID
   * @returns {Promise<object>} 会话视图，见接口文档附录 A.28
   */
  start(tenantId) {
    return http.post('/platform/conversations', { tenantId })
  },

  /**
   * 分页查询平台会话消息，后端按时间倒序返回，前端翻转后正序展示。
   *
   * @param {number} id 会话 ID
   * @param {{page?: number, size?: number}} params 分页参数
   * @param {object} [config] 额外的 axios 配置
   * @returns {Promise<{records: object[], total: number}>} 消息分页
   */
  pageMessages(id, params, config = {}) {
    return http.get(`/platform/conversations/${id}/messages`, { params, ...config })
  },

  /**
   * 向平台会话发送文本消息。
   *
   * @param {number} id 会话 ID
   * @param {{type: string, content: string}} payload 发送入参
   * @returns {Promise<object>} 已落库的消息
   */
  sendMessage(id, payload) {
    return http.post(`/platform/conversations/${id}/messages`, payload)
  },

  /**
   * 推进平台会话的已读游标。
   *
   * @param {number} id 会话 ID
   * @param {number} lastMessageId 实际看到的最后一条消息 ID
   * @returns {Promise<null>} 无返回数据
   */
  markRead(id, lastMessageId) {
    return http.post(`/platform/conversations/${id}/read`, { lastMessageId })
  }
}
