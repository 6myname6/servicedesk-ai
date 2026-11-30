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

@Slf4j
@Service
@RequiredArgsConstructor
public class LlmCallRecorder {
    private static final int ERROR_MESSAGE_MAX_LENGTH = 512;
    private static final int MODEL_MAX_LENGTH = 64;
    private final LlmCallMapper llmCallMapper;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordSuccess(AiCallContext context, String model,
            int promptTokens, int completionTokens, long latencyMs) {
        insertRecord(context, model, promptTokens, completionTokens, latencyMs, "OK", null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void recordFailure(AiCallContext context, String model, long latencyMs, String errorMessage) {
        insertRecord(context, model, 0, 0, latencyMs, "FAILED", errorMessage);
    }

    private void insertRecord(AiCallContext context, String model, int promptTokens, int completionTokens,
            long latencyMs, String status, String errorMessage) {
        try {
            LlmCall call = new LlmCall();
            call.setTraceId(context.traceId());
            call.setUserId(context.userId());
            call.setScene(context.scene().name());
            call.setModel(truncate(model, MODEL_MAX_LENGTH));
            call.setPromptTokens(promptTokens);
            call.setLatencyMs((int) Math.min(latencyMs, Integer.MAX_VALUE));
            call.setCost(BigDecimal.ZERO);
            call.setCacheHit(0);
            call.setStatus(status);
            call.setErrorMessage(truncate(errorMessage, ERROR_MESSAGE_MAX_LENGTH));
            call.setCompletionTokens(completionTokens);
            llmCallMapper.insert(call);
        } catch (Exception e) {
            log.warn("llm_call写入失败traceId={},scene={},model={}", context.traceId(), context.scene(), model, e);
        }
    }

    /**
     * 按列长度截断字符串
     * 
     * @param value
     * @param max
     * @return
     */
    private String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }
}
