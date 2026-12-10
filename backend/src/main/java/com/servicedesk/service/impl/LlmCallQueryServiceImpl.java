package com.servicedesk.service.impl;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Locale;

import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.admin.LlmCallQueryRequest;
import com.servicedesk.entity.LlmCall;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.mapper.LlmCallMapper;
import com.servicedesk.service.LlmCallQueryService;
import com.servicedesk.vo.LlmCallVO;

import lombok.RequiredArgsConstructor;

/**
 * 模型调用记录查询实现（接口 9.14）。
 *
 * <p>
 * 属于业务实现层，只做「条件归一化 + 一次分页查询 + 实体转 VO」，不碰缓存与 AI 网关。
 * </p>
 *
 * <p>
 * 三条口径：
 * </p>
 * <ul>
 * <li>场景与状态在入参处校验，非法直接 400，不把脏条件带进 SQL；</li>
 * <li>时间不传时默认近 7 天，且只取一次当前时刻，避免同一次请求出现两个时间基准；</li>
 * <li>排序固定「调用时间倒序 + 主键倒序」，同一毫秒内的多条记录顺序稳定。</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class LlmCallQueryServiceImpl implements LlmCallQueryService {

  /** 未传时间范围时的默认天数。 */
  private static final int DEFAULT_RANGE_DAYS = 7;

  /** 成功状态，对应 {@code llm_call.status}。 */
  private static final String STATUS_OK = "OK";

  /** 失败状态，对应 {@code llm_call.status}。 */
  private static final String STATUS_FAILED = "FAILED";

  /** 模型调用计量 Mapper，仅做分页查询。 */
  private final LlmCallMapper llmCallMapper;

  /** 业务时钟，用于计算默认时间范围，禁止直接用 {@code LocalDateTime.now()}。 */
  private final Clock clock;

  /**
   * 分页查询模型调用记录。
   *
   * @param query 查询条件
   * @return 分页结果，不含成本字段
   * @throws BusinessException 场景、状态非法或开始时间晚于结束时间时抛出 400
   */
  @Override
  public PageResult<LlmCallVO> page(LlmCallQueryRequest query) {
    String scene = normalizeScene(query.getScene());
    String status = normalizeStatus(query.getStatus());
    String model = trimToNull(query.getModel());
    String traceId = trimToNull(query.getTraceId());
    LocalDateTime endTime = query.getEndTime() == null ? LocalDateTime.now(clock) : query.getEndTime();
    LocalDateTime startTime = query.getStartTime() == null
        ? endTime.minusDays(DEFAULT_RANGE_DAYS)
        : query.getStartTime();
    if (startTime.isAfter(endTime)) {
      throw new BusinessException(400, "开始时间不能晚于结束时间");
    }

    LambdaQueryWrapper<LlmCall> wrapper = Wrappers.<LlmCall>lambdaQuery()
        .eq(scene != null, LlmCall::getScene, scene)
        .eq(model != null, LlmCall::getModel, model)
        .eq(status != null, LlmCall::getStatus, status)
        .eq(query.getCacheHit() != null, LlmCall::getCacheHit, query.getCacheHit())
        .eq(query.getUserId() != null, LlmCall::getUserId, query.getUserId())
        .eq(traceId != null, LlmCall::getTraceId, traceId)
        .ge(LlmCall::getCreatedAt, startTime)
        .le(LlmCall::getCreatedAt, endTime)
        .orderByDesc(LlmCall::getCreatedAt)
        .orderByDesc(LlmCall::getId);

    IPage<LlmCall> page = llmCallMapper.selectPage(new Page<>(query.getPage(), query.getSize()), wrapper);
    return PageResult.from(page, this::toVO);
  }

  /**
   * 校验并归一化场景过滤值。
   *
   * @param rawScene 原始场景，可为空
   * @return 枚举名；为空时返回 null 表示不过滤
   * @throws BusinessException 取值不在 {@link AiScene} 中时抛出 400
   */
  private String normalizeScene(String rawScene) {
    String scene = trimToNull(rawScene);
    if (scene == null) {
      return null;
    }
    String upper = scene.toUpperCase(Locale.ROOT);
    for (AiScene value : AiScene.values()) {
      if (value.name().equals(upper)) {
        return upper;
      }
    }
    throw new BusinessException(400, "scene 取值不合法");
  }

  /**
   * 校验并归一化状态过滤值。
   *
   * @param rawStatus 原始状态，可为空
   * @return OK 或 FAILED；为空时返回 null 表示不过滤
   * @throws BusinessException 取值不是 OK / FAILED 时抛出 400
   */
  private String normalizeStatus(String rawStatus) {
    String status = trimToNull(rawStatus);
    if (status == null) {
      return null;
    }
    String upper = status.toUpperCase(Locale.ROOT);
    if (STATUS_OK.equals(upper) || STATUS_FAILED.equals(upper)) {
      return upper;
    }
    throw new BusinessException(400, "status 只能为 OK 或 FAILED");
  }

  /**
   * 去掉首尾空白，空串归一为 null。
   *
   * @param value 原始字符串
   * @return 去空白后的值；空白时返回 null
   */
  private String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isEmpty() ? null : trimmed;
  }

  /**
   * 实体转视图对象，刻意不映射成本字段。
   *
   * @param call 计量记录
   * @return 接口出参
   */
  private LlmCallVO toVO(LlmCall call) {
    return LlmCallVO.builder()
        .id(call.getId())
        .traceId(call.getTraceId())
        .userId(call.getUserId())
        .scene(call.getScene())
        .model(call.getModel())
        .promptTokens(call.getPromptTokens())
        .completionTokens(call.getCompletionTokens())
        .latencyMs(call.getLatencyMs())
        .cacheHit(call.getCacheHit())
        .status(call.getStatus())
        .errorMessage(call.getErrorMessage())
        .createdAt(call.getCreatedAt())
        .build();
  }
}
