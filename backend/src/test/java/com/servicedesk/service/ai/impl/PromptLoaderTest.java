package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.AiScene;

/**
 * 提示词装载器测试。
 *
 * <p>
 * 属于不启 Spring 的纯单测：只验证「场景 → 文件名 → 分段」的映射与失败口径，
 * 真实调用模型的链路由各业务 Service 的测试覆盖。
 * </p>
 */
class PromptLoaderTest {

    /** 被测对象，无外部依赖可直接 new。 */
    private final PromptLoader promptLoader = new PromptLoader();

    /**
     * 没有段标记的文件整份作为 system，分类场景依赖这个口径。
     */
    @Test
    @DisplayName("加载：CLASSIFY 无段标记，整份作为 system")
    void shouldTreatWholeFileAsSystemWhenNoHeading() {
        String prompt = promptLoader.loadSection(AiScene.CLASSIFY, PromptLoader.Section.SYSTEM);

        assertThat(prompt).startsWith("你是企业设备报修工单的受理助手");
        assertThat(prompt).doesNotEndWith("\n");
    }

    /**
     * 分段文件中 {@code # SYSTEM} 之后、{@code # USER} 之前的内容归 system，段标记本身被去掉。
     */
    @Test
    @DisplayName("加载：SUGGEST 的 system 段不含段标记与 user 模板")
    void shouldSplitSuggestSystemSection() {
        String prompt = promptLoader.loadSection(AiScene.SUGGEST, PromptLoader.Section.SYSTEM);

        assertThat(prompt).startsWith("你是企业售后工单的知识助手");
        assertThat(prompt).doesNotContain("# SYSTEM").doesNotContain("# USER");
        assertThat(prompt).doesNotContain("【工单信息】");
    }

    /**
     * {@code # USER} 段的模板原样保留占位符，由调用方填充。
     */
    @Test
    @DisplayName("加载：SUGGEST 的 user 段保留占位符模板")
    void shouldSplitSuggestUserSection() {
        String prompt = promptLoader.loadSection(AiScene.SUGGEST, PromptLoader.Section.USER);

        assertThat(prompt).contains("【工单信息】").contains("{title}").contains("{description}");
        assertThat(prompt).doesNotContain("你是企业售后工单的知识助手");
    }

    /**
     * 文件存在但没有该段时按 503 返回，避免把空模板静默塞给模型。
     */
    @Test
    @DisplayName("加载：文件缺少 USER 段时返回 503")
    void shouldFailWith503WhenSectionMissing() {
        assertThatThrownBy(() -> promptLoader.loadSection(AiScene.CLASSIFY, PromptLoader.Section.USER))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI服务暂不可用，请稍后重试");
    }

    /**
     * 没有提示词文件的场景（Embedding）同样按 503 返回。
     */
    @Test
    @DisplayName("加载：缺少提示词文件的场景返回 503")
    void shouldFailWith503WhenPromptMissing() {
        assertThatThrownBy(() -> promptLoader.loadSection(AiScene.EMBEDDING, PromptLoader.Section.SYSTEM))
                .isInstanceOf(BusinessException.class)
                .hasMessage("AI服务暂不可用，请稍后重试");
    }
}
