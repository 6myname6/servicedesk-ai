package com.servicedesk.common.api;

import java.util.Objects;
import java.util.UUID;

import com.servicedesk.entity.enums.AiScene;

/**
 * AI调用上下文
 */
public record AiCallContext(AiScene scene, Long userId, String traceId) {

    /**
     * 紧凑构造器
     * 
     * @param scene   场景
     * @param userId  用户ID
     * @param traceId 链路ID
     * 
     */
    public AiCallContext {
        Objects.requireNonNull(scene, "scene不能为空");
        if (traceId == null || traceId.isEmpty()) {
            throw new IllegalArgumentException("traceId不能为空");
        }
    }

    /**
     * 创建AI调用上下文
     * 
     * @param scene  场景
     * @param userId 用户ID
     * @return AI调用上下文
     */
    public static AiCallContext of(AiScene scene, Long userId) {
        return new AiCallContext(scene, userId, UUID.randomUUID().toString());
    }
}
