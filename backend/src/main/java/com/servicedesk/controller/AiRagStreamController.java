package com.servicedesk.controller;

import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.service.ai.AiRagStreamService;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 对话模式流式知识问答入口（接口文档 7.7）。
 *
 * <p>
 * 属于接口层，只做参数绑定、{@code @Valid} 校验与返回 {@link SseEmitter}。
 * 参数校验与会话归属校验在写出第一帧之前由服务层同步完成，失败仍返回普通 JSON 错误响应；
 * 写出第一帧之后的任何失败都通过 {@code error} 事件返回，HTTP 状态码不再变化。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai/rag")
public class AiRagStreamController {

    /** 流式问答业务服务。 */
    private final AiRagStreamService aiRagStreamService;

    /**
     * 流式提问，逐段返回回答；引用先于正文推送。
     *
     * <p>
     * 日志只记录会话 ID，不记录问题与答案原文，避免业务内容进日志。
     * </p>
     *
     * @param request 问答入参，question 必填且不超过 2000 字
     * @return SSE 发射器
     */
    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream(@RequestBody @Valid AiRagChatRequest request) {
        log.debug("收到流式知识问答请求，conversationId={}", request.getConversationId());
        return aiRagStreamService.stream(request);
    }
}
