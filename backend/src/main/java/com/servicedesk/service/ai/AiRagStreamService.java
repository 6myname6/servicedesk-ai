package com.servicedesk.service.ai;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.servicedesk.dto.request.ai.AiRagChatRequest;

/**
 * 对话模式流式知识问答业务接口（AI-02，接口 7.7）。
 *
 * <p>
 * 属于业务接口层。编排顺序：预处理（领域门控 + 改写）→ 记忆召回 → Qdrant 混合检索 →
 * Prompt 拼装 → 流式调模型 → 异步落库；领域外短路与模型失败均按 SSE 事件协议返回。
 * </p>
 */
public interface AiRagStreamService {

    /**
     * 发起一次流式问答。
     *
     * <p>
     * 参数校验与会话归属校验在调用线程同步完成，失败抛业务异常由全局异常处理器返回普通 JSON
     * （400 / 404 / 503）；校验通过后创建 70s 超时的 {@link SseEmitter} 并提交到流式线程池，
     * 立即返回，事件推送在流式线程执行。
     * </p>
     *
     * @param request 问答入参，question 必填且不超过 2000 字
     * @return SSE 发射器
     * @throws com.servicedesk.common.exception.BusinessException 未登录 401、问题为空 400、
     *                                                             topK 越界 400、
     *                                                             会话不存在 / 过期 / 不属于本人 404、
     *                                                             流式线程池已满 503
     */
    SseEmitter stream(AiRagChatRequest request);
}
