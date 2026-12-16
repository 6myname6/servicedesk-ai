package com.servicedesk.common.tenant;

import com.servicedesk.common.exception.BusinessException;

/**
 * 当前请求的租户上下文。
 *
 * <p>
 * 属于多租户横切能力。由鉴权拦截器在解析 token 后写入、请求结束在 {@code finally} 中清理，
 * 持久层通过 {@link TenantLineHandler} 读取，业务代码不感知租户来源。
 * </p>
 *
 * <p>
 * 必须清理：Tomcat 线程会被复用，若不在请求结束时调用 {@link #clear()}，
 * 上一个请求的租户会串到下一个请求上，属于跨租户数据泄露。
 * </p>
 */
public final class TenantContext {

    /** 当前线程的租户 ID，未登录或系统任务未显式设置时为 null。 */
    private static final ThreadLocal<Long> TENANT_ID = new ThreadLocal<>();

    /** 当前线程的租户类型：PLATFORM / TENANT。 */
    private static final ThreadLocal<String> TENANT_TYPE = new ThreadLocal<>();

    /** 当前线程的企业编码，用于响应回填，避免每个 VO 再查一次租户表。 */
    private static final ThreadLocal<String> TENANT_CODE = new ThreadLocal<>();

    /**
     * 工具类禁止实例化。
     */
    private TenantContext() {
    }

    /**
     * 写入当前线程的租户上下文。
     *
     * @param tenantId   租户 ID，不允许为空
     * @param tenantType 租户类型：PLATFORM / TENANT
     * @param tenantCode 企业编码
     */
    public static void set(Long tenantId, String tenantType, String tenantCode) {
        TENANT_ID.set(tenantId);
        TENANT_TYPE.set(tenantType);
        TENANT_CODE.set(tenantCode);
    }

    /**
     * 获取当前租户 ID，可能为 null。
     *
     * @return 租户 ID，未设置时为 null
     */
    public static Long get() {
        return TENANT_ID.get();
    }

    /**
     * 获取当前租户 ID，缺失直接抛异常。
     *
     * <p>
     * 持久层注入租户条件时必须使用本方法：缺失说明拦截器漏配或走了未豁免路径，
     * 此时宁可拒绝执行，也不能退化成「不加租户条件查询全表」。
     * </p>
     *
     * @return 租户 ID，不会为 null
     * @throws BusinessException 上下文缺失时抛出，状态码 500
     */
    public static Long getRequiredId() {
        Long tenantId = TENANT_ID.get();
        if (tenantId == null) {
            throw new BusinessException(500, "租户上下文缺失，拒绝执行数据访问");
        }
        return tenantId;
    }

    /**
     * 获取当前租户类型，可能为 null。
     *
     * @return PLATFORM / TENANT，未设置时为 null
     */
    public static String getType() {
        return TENANT_TYPE.get();
    }

    /**
     * 获取当前企业编码，可能为 null。
     *
     * @return 企业编码，未设置时为 null
     */
    public static String getCode() {
        return TENANT_CODE.get();
    }

    /**
     * 清理当前线程的租户上下文，必须在请求结束时调用。
     */
    public static void clear() {
        TENANT_ID.remove();
        TENANT_TYPE.remove();
        TENANT_CODE.remove();
    }
}
