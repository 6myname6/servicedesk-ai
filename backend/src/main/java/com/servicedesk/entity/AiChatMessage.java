package com.servicedesk.entity;

import java.time.LocalDateTime;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

/**
 * 对话模式会话消息实体，对应表 {@code ai_chat_message}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.19 一一对应；
 * 消息只追加不修改，只在流式回答完整结束后写入，断流不落半截回答。
 * </p>
 */
@Data
@TableName("ai_chat_message")
public class AiChatMessage {

    /** 主键，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 所属租户 ID，逻辑外键 tenant.id。 */
    private Long tenantId;

    /** 所属会话 ID，逻辑外键 ai_chat_session.id。 */
    private Long sessionId;

    /** 角色：USER / ASSISTANT。 */
    private String role;

    /** 消息正文。 */
    private String content;

    /** 引用列表 JSON（与接口附录 A.14 一致）；用户消息为 null。 */
    private String citations;

    /** 该轮是否知识库无命中：true 表示无命中，不写入长期记忆。 */
    private Boolean noAnswer;

    /** 创建时间。 */
    private LocalDateTime createdAt;
}
