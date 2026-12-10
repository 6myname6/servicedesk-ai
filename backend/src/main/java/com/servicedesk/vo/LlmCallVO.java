package com.servicedesk.vo;

import java.time.LocalDateTime;

import lombok.Builder;
import lombok.Getter;

/**
 * 模型调用记录视图对象，对应接口文档附录 A.25。
 *
 * <p>
 * 属于接口出参层，字段与 {@code llm_call} 一一对应，但<b>刻意不含 {@code cost}</b>：
 * 计价尚未接入，成本恒为 0，返回给前端只会展示一个假数字。等单价配置落地后再补字段。
 * </p>
 */
@Getter
@Builder
public class LlmCallVO {

  /** 记录主键。 */
  private final Long id;

  /** 链路 ID，同一次请求内的多次模型调用共用。 */
  private final String traceId;

  /** 发起人 ID，系统任务为 null。 */
  private final Long userId;

  /** 调用场景：CLASSIFY / SUGGEST / RAG / AGENT / NL2SQL / SUMMARY / EMBEDDING。 */
  private final String scene;

  /** 实际调用的模型名。 */
  private final String model;

  /** 输入 token 数，上游未返回时为 0。 */
  private final Integer promptTokens;

  /** 输出 token 数，上游未返回时为 0；Embedding 场景恒为 0。 */
  private final Integer completionTokens;

  /** 端到端耗时（毫秒）。 */
  private final Integer latencyMs;

  /** 是否命中缓存：1 命中 / 0 未命中。 */
  private final Integer cacheHit;

  /** 调用状态：OK / FAILED。 */
  private final String status;

  /** 失败原因，成功时为 null；只记可读摘要。 */
  private final String errorMessage;

  /** 调用时间。 */
  private final LocalDateTime createdAt;
}
