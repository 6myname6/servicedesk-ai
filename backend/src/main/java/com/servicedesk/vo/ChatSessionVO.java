package com.servicedesk.vo;

import java.time.LocalDateTime;

import lombok.Builder;
import lombok.Data;

/**
 * 历史会话列表项（接口文档附录 A.29）。
 *
 * <p>
 * 属于响应对象，用于接口 7.8 历史会话列表；只返回当前登录用户的会话，
 * 按最后活跃时间倒序。
 * </p>
 */
@Data
@Builder
public class ChatSessionVO {

    /** 会话 ID，与 Redis 短期会话 key 对齐。 */
    private String conversationId;

    /** 会话标题，取首条问题摘要。 */
    private String title;

    /** 消息条数。 */
    private Integer messageCount;

    /** 最后活跃时间，用于列表排序。 */
    private LocalDateTime lastActiveAt;

    /** 创建时间。 */
    private LocalDateTime createdAt;
}
