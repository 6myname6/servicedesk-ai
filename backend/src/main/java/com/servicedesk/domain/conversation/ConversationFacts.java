package com.servicedesk.domain.conversation;

import java.util.Objects;

import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.TicketStatus;

/**
 * 一次会话访问判定所需的全部事实。
 *
 * <p>
 * 属于领域层，不依赖 Spring、Mapper 与 HTTP。所有事实由 Guard 查库后传入，
 * 本记录只回答两个问题：当前用户是不是参与方、会话是否只读。
 * </p>
 *
 * <p>
 * 只读不落库：工单终态、改派（当前接单人与快照不一致）、账号停用或关系解除，
 * 都在读取时按事实派生，避免关系变化时批量更新会话（开发文档 7.23.3）。
 * </p>
 *
 * @param type               会话类型
 * @param participantAId     参与方 A（较小用户 ID）
 * @param participantBId     参与方 B（较大用户 ID）
 * @param ticketAssigneeId   工单会话创建时的接单工程师快照；DIRECT / PLATFORM 为 null
 * @param currentAssigneeId  工单当前接单工程师；DIRECT / PLATFORM 为 null
 * @param ticketStatus       工单当前状态；DIRECT / PLATFORM 为 null
 * @param participantsActive 双方账号是否都启用；DIRECT 为双方账号，PLATFORM 为「租户启用且企业联系人可用」
 * @param relationValid      关系是否仍成立；DIRECT 为关系白名单，PLATFORM 与 participantsActive 同值
 */
public record ConversationFacts(
        ConversationType type,
        Long participantAId,
        Long participantBId,
        Long ticketAssigneeId,
        Long currentAssigneeId,
        TicketStatus ticketStatus,
        boolean participantsActive,
        boolean relationValid) {

    /**
     * 判断用户是否为会话参与方。
     *
     * <p>只比对落库的两个参与方 ID，不看角色、不看团队：主管与管理员不是天然读者。</p>
     *
     * @param userId 当前用户 ID，可为 null
     * @return true 表示是参与方
     */
    public boolean includes(Long userId) {
        return userId != null
                && (Objects.equals(userId, participantAId)
                || Objects.equals(userId, participantBId));
    }

    /**
     * 判断会话是否只读。
     *
     * <p>
     * TICKET：工单进入终态，或当前接单人与创建快照不一致（改派）即只读；
     * DIRECT：任一方停用或关系解除即只读；PLATFORM：租户停用或企业联系人不可用即只读。
     * 关系恢复后自动解冻，不做额外写操作。
     * </p>
     *
     * @return true 表示只读，只允许读历史，发送返回 409
     */
    public boolean isReadOnly() {
        return switch (type) {
            case TICKET -> ticketStatus == null
                    || ticketStatus.isTerminal()
                    || !Objects.equals(ticketAssigneeId, currentAssigneeId);
            case DIRECT, PLATFORM -> !participantsActive || !relationValid;
        };
    }
}
