package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.LlmCall;

/**
 * 模型调用计量 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层。接口由启动类上的 {@code @MapperScan("com.servicedesk.mapper")} 生成代理。
 * 目前只用到 {@code insert}；配额与场景统计的聚合 SQL 等对应切片再补，不在这里提前写死。
 * </p>
 */
public interface LlmCallMapper extends BaseMapper<LlmCall> {
}
