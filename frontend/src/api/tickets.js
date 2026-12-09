import http from './http'

/**
 * 新建工单。
 *
 * @param {object} payload TicketCreateRequest，见接口文档 2.2
 * @returns {Promise<object>} 建单后的工单详情（含工单号与 SLA deadline）
 */
export function createTicket(payload) {
  return http.post('/tickets', payload)
}

/**
 * 分页查询工单，数据范围由后端按当前登录身份裁剪。
 *
 * @param {object} params 关键词、状态、紧急度、分类、我相关与分页参数
 * @returns {Promise<{records: object[], total: number, curPage: number, pageSize: number, pages: number}>}
 */
export function pageTickets(params) {
  return http.get('/tickets', { params })
}

/**
 * 查询工单详情。
 *
 * @param {number|string} id 工单 ID
 * @returns {Promise<object>} 工单详情，见接口文档 2.3 与附录 A.8
 */
export function getTicketDetail(id) {
  return http.get(`/tickets/${id}`)
}

/**
 * 编辑工单。
 *
 * <p>五个业务字段均可选，不传保留原值；{@code version} 必填用于乐观锁。
 * 报修人仅未派单前可改，主管与管理员在工单结束前可改。</p>
 *
 * @param {number|string} id 工单 ID
 * @param {{title?: string, description?: string, category?: string, urgency?: string, deviceId?: number, version: number}} payload 编辑入参
 * @returns {Promise<object>} 编辑后的工单详情
 */
export function updateTicket(id, payload) {
  return http.put(`/tickets/${id}`, payload)
}

/**
 * 查询工单时间线，后端已按角色过滤内部备注。
 *
 * @param {number|string} id 工单 ID
 * @returns {Promise<object[]>} 事件列表，按时间正序
 */
export function getTicketEvents(id) {
  return http.get(`/tickets/${id}/events`)
}

/**
 * 查询工单评价。
 *
 * @param {number|string} id 工单 ID
 * @returns {Promise<object|null>} 评价；未评价时为 null
 */
export function getTicketFeedback(id) {
  return http.get(`/tickets/${id}/feedback`)
}

/**
 * 追加处理记录或内部备注。
 *
 * @param {number|string} id 工单 ID
 * @param {{content: string, internal?: boolean}} payload 正文与内部备注标记
 * @returns {Promise<object>} 新写入的事件
 */
export function addTicketComment(id, payload) {
  return http.post(`/tickets/${id}/comments`, payload)
}

/**
 * 派单。
 *
 * @param {number|string} id 工单 ID
 * @param {{assigneeId: number, comment?: string, version: number}} payload 工程师、备注与版本号
 * @returns {Promise<object>} 派单后的工单详情
 */
export function assignTicket(id, payload) {
  return http.post(`/tickets/${id}/assign`, payload)
}

/**
 * 状态迁移。
 *
 * @param {number|string} id 工单 ID
 * @param {{targetStatus: string, comment?: string, version: number}} payload 目标状态、备注与版本号
 * @returns {Promise<object>} 迁移后的工单详情
 */
export function transitionTicket(id, payload) {
  return http.patch(`/tickets/${id}/status`, payload)
}

/**
 * 取消工单。
 *
 * @param {number|string} id 工单 ID
 * @param {{reason: string, version: number}} payload 取消原因与版本号
 * @returns {Promise<object>} 取消后的工单详情
 */
export function cancelTicket(id, payload) {
  return http.post(`/tickets/${id}/cancel`, payload)
}

/**
 * 提交报修人评价。
 *
 * @param {number|string} id 工单 ID
 * @param {{score: number, comment?: string}} payload 评分与评价内容
 * @returns {Promise<object>} 新建的评价
 */
export function submitTicketFeedback(id, payload) {
  return http.post(`/tickets/${id}/feedback`, payload)
}

/**
 * 查询当前用户可派单的工程师候选人。
 *
 * @returns {Promise<object[]>} 工程师列表，含 id、displayName、teamId、teamName
 */
export function listAssignableEngineers() {
  return http.get('/engineers')
}
