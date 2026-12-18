package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.vo.CitationVO;

/**
 * 问答提示词组装器测试。
 *
 * <p>
 * 属于不启 Spring 的纯单测：system 段读真实的 {@code prompts/rag.md}，
 * user 段只验证「历史 → 资料 → 当前问题」的顺序与编号口径。
 * </p>
 */
class RagPromptLoaderTest {

    /** 被测对象，只有 PromptLoader 一个依赖，可直接 new */
    private final RagPromptLoader loader = new RagPromptLoader(new PromptLoader());

    /**
     * system 段来自 rag.md，段标记不进入内容。
     */
    @Test
    @DisplayName("提示词：system 段来自 rag.md 且不含段标记")
    void shouldLoadSystemSection() {
        String system = loader.system();

        assertThat(system).startsWith("你是企业售后服务知识助手");
        assertThat(system).doesNotContain("# SYSTEM");
        assertThat(system).contains("【历史对话】只用于理解追问的指代");
    }

    /**
     * 无历史时不出现历史小节，避免把空标题交给模型。
     */
    @Test
    @DisplayName("提示词：无历史时不拼历史小节")
    void shouldOmitHistoryWhenEmpty() {
        String user = loader.user(List.of(), List.of(citation("手册", null)), "P1 响应时限？");

        assertThat(user).doesNotContain("【历史对话】");
        assertThat(user).contains("【参考资料】").contains("【当前问题】");
        assertThat(user).endsWith("P1 响应时限？");
    }

    /**
     * 无引用时资料小节写入固定占位，避免空白资料段让模型自由发挥。
     */
    @Test
    @DisplayName("提示词：无引用时资料小节写入无匹配占位")
    void shouldMarkReferenceSectionWhenEmpty() {
        String user = loader.user(List.of(), List.of(), "今天天气怎么样？");

        assertThat(user).contains("【参考资料】\n（无匹配资料）");
        assertThat(user).endsWith("今天天气怎么样？");
    }

    /**
     * 有历史时按时间正序放在参考资料之前，当前问题在最后。
     */
    @Test
    @DisplayName("提示词：历史在资料之前，当前问题在最后")
    void shouldOrderHistoryBeforeReferences() {
        String user = loader.user(List.of("Q: 上一问\nA: 上一答"), List.of(citation("手册", "2. 分级标准")),
                "那 P2 呢");

        assertThat(user.indexOf("【历史对话】")).isLessThan(user.indexOf("【参考资料】"));
        assertThat(user.indexOf("【参考资料】")).isLessThan(user.indexOf("【当前问题】"));
        assertThat(user).contains("Q: 上一问").contains("2. 分级标准");
    }

    /**
     * 引用编号从 1 起且顺序与入参一致，heading 为空时不拼 {@code " > "}。
     */
    @Test
    @DisplayName("提示词：引用编号从 1 起，空章节不拼分隔符")
    void shouldNumberCitationsFromOne() {
        String user = loader.user(List.of(),
                List.of(citation("SLA 管理办法", "2. 分级标准"), citation("报修须知", null)),
                "问题");

        assertThat(user).contains("[1] SLA 管理办法 > 2. 分级标准");
        assertThat(user).contains("[2] 报修须知\n");
        assertThat(user).doesNotContain("[2] 报修须知 >");
    }

    /**
     * 拒答场景 system 段来自 rag-refuse.md，明确禁止回答无关问题本身。
     */
    @Test
    @DisplayName("拒答提示词：加载 rag-refuse.md 且禁止回答无关问题本身")
    void shouldLoadRefusalSystemSection() {
        String system = loader.refusalSystem();

        assertThat(system).startsWith("你是企业售后服务知识助手");
        assertThat(system).contains("严禁回答、解释、计算");
        assertThat(system).contains("【历史对话】");
        assertThat(system).doesNotContain("# SYSTEM");
    }

    /**
     * 拒答场景 user 段只拼历史与当前问题，不含参考资料小节。
     */
    @Test
    @DisplayName("拒答提示词：user 段只含历史与当前问题，不含参考资料")
    void shouldBuildRefusalUserWithoutReferences() {
        String user = loader.refusalUser(List.of("Q: 扫码枪连不上 MES 怎么排查？\nA: 知识库暂未收录"),
                "我刚刚问了什么");

        assertThat(user).contains("【历史对话】").contains("Q: 扫码枪连不上 MES 怎么排查？");
        assertThat(user).endsWith("【当前问题】\n我刚刚问了什么");
        assertThat(user).doesNotContain("【参考资料】");
    }

    /**
     * 造一条引用。
     *
     * @param title   文章标题
     * @param heading 章节标题，可为 null
     * @return 引用对象
     */
    private CitationVO citation(String title, String heading) {
        return CitationVO.builder()
                .articleId(1L)
                .title(title)
                .chunkId("chunk-11")
                .heading(heading)
                .snippet("片段内容")
                .score(0.9)
                .build();
    }
}
