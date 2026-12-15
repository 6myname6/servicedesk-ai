package com.servicedesk.controller;

import com.servicedesk.common.api.Result;
import com.servicedesk.service.WsTicketService;
import com.servicedesk.vo.WsTicketVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * WebSocket 连接票据接口，对应接口文档 3.15。
 *
 * <p>
 * 属于接口层，只做响应包装。路径不含 {@code /api}：上下文路径在进入
 * DispatcherServlet 前已被剥离。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ws")
public class WsTicketController {

  /** 票据服务。 */
  private final WsTicketService wsTicketService;

  /**
   * 为当前登录用户签发一次性握手票据。
   *
   * @return 票据与有效期
   */
  @PostMapping("/tickets")
  public Result<WsTicketVO> createTicket() {
    return Result.success(wsTicketService.createTicket());
  }
}
