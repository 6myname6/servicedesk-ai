package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.AgentRun;

/**
 * Agent 运行记录 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。租户条件由租户拦截器自动注入，业务代码不手写 {@code tenant_id} 条件；
 * 运行与步骤的写入统一经 {@code AgentRunRecorder}，不直接散落在编排类中。
 * </p>
 */
public interface AgentRunMapper extends BaseMapper<AgentRun> {
}
