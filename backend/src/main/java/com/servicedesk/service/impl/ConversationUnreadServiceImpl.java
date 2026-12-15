package com.servicedesk.service.impl;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.conversation.ConversationReadRequest;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.ConversationReadMapper;
import com.servicedesk.service.ConversationUnreadService;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationNotificationPublisher;
import com.servicedesk.vo.UnreadSummaryVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * 私信未读服务实现，对应接口文档 3.13 与 3.14。
 *
 * <p>
 * 属于业务实现层。两条硬约束：未读只查不写；标记已读的顺序固定为
 * 参与方 404 → 消息归属 400 → UPSERT，避免通过 400 探测会话是否存在。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationUnreadServiceImpl implements ConversationUnreadService {

  /** 消息不存在或不属于该会话的统一提示。 */
  private static final String MSG_MESSAGE_NOT_IN_CONVERSATION = "消息不属于该会话";

  /** 会话访问守卫，负责参与方 404。 */
  private final ConversationAccessGuard accessGuard;

  /** 已读游标 Mapper。 */
  private final ConversationReadMapper conversationReadMapper;

  /** 消息 Mapper，用于校验消息归属。 */
  private final ConversationMessageMapper conversationMessageMapper;

  /** 实时事件发布器。 */
  private final ConversationNotificationPublisher notificationPublisher;

  /**
   * 查询当前用户的未读汇总。
   *
   * @return 是否存在未读与存在未读的会话 ID
   */
  @Override
  public UnreadSummaryVO getUnreadSummary() {
    Long userId = UserContext.getUserId();
    List<Long> conversationIds = conversationReadMapper.selectUnreadConversationIds(userId);
    return UnreadSummaryVO.builder()
        .hasUnread(!conversationIds.isEmpty())
        .conversationIds(conversationIds)
        .build();
  }

  /**
   * 标记会话已读。
   *
   * <p>
   * 只读会话不拦截：只读限制的是发送，不影响查看历史与清除红点。
   * 游标由 SQL 层的 {@code GREATEST} 保证只前进，重复调用幂等。
   * </p>
   *
   * @param conversationId 会话 ID
   * @param request        已读入参
   * @throws BusinessException 非参与方 404；消息不存在或不属于该会话 400
   */
  @Override
  @Transactional(rollbackFor = Exception.class)
  public void markRead(Long conversationId, ConversationReadRequest request) {
    LoginUser operator = UserContext.getRequired();
    accessGuard.requireParticipant(conversationId, operator);

    ConversationMessage message = conversationMessageMapper.selectById(request.getLastMessageId());
    if (message == null || !Objects.equals(message.getConversationId(), conversationId)) {
      log.warn("标记已读被拒绝：消息不属于会话, conversationId={}, messageId={}, userId={}",
          conversationId, request.getLastMessageId(), operator.id());
      throw new BusinessException(400, MSG_MESSAGE_NOT_IN_CONVERSATION);
    }

    int affected = conversationReadMapper.upsertLastReadMessageId(
        conversationId, operator.id(), request.getLastMessageId());
    log.info("标记会话已读, conversationId={}, userId={}, lastMessageId={}, affectedRows={}",
        conversationId, operator.id(), request.getLastMessageId(), affected);

    notificationPublisher.publishRead(operator.id(), conversationId, request.getLastMessageId());
  }
}
