package com.servicedesk.common.tenant;

import org.springframework.stereotype.Component;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;

/**
 * MyBatis-Plus 租户条件注入器。
 *
 * <p>
 * 属于持久层横切能力。由 {@code MybatisPlusConfig} 注册到拦截器链，对所有未豁免的
 * SQL 自动追加 {@code tenant_id = 当前租户}，业务代码禁止手写该条件。
 * </p>
 *
 * <p>
 * 唯一忽略表是 {@code tenant} 自身：它没有 {@code tenant_id} 列，且登录阶段需要跨租户
 * 按企业编码查询。其余豁免路径（登录、平台接口、定时任务）通过
 * {@code @InterceptorIgnore(tenantLine = "true")} 显式标注，见编码规范 4.5。
 * </p>
 */
@Component
public class TenantLineHandler implements com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler {

    /** 租户列名，所有业务表统一为下划线风格。 */
    private static final String TENANT_ID_COLUMN = "tenant_id";

    /** 租户根表名，唯一不参与自动注入的表。 */
    private static final String TENANT_TABLE = "tenant";

    /**
     * 返回当前请求的租户 ID，写入 SQL 条件。
     *
     * <p>
     * 上下文缺失时直接抛异常而不是返回空值：漏配拦截器必须立刻暴露，
     * 不能悄悄放开全表查询。
     * </p>
     *
     * @return 租户 ID 表达式
     */
    @Override
    public Expression getTenantId() {
        return new LongValue(TenantContext.getRequiredId());
    }

    /**
     * 返回租户列名。
     *
     * @return 固定为 {@code tenant_id}
     */
    @Override
    public String getTenantIdColumn() {
        return TENANT_ID_COLUMN;
    }

    /**
     * 判断表是否跳过租户条件。
     *
     * @param tableName 表名
     * @return 仅 {@code tenant} 表返回 true
     */
    @Override
    public boolean ignoreTable(String tableName) {
        return TENANT_TABLE.equalsIgnoreCase(tableName);
    }
}
