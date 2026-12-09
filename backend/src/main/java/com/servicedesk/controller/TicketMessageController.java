package com.servicedesk.controller;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.service.ConversationQueryService;
import com.servicedesk.service.ConversationService;
import com.servicedesk.vo.ConversationMessageVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工单私信入口，对应接口文档 3.5 / 3.6。
 *
 * <p>
 * 属于接口层。路径保留在 {@code /tickets/{id}/messages}，内部映射到该工单当前的
 * {@code TICKET} 会话；权限仍是会话参与方，主管与管理员不可读写。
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
@RequestMapping("/tickets")
public class TicketMessageController {

    /** 发送服务。 */
    private final ConversationService conversationService;

    /** 查询服务。 */
    private final ConversationQueryService conversationQueryService;

    /**
     * 通过工单入口查询私信。
     *
     * @param id    工单 ID
     * @param query 分页参数
     * @return 消息分页；未派单或尚无会话时为空分页
     */
    @GetMapping("/{id}/messages")
    public Result<PageResult<ConversationMessageVO>> pageMessages(
            @PathVariable Long id,
            @Valid ConversationMessageQueryRequest query) {
        log.debug("收到工单私信查询请求, ticketId={}, page={}, size={}",
                id, query.getPage(), query.getSize());
        return Result.success(conversationQueryService.pageTicketMessages(id, query));
    }

    /**
     * 通过工单入口发送私信。
     *
     * @param id      工单 ID
     * @param request 发送入参
     * @return 已落库的消息
     */
    @PostMapping("/{id}/messages")
    public Result<ConversationMessageVO> sendMessage(
            @PathVariable Long id,
            @Valid @RequestBody ConversationMessageSendRequest request) {
        log.debug("收到工单私信发送请求, ticketId={}, type={}", id, request.getType());
        return Result.success(conversationService.sendByTicket(id, request));
    }
}
