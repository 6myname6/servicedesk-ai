package com.servicedesk.service.support;

import java.util.List;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.impl.PromptLoader;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 问题预处理器：售后领域门控与书面化改写（对话模式与工作模式共用）。
 *
 * <p>
 * 属于 service.support 的共用组件。职责边界：只做「拼提示词 → 调一次模型 → 严格解析 JSON → 失败按原文放行」，
 * 不负责检索、不调用主模型、不写会话历史与长期记忆；是否短路由调用方根据
 * {@link PreprocessResult#relevant()} 决定。
 * </p>
 *
 * <p>
 * 三条硬约束：
 * </p>
 * <ul>
 * <li>fail-open：超时、503、非 JSON、字段缺失或类型不符、改写为空或超长时，一律返回
 * {@code {relevant=true, rewritten=原文}}，不阻塞主链路；</li>
 * <li>改写结果只用于检索或编排，原文仍由调用方用于回答、展示与审计；</li>
 * <li>日志只记录长度与原因，禁止打印用户原文与模型输出，避免业务内容进日志。</li>
 * </ul>
 *
 * <p>
 * 依赖方向：只依赖 {@link AiGateway}（统一超时、计量）与 {@link PromptLoader}（读取
 * {@code prompts/preprocess.md}），不依赖 Mapper 与业务 Service，可被对话模式与工作模式共同调用。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class QueryPreprocessor {

    /** 改写结果最大长度（字符数），超出回退原文，与开发文档 7.5 一致 */
    private static final int MAX_REWRITE_LENGTH = 500;

    /** 询问上文对话内容的关键词：命中时领域外拒答路径才携带历史对话，避免无关问题复述上一轮 */
    private static final List<String> HISTORY_QUESTION_KEYWORDS = List.of(
            "刚刚", "刚才", "上一", "上个", "前面", "之前", "我问了", "我说了",
            "问了什么", "说了什么", "问的是", "提的问题", "上轮");

    /** AI 网关，负责超时、降级与 llm_call 计量 */
    private final AiGateway aiGateway;

    /** 提示词装载器，按场景读取 system 提示词 */
    private final PromptLoader promptLoader;

    /** JSON 解析器，由 Spring Boot 自动配置注入 */
    private final ObjectMapper objectMapper;

    /**
     * 预处理结果。
     *
     * @param relevant  是否属于售后领域；false 表示明确领域外或无检索意义，调用方应直接短路返回固定拒答
     * @param rewritten 用于检索或编排的改写结果；短路与 fail-open 时为原文
     */
    public record PreprocessResult(boolean relevant, String rewritten) {
    }

    /**
     * 对用户问题做一次预处理：领域门控 + 书面化改写。
     *
     * <p>
     * 以 {@code PREPROCESS} 场景调用一次模型（独立 4s 超时档并写 {@code llm_call}），
     * 用户原话与历史轮次只放入 user 段，不拼进 system。任何失败都按原文放行（fail-open），不向上抛异常。
     * </p>
     *
     * @param rawText 用户当前问题原文
     * @param history 最近历史轮次，按时间正序，可为 null 或空列表
     * @return 预处理结果；领域外短路返回 {@code relevant=false}，其余情况 {@code relevant=true}
     * @throws BusinessException 未登录时抛出 401（不 fail-open，避免缺失计量用户）
     */
    public PreprocessResult preprocess(String rawText, List<String> history) {
        if (rawText == null || rawText.isBlank()) {
            return new PreprocessResult(true, rawText == null ? "" : rawText);
        }
        AiCallContext context = AiCallContext.of(AiScene.PREPROCESS, UserContext.getUserId());
        String output;
        try {
            String systemPrompt = promptLoader.loadSection(AiScene.PREPROCESS, PromptLoader.Section.SYSTEM);
            output = aiGateway.chat(context, systemPrompt, buildUserPrompt(rawText, history)).text();
        } catch (BusinessException e) {
            log.warn("问题预处理调用失败，按原文放行，code={}, rawLength={}", e.getCode(), rawText.length());
            return failOpen(rawText);
        } catch (RuntimeException e) {
            log.warn("问题预处理调用异常，按原文放行，error={}, rawLength={}", e.getClass().getSimpleName(),
                    rawText.length());
            return failOpen(rawText);
        }
        return parseOutput(output, rawText);
    }

    /**
     * 判断问题是否在询问上文对话内容（如「我刚刚问了什么」「上一个问题是什么」）。
     *
     * <p>
     * 领域外拒答路径只在命中时携带历史对话：其他无关问题不携带历史，避免主模型把上一轮问题
     * 当成回答内容复述出来；该判断只影响拒答提示词是否带历史，不影响领域判定结果。
     * </p>
     *
     * @param question 用户问题原文，可为 null
     * @return true 表示在询问上文对话内容
     */
    public static boolean isHistoryQuestion(String question) {
        if (question == null || question.isBlank()) {
            return false;
        }
        String text = question.strip();
        for (String keyword : HISTORY_QUESTION_KEYWORDS) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析模型输出并按严格口径校验字段类型与改写长度。
     *
     * @param output  模型原始输出，可为 null
     * @param rawText 用户问题原文，用于 fail-open 回退
     * @return 合法时返回解析结果；不合法时返回原文放行结果
     */
    private PreprocessResult parseOutput(String output, String rawText) {
        if (output == null || output.isBlank()) {
            log.warn("问题预处理输出为空，按原文放行，rawLength={}", rawText.length());
            return failOpen(rawText);
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(extractJson(output));
        } catch (Exception e) {
            // 只记异常类型：Jackson 的 message 会回显模型输出，属于业务内容，不进日志
            log.warn("问题预处理输出不是合法JSON，按原文放行，error={}, outputLength={}",
                    e.getClass().getSimpleName(), output.length());
            return failOpen(rawText);
        }
        if (root == null || !root.isObject()) {
            log.warn("问题预处理输出不是JSON对象，按原文放行，outputLength={}", output.length());
            return failOpen(rawText);
        }
        JsonNode relevantNode = root.get("relevant");
        if (relevantNode == null || !relevantNode.isBoolean()) {
            log.warn("问题预处理输出缺少布尔字段relevant，按原文放行，outputLength={}", output.length());
            return failOpen(rawText);
        }
        if (!relevantNode.booleanValue()) {
            // 明确领域外或无检索意义：调用方直接返回固定拒答，不检索、不调主模型
            return new PreprocessResult(false, rawText);
        }
        JsonNode rewrittenNode = root.get("rewritten");
        if (rewrittenNode == null || !rewrittenNode.isTextual()) {
            log.warn("问题预处理输出缺少文本字段rewritten，按原文放行，outputLength={}", output.length());
            return failOpen(rawText);
        }
        String rewritten = rewrittenNode.asText().strip();
        if (rewritten.isEmpty()) {
            log.warn("问题预处理改写结果为空，按原文放行，rawLength={}", rawText.length());
            return failOpen(rawText);
        }
        if (rewritten.length() > MAX_REWRITE_LENGTH) {
            log.warn("问题预处理改写结果超长，按原文放行，rewrittenLength={}, maxLength={}", rewritten.length(),
                    MAX_REWRITE_LENGTH);
            return failOpen(rawText);
        }
        return new PreprocessResult(true, rewritten);
    }

    /**
     * 组装 user 段：历史对话（可选）+ 当前问题，两者都只作为数据传入。
     *
     * @param rawText 当前问题原文
     * @param history 最近历史轮次，可为 null
     * @return user 提示词
     */
    private String buildUserPrompt(String rawText, List<String> history) {
        StringBuilder builder = new StringBuilder();
        if (history != null && !history.isEmpty()) {
            builder.append("【历史对话】\n");
            for (String round : history) {
                if (round != null && !round.isBlank()) {
                    builder.append(round.strip()).append('\n');
                }
            }
            builder.append('\n');
        }
        builder.append("【当前问题】\n").append(rawText.strip());
        return builder.toString();
    }

    /**
     * 从模型输出中截取 JSON 片段，兼容 Markdown 代码块包裹或前后带解释文字。
     *
     * @param output 模型原始输出
     * @return 第一个左花括号到最后一个右花括号之间的内容；找不到时原样返回交给 Jackson 报错
     */
    private String extractJson(String output) {
        String text = output.strip();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return text;
        }
        return text.substring(start, end + 1);
    }

    /**
     * 构造 fail-open 结果：按原文放行。
     *
     * @param rawText 用户问题原文
     * @return {@code {relevant=true, rewritten=原文}}
     */
    private PreprocessResult failOpen(String rawText) {
        return new PreprocessResult(true, rawText);
    }
}
