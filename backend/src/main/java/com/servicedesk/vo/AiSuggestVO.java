package com.servicedesk.vo;

import java.util.List;

import lombok.Builder;
import lombok.Data;

/**
 * 工单知识推荐响应（接口文档 7.2）。
 *
 * <p>
 * 属于响应对象。{@link #citations} 与 {@link #noAnswer} 共同构成可信度契约：
 * 前端只展示带引用的答案，<code>noAnswer=true</code> 时直接展示拒答话术，
 * 不渲染建议正文。
 * </p>
 */
@Data
@Builder
public class AiSuggestVO {

    /** 建议正文，由模型基于引用生成；无命中时为固定拒答话术 */
    private String answer;

    /** 引用列表，全部来自检索结果；无命中时为空列表而不是 null */
    private List<CitationVO> citations;

    /** true 表示知识库无命中，此时 answer 为固定话术且未调用模型 */
    private Boolean noAnswer;
}
