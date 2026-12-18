package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.AiChatSession;

/**
 * 对话模式历史会话 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。租户条件由租户拦截器自动注入，业务代码不手写 {@code tenant_id} 条件；
 * 唯一键 {@code uk_tenant_conversation_id(tenant_id, conversation_id)} 承载幂等与并发兜底。
 * </p>
 */
public interface AiChatSessionMapper extends BaseMapper<AiChatSession> {
}
