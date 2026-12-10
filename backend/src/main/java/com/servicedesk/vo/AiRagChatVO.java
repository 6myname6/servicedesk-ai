package com.servicedesk.vo;

import java.util.List;

import lombok.Builder;
import lombok.Data;

/**
 * 知识库问答响应（接口文档 7.3）。
 *
 * <p>
 * 属于响应对象。{@link #conversationId} 是下一轮追问的唯一凭据，首次请求为空时由服务端生成，
 * 前端必须原样回传；{@link #citations} 与 {@link #noAnswer} 共同构成可信度契约，
 * 无命中时 {@code noAnswer=true}、{@code citations} 为空列表，answer 为模型给出的委婉拒答或引导话术。
 * </p>
 */
@Data
@Builder
public class AiRagChatVO {

    /** 会话 ID，UUID 字符串；后续追问必须回传 */
    private String conversationId;

    /** 答案正文，由模型生成；无命中时为委婉拒答或引导话术 */
    private String answer;

    /** 引用列表，全部来自检索结果；无命中时为空列表而不是 null */
    private List<CitationVO> citations;

    /** true 表示知识库无命中：citations 为空，且该轮不写入会话历史 */
    private Boolean noAnswer;
}
