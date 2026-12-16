package com.servicedesk.service;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.dto.request.admin.TenantCreateRequest;
import com.servicedesk.dto.request.admin.TenantQueryRequest;
import com.servicedesk.dto.request.admin.TenantStatusUpdateRequest;
import com.servicedesk.vo.TenantVO;

/**
 * 平台侧租户管理服务，对应接口文档第 10 章（US2）。
 *
 * <p>
 * 属于业务接口层。只允许平台管理员调用，租户内角色一律 403（由接口层与
 * {@code RoleInterceptor} 共同保证）；服务本身不处理登录态。
 * </p>
 */
public interface TenantService {

    /**
     * 分页查询租户，只返回 {@code type=TENANT} 的记录。
     *
     * @param query 关键字、状态与分页参数
     * @return 租户分页，元素含跨租户统计的账号数
     */
    PageResult<TenantVO> page(TenantQueryRequest query);

    /**
     * 开通租户并创建首个管理员账号，两者同一事务。
     *
     * @param request 租户与管理员信息
     * @return 新建租户
     * @throws com.servicedesk.common.exception.BusinessException 编码重复 409、格式非法 400
     */
    TenantVO create(TenantCreateRequest request);

    /**
     * 查询租户详情。
     *
     * @param tenantId 租户 ID
     * @return 租户详情，含账号数
     * @throws com.servicedesk.common.exception.BusinessException 不存在或为平台记录 404
     */
    TenantVO detail(Long tenantId);

    /**
     * 启用 / 停用租户。
     *
     * @param tenantId 租户 ID
     * @param request  目标状态
     * @return 更新后的租户
     * @throws com.servicedesk.common.exception.BusinessException 不存在 404、平台记录 403
     */
    TenantVO updateStatus(Long tenantId, TenantStatusUpdateRequest request);
}
