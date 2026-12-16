package com.servicedesk.vo;

import java.time.LocalDateTime;

import lombok.Builder;
import lombok.Getter;

/**
 * 平台会话视图，对应接口文档附录 A.28。
 *
 * <p>
 * 属于接口出参层。与企业侧 {@link ConversationVO} 的区别是多带租户信息：
 * 平台管理员的列表要按企业区分，而企业侧登录后天然只有一个租户。
 * </p>
 *
 * <p>
 * {@code readonly} 由服务端派生（租户停用或企业联系人不可用），不落库，
 * 前端据此禁用输入框（开发文档 7.23.3）。
 * </p>
 */
@Getter
@Builder
public class PlatformConversationVO {

    /** 会话 ID。 */
    private final Long id;

    /** 会话类型，固定为 PLATFORM。 */
    private final String type;

    /** 企业租户 ID。 */
    private final Long tenantId;

    /** 企业编码。 */
    private final String tenantCode;

    /** 企业名称。 */
    private final String tenantName;

    /** 对方（企业联系人）用户 ID。 */
    private final Long peerId;

    /** 对方显示名。 */
    private final String peerName;

    /** 对方角色，固定为 ADMIN。 */
    private final String peerRole;

    /** 最后一条消息；新建会话为 null。 */
    private final ConversationVO.LastMessageBrief lastMessage;

    /** 是否只读；只读会话可读历史但不能发送。 */
    private final boolean readonly;

    /** 最后消息时间，用于列表排序；无消息为 null。 */
    private final LocalDateTime lastMessageAt;
}
