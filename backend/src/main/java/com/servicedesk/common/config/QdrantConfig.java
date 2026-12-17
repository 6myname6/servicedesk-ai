package com.servicedesk.common.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

import io.qdrant.client.QdrantClient;
import io.qdrant.client.QdrantGrpcClient;

/**
 * Qdrant 客户端装配。
 *
 * <p>
 * 属于公共配置层，只负责按配置创建并托管 {@link QdrantClient}，不含任何业务语义。
 * 本地开发使用明文 gRPC（{@code useTls=false}）；云端实例开启鉴权时通过 {@code qdrant.api-key} 注入。
 * </p>
 */
@Configuration
public class QdrantConfig {

    /**
     * 创建 Qdrant 客户端，容器关闭时自动释放底层连接。
     *
     * @param properties Qdrant 配置
     * @return Qdrant 客户端
     */
    @Bean(destroyMethod = "close")
    public QdrantClient qdrantClient(QdrantProperties properties) {
        QdrantGrpcClient.Builder builder = QdrantGrpcClient.newBuilder(properties.host(), properties.port(), false);
        if (StringUtils.hasText(properties.apiKey())) {
            builder.withApiKey(properties.apiKey());
        }
        if (properties.timeout() != null) {
            builder.withTimeout(properties.timeout());
        }
        return new QdrantClient(builder.build());
    }
}
