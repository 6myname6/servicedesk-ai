import http from './http'

/**
 * WebSocket 握手票据接口，对应接口文档 3.15。
 *
 * <p>票据一次性且 60 秒过期，只用于握手；JWT 不拼进连接 URL，
 * 避免被访问日志或反向代理记录。</p>
 */
export const wsApi = {
  /**
   * 换取 WebSocket 握手票据。
   *
   * @param {object} [config] 额外的 axios 配置
   * @returns {Promise<{ticket: string, expiresIn: number}>} 一次性票据与有效期（秒）
   */
  createTicket(config = {}) {
    return http.post('/ws/tickets', null, config)
  }
}
