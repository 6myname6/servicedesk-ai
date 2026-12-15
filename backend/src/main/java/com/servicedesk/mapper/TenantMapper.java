package com.servicedesk.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.Tenant;

/**
 * 租户 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层。{@code tenant} 表在租户拦截器中被忽略，除「按企业编码解析租户」
 * 与平台侧租户管理外，业务代码不得直接注入本 Mapper（编码规范 4.5）。
 * 接口由启动类的 {@code @MapperScan("com.servicedesk.mapper")} 生成代理，无需 {@code @Mapper}。
 * </p>
 */
public interface TenantMapper extends BaseMapper<Tenant> {
}
