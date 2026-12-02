package com.servicedesk.service.ai.impl;

import java.math.BigDecimal;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.entity.LlmCall;
import com.servicedesk.mapper.LlmCallMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * AI 调用计量记录器：把每次模型调用落到 {@code llm_call} 表。
 *
 * <p>
 * 属于 AI 场景内部的支撑组件，是成本与排障的唯一数据源：谁、在什么场景、用了哪个模型、
 * 花了多少 token、耗时多久、成功还是失败。业务代码不直接操作这张表，统一走这里。
 * </p>
 *
 * <p>
 * 三条设计约束：
 * </p>
 * <ul>
 * <li><b>独立事务</b>（{@link Propagation#REQUIRES_NEW}）：计量与业务事务解耦。
 * 业务回滚不该抹掉“这次确实调了模型”的事实；业务大事务也不会因为多一条 insert 而拉长锁时间。</li>
 * <li><b>写失败只记日志</b>：计量是旁路，表满、连接抖动都不允许把用户的分类/问答请求打挂。</li>
 * <li><b>落库前截断</b>：错误信息来自上游异常，长度不可控，超过列宽会报 1406 并被吞掉，
 * 结果就是“失败了却没有记录”，所以先按列宽裁剪。</li>
 * </ul>
 *
 * <p>
 * 缓存命中同样要落一条：{@code cache_hit=1}、token 与耗时都是 0。否则月底对账时
 * “调用次数”与账单对不上，会误判模型降价。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmCallRecorder {
    /** 错误信息落库最大长度，与 {@code llm_call.error_message} 列宽一致。 */
    private static final int ERROR_MESSAGE_MAX_LENGTH = 512;

    /** 模型名落库最大长度，与 {@code llm_call.model} 列宽一致。 */
    private static final int MODEL_MAX_LENGTH = 64;

    /** 未命中缓存，对应 {@code llm_call.cache_hit} 的 0。 */
    private static final int CACHE_MISS = 0;

    /** 命中缓存，对应 {@code llm_call.cache_hit} 的 1。 */
    private static final int CACHE_HIT = 1;

    /** 计量表 Mapper，仅做 insert，不在这里查历史记录。 */
    private final LlmCallMapper llmCallMapper;

    /**
     * 记录一次成功的模型调用。
     *
     * @param context          调用上下文，提供 traceId、用户与场景
     * @param model            实际调用的模型名，超长会按列宽截断
     * @param promptTokens     输入 token 数，来自模型返回的用量
     * @param completionTokens 输出 token 数，来自模型返回的用量
     * @param latencyMs        端到端耗时（毫秒）
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordSuccess(AiCallContext context, String model,
            int promptTokens, int completionTokens, long latencyMs) {
        insertRecord(context, model, promptTokens, completionTokens, latencyMs, "OK", null, CACHE_MISS);
    }

    /**
     * 记录一次失败的模型调用：token 按 0 计，因为上游失败时通常拿不到用量。
     *
     * @param context      调用上下文
     * @param model        尝试调用的模型名
     * @param latencyMs    失败前的耗时（毫秒），用于区分“秒失败”与“超时失败”
     * @param errorMessage 失败原因，落库前截断到 512 字
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(AiCallContext context, String model, long latencyMs, String errorMessage) {
        insertRecord(context, model, 0, 0, latencyMs, "FAILED", errorMessage, CACHE_MISS);
    }

    /**
     * 记录一次缓存命中：没有真实 token 消耗与耗时，但要留痕，便于统计缓存收益。
     *
     * @param context 调用上下文
     * @param model   原调用使用的模型名，缓存不改变模型分工
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordCacheHit(AiCallContext context, String model) {
        insertRecord(context, model, 0, 0, 0L, "OK", null, CACHE_HIT);
    }

    /**
     * 组装并插入一条计量记录，所有对外方法最终都汇到这里。
     *
     * <p>
     * 整个 insert 包在 try/catch 里：计量是旁路，写失败只吞掉并记 warn，
     * 绝不向上抛，避免“记录失败”反过来影响业务结果。
     * </p>
     *
     * @param context          调用上下文
     * @param model            模型名，按 64 字截断
     * @param promptTokens     输入 token 数
     * @param completionTokens 输出 token 数
     * @param latencyMs        耗时（毫秒），超出 int 上限时按 int 最大值落库
     * @param status           调用结果，OK 或 FAILED
     * @param errorMessage     失败原因，成功时为 null
     * @param cacheHit         是否命中缓存，0 未命中 / 1 命中
     */
    private void insertRecord(AiCallContext context, String model, int promptTokens, int completionTokens,
            long latencyMs, String status, String errorMessage, int cacheHit) {
        try {
            LlmCall call = new LlmCall();
            call.setTraceId(context.traceId());
            call.setUserId(context.userId());
            call.setScene(context.scene().name());
            call.setModel(truncate(model, MODEL_MAX_LENGTH));
            call.setPromptTokens(promptTokens);
            // latency_ms 是 int 列，先夹紧再强转，防止溢出成负数
            call.setLatencyMs((int) Math.min(latencyMs, Integer.MAX_VALUE));
            // 价目表尚未接入，成本先记 0；对账以 token 为准，接入单价后在这里计算
            call.setCost(BigDecimal.ZERO);
            call.setCacheHit(cacheHit);
            call.setStatus(status);
            call.setErrorMessage(truncate(errorMessage, ERROR_MESSAGE_MAX_LENGTH));
            call.setCompletionTokens(completionTokens);
            llmCallMapper.insert(call);
        } catch (Exception e) {
            log.warn("llm_call写入失败traceId={},scene={},model={}", context.traceId(), context.scene(), model, e);
        }
    }

    /**
     * 按列长度截断字符串，防止超长值触发 MySQL 1406 导致整条记录丢失。
     *
     * @param value 原始文本，可为 null
     * @param max   最大保留长度
     * @return 截断后的文本；null 原样返回
     */
    private String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
