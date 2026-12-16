package com.servicedesk.service.impl;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.dto.projection.TenantUserCount;
import com.servicedesk.dto.request.admin.TenantCreateRequest;
import com.servicedesk.dto.request.admin.TenantQueryRequest;
import com.servicedesk.dto.request.admin.TenantStatusUpdateRequest;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TenantMapper;
import com.servicedesk.service.TenantService;
import com.servicedesk.vo.TenantVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 平台侧租户管理实现，对应接口文档第 10 章。
 *
 * <p>
 * 属于业务实现层。四条约定：
 * </p>
 *
 * <ul>
 * <li>列表与详情只暴露 {@code type=TENANT}，平台记录不参与管理；</li>
 * <li>开通时租户与首个管理员同一事务，管理员写入显式带新租户 ID，
 * 不能依赖平台上下文自动注入；</li>
 * <li>停用只改状态并失效状态缓存，不删除、不迁移任何业务数据；</li>
 * <li>账号数一律走 {@code GROUP BY tenant_id} 的聚合查询，不返回账号明细。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TenantServiceImpl implements TenantService {

    /** 平台保留编码，不允许开通为普通租户。 */
    private static final String RESERVED_CODE = "platform";

    /** 管理员账号启用状态。 */
    private static final int STATUS_ENABLED = 1;

    /** 租户 Mapper；{@code tenant} 表在租户拦截器中豁免，可跨租户查询。 */
    private final TenantMapper tenantMapper;

    /** 账号 Mapper，平台侧写入与统计使用其豁免方法。 */
    private final SysUserMapper sysUserMapper;

    /** 密码编码器，管理员密码必须 BCrypt 落库。 */
    private final PasswordEncoder passwordEncoder;

    /** 租户解析器，状态变更后失效缓存，让下一次请求立刻生效。 */
    private final TenantResolver tenantResolver;

    /**
     * 分页查询租户。
     *
     * @param query 关键字、状态与分页参数
     * @return 租户分页
     */
    @Override
    public PageResult<TenantVO> page(TenantQueryRequest query) {
        LambdaQueryWrapper<Tenant> wrapper = Wrappers.<Tenant>lambdaQuery()
                .eq(Tenant::getType, TenantResolver.TYPE_TENANT)
                .orderByDesc(Tenant::getCreatedAt)
                .orderByDesc(Tenant::getId);
        String keyword = trimToNull(query.getKeyword());
        if (keyword != null) {
            wrapper.and(condition -> condition.like(Tenant::getCode, keyword)
                    .or()
                    .like(Tenant::getName, keyword));
        }
        if (query.getStatus() != null) {
            wrapper.eq(Tenant::getStatus, query.getStatus());
        }

        IPage<Tenant> page = tenantMapper.selectPage(new Page<>(query.getPage(), query.getSize()), wrapper);
        Map<Long, Long> userCounts = countUsers(page.getRecords().stream().map(Tenant::getId).toList());
        return PageResult.from(page,
                tenant -> toVO(tenant, userCounts.getOrDefault(tenant.getId(), 0L)));
    }

    /**
     * 开通租户并创建首个管理员账号。
     *
     * @param request 租户与管理员信息
     * @return 新建租户，账号数为 1
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public TenantVO create(TenantCreateRequest request) {
        String code = request.getCode().trim();
        if (RESERVED_CODE.equals(code) || existsByCode(code)) {
            log.warn("开通租户被拒绝：企业编码已存在, code={}", code);
            throw new BusinessException(409, "企业编码已存在");
        }

        Tenant tenant = new Tenant();
        tenant.setCode(code);
        tenant.setName(request.getName().trim());
        tenant.setType(TenantResolver.TYPE_TENANT);
        tenant.setStatus(TenantResolver.STATUS_ACTIVE);
        tenant.setContactName(trimToNull(request.getContactName()));
        tenant.setContactEmail(trimToNull(request.getContactEmail()));
        tenant.setRemark(trimToNull(request.getRemark()));

        try {
            tenantMapper.insert(tenant);
            // 平台上下文不能自动注入新租户 ID，必须显式写入并跳过租户注入
            sysUserMapper.insertTenantAdmin(tenant.getId(),
                    request.getAdminUsername().trim(),
                    passwordEncoder.encode(request.getAdminPassword()),
                    request.getAdminDisplayName().trim(),
                    Role.ADMIN.name(),
                    STATUS_ENABLED);
        } catch (DuplicateKeyException e) {
            log.warn("开通租户失败：企业编码并发冲突, code={}", code);
            throw new BusinessException(409, "企业编码已存在");
        }

        log.info("开通租户成功, tenantId={}, code={}, name={}", tenant.getId(), code, tenant.getName());
        return toVO(tenant, 1L);
    }

    /**
     * 查询租户详情。
     *
     * @param tenantId 租户 ID
     * @return 租户详情
     */
    @Override
    public TenantVO detail(Long tenantId) {
        Tenant tenant = tenantMapper.selectById(tenantId);
        if (tenant == null || TenantResolver.TYPE_PLATFORM.equals(tenant.getType())) {
            log.warn("查询租户详情失败：不存在或为平台记录, tenantId={}", tenantId);
            throw new BusinessException(404, "租户不存在");
        }
        Map<Long, Long> userCounts = countUsers(List.of(tenantId));
        return toVO(tenant, userCounts.getOrDefault(tenantId, 0L));
    }

    /**
     * 启用 / 停用租户。
     *
     * @param tenantId 租户 ID
     * @param request  目标状态
     * @return 更新后的租户
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public TenantVO updateStatus(Long tenantId, TenantStatusUpdateRequest request) {
        Tenant tenant = tenantMapper.selectById(tenantId);
        if (tenant == null) {
            log.warn("变更租户状态失败：租户不存在, tenantId={}", tenantId);
            throw new BusinessException(404, "租户不存在");
        }
        if (TenantResolver.TYPE_PLATFORM.equals(tenant.getType())) {
            log.warn("变更租户状态被拒绝：平台记录不允许操作, tenantId={}", tenantId);
            throw new BusinessException(403, "平台记录不允许操作");
        }

        String status = request.getStatus();
        if (!status.equals(tenant.getStatus())) {
            tenantMapper.update(null, new LambdaUpdateWrapper<Tenant>()
                    .eq(Tenant::getId, tenantId)
                    .set(Tenant::getStatus, status));
            // 停用 / 启用必须让下一次请求立刻看到新状态，不能等缓存过期
            tenantResolver.evictStatus(tenantId);
            log.info("变更租户状态成功, tenantId={}, from={}, to={}", tenantId, tenant.getStatus(), status);
        }

        Tenant updated = tenantMapper.selectById(tenantId);
        Map<Long, Long> userCounts = countUsers(List.of(tenantId));
        return toVO(updated, userCounts.getOrDefault(tenantId, 0L));
    }

    /**
     * 判断企业编码是否已被占用（含平台保留编码）。
     *
     * @param code 企业编码
     * @return 已存在返回 true
     */
    private boolean existsByCode(String code) {
        return tenantMapper.selectCount(Wrappers.<Tenant>lambdaQuery()
                .eq(Tenant::getCode, code)) > 0;
    }

    /**
     * 按租户分组统计账号数。
     *
     * <p>空列表直接返回空 Map，避免拼出非法的 {@code IN ()} 语句。</p>
     *
     * @param tenantIds 租户 ID 列表
     * @return 租户 ID → 账号数
     */
    private Map<Long, Long> countUsers(List<Long> tenantIds) {
        if (tenantIds.isEmpty()) {
            return Map.of();
        }
        return sysUserMapper.countUsersByTenantIds(tenantIds).stream()
                .collect(Collectors.toMap(TenantUserCount::tenantId, TenantUserCount::userCount));
    }

    /**
     * 实体转视图对象。
     *
     * @param tenant    租户实体
     * @param userCount 账号数
     * @return 租户视图
     */
    private TenantVO toVO(Tenant tenant, long userCount) {
        return TenantVO.builder()
                .id(tenant.getId())
                .code(tenant.getCode())
                .name(tenant.getName())
                .type(tenant.getType())
                .status(tenant.getStatus())
                .userCount(userCount)
                .contactName(tenant.getContactName())
                .contactEmail(tenant.getContactEmail())
                .remark(tenant.getRemark())
                .createdAt(tenant.getCreatedAt())
                .build();
    }

    /**
     * 空白字符串转 null，供可空字段落库使用。
     *
     * @param value 原始值
     * @return 去首尾空白后的值；原值为 null 或全空白时返回 null
     */
    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
