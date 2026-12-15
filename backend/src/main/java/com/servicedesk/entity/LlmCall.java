package com.servicedesk.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 模型调用计量实体，对应表 {@code llm_call}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.13 一一对应；一次模型调用写一行，
 * 用于 token 配额、成本估算与按场景排障，业务代码不直接读本表做业务流程判断。
 * </p>
 *
 * <p>
 * {@link #scene} 取值见 {@code docs/开发文档.md} 12.1，必须传枚举名而不是中文；
 * {@link #userId} 允许为空，表示定时任务等无登录上下文的系统调用；
 * {@link #cost} 是估算值，未配置模型单价时写 0，不要用它做财务口径。
 * </p>
 */
@Data
@TableName("llm_call")
public class LlmCall {

  /** 主键，数据库自增。 */
  @TableId(type = IdType.AUTO)
  private Long id;

  /** 所属租户 ID，逻辑外键 tenant.id；用于按租户计量与配额。 */
  private Long tenantId;

  /** 链路 ID，必填；同一次请求内的多次模型调用共用一个值，便于串联日志。 */
  private String traceId;

  /** 发起人，可空，逻辑外键 sys_user.id；系统任务不写。 */
  private Long userId;

  /** 调用场景：CLASSIFY / SUGGEST / RAG / AGENT / NL2SQL / SUMMARY / EMBEDDING。 */
  private String scene;

  /** 实际调用的模型名，例如 qwen-plus、qwen-vl-plus、text-embedding-v4。 */
  private String model;

  /** 输入 token 数，未知时写 0。 */
  private Integer promptTokens;

  /** 输出 token 数，未知时写 0；Embedding 场景通常为 0。 */
  private Integer completionTokens;

  /** 调用耗时（毫秒），包含网络与服务端处理时间。 */
  private Integer latencyMs;

  /** 估算成本（元），DECIMAL(10,6)；未配置单价时为 0。 */
  private BigDecimal cost;

  /** 是否命中缓存：1 命中 / 0 未命中，默认 0。 */
  private Integer cacheHit;

  /** 调用状态：OK / FAILED，默认 OK。 */
  private String status;

  /** 失败原因，可空；只记可读摘要，不写完整 prompt 或响应。 */
  private String errorMessage;

  /** 调用时间，数据库默认值填充。 */
  private LocalDateTime createdAt;
}
