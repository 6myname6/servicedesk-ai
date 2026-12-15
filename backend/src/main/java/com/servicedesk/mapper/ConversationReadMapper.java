package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.ConversationRead;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * 会话已读游标 Mapper，对应表 {@code conversation_read}。
 *
 * <p>
 * 属于持久化层。只提供两个能力：推进游标与查询未读会话 ID。
 * 未读是派生值，不存计数，避免与消息表漂移（开发文档 7.23.5）。
 * </p>
 */
public interface ConversationReadMapper extends BaseMapper<ConversationRead> {

  /**
   * 推进已读游标，唯一键冲突时取新旧游标的较大值。
   *
   * <p>
   * 单条 UPSERT 同时覆盖「首次已读」与「继续已读」，并发与重复调用天然幂等；
   * {@code GREATEST} 保证传入更小的消息 ID 时游标不后退。
   * </p>
   *
   * <p>
   * 返回值语义：插入 1、实际更新 2、值未变化 0。调用方只能用于日志，
   * 不能把 0 当作失败。
   * </p>
   *
   * @param conversationId 会话 ID
   * @param userId         已读用户 ID
   * @param lastMessageId  已读到的消息 ID
   * @return 受影响行数
   */
  @Insert("INSERT INTO conversation_read (conversation_id, user_id, last_read_message_id) "
      + "VALUES (#{conversationId}, #{userId}, #{lastMessageId}) "
      + "ON DUPLICATE KEY UPDATE "
      + "last_read_message_id = GREATEST(last_read_message_id, #{lastMessageId})")
  int upsertLastReadMessageId(@Param("conversationId") Long conversationId,
      @Param("userId") Long userId,
      @Param("lastMessageId") Long lastMessageId);

  /**
   * 查询当前用户存在未读的会话 ID，按最后消息时间倒序。
   *
   * <p>
   * 未读口径：会话内存在「他人发送且 ID 大于本人游标」的消息；
   * 本人发送的消息永不计未读；没有消息的会话不返回；排序与 3.8 会话列表一致。
   * </p>
   *
   * @param userId 当前用户 ID
   * @return 存在未读的会话 ID，无未读时为空列表
   */
  @Select("SELECT c.id FROM conversation c "
      + "WHERE (c.participant_a_id = #{userId} OR c.participant_b_id = #{userId}) "
      + "AND c.last_message_at IS NOT NULL "
      + "AND EXISTS (SELECT 1 FROM conversation_message m "
      + "LEFT JOIN conversation_read r ON r.conversation_id = c.id AND r.user_id = #{userId} "
      + "WHERE m.conversation_id = c.id "
      + "AND m.sender_id <> #{userId} "
      + "AND m.id > COALESCE(r.last_read_message_id, 0)) "
      + "ORDER BY c.last_message_at DESC, c.id DESC")
  List<Long> selectUnreadConversationIds(@Param("userId") Long userId);
}
