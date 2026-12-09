package com.servicedesk.controller;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.ai.AiRagChatRequest;
import com.servicedesk.service.ai.AiRagService;
import com.servicedesk.vo.AiRagChatVO;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识库问答入口（接口文档 7.3）。
 *
 * <p>
 * 属于接口层，只做参数绑定、{@code @Valid} 校验与响应包装。
 * 路径前缀由 {@code server.servlet.context-path=/api} 提供，这里不再写 {@code /api}。
 * </p>
 *
 * <p>
 * 权限是「登录用户」：知识库文章对所有角色可见，这里不判数据范围；
 * 会话归属由 Service 通过 userId 绑定的 key 校验，越权与过期统一 404。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai/rag")
public class AiRagController {

    /** 知识库问答业务服务 */
    private final AiRagService aiRagService;

    /**
     * 面向知识库提问，返回答案与会话 ID。
     *
     * <p>
     * 只记录会话 ID，不记录问题与答案原文：AI 工程基线要求日志不落完整 prompt 与回答。
     * </p>
     *
     * @param request 问答入参，question 必填且不超过 2000 字
     * @return 会话 ID、答案、引用列表与无命中标记
     */
    @PostMapping("/chat")
    public Result<AiRagChatVO> chat(@RequestBody @Valid AiRagChatRequest request) {
        log.debug("收到知识库问答请求，conversationId={}", request.getConversationId());
        return Result.success(aiRagService.chat(request));
    }
}
