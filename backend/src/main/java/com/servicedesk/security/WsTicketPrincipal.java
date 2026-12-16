package com.servicedesk.security;

/**
 * WebSocket 票据解析出的连接主体。
 *
 * <p>
 * 属于鉴权基础设施层的值对象。票据签发时把用户与其租户一起写入，
 * 握手阶段原样取出并绑定到会话，推送前再按租户比对，
 * 避免 userId 相同但租户不同的连接串推。
 * </p>
 *
 * @param userId   登录用户 ID
 * @param tenantId 所属租户 ID
 */
public record WsTicketPrincipal(Long userId, Long tenantId) {
}
