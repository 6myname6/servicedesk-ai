package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.Conversation;

/**
 * 私信会话 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。会话唯一键为 {@code conversation_key}，
 * 懒创建并发冲突由该唯一索引兜底，本接口不拼接业务 SQL。
 * </p>
 */
public interface ConversationMapper extends BaseMapper<Conversation> {

}
