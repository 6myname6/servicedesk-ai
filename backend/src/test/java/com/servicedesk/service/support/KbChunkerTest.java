package com.servicedesk.service.support;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.service.support.KbChunker.Draft;

/**
 * 分块器纯函数测试（K-02）。
 *
 * <p>
 * 不启 Spring、不连库、不调模型：分块的全部风险都在边界上，用 JUnit 直接打穿，
 * 才能在改阈值时不靠肉眼看日志判断有没有跑偏。
 * </p>
 */
class KbChunkerTest {

    /** 被测对象，无依赖可直接 new。 */
    private final KbChunker chunker = new KbChunker();

    /**
     * 没有 Markdown 标题时整篇一个章节，块首只拼文章标题。
     */
    @Test
    @DisplayName("分块：无标题正文整篇一个章节，前缀只带文章标题")
    void shouldKeepSingleSectionWithoutHeading() {
        List<Draft> drafts = chunker.split("空压机手册", "第一段。\n\n第二段。");

        assertThat(drafts).hasSize(1);
        Draft draft = drafts.get(0);
        assertThat(draft.chunkNo()).isEqualTo(1);
        assertThat(draft.heading()).isNull();
        assertThat(draft.content()).startsWith("空压机手册\n");
        assertThat(draft.content()).contains("第一段。").contains("第二段。");
    }

    /**
     * Markdown 标题切章节，块首拼「文章标题 > 章节标题」，块序号连续。
     */
    @Test
    @DisplayName("分块：Markdown 标题切章节并拼标题路径")
    void shouldSplitByMarkdownHeading() {
        String content = """
                # 安装

                安装步骤一。

                ## 配置

                配置步骤一。
                """;

        List<Draft> drafts = chunker.split("空压机手册", content);

        assertThat(drafts).hasSize(2);
        assertThat(drafts.get(0).chunkNo()).isEqualTo(1);
        assertThat(drafts.get(0).heading()).isEqualTo("安装");
        assertThat(drafts.get(0).content()).startsWith("空压机手册 > 安装\n").contains("安装步骤一。");
        assertThat(drafts.get(1).chunkNo()).isEqualTo(2);
        assertThat(drafts.get(1).heading()).isEqualTo("配置");
        assertThat(drafts.get(1).content()).startsWith("空压机手册 > 配置\n").contains("配置步骤一。");
    }

    /**
     * 超过 600 token 收块，并把上一块尾部段落作为重叠种子带入下一块。
     *
     * <p>
     * 段落约 98 token，六段装满第一块；第七段触发收块，尾段在 100 token 预算内，
     * 因此第二块必须以第六段开头——这正是「重叠 80-120 token」的契约。
     * </p>
     */
    @Test
    @DisplayName("分块：超过 600 token 收块，并保留约 100 token 重叠")
    void shouldSplitAndOverlapWhenExceedingTarget() {
        StringBuilder content = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            content.append("第").append(i).append("段").append("甲".repeat(95)).append("\n\n");
        }

        List<Draft> drafts = chunker.split("长文", content.toString());

        assertThat(drafts).hasSizeGreaterThanOrEqualTo(2);
        assertThat(drafts.get(0).content()).contains("第1段").contains("第6段");
        assertThat(drafts.get(1).content()).startsWith("长文\n").contains("第6段").contains("第7段");
    }

    /**
     * 单个超长段落先按兜底字符数切开，避免一块塞进整篇。
     */
    @Test
    @DisplayName("分块：单个超长段落按兜底字符数切开")
    void shouldHardCutOversizedParagraph() {
        String paragraph = "甲".repeat(1300);

        List<Draft> drafts = chunker.split("长文", paragraph);

        assertThat(drafts).hasSize(3);
        assertThat(drafts).allSatisfy(draft -> assertThat(draft.content().length()).isLessThanOrEqualTo(700));
    }

    /**
     * 正文为空或全空白时不产出任何块，由调用方转 FAILED。
     */
    @Test
    @DisplayName("分块：空正文返回空列表")
    void shouldReturnEmptyWhenContentBlank() {
        assertThat(chunker.split("标题", null)).isEmpty();
        assertThat(chunker.split("标题", "   \n\n  ")).isEmpty();
    }

    /**
     * 标题行下没有正文时该章节被丢弃，不产出只有前缀的空块。
     */
    @Test
    @DisplayName("分块：空章节被丢弃，不产出只有前缀的块")
    void shouldDropEmptySection() {
        List<Draft> drafts = chunker.split("空压机手册", "# 只有标题\n\n# 安装\n\n安装步骤一。");

        assertThat(drafts).hasSize(1);
        assertThat(drafts.get(0).heading()).isEqualTo("安装");
    }
}
