package com.servicedesk.service.support.conversation;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.function.Supplier;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.servicedesk.domain.conversation.ConversationKeys;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.mapper.ConversationMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 会话创建器：按唯一键查找或创建会话，是懒创建的唯一入口。
 *
 * <p>
 * 属于业务支撑层。并发策略是「先查、插入、冲突后重查」：
 * 唯一索引 {@code uk_conversation_key} 保证不会出现两条同键会话，
 * 捕获 {@link DuplicateKeyException} 说明另一个请求刚插入成功，直接复用即可。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ConversationWriter {

    /** 会话 Mapper。 */
    private final ConversationMapper conversationMapper;

    /** 业务时钟，创建时间统一由它生成。 */
    private final Clock clock;

    /**
     * 按工单与接单工程师查找会话，不创建。
     *
     * <p>供读接口使用：没有会话时返回 null，由调用方返回空消息列表。</p>
     *
     * @param ticketId   工单 ID
     * @param assigneeId 接单工程师 ID
     * @return 会话，未创建时为 null
     */
    public Conversation findTicket(Long ticketId, Long assigneeId) {
        return findByKey(ConversationKeys.ofTicket(ticketId, assigneeId));
    }

    /**
     * 查找或创建工单会话。
     *
     * @param ticket 工单，必须已派单
     * @return 已存在的或新建的会话
     */
    public Conversation getOrCreateTicket(Ticket ticket) {
        String key = ConversationKeys.ofTicket(ticket.getId(), ticket.getAssigneeId());
        return getOrCreate(key, () -> newTicketConversation(ticket, key));
    }

    /**
     * 查找或创建组织直聊会话。
     *
     * @param first  参与方 A
     * @param second 参与方 B
     * @return 已存在的或新建的会话
     */
    public Conversation getOrCreateDirect(SysUser first, SysUser second) {
        String key = ConversationKeys.ofDirect(first.getId(), second.getId());
        return getOrCreate(key, () -> newDirectConversation(first, second, key));
    }

    /**
     * 查找或创建平台会话。
     *
     * <p>
     * 调用方必须已把租户上下文切到企业租户：会话与后续消息都归属企业租户，
     * 平台上下文插入会把 {@code tenant_id} 写成平台租户，企业侧将完全看不到这条会话。
     * </p>
     *
     * @param platformUser 平台管理员账号
     * @param tenantUser   企业联系人账号（租户首个管理员）
     * @return 已存在的或新建的会话
     */
    public Conversation getOrCreatePlatform(SysUser platformUser, SysUser tenantUser) {
        String key = ConversationKeys.ofPlatform(platformUser.getId(), tenantUser.getId());
        return getOrCreate(key, () -> newConversation(ConversationType.PLATFORM, key,
                platformUser.getId(), tenantUser.getId(), null, null));
    }

    /**
     * 按唯一键查询会话。
     *
     * @param key 会话唯一键
     * @return 会话，不存在时为 null
     */
    private Conversation findByKey(String key) {
        return conversationMapper.selectOne(new LambdaQueryWrapper<Conversation>()
                .eq(Conversation::getConversationKey, key));
    }

    /**
     * 按唯一键查找或创建会话。
     *
     * <p>
     * 冲突后的重查必须保留：MySQL 唯一索引抛错时事务仍可继续，
     * 重查能拿到并发请求刚插入的那一行；重查仍为空说明不是键冲突，原样上抛。
     * </p>
     *
     * @param key     会话唯一键
     * @param creator 新建逻辑，仅在不存在时执行
     * @return 会话
     */
    private Conversation getOrCreate(String key, Supplier<Conversation> creator) {
        Conversation existing = findByKey(key);
        if (existing != null) {
            return existing;
        }
        Conversation conversation = creator.get();
        try {
            conversationMapper.insert(conversation);
            log.info("创建会话成功，conversationId={},type={},key={}",
                    conversation.getId(), conversation.getType(), key);
            return conversation;
        } catch (DuplicateKeyException e) {
            Conversation reloaded = findByKey(key);
            if (reloaded == null) {
                throw e;
            }
            log.info("会话已被创建，复用已有记录，conversationId={},key={}", reloaded.getId(), key);
            return reloaded;
        }
    }

    /**
     * 构造工单会话。
     *
     * @param ticket 工单
     * @param key    会话唯一键
     * @return 未落库的会话
     */
    private Conversation newTicketConversation(Ticket ticket, String key) {
        return newConversation(ConversationType.TICKET, key, ticket.getReporterId(), ticket.getAssigneeId(),
                ticket.getId(), ticket.getAssigneeId());
    }

    /**
     * 构造直聊会话。
     *
     * @param first  参与方 A
     * @param second 参与方 B
     * @param key    会话唯一键
     * @return 未落库的会话
     */
    private Conversation newDirectConversation(SysUser first, SysUser second, String key) {
        return newConversation(ConversationType.DIRECT, key, first.getId(), second.getId(), null, null);
    }

    /**
     * 构造会话公共字段，参与方按 ID 升序落库。
     *
     * @param type             会话类型
     * @param key              唯一键
     * @param firstUserId      参与方 A
     * @param secondUserId     参与方 B
     * @param ticketId         工单 ID，直聊为 null
     * @param assigneeSnapshot 接单工程师快照，直聊为 null
     * @return 未落库的会话
     */
    private Conversation newConversation(ConversationType type, String key, Long firstUserId,
            Long secondUserId, Long ticketId, Long assigneeSnapshot) {
        Conversation conversation = new Conversation();
        conversation.setType(type.name());
        conversation.setConversationKey(key);
        conversation.setParticipantAId(Math.min(firstUserId, secondUserId));
        conversation.setParticipantBId(Math.max(firstUserId, secondUserId));
        conversation.setTicketId(ticketId);
        conversation.setTicketAssigneeId(assigneeSnapshot);
        conversation.setCreatedAt(LocalDateTime.now(clock).withNano(0));
        return conversation;
    }
}
