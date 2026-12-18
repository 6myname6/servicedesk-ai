package com.servicedesk.controller;

import java.util.List;

import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.service.ai.AiRagSessionService;
import com.servicedesk.vo.ChatMessageVO;
import com.servicedesk.vo.ChatSessionVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 对话模式历史会话与清空长期记忆入口（接口文档 7.8 / 7.9 / 7.10）。
 *
 * <p>
 * 属于接口层，只做参数绑定与响应包装。所有接口登录即可，只操作当前登录用户自己的会话与记忆；
 * 会话不存在、已过期或不属于本人统一 404。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai/rag")
public class AiRagSessionController {

    /** 历史会话与记忆管理业务服务。 */
    private final AiRagSessionService aiRagSessionService;

    /**
     * 查询当前用户的历史会话，按最后活跃时间倒序。
     *
     * @param page 页码，默认 1
     * @param size 每页条数，默认 10，上限 100
     * @return 会话分页结果
     */
    @GetMapping("/sessions")
    public Result<PageResult<ChatSessionVO>> listSessions(
            @RequestParam(defaultValue = "1") Integer page,
            @RequestParam(defaultValue = "10") Integer size) {
        log.debug("收到历史会话列表请求，page={}, size={}", page, size);
        return Result.success(aiRagSessionService.listSessions(page, size));
    }

    /**
     * 查询某次会话的全部消息，按时间正序。
     *
     * @param conversationId 会话 ID
     * @return 消息列表
     */
    @GetMapping("/sessions/{conversationId}/messages")
    public Result<List<ChatMessageVO>> listMessages(@PathVariable String conversationId) {
        log.debug("收到会话消息查询请求，conversationId={}", conversationId);
        return Result.success(aiRagSessionService.listMessages(conversationId));
    }

    /**
     * 清空当前用户的长期记忆，不影响知识库检索与历史会话。
     *
     * @return 无数据的成功响应
     */
    @DeleteMapping("/memory")
    public Result<Void> clearMemory() {
        log.debug("收到清空长期记忆请求");
        aiRagSessionService.clearMemory();
        return Result.success();
    }
}
