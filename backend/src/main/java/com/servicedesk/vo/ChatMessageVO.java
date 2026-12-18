package com.servicedesk.vo;

import java.time.LocalDateTime;
import java.util.List;

import lombok.Builder;
import lombok.Data;

/**
 * 会话消息（接口文档附录 A.30）。
 *
 * <p>
 * 属于响应对象，用于接口 7.9 会话消息查询；按时间正序返回。
 * 用户消息与无命中时 {@link #citations} 为空列表。
 * </p>
 */
@Data
@Builder
public class ChatMessageVO {

    /** 角色：USER / ASSISTANT。 */
    private String role;

    /** 消息正文。 */
    private String content;

    /** 引用列表，见附录 A.14；用户消息与无命中时为空列表。 */
    private List<CitationVO> citations;

    /** 该轮是否知识库无命中。 */
    private Boolean noAnswer;

    /** 创建时间。 */
    private LocalDateTime createdAt;
}
