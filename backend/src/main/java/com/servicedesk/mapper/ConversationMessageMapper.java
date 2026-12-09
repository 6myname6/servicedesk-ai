package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.ConversationMessage;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.Collection;
import java.util.List;

/**
 * 会话消息 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层。消息只追加不修改，因此只使用插入与分页查询，
 * 不提供更新、删除方法。
 * </p>
 */
public interface ConversationMessageMapper extends BaseMapper<ConversationMessage> {

    /**
     * 批量查询每个会话的最后一条消息。
     *
     * <p>
     * 会话列表需要每条会话的最后消息摘要。逐条查会产生 N+1，这里用
     * {@code MAX(id)} 子查询一次取回；消息表自增，{@code id} 最大即最新。
     * </p>
     *
     * @param conversationIds 会话 ID 集合，不能为空
     * @return 每个会话最多一条消息，顺序不保证
     */
    @Select("<script>"
            + "SELECT m.* FROM conversation_message m "
            + "JOIN (SELECT conversation_id, MAX(id) AS max_id FROM conversation_message "
            + "WHERE conversation_id IN "
            + "<foreach collection='conversationIds' item='id' open='(' separator=',' close=')'>#{id}</foreach> "
            + "GROUP BY conversation_id) latest ON m.id = latest.max_id"
            + "</script>")
    List<ConversationMessage> selectLastByConversationIds(
            @Param("conversationIds") Collection<Long> conversationIds);
}
