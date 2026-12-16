package com.servicedesk.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.admin.TenantCreateRequest;
import com.servicedesk.dto.request.admin.TenantQueryRequest;
import com.servicedesk.dto.request.admin.TenantStatusUpdateRequest;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.RequiredRole;
import com.servicedesk.service.TenantService;
import com.servicedesk.vo.TenantVO;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 平台侧租户管理接口，对应接口文档第 10 章（US2）。
 *
 * <p>
 * 属于接口层，只做参数接收与响应包装。类级 {@link RequiredRole} 固定为平台管理员：
 * 租户内任何角色调用一律 403，平台管理员访问租户业务接口也由 {@code RoleInterceptor}
 * 统一拒绝。路径不含 {@code /api}，前缀由 {@code server.servlet.context-path} 提供。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/platform/tenants")
@RequiredRole(Role.PLATFORM_ADMIN)
public class TenantAdminController {

    /** 租户管理服务。 */
    private final TenantService tenantService;

    /**
     * 分页查询租户。
     *
     * @param query 关键字、状态与分页参数
     * @return 租户分页
     */
    @GetMapping
    public Result<PageResult<TenantVO>> page(@Valid TenantQueryRequest query) {
        log.debug("收到租户列表请求, keyword={}, status={}", query.getKeyword(), query.getStatus());
        return Result.success(tenantService.page(query));
    }

    /**
     * 开通租户并创建首个管理员。
     *
     * @param request 租户与管理员信息
     * @return 新建租户
     */
    @PostMapping
    public Result<TenantVO> create(@RequestBody @Valid TenantCreateRequest request) {
        log.debug("收到开通租户请求, code={}, name={}", request.getCode(), request.getName());
        return Result.success(tenantService.create(request));
    }

    /**
     * 查询租户详情。
     *
     * @param tenantId 租户 ID
     * @return 租户详情
     */
    @GetMapping("/{tenantId}")
    public Result<TenantVO> detail(@PathVariable Long tenantId) {
        log.debug("收到租户详情请求, tenantId={}", tenantId);
        return Result.success(tenantService.detail(tenantId));
    }

    /**
     * 启用 / 停用租户。
     *
     * @param tenantId 租户 ID
     * @param request  目标状态
     * @return 更新后的租户
     */
    @PatchMapping("/{tenantId}/status")
    public Result<TenantVO> updateStatus(@PathVariable Long tenantId,
            @RequestBody @Valid TenantStatusUpdateRequest request) {
        log.debug("收到变更租户状态请求, tenantId={}, status={}", tenantId, request.getStatus());
        return Result.success(tenantService.updateStatus(tenantId, request));
    }
}
