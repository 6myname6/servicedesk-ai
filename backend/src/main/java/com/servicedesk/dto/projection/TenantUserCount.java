package com.servicedesk.dto.projection;

/**
 * 租户账号数投影，对应 {@code sys_user} 按租户分组的计数结果。
 *
 * <p>
 * 属于持久化投影层，只服务于平台侧租户列表与详情的 {@code userCount}；
 * 不对外暴露，也不参与任何租户内业务。
 * </p>
 *
 * @param tenantId  租户 ID
 * @param userCount 该租户的账号数
 */
public record TenantUserCount(Long tenantId, Long userCount) {
}
