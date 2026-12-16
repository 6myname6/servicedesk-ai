package com.servicedesk.support;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.entity.Tenant;
import com.servicedesk.mapper.TenantMapper;

/**
 * 多租户测试基类：为每个用例动态创建独立租户并维护租户上下文。
 *
 * <p>
 * 属于测试支撑层。多租户改造后，持久层对未豁免的表强制追加 {@code tenant_id = 当前租户}，
 * 测试造数与断言同样走 Mapper，因此用例执行期间必须始终有租户上下文：
 * </p>
 * <ul>
 * <li>{@code @BeforeEach} 创建一个 {@code type=TENANT}、{@code status=ACTIVE} 的租户并写入
 * {@link TenantContext}，子类 {@code @BeforeEach} 因此可以直接造数；</li>
 * <li>{@code @AfterEach} 清理上下文、Redis 状态缓存与租户记录，避免自增 ID 复用时读到上一轮的缓存；
 * 事务型用例的数据最终由 {@code @Transactional} 回滚，这里的删除只对非事务用例生效。</li>
 * </ul>
 *
 * <p>
 * 租户编码按「前缀 + 纳秒 base36」生成，默认前缀 {@code t}，满足 {@code ^[a-z0-9-]+$}
 * 且不与其他用例冲突。
 * </p>
 */
@SpringBootTest
public abstract class TenantTestSupport {

    /** 租户 Mapper，用于创建与清理用例租户。 */
    @Autowired
    private TenantMapper tenantMapper;

    /** 租户解析器，用于失效状态缓存。 */
    @Autowired
    private TenantResolver tenantResolver;

    /** 本用例的主租户，所有造数默认归属它。 */
    private Tenant tenant;

    /** 本用例额外创建的租户 ID，用例结束后一并清理。 */
    private final List<Long> extraTenantIds = new ArrayList<>();

    /**
     * 创建主租户并写入租户上下文，保证子类造数时租户条件可注入。
     */
    @BeforeEach
    void createTestTenant() {
        tenant = insertTenant("t");
        TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
    }

    /**
     * 清理租户上下文、Redis 状态缓存与用例创建的租户记录。
     *
     * <p>
     * 子类的 {@code @AfterEach} 先执行（JUnit 规定子类清理先于父类），
     * 因此这里最后清上下文，不影响子类清理时使用 Mapper。
     * </p>
     */
    @AfterEach
    void destroyTestTenant() {
        TenantContext.clear();
        if (tenant != null) {
            evictAndDelete(tenant.getId());
            tenant = null;
        }
        for (Long tenantId : extraTenantIds) {
            evictAndDelete(tenantId);
        }
        extraTenantIds.clear();
    }

    /**
     * 本次用例的主租户。
     *
     * @return 已落库的租户实体，不会为 null
     */
    protected Tenant testTenant() {
        return tenant;
    }

    /**
     * 重新写入本用例的租户上下文。
     *
     * <p>
     * 定时任务与补偿任务在 {@code finally} 中清理 ThreadLocal（生产必须如此，避免线程复用时串租户），
     * 用例直接调用这些入口之后若还要用 Mapper 断言落库结果，需调用本方法把上下文补回来。
     * </p>
     */
    protected void restoreTenantContext() {
        TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
    }

    /**
     * 额外创建一个企业租户，用于跨租户场景（例如同名账号分别登录）。
     *
     * @param prefix 编码前缀，最终编码仍带纳秒后缀
     * @param status 状态：ACTIVE / SUSPENDED
     * @return 已落库的租户实体
     */
    protected Tenant insertExtraTenant(String prefix, String status) {
        Tenant extra = insertTenant(prefix);
        extra.setStatus(status);
        tenantMapper.updateById(extra);
        extraTenantIds.add(extra.getId());
        return extra;
    }

    /**
     * 在指定租户下执行造数动作，结束后恢复主租户上下文。
     *
     * @param target 目标租户
     * @param action 造数动作
     */
    protected void runAsTenant(Tenant target, Runnable action) {
        TenantContext.set(target.getId(), target.getType(), target.getCode());
        try {
            action.run();
        } finally {
            TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
        }
    }

    /**
     * 直接插入一条启用中的企业租户。
     *
     * @param prefix 编码前缀
     * @return 插入后的租户实体（含自增 ID）
     */
    private Tenant insertTenant(String prefix) {
        Tenant entity = new Tenant();
        entity.setCode(prefix + Long.toString(System.nanoTime(), 36));
        entity.setName("测试租户-" + entity.getCode());
        entity.setType(TenantResolver.TYPE_TENANT);
        entity.setStatus(TenantResolver.STATUS_ACTIVE);
        tenantMapper.insert(entity);
        return entity;
    }

    /**
     * 失效状态缓存并删除租户记录。
     *
     * @param tenantId 租户 ID
     */
    private void evictAndDelete(Long tenantId) {
        tenantResolver.evictStatus(tenantId);
        tenantMapper.deleteById(tenantId);
    }
}
