import http from './http'

/**
 * 平台侧租户管理接口，对应接口文档第 10 章。
 *
 * <p>只允许平台管理员调用，租户内角色调用会返回 403。</p>
 */
export const tenantApi = {
  /**
   * 分页查询租户。
   *
   * @param {{keyword?: string, status?: string, page?: number, size?: number}} params 查询条件
   * @returns {Promise<{total: number, records: object[]}>} 租户分页
   */
  page(params) {
    return http.get('/platform/tenants', { params })
  },

  /**
   * 开通租户并创建首个管理员。
   *
   * @param {object} payload 租户与管理员信息
   * @returns {Promise<object>} 新建租户
   */
  create(payload) {
    return http.post('/platform/tenants', payload)
  },

  /**
   * 查询租户详情。
   *
   * @param {number} tenantId 租户 ID
   * @returns {Promise<object>} 租户详情
   */
  detail(tenantId) {
    return http.get(`/platform/tenants/${tenantId}`)
  },

  /**
   * 启用 / 停用租户。
   *
   * @param {number} tenantId 租户 ID
   * @param {'ACTIVE'|'SUSPENDED'} status 目标状态
   * @returns {Promise<object>} 更新后的租户
   */
  updateStatus(tenantId, status) {
    return http.patch(`/platform/tenants/${tenantId}/status`, { status })
  }
}
