package com.servicedesk.service;

import com.servicedesk.vo.WsTicketVO;

/**
 * WebSocket 票据服务，对应接口文档 3.15。
 *
 * <p>
 * 属于业务接口层。票据只用于握手，签发接口必须登录。
 * </p>
 */
public interface WsTicketService {

  /**
   * 为当前登录用户签发一次性握手票据。
   *
   * @return 票据与有效期
   * @throws com.servicedesk.common.exception.BusinessException Redis 不可用时抛 503
   */
  WsTicketVO createTicket();
}
