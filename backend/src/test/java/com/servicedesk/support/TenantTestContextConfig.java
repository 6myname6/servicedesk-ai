package com.servicedesk.support;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import com.servicedesk.common.tenant.TenantContext;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 测试专用 MVC 配置：让租户上下文在 MockMvc 请求结束后回到用例线程。
 *
 * <p>
 * 仅存在于测试类路径，不进入生产包。生产侧 {@code AuthInterceptor#afterCompletion} 必须清理
 * {@link TenantContext}（Tomcat 线程复用，不清理会跨请求串租户），但测试是用例线程发请求、
 * 请求返回后继续用 Mapper 断言落库结果，清理后持久层会因「租户上下文缺失」直接报 500。
 * </p>
 *
 * <p>
 * 处理方式：以 {@code order(0)} 注册一个只做上下文快照与还原的拦截器。后置回调按 order 倒序执行，
 * 因此它排在 {@code AuthInterceptor}(1) 与 {@code RoleInterceptor}(2) 之后，正好在两者清理之后
 * 把用例线程的租户上下文还原。用例线程本身没有租户时不做任何动作，不影响纯单元测试。
 * </p>
 */
@Configuration
public class TenantTestContextConfig implements WebMvcConfigurer {

    /**
     * 注册租户上下文快照拦截器。
     *
     * @param registry 拦截器注册表
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new TenantContextSnapshotInterceptor())
                .order(0)
                .addPathPatterns("/**");
    }

    /**
     * 请求进入时快照用例线程的租户上下文，请求结束后还原。
     */
    static class TenantContextSnapshotInterceptor implements HandlerInterceptor {

        /** 请求属性名，存放本次请求进入前的租户快照。 */
        private static final String SNAPSHOT_ATTR = TenantContextSnapshotInterceptor.class.getName() + ".snapshot";

        /**
         * 记录用例线程当前的租户上下文。
         *
         * @param request  当前请求
         * @param response 当前响应
         * @param handler  处理器
         * @return 恒为 true，不参与鉴权判定
         */
        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
            Long tenantId = TenantContext.get();
            if (tenantId != null) {
                request.setAttribute(SNAPSHOT_ATTR,
                        new Snapshot(tenantId, TenantContext.getType(), TenantContext.getCode()));
            }
            return true;
        }

        /**
         * 还原用例线程的租户上下文，供请求之后的 Mapper 断言使用。
         *
         * @param request  当前请求
         * @param response 当前响应
         * @param handler  处理器
         * @param ex       处理过程中的异常，正常结束时为 null
         */
        @Override
        public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                Exception ex) {
            if (request.getAttribute(SNAPSHOT_ATTR) instanceof Snapshot snapshot) {
                TenantContext.set(snapshot.tenantId(), snapshot.tenantType(), snapshot.tenantCode());
            }
        }
    }

    /**
     * 用例线程租户上下文的一次快照。
     *
     * @param tenantId   租户 ID
     * @param tenantType 租户类型
     * @param tenantCode 企业编码
     */
    record Snapshot(Long tenantId, String tenantType, String tenantCode) {
    }
}
