package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.AiChatMessage;

/**
 * 对话模式会话消息 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。消息只追加不修改；租户条件由租户拦截器自动注入。
 * </p>
 */
public interface AiChatMessageMapper extends BaseMapper<AiChatMessage> {
}
