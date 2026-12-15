package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

/**
 * WebSocket 握手票据视图，对应接口文档 3.15。
 *
 * <p>
 * 属于接口出参层。票据一次性且短时有效，只用于握手；JWT 不拼进连接 URL。
 * </p>
 */
@Getter
@Builder
public class WsTicketVO {

  /** 一次性握手票据。 */
  private final String ticket;

  /** 有效期（秒），固定 60。 */
  private final long expiresIn;
}
