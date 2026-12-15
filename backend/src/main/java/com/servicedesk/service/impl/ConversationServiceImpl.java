package com.servicedesk.service.impl;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Objects;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.ConversationService;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationMessageValidator;
import com.servicedesk.service.support.conversation.ConversationNotificationPublisher;
import com.servicedesk.service.support.conversation.ConversationPayload;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ConversationMessageVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 私信会话服务实现（F-06 / F-07），对应接口文档 3.10。
 *
 * <p>
 * 属于业务实现层。发送链路固定为：参与方 404 → 只读 409 → 载荷 400 → 插消息 →
 * 更新 {@code last_message_at}，后两步同一事务，避免列表排序与消息落库不一致。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationServiceImpl implements ConversationService {
    /** 工单不存在或非对话双方的统一提示。 */
    private static final String MSG_TICKET_NOT_FOUND = "工单不存在";

    /** 未派单时发送私信的提示。 */
    private static final String MSG_NOT_ASSIGNED = "工单尚未派单";
    /** 会话访问守卫。 */
    private final ConversationAccessGuard accessGuard;

    /** 载荷校验器。 */
    private final ConversationMessageValidator messageValidator;

    /** 会话 Mapper，只用于更新最后消息时间。 */
    private final ConversationMapper conversationMapper;

    /** 消息 Mapper。 */
    private final ConversationMessageMapper messageMapper;

    /** 用户 Mapper，取发送者当前显示名。 */
    private final SysUserMapper sysUserMapper;
    /** 工单 Mapper，工单入口取报修人与当前接单人。 */
    private final TicketMapper ticketMapper;

    /** 会话创建器，工单入口懒创建会话。 */
    private final ConversationWriter conversationWriter;

    /** 实时事件发布器，消息提交后推送 MESSAGE。 */
    private final ConversationNotificationPublisher notificationPublisher;

    /** 业务时钟，消息时间统一由它生成。 */
    private final Clock clock;

    /**
     * 发送一条消息。
     *
     * <p>
     * 顺序不可调换：先确认是参与方（404），再确认可写（409），最后校验载荷（400）。
     * 反过来会通过 400/409 确认会话存在，违反「越权与不存在统一 404」。
     * </p>
     *
     * @param conversationId 会话 ID
     * @param request        发送入参
     * @return 已落库的消息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConversationMessageVO send(Long conversationId, ConversationMessageSendRequest request) {
        LoginUser operator = UserContext.getRequired();
        ConversationAccessGuard.Access access = accessGuard.requireWritable(conversationId, operator);
        ConversationPayload payload = messageValidator.validate(request);
        return doSend(access.conversation(), payload, operator);
    }

    /**
     * 通过工单入口发送消息，对应接口文档 3.5。
     *
     * <p>
     * 顺序固定：工单不存在或非对话双方 404 → 终态/未派单 409 → 载荷 400 → 懒创建 → 落库。
     * 载荷校验放在创建之前，避免 400 请求留下空会话。
     * </p>
     *
     * @param ticketId 工单 ID
     * @param request  发送入参
     * @return 已落库的消息
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public ConversationMessageVO sendByTicket(Long ticketId, ConversationMessageSendRequest request) {
        LoginUser operator = UserContext.getRequired();
        Ticket ticket = requireTicketParticipant(ticketId, operator);
        TicketStatus status = TicketStatus.from(ticket.getStatus());
        if (status.isTerminal()) {
            log.warn("工单入口发送被拒绝：工单已结束, ticketId={}, status={}, operatorId={}",
                    ticketId, status, operator.id());
            throw new BusinessException(409, ConversationAccessGuard.MSG_CLOSED);
        }
        if (ticket.getAssigneeId() == null) {
            log.warn("工单入口发送被拒绝：尚未派单, ticketId={}, operatorId={}",
                    ticketId, operator.id());
            throw new BusinessException(409, MSG_NOT_ASSIGNED);
        }
        ConversationPayload payload = messageValidator.validate(request);
        Conversation conversation = conversationWriter.getOrCreateTicket(ticket);
        return doSend(conversation, payload, operator);
    }

    /**
     * 校验当前用户是本单报修人或当前接单工程师。
     *
     * <p>主管、管理员即使能看到工单，也不是私信参与方，统一 404。</p>
     *
     * @param ticketId 工单 ID
     * @param operator 当前登录用户
     * @return 工单实体
     * @throws BusinessException 工单不存在或当前用户不是对话双方时抛出 404
     */
    private Ticket requireTicketParticipant(Long ticketId, LoginUser operator) {
        Ticket ticket = ticketMapper.selectById(ticketId);
        boolean participant = ticket != null
                && (Objects.equals(ticket.getReporterId(), operator.id())
                || Objects.equals(ticket.getAssigneeId(), operator.id()));
        if (!participant) {
            log.warn("工单私信越权被拒绝, ticketId={}, operatorId={}", ticketId, operator.id());
            throw new BusinessException(404, MSG_TICKET_NOT_FOUND);
        }
        return ticket;
    }

    /**
     * 消息落库与 VO 组装的公共段。
     *
     * @param conversation 已确认可写的会话
     * @param payload      已校验的载荷
     * @param operator     当前登录用户
     * @return 已落库的消息
     */
    private ConversationMessageVO doSend(Conversation conversation,
            ConversationPayload payload, LoginUser operator) {
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        ConversationMessage message = new ConversationMessage();
        message.setType(payload.type().name());
        message.setConversationId(conversation.getId());
        message.setSenderId(operator.id());
        message.setContent(payload.content());
        message.setImageUrl(payload.imageUrl());
        message.setCreatedAt(now);
        messageMapper.insert(message);

        Conversation patch = new Conversation();
        patch.setId(conversation.getId());
        patch.setLastMessageAt(now);
        conversationMapper.updateById(patch);

        notificationPublisher.publishMessage(conversation, message);

        log.info("发送私信成功, conversationId={}, messageId={}, type={}, senderId={}, contentLength={}",
                conversation.getId(), message.getId(), payload.type(), operator.id(),
                payload.content() == null ? 0 : payload.content().length());

        return ConversationMessageVO.builder()
                .id(message.getId())
                .conversationId(conversation.getId())
                .ticketId(conversation.getTicketId())
                .senderId(operator.id())
                .senderName(loadSenderName(operator))
                .type(payload.type().name())
                .content(payload.content())
                .imageUrl(payload.imageUrl())
                .createdAt(now)
                .build();
    }

    /**
     * 取发送者当前显示名。
     *
     * <p>
     * 不用 token 里的 {@code displayName}：它是登录快照，改名后与历史消息的读模型不一致。
     * 账号查不到时回退到登录快照，避免因为脏数据让发送失败。
     * </p>
     *
     * @param operator 当前登录用户
     * @return 显示名，不会为 null
     */
    private String loadSenderName(LoginUser operator) {
        SysUser sender = sysUserMapper.selectById(operator.id());
        return sender == null ? operator.displayName() : sender.getDisplayName();
    }

}
