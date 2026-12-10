package com.servicedesk.service.ai.impl;

import java.util.List;

import org.springframework.stereotype.Component;

import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.service.ai.impl.PromptLoader.Section;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识库问答场景的提示词组装器（接口 7.3）。
 *
 * <p>
 * 属于 AI 场景内部的支撑组件：system 段来自 {@code prompts/rag.md}，
 * user 段由历史对话、检索引用与当前问题在代码里拼装。
 * </p>
 *
 * <p>
 * 历史对话只进 user 段、不进 system：开发文档 7.5 要求用户内容只作为数据传递，
 * 拼进 system 会让历史里的一句话获得指令效力。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RagPromptLoader {

    /** 历史对话小节标题，无历史时整节不出现 */
    private static final String HISTORY_HEADER = "【历史对话】";

    /** 参考资料小节标题，编号与 citations 顺序一致 */
    private static final String REFERENCE_HEADER = "【参考资料】";

    /** 无引用时的占位说明，避免资料小节留空让模型误以为可以自由发挥 */
    private static final String NO_REFERENCE = "（无匹配资料）";

    /** 当前问题小节标题，放在最后，让模型先读资料再看问题 */
    private static final String QUESTION_HEADER = "【当前问题】";

    /** 提示词装载器，只负责读文件 */
    private final PromptLoader promptLoader;

    /**
     * 取 system 段。
     *
     * @return 角色与输出约束
     */
    public String system() {
        return promptLoader.loadSection(AiScene.RAG, Section.SYSTEM);
    }

    /**
     * 拼 user 段：历史对话 + 带编号的参考资料 + 当前问题。
     *
     * <p>
     * 编号从 1 起、顺序与 citations 一致，模型回答里的 {@code [n]} 才能被前端对上引用；
     * 片段取 {@link CitationVO#getSnippet()} 而不是整块正文，控制提示词长度。
     * </p>
     *
     * @param rounds    历史轮次，按时间正序，可为空
     * @param citations 检索到的引用，可为空；为空时资料小节写入固定占位，提示模型必须拒答
     * @param question  当前问题
     * @return 用户提示词
     */
    public String user(List<String> rounds, List<CitationVO> citations, String question) {
        StringBuilder builder = new StringBuilder();
        if (!rounds.isEmpty()) {
            builder.append(HISTORY_HEADER).append('\n');
            for (String round : rounds) {
                builder.append(round).append('\n');
            }
            builder.append('\n');
        }
        builder.append(REFERENCE_HEADER).append('\n');
        if (citations.isEmpty()) {
            builder.append(NO_REFERENCE);
        }
        for (int i = 0; i < citations.size(); i++) {
            CitationVO citation = citations.get(i);
            builder.append('[').append(i + 1).append("] ").append(nullToEmpty(citation.getTitle()));
            if (citation.getHeading() != null && !citation.getHeading().isBlank()) {
                builder.append(" > ").append(citation.getHeading());
            }
            builder.append('\n').append(nullToEmpty(citation.getSnippet())).append('\n');
        }
        builder.append('\n').append(QUESTION_HEADER).append('\n').append(nullToEmpty(question));
        return builder.toString().strip();
    }

    /**
     * null 转空串，避免字符串拼接出现字面量 {@code null}。
     *
     * @param value 原值
     * @return 原值或空串
     */
    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
