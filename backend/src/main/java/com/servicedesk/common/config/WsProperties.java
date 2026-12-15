package com.servicedesk.common.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * WebSocket 配置项，对应 {@code application.yml} 中的 {@code app.ws} 前缀。
 *
 * <p>
 * 属于公共配置层。允许来源用于握手阶段的 Origin 校验；票据有效期与接口文档 3.15
 * 约定的 60 秒保持一致。
 * </p>
 *
 * @param allowedOrigins  允许的 Origin，多个用逗号分隔；为空时按 {@code *} 处理
 * @param ticketTtlSeconds 握手票据有效期（秒）
 */
@ConfigurationProperties(prefix = "app.ws")
public record WsProperties(List<String> allowedOrigins, long ticketTtlSeconds) {
}
