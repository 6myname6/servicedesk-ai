package com.servicedesk.service.ai;

import java.util.List;

import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiEmbeddingResult;

/**
 * AI 网关：业务侧唯一接触模型的入口。
 *
 * <p>
 * 属于 AI 模块的对外契约。业务层只依赖本接口，不直接持有 {@code ChatModel} /
 * {@code EmbeddingModel}，这样才能在网关内部统一处理超时、降级、图片预检与 {@code llm_call} 计量。
 * </p>
 *
 * <p>
 * 失败口径固定：未配置 Key、超时、上游异常统一 503；入参为空 400。
 * 业务层按「AI 暂不可用」降级即可，不需要区分具体是哪种上游错误。
 * </p>
 */
public interface AiGateway {

    /**
     * 文本对话：分类、摘要、知识推荐、Agent 单步共用。
     *
     * @param context      调用上下文，提供 scene（决定超时分档）、userId 与 traceId
     * @param systemPrompt 系统提示词，承载角色与输出约束
     * @param userPrompt   用户输入，只作为数据传入，禁止拼进系统提示词
     * @return 模型输出文本、模型名、双 token 与耗时
     * @throws com.servicedesk.common.exception.BusinessException 入参为空
     *                                                            400；未配置、超时或上游异常
     *                                                            503
     */
    AiChatResult chat(AiCallContext context, String systemPrompt, String userPrompt);

    /**
     * 带图对话：图片以 URL 透传供应商，不下载正文。
     *
     * <p>
     * 图片先经白名单与 HEAD 预检，单张不可用时按无图处理，不影响其余图片与文本部分。
     * </p>
     *
     * @param context      调用上下文，scene 决定超时分档
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户输入
     * @param imageUrls    图片地址，须为本系统对象存储域名
     * @return 模型输出文本与计量信息
     * @throws com.servicedesk.common.exception.BusinessException 未配置、超时或上游异常 503
     */
    AiChatResult chatWithImages(AiCallContext context, String systemPrompt,
            String userPrompt, List<String> imageUrls);

    /**
     * 文本向量化：索引写入与检索查询共用。
     *
     * <p>
     * 实现按 {@code ai.embedding.batch-size} 自动分批，并校验向量维度为 1024、
     * 数量与入参文本一致；每批写一条计量。
     * </p>
     *
     * @param context 调用上下文，scene 固定为 {@code EMBEDDING}
     * @param texts   待向量化文本，不可为空
     * @return 与 texts 顺序一致的向量列表及计量信息
     * @throws com.servicedesk.common.exception.BusinessException 未配置、超时或上游异常 503
     */
    AiEmbeddingResult embed(AiCallContext context, List<String> texts);
}
