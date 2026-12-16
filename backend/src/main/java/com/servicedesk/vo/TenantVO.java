package com.servicedesk.vo;

import java.time.LocalDateTime;

import lombok.Builder;
import lombok.Getter;

/**
 * 租户视图对象，对应接口文档附录 A.27。
 *
 * <p>
 * 属于接口出参层。{@code userCount} 是平台侧跨租户分组统计值，
 * 租户侧不暴露该字段；禁止直接把 {@code tenant} 实体返回给前端。
 * </p>
 */
@Getter
@Builder
public class TenantVO {

    /** 租户 ID。 */
    private final Long id;

    /** 企业编码，登录时输入，创建后不可修改。 */
    private final String code;

    /** 企业名称。 */
    private final String name;

    /** 类型：PLATFORM 平台 / TENANT 租户。 */
    private final String type;

    /** 状态：ACTIVE 启用 / SUSPENDED 停用。 */
    private final String status;

    /** 账号数，跨租户按 tenant_id 分组统计。 */
    private final Long userCount;

    /** 联系人。 */
    private final String contactName;

    /** 联系邮箱。 */
    private final String contactEmail;

    /** 备注。 */
    private final String remark;

    /** 创建时间。 */
    private final LocalDateTime createdAt;
}
