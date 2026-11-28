import http from './http'

/**
 * 查询当前登录用户的工作台聚合数据。
 *
 * <p>服务端按角色裁剪数据范围，一次返回指标卡、SLA 告警、我的待办、
 * 近 7 天趋势与状态分布，见接口文档 8.3。</p>
 *
 * @returns {Promise<object>} 工作台聚合，见附录 A.22
 */
export function getDashboard() {
  return http.get('/dashboard')
}
