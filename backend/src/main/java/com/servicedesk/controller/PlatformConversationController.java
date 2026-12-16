package com.servicedesk.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.dto.request.conversation.PlatformConversationStartRequest;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.RequiredRole;
import com.servicedesk.service.PlatformConversationService;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.PlatformConversationVO;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 平台会话接口，对应接口文档第 10.5 节（F-08）。
 *
 * <p>
 * 属于接口层，只做参数绑定、{@code @Valid} 校验与响应包装。类级 {@link RequiredRole}
 * 固定为平台管理员，与企业侧 {@code /conversations} 完全分离：平台账号调企业侧接口仍由
 * {@code RoleInterceptor} 拒绝，租户内角色调本组接口同样 403。
 * </p>
 *
 * <p>
 * 路径不含 {@code /api}：{@code server.servlet.context-path} 在进入 DispatcherServlet
 * 前已被剥离。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/platform/conversations")
@RequiredRole(Role.PLATFORM_ADMIN)
public class PlatformConversationController {

    /** 平台会话服务。 */
    private final PlatformConversationService platformConversationService;

    /**
     * 分页查询当前平台管理员参与的平台会话。
     *
     * @param query 分页参数
     * @return 按最后消息时间倒序的会话分页
     */
    @GetMapping
    public Result<PageResult<PlatformConversationVO>> page(@Valid ConversationQueryRequest query) {
        log.debug("收到平台会话列表请求, page={}, size={}", query.getPage(), query.getSize());
        return Result.success(platformConversationService.page(query));
    }

    /**
     * 发起或获取指定企业的平台会话。
     *
     * @param request 目标租户
     * @return 会话视图
     */
    @PostMapping
    public Result<PlatformConversationVO> start(
            @Valid @RequestBody PlatformConversationStartRequest request) {
        log.debug("收到发起平台会话请求, tenantId={}", request.getTenantId());
        return Result.success(platformConversationService.start(request));
    }

    /**
     * 查询平台会话消息。
     *
     * @param id    会话 ID
     * @param query 分页参数
     * @return 消息分页
     */
    @GetMapping("/{id}/messages")
    public Result<PageResult<ConversationMessageVO>> pageMessages(@PathVariable Long id,
            @Valid ConversationMessageQueryRequest query) {
        log.debug("收到平台会话消息请求, conversationId={}, page={}, size={}",
                id, query.getPage(), query.getSize());
        return Result.success(platformConversationService.pageMessages(id, query));
    }

    /**
     * 发送消息。
     *
     * @param id      会话 ID
     * @param request 发送入参
     * @return 已落库的消息
     */
    @PostMapping("/{id}/messages")
    public Result<ConversationMessageVO> sendMessage(@PathVariable Long id,
            @Valid @RequestBody ConversationMessageSendRequest request) {
        log.debug("收到发送平台消息请求, conversationId={}, type={}", id, request.getType());
        return Result.success(platformConversationService.send(id, request));
    }

    /**
     * 标记会话已读。
     *
     * @param id      会话 ID
     * @param request 已读入参
     * @return 无数据的成功响应
     */
    @PostMapping("/{id}/read")
    public Result<Void> markRead(@PathVariable Long id,
            @Valid @RequestBody ConversationReadRequest request) {
        log.debug("收到平台会话标记已读请求, conversationId={}, lastMessageId={}",
                id, request.getLastMessageId());
        platformConversationService.markRead(id, request);
        return Result.success();
    }
}
