package com.servicedesk.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 租户实体，对应表 {@code tenant}。
 *
 * <p>
 * 属于持久化层，是多租户隔离根：除本表外所有业务表都含 {@code tenant_id}。
 * 平台自身也是一条 {@code type=PLATFORM} 的记录，保证 {@code tenant_id} 全表非空，
 * 自动注入不需要处理 NULL 分支。字段与 {@code docs/数据库设计.md} 4.0 一一对应。
 * </p>
 */
@Data
@TableName("tenant")
public class Tenant {

  /** 主键，数据库自增。 */
  @TableId(type = IdType.AUTO)
  private Long id;

  /** 企业编码，登录时输入，全局唯一；小写字母、数字、短横线，创建后不可修改。 */
  private String code;

  /** 企业名称。 */
  private String name;

  /** 类型：PLATFORM 平台 / TENANT 租户；平台记录有且仅有一条。 */
  private String type;

  /** 状态：ACTIVE 启用 / SUSPENDED 停用；平台记录不可停用。 */
  private String status;

  /** 联系人。 */
  private String contactName;

  /** 联系邮箱。 */
  private String contactEmail;

  /** 备注。 */
  private String remark;

  /** 创建时间，数据库默认值填充。 */
  private LocalDateTime createdAt;

  /** 更新时间，数据库 ON UPDATE 维护。 */
  private LocalDateTime updatedAt;
}
