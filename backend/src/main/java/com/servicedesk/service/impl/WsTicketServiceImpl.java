package com.servicedesk.service.impl;

import com.servicedesk.common.config.WsProperties;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.security.WsTicketStore;
import com.servicedesk.service.WsTicketService;
import com.servicedesk.vo.WsTicketVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;

/**
 * WebSocket 票据服务实现，对应接口文档 3.15。
 *
 * <p>
 * 属于业务实现层。票据签发的唯一依赖是 Redis，写入失败按 503 返回，
 * 与登录频控、有效登录指纹的 fail-closed 口径一致。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WsTicketServiceImpl implements WsTicketService {

  /** 票据存储。 */
  private final WsTicketStore wsTicketStore;

  /** WebSocket 配置，提供有效期。 */
  private final WsProperties wsProperties;

  /**
   * 为当前登录用户签发一次性握手票据。
   *
   * @return 票据与有效期
   * @throws BusinessException 未登录 401；Redis 不可用 503
   */
  @Override
  public WsTicketVO createTicket() {
    Long userId = UserContext.getUserId();
    try {
      String ticket = wsTicketStore.issue(userId);
      return WsTicketVO.builder()
          .ticket(ticket)
          .expiresIn(wsProperties.ticketTtlSeconds())
          .build();
    } catch (DataAccessException e) {
      log.error("签发 WebSocket 票据失败：Redis 不可用, userId={}", userId, e);
      throw new BusinessException(503, "服务暂时不可用，请稍后重试");
    }
  }
}
