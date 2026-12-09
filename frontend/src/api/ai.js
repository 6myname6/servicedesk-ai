import http from './http'

/**
 * AI 请求超时上限。
 *
 * <p>后端模型调用与各场景统一为 60 秒，前端必须比它长，否则后端还没来得及返回 503，
 * 前端就先按超时断开，用户只看到「网络异常」；这里留 10 秒网络余量。</p>
 */
const AI_TIMEOUT = 70000

/**
 * 建单分类 / 定级 / 摘要（接口文档 7.1）。
 *
 * <p>AI 失败不阻塞建单，因此标记 silent：错误提示由调用方决定是否展示。</p>
 *
 * @param {{title: string, description: string, imageUrls?: string[], deviceId?: number}} payload 分类入参
 * @returns {Promise<object>} 分类结果，见接口文档附录 A.15
 */
export function classifyTicket(payload) {
  return http.post('/ai/tickets/classify', payload, { silent: true, timeout: AI_TIMEOUT })
}

/**
 * 工单知识推荐（接口文档 7.2）。
 *
 * <p>为数据范围内用户，越权与不存在统一 404；不传 topK 时后端按默认 5 条处理。</p>
 *
 * @param {number|string} ticketId 工单 ID
 * @param {number} [topK] 引用条数，取值 1-10
 * @returns {Promise<{answer: string, citations: object[], noAnswer: boolean}>} 建议正文、引用与无命中标记
 */
export function suggestForTicket(ticketId, topK) {
  const body = topK ? { topK } : {}
  return http.post(`/ai/tickets/${ticketId}/suggest`, body, { silent: true, timeout: AI_TIMEOUT })
}

/**
 * 知识库多轮问答（接口文档 7.3）。
 *
 * <p>会话 ID 由服务端生成，前端必须原样回传；不存在、已过期或不属于本人统一返回 404。</p>
 *
 * @param {{question: string, conversationId?: string, topK?: number}} payload 问答入参
 * @returns {Promise<{conversationId: string, answer: string, citations: object[], noAnswer: boolean}>} 答案与会话 ID
 */
export function ragChat(payload) {
  return http.post('/ai/rag/chat', payload, { silent: true, timeout: AI_TIMEOUT })
}
