package com.servicedesk.domain.conversation;

import java.util.Objects;

/**
 * 会话唯一键生成规则，对应数据库设计 4.15 的 {@code conversation_key}。
 *
 * <p>
 * 属于领域层，纯函数、无 IO。键格式是幂等契约的一部分：
 * 工单会话为 {@code T:{ticketId}:{assigneeId}}，直聊为 {@code D:{minUserId}:{maxUserId}}，
 * 平台会话为 {@code P:{minUserId}:{maxUserId}}。
 * 任何地方都不要再手拼这三个前缀。
 * </p>
 */
public final class ConversationKeys {

    /**
     * 工具类禁止实例化。
     */
    private ConversationKeys() {
    }

    /**
     * 生成工单私信的唯一键。
     *
     * <p>把接单工程师放进键里：改派后新工程师会得到新键，旧会话自然冻结。</p>
     *
     * @param ticketId   工单 ID，不能为 null
     * @param assigneeId 派单时的接单工程师 ID，不能为 null
     * @return 形如 {@code T:101:2}
     */
    public static String ofTicket(Long ticketId, Long assigneeId) {
        Objects.requireNonNull(ticketId, "工单id不能为空");
        Objects.requireNonNull(assigneeId, "接单工程师不能为空");
        return "T:" + ticketId + ":" + assigneeId;
    }

    /**
     * 生成组织直聊的唯一键。
     *
     * <p>按 ID 大小排序后拼接，保证同一对人无论谁先发起都落到同一个键。</p>
     *
     * @param firstUserId  参与方 A，不能为 null
     * @param secondUserId 参与方 B，不能为 null
     * @return 形如 {@code D:2:3}
     */
    public static String ofDirect(Long firstUserId, Long secondUserId) {
        Objects.requireNonNull(firstUserId, "参与方不能为空");
        Objects.requireNonNull(secondUserId, "参与方不能为空");
        long min = Math.min(firstUserId, secondUserId);
        long max = Math.max(firstUserId, secondUserId);
        return "D:" + min + ":" + max;
    }

    /**
     * 生成平台会话的唯一键。
     *
     * <p>
     * 会话归属企业租户，键在企业租户内唯一，因此同一对「平台管理员 + 企业联系人」只会有一条；
     * 与直聊同样按用户 ID 排序，保证谁先发起都落到同一个键。
     * </p>
     *
     * @param platformUserId 平台管理员用户 ID，不能为 null
     * @param tenantUserId   企业联系人用户 ID，不能为 null
     * @return 形如 {@code P:1:8}
     */
    public static String ofPlatform(Long platformUserId, Long tenantUserId) {
        Objects.requireNonNull(platformUserId, "平台管理员不能为空");
        Objects.requireNonNull(tenantUserId, "企业联系人不能为空");
        long min = Math.min(platformUserId, tenantUserId);
        long max = Math.max(platformUserId, tenantUserId);
        return "P:" + min + ":" + max;
    }
}
