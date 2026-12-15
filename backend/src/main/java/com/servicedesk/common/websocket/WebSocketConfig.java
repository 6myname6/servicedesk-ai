package com.servicedesk.common.websocket;

import com.servicedesk.common.config.WsProperties;
import com.servicedesk.security.WsHandshakeInterceptor;
import lombok.RequiredArgsConstructor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

import java.util.List;

/**
 * WebSocket 配置：注册私信通知通道与容器级限制。
 *
 * <p>
 * 属于公共配置层。握手路径为 {@code /ws/notifications}，实际访问地址带上下文路径
 * {@code /api}；握手鉴权由 {@link WsHandshakeInterceptor} 完成，不走 MVC 拦截器。
 * </p>
 *
 * <p>
 * 容器限制与开发文档 7.23.6 一致：单帧最大 4KB，90 秒无任何帧则关闭连接；
 * 客户端每 25 秒发送 {@code PING} 续命。帧大小在连接建立时设置，
 * 空闲关闭由处理器的定时任务完成，避免依赖 Servlet 容器的 WebSocket 扩展。
 * </p>
 */
@Configuration
@EnableWebSocket
@RequiredArgsConstructor
public class WebSocketConfig implements WebSocketConfigurer {

  /** 通知通道处理器。 */
  private final NotificationWebSocketHandler notificationWebSocketHandler;

  /** 握手拦截器。 */
  private final WsHandshakeInterceptor wsHandshakeInterceptor;

  /** WebSocket 配置。 */
  private final WsProperties wsProperties;

  /**
   * 注册通知通道与握手拦截器。
   *
   * @param registry WebSocket 处理器注册表
   */
  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(notificationWebSocketHandler, "/ws/notifications")
        .addInterceptors(wsHandshakeInterceptor)
        .setAllowedOriginPatterns(allowedOrigins());
  }

  /**
   * 取允许的 Origin，未配置时默认全部放行。
   *
   * @return Origin 数组
   */
  private String[] allowedOrigins() {
    List<String> configured = wsProperties.allowedOrigins();
    if (configured == null || configured.isEmpty()) {
      return new String[] {"*"};
    }
    return configured.toArray(String[]::new);
  }
}
