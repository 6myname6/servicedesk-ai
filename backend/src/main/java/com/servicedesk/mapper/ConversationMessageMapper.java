package com.servicedesk.mapper;

import java.util.Collection;
import java.util.List;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.ConversationMessage;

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
     * 取每个会话最后一条消息的 SQL，租户内与跨租户两个入口共用。
     *
     * <p>
     * 用 {@code MAX(id)} 子查询一次取回，避免逐条查产生的 N+1；消息表自增，{@code id} 最大即最新。
     * </p>
     */
    String LAST_MESSAGE_SQL = "<script>"
            + "SELECT m.* FROM conversation_message m "
            + "JOIN (SELECT conversation_id, MAX(id) AS max_id FROM conversation_message "
            + "WHERE conversation_id IN "
            + "<foreach collection='conversationIds' item='id' open='(' separator=',' close=')'>#{id}</foreach> "
            + "GROUP BY conversation_id) latest ON m.id = latest.max_id"
            + "</script>";

    /**
     * 批量查询每个会话的最后一条消息。
     *
     * @param conversationIds 会话 ID 集合，不能为空
     * @return 每个会话最多一条消息，顺序不保证
     */
    @Select(LAST_MESSAGE_SQL)
    List<ConversationMessage> selectLastByConversationIds(
            @Param("conversationIds") Collection<Long> conversationIds);

    /**
     * 跨租户批量查询每个会话的最后一条消息，仅供平台会话列表使用。
     *
     * <p>
     * 平台会话分散在不同企业租户下，租户内查询只能取到当前租户那一条，
     * 摘要会整片缺失；本方法只读消息摘要，不参与任何权限判定。
     * </p>
     *
     * @param conversationIds 会话 ID 集合，不能为空
     * @return 每个会话最多一条消息，顺序不保证
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select(LAST_MESSAGE_SQL)
    List<ConversationMessage> selectLastByConversationIdsAcrossTenants(
            @Param("conversationIds") Collection<Long> conversationIds);
}
