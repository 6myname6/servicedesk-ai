package com.servicedesk.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.impl.PromptLoader;
import com.servicedesk.service.support.QueryPreprocessor;
import com.servicedesk.service.support.QueryPreprocessor.PreprocessResult;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * 问题预处理器单元测试：不启动 Spring，不访问真实模型。
 *
 * <p>
 * 覆盖领域外短路、领域内放行、边界模糊放行、改写保留关键实体、改写为空或超长回退原文、
 * 非 JSON / 字段缺失 / 503 / 超时 fail-open、调用上下文与日志脱敏。
 * 提示词使用真实的 {@code prompts/preprocess.md}，顺带校验提示词文件可加载且约束完整。
 * </p>
 */
class QueryPreprocessorTest {

    /** 当前登录用户 ID，用于断言计量上下文。 */
    private static final Long USER_ID = 42L;

    /** AI 网关替身。 */
    private AiGateway aiGateway;

    /** 被测预处理器。 */
    private QueryPreprocessor preprocessor;

    /**
     * 组装被测对象并设置登录上下文。
     */
    @BeforeEach
    void setUp() {
        aiGateway = mock(AiGateway.class);
        preprocessor = new QueryPreprocessor(aiGateway, new PromptLoader(), new ObjectMapper());
        UserContext.set(new LoginUser(USER_ID, "eng1", "工程师", "ENGINEER", 3L));
    }

    /**
     * 清理登录上下文，避免串到其他用例。
     */
    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /**
     * 明确领域外：返回 relevant=false 短路结果，不携带改写结果。
     */
    @Test
    @DisplayName("领域外短路：relevant=false 直接返回短路结果")
    void shouldShortCircuitWhenOutOfDomain() {
        stubOutput("{\"relevant\": false, \"rewritten\": \"\"}");

        PreprocessResult result = preprocessor.preprocess("1+1 等于几", List.of());

        assertThat(result.relevant()).isFalse();
        assertThat(result.rewritten()).isEqualTo("1+1 等于几");
    }

    /**
     * 领域内：返回改写结果，用户原文保持不变。
     */
    @Test
    @DisplayName("领域内放行：返回改写结果且原文不被篡改")
    void shouldPassThroughAndUseRewrittenWhenInDomain() {
        stubOutput("{\"relevant\": true, \"rewritten\": \"空压机运行时出现异响的排查步骤\"}");
        String rawText = "那个异响咋弄";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo("空压机运行时出现异响的排查步骤");
        assertThat(rawText).isEqualTo("那个异响咋弄");
    }

    /**
     * 边界模糊：模型按提示词保守判 true 时正常放行，并确认提示词包含保守放行约束。
     */
    @Test
    @DisplayName("边界模糊放行：模型判 true 时放行，提示词含保守放行约束")
    void shouldPassThroughWhenBoundaryAmbiguous() {
        stubOutput("{\"relevant\": true, \"rewritten\": \"设备报修流程咨询\"}");

        PreprocessResult result = preprocessor.preprocess("你们那个流程怎么走", List.of());

        assertThat(result.relevant()).isTrue();
        ArgumentCaptor<String> systemCaptor = ArgumentCaptor.forClass(String.class);
        verify(aiGateway).chat(any(AiCallContext.class), systemCaptor.capture(), anyString());
        assertThat(systemCaptor.getValue()).contains("边界模糊").contains("保守判 relevant=true");
    }

    /**
     * 改写保留关键实体：设备型号与错误码原样保留，不被模型改写或省略。
     */
    @Test
    @DisplayName("改写保留关键实体：设备型号与错误码原样保留")
    void shouldPreserveKeyEntitiesInRewritten() {
        stubOutput("{\"relevant\": true, \"rewritten\": \"PAK-200 空压机报 E023 故障的处理方法\"}");
        String rawText = "那个 PAK-200 报 E023 咋弄";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).contains("PAK-200").contains("E023");
        assertThat(rawText).isEqualTo("那个 PAK-200 报 E023 咋弄");
    }

    /**
     * 改写为空：回退原文放行。
     */
    @Test
    @DisplayName("改写为空：回退原文放行")
    void shouldFallbackToRawWhenRewrittenBlank() {
        stubOutput("{\"relevant\": true, \"rewritten\": \"   \"}");
        String rawText = "空压机异响怎么排查";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo(rawText);
    }

    /**
     * 改写超长：超过 500 字回退原文放行。
     */
    @Test
    @DisplayName("改写超长：超过 500 字回退原文放行")
    void shouldFallbackToRawWhenRewrittenTooLong() {
        String tooLong = "长".repeat(501);
        stubOutput("{\"relevant\": true, \"rewritten\": \"" + tooLong + "\"}");
        String rawText = "空压机异响怎么排查";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo(rawText);
    }

    /**
     * 改写恰好 500 字：属于上限内，正常采用改写结果。
     */
    @Test
    @DisplayName("改写上限：恰好 500 字正常采用")
    void shouldAcceptRewrittenAtMaxLength() {
        String maxLength = "长".repeat(500);
        stubOutput("{\"relevant\": true, \"rewritten\": \"" + maxLength + "\"}");

        PreprocessResult result = preprocessor.preprocess("空压机异响怎么排查", List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo(maxLength);
    }

    /**
     * 非 JSON 输出：fail-open 按原文放行。
     */
    @Test
    @DisplayName("非 JSON：fail-open 按原文放行")
    void shouldFallbackToRawWhenOutputNotJson() {
        stubOutput("我认为这是售后问题");
        String rawText = "空压机异响怎么排查";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo(rawText);
    }

    /**
     * 字段缺失或类型不符：一律 fail-open 按原文放行。
     */
    @Test
    @DisplayName("字段缺失或类型不符：fail-open 按原文放行")
    void shouldFallbackToRawWhenFieldsMissingOrWrongType() {
        List<String> invalidOutputs = List.of(
                "{\"rewritten\": \"空压机异响排查步骤\"}",
                "{\"relevant\": \"true\", \"rewritten\": \"空压机异响排查步骤\"}",
                "{\"relevant\": true}",
                "{\"relevant\": true, \"rewritten\": 123}",
                "[]");
        String rawText = "空压机异响怎么排查";

        for (String invalidOutput : invalidOutputs) {
            stubOutput(invalidOutput);

            PreprocessResult result = preprocessor.preprocess(rawText, List.of());

            assertThat(result.relevant()).isTrue();
            assertThat(result.rewritten()).isEqualTo(rawText);
        }
    }

    /**
     * 模型输出被 Markdown 代码块包裹时仍能提取并解析。
     */
    @Test
    @DisplayName("Markdown 代码块包裹：可正常解析")
    void shouldParseJsonWrappedInMarkdownFence() {
        stubOutput("```json\n{\"relevant\": true, \"rewritten\": \"空压机异响排查步骤\"}\n```");

        PreprocessResult result = preprocessor.preprocess("那个异响咋弄", List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo("空压机异响排查步骤");
    }

    /**
     * 网关返回 503：fail-open 按原文放行，不向上抛异常。
     */
    @Test
    @DisplayName("503：fail-open 按原文放行")
    void shouldFallbackToRawWhenGatewayUnavailable() {
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenThrow(new BusinessException(503, "AI服务暂时不可用，请稍后重试"));
        String rawText = "空压机异响怎么排查";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo(rawText);
    }

    /**
     * 网关超时（映射为 503）：fail-open 按原文放行。
     */
    @Test
    @DisplayName("超时：fail-open 按原文放行")
    void shouldFallbackToRawWhenGatewayTimeout() {
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenThrow(new BusinessException(503, "AI响应超时，请稍后重试"));
        String rawText = "空压机异响怎么排查";

        PreprocessResult result = preprocessor.preprocess(rawText, List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo(rawText);
    }

    /**
     * 调用上下文：场景为 PREPROCESS、userId 为当前登录用户，用户输入只进 user 段不进 system。
     */
    @Test
    @DisplayName("调用上下文：scene=PREPROCESS、userId 正确且输入只进 user 段")
    void shouldCallGatewayWithPreprocessSceneAndCurrentUserId() {
        stubOutput("{\"relevant\": true, \"rewritten\": \"空压机异响排查步骤\"}");
        String rawText = "那个异响咋弄";

        preprocessor.preprocess(rawText, List.of("Q: 空压机异响\nA: 先检查轴承间隙"));

        ArgumentCaptor<AiCallContext> contextCaptor = ArgumentCaptor.forClass(AiCallContext.class);
        ArgumentCaptor<String> systemCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
        verify(aiGateway).chat(contextCaptor.capture(), systemCaptor.capture(), userCaptor.capture());

        AiCallContext context = contextCaptor.getValue();
        assertThat(context.scene()).isEqualTo(AiScene.PREPROCESS);
        assertThat(context.userId()).isEqualTo(USER_ID);
        assertThat(context.traceId()).isNotBlank();
        assertThat(systemCaptor.getValue()).contains("售后领域").contains("relevant");
        assertThat(systemCaptor.getValue()).doesNotContain(rawText);
        assertThat(userCaptor.getValue()).contains("【历史对话】").contains("Q: 空压机异响")
                .contains("【当前问题】").contains(rawText);
    }

    /**
     * 日志脱敏：fail-open 时只记录原因与长度，不包含用户原文与模型输出。
     */
    @Test
    @DisplayName("日志脱敏：fail-open 日志不含用户原文")
    void shouldNotLogRawTextOnFailOpen() {
        Logger logger = (Logger) LoggerFactory.getLogger(QueryPreprocessor.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        String rawText = "机密问题XYZ-12345 咋弄";
        try {
            when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                    .thenThrow(new BusinessException(503, "AI服务暂时不可用，请稍后重试"));

            PreprocessResult result = preprocessor.preprocess(rawText, List.of());

            assertThat(result.rewritten()).isEqualTo(rawText);
            assertThat(appender.list).isNotEmpty();
            assertThat(appender.list).allSatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).doesNotContain(rawText);
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    /**
     * 询问上文判断：命中历史提问关键词返回 true，无关问题返回 false。
     */
    @Test
    @DisplayName("询问上文判断：仅历史类提问返回 true")
    void shouldDetectHistoryQuestion() {
        assertThat(QueryPreprocessor.isHistoryQuestion("我刚刚问了什么")).isTrue();
        assertThat(QueryPreprocessor.isHistoryQuestion("上一个问题是什么")).isTrue();
        assertThat(QueryPreprocessor.isHistoryQuestion("刚才我说了什么")).isTrue();
        assertThat(QueryPreprocessor.isHistoryQuestion("今天天气怎么样")).isFalse();
        assertThat(QueryPreprocessor.isHistoryQuestion("1+1 等于几")).isFalse();
        assertThat(QueryPreprocessor.isHistoryQuestion("  ")).isFalse();
        assertThat(QueryPreprocessor.isHistoryQuestion(null)).isFalse();
    }

    /**
     * 空白问题：不调用模型，直接按原文放行。
     */
    @Test
    @DisplayName("空白问题：不调用模型直接放行")
    void shouldPassThroughBlankInputWithoutCallingModel() {
        PreprocessResult result = preprocessor.preprocess("   ", List.of());

        assertThat(result.relevant()).isTrue();
        assertThat(result.rewritten()).isEqualTo("   ");
        verifyNoInteractions(aiGateway);
    }

    /**
     * 为网关替身打桩：返回固定模型输出。
     *
     * @param output 模型输出文本
     */
    private void stubOutput(String output) {
        when(aiGateway.chat(any(AiCallContext.class), anyString(), anyString()))
                .thenReturn(new AiChatResult(output, "qwen-plus", 10, 20, 100L, "trace"));
    }
}
