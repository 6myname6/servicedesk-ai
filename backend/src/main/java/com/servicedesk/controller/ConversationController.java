package com.servicedesk.controller;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.conversation.ConversationDirectRequest;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.service.ConversationDirectService;
import com.servicedesk.service.ConversationQueryService;
import com.servicedesk.service.ConversationService;
import com.servicedesk.service.ConversationUnreadService;
import com.servicedesk.service.PlatformConversationService;
import com.servicedesk.vo.ContactVO;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;
import com.servicedesk.vo.UnreadSummaryVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 私信会话接口，对应接口文档 3.8 ~ 3.12。
 *
 * <p>
 * 属于接口层，只做参数绑定、{@code @Valid} 校验与响应包装。
 * 会话参与方、只读与关系白名单全部由业务层判定；所有接口登录即可，
 * 不按角色拦截，避免给管理员留下「可读全部私信」的错觉。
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
@RequestMapping("/conversations")
public class ConversationController {

    /** 发送服务。 */
    private final ConversationService conversationService;

    /** 查询服务。 */
    private final ConversationQueryService conversationQueryService;

    /** 直聊服务。 */
    private final ConversationDirectService conversationDirectService;

    /** 未读服务。 */
    private final ConversationUnreadService conversationUnreadService;

    /** 平台会话服务，企业侧发起入口使用。 */
    private final PlatformConversationService platformConversationService;

    /**
     * 查询当前用户的未读汇总，对应接口文档 3.13。
     *
     * @return 是否存在未读与存在未读的会话 ID
     */
    @GetMapping("/unread")
    public Result<UnreadSummaryVO> getUnreadSummary() {
        log.debug("收到未读汇总请求");
        return Result.success(conversationUnreadService.getUnreadSummary());
    }

    /**
     * 标记会话已读，对应接口文档 3.14。
     *
     * @param id      会话 ID
     * @param request 已读入参
     * @return 无数据的成功响应
     */
    @PostMapping("/{id}/read")
    public Result<Void> markRead(@PathVariable Long id,
            @Valid @RequestBody ConversationReadRequest request) {
        log.debug("收到标记已读请求, conversationId={}, lastMessageId={}",
                id, request.getLastMessageId());
        conversationUnreadService.markRead(id, request);
        return Result.success();
    }

    /**
     * 查询当前用户的会话列表。
     *
     * @param query 分页参数
     * @return 按最后消息时间倒序的会话分页
     */
    @GetMapping
    public Result<PageResult<ConversationVO>> pageConversations(
            @Valid ConversationQueryRequest query) {
        log.debug("收到会话列表请求, page={}, size={}", query.getPage(), query.getSize());
        return Result.success(conversationQueryService.pageConversations(query));
    }

    /**
     * 查询会话消息。
     *
     * @param id    会话 ID
     * @param query 分页参数
     * @return 消息分页
     */
    @GetMapping("/{id}/messages")
    public Result<PageResult<ConversationMessageVO>> pageMessages(
            @PathVariable Long id,
            @Valid ConversationMessageQueryRequest query) {
        log.debug("收到会话消息请求, conversationId={}, page={}, size={}",
                id, query.getPage(), query.getSize());
        return Result.success(conversationQueryService.pageMessages(id, query));
    }

    /**
     * 发送消息。
     *
     * @param id      会话 ID
     * @param request 发送入参
     * @return 已落库的消息
     */
    @PostMapping("/{id}/messages")
    public Result<ConversationMessageVO> sendMessage(
            @PathVariable Long id,
            @Valid @RequestBody ConversationMessageSendRequest request) {
        log.debug("收到发送私信请求, conversationId={}, type={}", id, request.getType());
        return Result.success(conversationService.send(id, request));
    }

    /**
     * 查询可联系人。
     *
     * @return 可联系人列表
     */
    @GetMapping("/contacts")
    public Result<List<ContactVO>> listContacts() {
        log.debug("收到可联系人列表请求");
        return Result.success(conversationQueryService.listContacts());
    }

    /**
     * 发起或获取组织直聊。
     *
     * @param request 发起入参
     * @return 会话视图
     */
    @PostMapping("/direct")
    public Result<ConversationVO> startDirect(
            @Valid @RequestBody ConversationDirectRequest request) {
        log.debug("收到发起直聊请求, targetUserId={}", request.getTargetUserId());
        return Result.success(conversationDirectService.startDirect(request));
    }

    /**
     * 企业侧发起或获取平台会话，对应接口文档 3.17。
     *
     * <p>只有企业联系人（租户首个管理员）可调用，对方固定为平台管理员，不需要入参。</p>
     *
     * @return 会话视图
     */
    @PostMapping("/platform")
    public Result<ConversationVO> startPlatform() {
        log.debug("收到企业侧发起平台会话请求");
        return Result.success(platformConversationService.startByTenant());
    }
}
