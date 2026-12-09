package com.servicedesk.entity.enums;

/**
 * 私信消息类型（2 种），对应开发文档 12.1 与数据库设计第 6 节。
 *
 * <p>
 * 属于枚举字典层。枚举名必须与 {@code conversation_message.type} 的存储值一致。
 * 一条消息只能是其中一种：{@code TEXT} 只写正文，{@code IMAGE} 只写图片地址，
 * 字段互斥由业务层校验（开发文档 7.23.2）。
 * </p>
 */
public enum MessageType {

    /** 文本消息：只写 content，去空白后 1-1000 字。 */
    TEXT,
    /** 图片消息：只写 image_url，单张 ≤10MB，地址必须属于本系统 COS。 */
    IMAGE
}
