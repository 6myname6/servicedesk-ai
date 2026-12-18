package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.AgentStep;

/**
 * Agent 步骤明细 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。租户条件由租户拦截器自动注入，业务代码不手写 {@code tenant_id} 条件；
 * 步骤只追加不修改，轨迹回放按 {@code step_no} 正序读取。
 * </p>
 */
public interface AgentStepMapper extends BaseMapper<AgentStep> {
}
