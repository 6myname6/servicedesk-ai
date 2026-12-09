package com.servicedesk.service.support.conversation;

import java.util.Locale;

import org.springframework.stereotype.Component;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.entity.enums.MessageType;
import com.servicedesk.storage.FileStorageService;

import lombok.RequiredArgsConstructor;

/**
 * 私信载荷校验：把请求归一化成 {@link Payload}，不通过直接 400。
 *
 * <p>
 * 属于业务支撑层。DTO 只做单字段格式校验，本类负责跨字段互斥：
 * {@code TEXT} 必须有正文且不能带图片，{@code IMAGE} 必须有图片且不能带正文；
 * 图片地址必须属于本系统 COS 公网前缀（开发文档 7.23.2）。
 * </p>
 */
@Component
@RequiredArgsConstructor
public class ConversationMessageValidator {

    /** 文本消息正文上限，与接口文档 3.5 / 3.10 一致。 */
    private static final int MAX_CONTENT_LENGTH = 1000;

    /** 文件存储抽象，用于取 COS 公网前缀。 */
    private final FileStorageService fileStorageService;

    /**
     * 校验并归一化发送入参。
     *
     * @param request 发送入参，不能为 null
     * @return 归一化后的载荷
     * @throws BusinessException 类型非法、字段互斥、内容为空/超长、图片地址不在白名单时抛出 400
     */
    public ConversationPayload validate(ConversationMessageSendRequest request) {
        MessageType type = parseType(request.getType());
        String content = trimToNull(request.getContent());
        String imageUrl = trimToNull(request.getImageUrl());
        return switch (type) {
            case TEXT -> validateText(content, imageUrl);
            case IMAGE -> validateImage(content, imageUrl);
        };
    }

    /**
     * 校验图片消息。
     *
     * @param content  去空白后的正文
     * @param imageUrl 去空白后的图片地址
     * @return 图片载荷
     * @throws BusinessException 带正文、地址为空或不属于本系统 COS 时抛出 400
     */
    private ConversationPayload validateImage(String content, String imageUrl) {
        if (content != null) {
            throw new BusinessException(400, "图片消息不能包含文本");
        }
        if (imageUrl == null) {
            throw new BusinessException(400, "图片地址不能为空");
        }
        if (!imageUrl.startsWith(fileStorageService.publicUrlPrefix())) {
            throw new BusinessException(400, "图片地址不合法");
        }
        return new ConversationPayload(MessageType.IMAGE, null, imageUrl);
    }

    /**
     * 去首尾空白，空串归一为 null。
     *
     * @param content 原始文本
     * @return 去空白后的文本，空白时为 null
     */
    private String trimToNull(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        return content.trim();
    }

    /**
     * 解析消息类型。
     *
     * @param type 原始类型
     * @return 消息类型
     * @throws BusinessException 为空或不在字典内时抛出 400
     */
    private MessageType parseType(String type) {
        if (type == null || type.isBlank()) {
            throw new BusinessException(400, "消息类型不能为空");
        }
        try {
            return MessageType.valueOf(type.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new BusinessException(400, "消息类型不合法: " + type);
        }
    }

    /**
     * 校验文本消息。
     *
     * @param content  去空白后的正文
     * @param imageUrl 去空白后的图片地址
     * @return 文本载荷
     * @throws BusinessException 带图片、正文为空或超长时抛出 400
     */
    private ConversationPayload validateText(String content, String imageUrl) {
        if (imageUrl != null) {
            throw new BusinessException(400, "文本消息不能包含图片");
        }
        if (content == null) {
            throw new BusinessException(400, "消息内容不能为空");
        }
        if (content.length() > MAX_CONTENT_LENGTH) {
            throw new BusinessException(400, "消息不能超过 1000 字");
        }
        return new ConversationPayload(MessageType.TEXT, content, null);
    }
}
