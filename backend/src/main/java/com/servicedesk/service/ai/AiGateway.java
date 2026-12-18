package com.servicedesk.service.ai;

import java.util.List;

import com.servicedesk.common.api.AiAgentMessage;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.api.AiToolChatResult;
import com.servicedesk.common.api.AiToolSpec;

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
     * 带工具定义的文本对话：Agent 工作模式单步编排使用。
     *
     * <p>
     * 与 {@link #chat(AiCallContext, String, String)} 共用同一文本模型、超时分档与
     * {@code llm_call} 计量口径，区别仅在于请求携带工具定义与多轮消息、响应额外返回模型请求的工具调用。
     * 工具定义与消息均通过自有契约对象传入，不把底层模型 SDK 类型暴露给业务层。
     * </p>
     *
     * @param context      调用上下文，scene 应为 {@code AGENT}，决定 20s 单步超时与计量归属
     * @param systemPrompt 系统提示词，承载角色与工具选择纪律；为空时不追加 system 消息
     * @param messages     多轮消息（用户目标、历史 assistant 工具调用、工具结果），不能为空
     * @param tools        暴露给模型的工具定义列表，为空时不携带工具
     * @return 模型正文、工具调用请求、结束原因与计量信息
     * @throws com.servicedesk.common.exception.BusinessException 未配置、超时或上游异常 503；
     *                                                            消息为空 400
     */
    AiToolChatResult chatWithTools(AiCallContext context, String systemPrompt, List<AiAgentMessage> messages,
            List<AiToolSpec> tools);

    /**
     * 流式文本对话：对话模式流式问答（接口 7.7）使用。
     *
     * <p>
     * 回调分段输出，场景超时、失败 503 与 {@code llm_call} 计量口径与同步
     * {@link #chat(AiCallContext, String, String)} 一致；供应商未返回 usage 时 token 记 0 并在日志标注。
     * 校验类失败（未配置 503、入参为空 400）同步抛出；流开始后的超时与上游失败通过
     * {@link StreamCallbacks#onError(BusinessException)} 回调。
     * </p>
     *
     * @param context      调用上下文，提供 scene（决定超时分档）、userId 与 traceId
     * @param systemPrompt 系统提示词，承载角色与输出约束
     * @param userPrompt   用户输入，只作为数据传入
     * @param callbacks    流式回调，不能为空
     * @throws com.servicedesk.common.exception.BusinessException 未配置 503、入参为空 400
     */
    void chatStream(AiCallContext context, String systemPrompt, String userPrompt, StreamCallbacks callbacks);

    /**
     * 流式对话回调：分段文本、正常完成、失败。
     *
     * <p>
     * 三个回调至多触发一次终态（{@link #onComplete()} 或 {@link #onError(BusinessException)} 二选一），
     * {@link #onDelta(String)} 只在完成前触发。
     * </p>
     */
    interface StreamCallbacks {

        /**
         * 收到一段增量文本。
         *
         * @param text 文本片段，非空
         */
        void onDelta(String text);

        /**
         * 模型流正常结束，计量已落库。
         */
        void onComplete();

        /**
         * 流式调用失败或超时，计量已落库。
         *
         * @param error 业务异常，状态码固定 503
         */
        void onError(com.servicedesk.common.exception.BusinessException error);
    }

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
