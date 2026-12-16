package com.servicedesk.service.support.conversation;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.vo.ContactVO;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 会话出参装配器：实体到 VO 的唯一转换点。
 *
 * <p>
 * 属于业务支撑层，不查库、不判权限。发送者姓名、对方账号、工单与只读标记
 * 都由调用方批量查好后传入，避免在装配阶段产生 N+1。
 * </p>
 */
@Component
public class ConversationAssembler {

    /**
     * 装配单条消息。
     *
     * @param message    消息实体
     * @param ticketId   所属工单 ID，DIRECT 会话为 null
     * @param senderName 发送者显示名，账号缺失时为 null
     * @return 消息视图
     */
    public ConversationMessageVO toMessageVO(ConversationMessage message, Long ticketId,
            String senderName) {
        return ConversationMessageVO.builder()
                .id(message.getId())
                .conversationId(message.getConversationId())
                .ticketId(ticketId)
                .senderId(message.getSenderId())
                .senderName(senderName)
                .type(message.getType())
                .content(message.getContent())
                .imageUrl(message.getImageUrl())
                .createdAt(message.getCreatedAt())
                .build();
    }

    /**
     * 装配消息分页，发送者姓名按 ID 批量回填。
     *
     * @param page      消息分页结果
     * @param ticketId  所属工单 ID，DIRECT 会话为 null
     * @param senderNames 发送者 ID 到显示名的映射
     * @return 消息分页视图
     */
    public PageResult<ConversationMessageVO> toMessagePage(IPage<ConversationMessage> page,
            Long ticketId, Map<Long, String> senderNames) {
        return PageResult.from(page,
                message -> toMessageVO(message, ticketId, senderNames.get(message.getSenderId())));
    }

    /**
     * 装配会话视图。
     *
     * @param conversation  会话实体
     * @param currentUserId 当前用户 ID，用于定位对方
     * @param peer          对方账号，账号缺失时为 null
     * @param ticket        工单，DIRECT 会话为 null
     * @param facts         判定事实，提供只读标记
     * @param lastMessage   最后一条消息，可为 null
     * @return 会话视图
     */
    public ConversationVO toConversationVO(Conversation conversation, Long currentUserId,
            SysUser peer, Ticket ticket, ConversationFacts facts, ConversationMessage lastMessage) {
        Long peerId = conversation.getParticipantAId().equals(currentUserId)
                ? conversation.getParticipantBId()
                : conversation.getParticipantAId();
        ConversationVO.LastMessageBrief brief = lastMessage == null
                ? null
                : new ConversationVO.LastMessageBrief(
                        lastMessage.getContent(), lastMessage.getSenderId(),
                        lastMessage.getCreatedAt());
        return ConversationVO.builder()
                .id(conversation.getId())
                .type(conversation.getType())
                .peerId(peerId)
                .peerName(peer == null ? null : peer.getDisplayName())
                .peerRole(peer == null ? null : peer.getRole())
                .ticketId(conversation.getTicketId())
                .ticketNo(ticket == null ? null : ticket.getTicketNo())
                .lastMessage(brief)
                .readonly(facts.isReadOnly())
                .lastMessageAt(conversation.getLastMessageAt())
                .build();
    }

    /**
     * 装配可联系人。
     *
     * @param kind           联系人类型：TICKET / DIRECT / PLATFORM
     * @param peer           对方账号
     * @param ticket         关联工单，DIRECT / PLATFORM 项为 null
     * @param teamName       对方团队名，无团队为 null
     * @param conversationId 已有会话 ID，未建会话为 null
     * @return 可联系人视图
     */
    public ContactVO toContactVO(String kind, SysUser peer, Ticket ticket, String teamName,
            Long conversationId) {
        return ContactVO.builder()
                .kind(kind)
                .userId(peer.getId())
                .displayName(peer.getDisplayName())
                .role(peer.getRole())
                .ticketId(ticket == null ? null : ticket.getId())
                .ticketNo(ticket == null ? null : ticket.getTicketNo())
                .teamName(teamName)
                .conversationId(conversationId)
                .build();
    }
}
