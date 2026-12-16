package com.servicedesk.entity.enums;

/**
 * 私信会话类型（3 种），对应开发文档 12.1 与数据库设计第 6 节。
 *
 * <p>
 * 属于枚举字典层。枚举名必须与 {@code conversation.type} 的存储值一致，禁止魔法字符串。
 * 三类会话共用 {@code conversation} / {@code conversation_message} 两张表。
 * </p>
 */
public enum ConversationType {

    /** 工单私信：报修人与派单时的接单工程师，绑定工单与接单快照。 */
    TICKET,
    /** 组织直聊：工程师与所属团队主管、主管与管理员之间的一对一会话。 */
    DIRECT,
    /** 平台会话：平台管理员与企业联系人（租户首个管理员），会话归属企业租户，平台侧跨租户读写。 */
    PLATFORM
}
