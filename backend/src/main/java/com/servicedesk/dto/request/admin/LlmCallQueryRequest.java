package com.servicedesk.dto.request.admin;

import java.time.LocalDateTime;

import org.springframework.format.annotation.DateTimeFormat;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 模型调用记录的查询条件，对应接口文档 9.14。
 *
 * <p>
 * 属于接口入参层，通过 queryString 绑定。所有过滤条件互相独立，为空即不过滤；
 * 时间不传时由 Service 兜底为近 7 天，避免百万级计量表被全量分页扫描。
 * </p>
 *
 * <p>
 * 不含 {@code cost} 条件：计价未接入，按成本过滤没有意义。
 * </p>
 */
@Data
public class LlmCallQueryRequest {

  /** 场景过滤，取值见 {@code com.servicedesk.entity.enums.AiScene}，为空表示不过滤。 */
  private String scene;

  /** 模型名过滤，精确匹配，为空表示不过滤。 */
  private String model;

  /** 状态过滤：OK / FAILED，为空表示不过滤。 */
  private String status;

  /** 缓存命中过滤：1 命中 / 0 未命中，为空表示不过滤。 */
  @Min(value = 0, message = "cacheHit 只能为 0 或 1")
  @Max(value = 1, message = "cacheHit 只能为 0 或 1")
  private Integer cacheHit;

  /** 发起人过滤，为空表示不过滤。 */
  private Long userId;

  /** 链路 ID 过滤，精确匹配，为空表示不过滤。 */
  private String traceId;

  /** 起始时间（含），格式 {@code yyyy-MM-dd'T'HH:mm:ss}，为空时取结束时间前 7 天。 */
  @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
  private LocalDateTime startTime;

  /** 结束时间（含），格式同上，为空时取当前时刻。 */
  @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
  private LocalDateTime endTime;

  /** 页码，从 1 开始，默认 1。 */
  @Min(value = 1, message = "页码不能小于 1")
  private Integer page = 1;

  /** 每页条数，默认 10，上限 100；超出直接 400，不静默截断。 */
  @Min(value = 1, message = "每页条数不能小于 1")
  @Max(value = 100, message = "每页条数不能超过 100")
  private Integer size = 10;
}
