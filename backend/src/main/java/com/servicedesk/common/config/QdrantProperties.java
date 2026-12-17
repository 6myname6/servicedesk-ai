package com.servicedesk.common.config;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Qdrant 向量库配置，对应 {@code application.yml} 的 {@code qdrant} 前缀。
 *
 * <p>
 * 属于公共配置层。知识分块与长期记忆分别落在两个 collection，名称全部配置化，
 * 便于测试或迁移时替换；本地单节点无需 api-key，云端或开启鉴权时由环境变量注入。
 * </p>
 *
 * @param host       Qdrant 服务地址，默认 localhost
 * @param port       gRPC 端口，默认 6334（HTTP 6333 不走本客户端）
 * @param apiKey     API Key，可空
 * @param timeout    单次调用超时，默认 10s
 * @param collection collection 名称配置
 */
@ConfigurationProperties(prefix = "qdrant")
public record QdrantProperties(String host, int port, String apiKey, Duration timeout, Collection collection) {

    /**
     * collection 名称配置。
     *
     * @param kbChunk  知识分块 collection，默认 kb_chunk
     * @param aiMemory 长期记忆 collection，默认 ai_memory
     */
    public record Collection(String kbChunk, String aiMemory) {
    }
}
