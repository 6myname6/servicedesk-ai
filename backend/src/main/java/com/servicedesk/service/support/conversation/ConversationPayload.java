package com.servicedesk.service.support.conversation;

import com.servicedesk.entity.enums.MessageType;

/**
 * 校验通过的私信载荷。
 *
 * <p>
 * 属于业务支撑层的数据载体，字段互斥由 {@link ConversationMessageValidator} 保证：
 * {@code TEXT} 只填 {@code content}，{@code IMAGE} 只填 {@code imageUrl}。
 * </p>
 *
 * @param type     消息类型
 * @param content  文本正文，图片消息为 null
 * @param imageUrl 图片地址，文本消息为 null
 */
public record ConversationPayload(MessageType type, String content, String imageUrl) {
}
