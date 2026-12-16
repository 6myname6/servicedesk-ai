package com.servicedesk.service.support.conversation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TenantMapper;
import com.servicedesk.mapper.TicketMapper;

import lombok.RequiredArgsConstructor;

/**
 * 会话事实加载器：把会话相关的工单、账号与关系查成 {@link ConversationFacts}。
 *
 * <p>
 * 属于业务支撑层，是访问判定链路中唯一的 IO 点。领域层只接收事实，
 * 因此改派、停用、卸任这些变化不需要回写会话表，读取时重新加载即可。
 * </p>
 *
 * <p>
 * 单条方法供发送与详情使用；会话列表必须走 {@link #loadAll(List)}，
 * 一次批量加载工单、账号、团队与主管集合，禁止在列表里循环调用单条方法。
 * </p>
 */
@Component
@RequiredArgsConstructor
public class ConversationFactsLoader {

    /** 工单 Mapper，取当前状态与当前接单人。 */
    private final TicketMapper ticketMapper;

    /** 用户 Mapper，取 DIRECT 双方的角色与启用状态。 */
    private final SysUserMapper sysUserMapper;

    /** 团队 Mapper，批量加载团队与主管集合。 */
    private final TeamMapper teamMapper;

    /** 租户 Mapper，取 PLATFORM 会话所属租户的状态（{@code tenant} 表不受租户注入约束）。 */
    private final TenantMapper tenantMapper;

    /** 关系判定器，判断 DIRECT 关系是否仍成立。 */
    private final ConversationRelationResolver relationResolver;

    /**
     * 加载一个会话的判定事实。
     *
     * @param conversation 会话实体，不能为 null
     * @return 判定事实，不会为 null
     * @throws IllegalStateException 会话类型不是 TICKET / DIRECT / PLATFORM 时抛出，属于数据损坏
     */
    public ConversationFacts load(Conversation conversation) {
        ConversationType type = ConversationType.valueOf(conversation.getType());
        return switch (type) {
            case TICKET -> loadTicket(conversation);
            case DIRECT -> loadDirect(conversation);
            case PLATFORM -> loadPlatform(conversation);
        };
    }

    /**
     * 批量加载会话判定事实，供会话列表使用。
     *
     * <p>
     * 固定查询次数：工单一次、用户一次、团队一次、主管集合一次，与会话条数无关。
     * </p>
     *
     * @param conversations 当前页会话，可为空
     * @return 会话 ID 到判定事实的映射；入参为空时返回空 Map
     * @throws IllegalStateException 会话类型非法时抛出，属于数据损坏
     */
    public Map<Long, ConversationFacts> loadAll(List<Conversation> conversations) {
        if (conversations.isEmpty()) {
            return Map.of();
        }
        Set<Long> ticketIds = conversations.stream()
                .filter(item -> ConversationType.TICKET.name().equals(item.getType()))
                .map(Conversation::getTicketId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<Long> userIds = conversations.stream()
                .flatMap(item -> Stream.of(item.getParticipantAId(), item.getParticipantBId()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        Map<Long, Ticket> ticketById = loadTickets(ticketIds);
        Map<Long, SysUser> userById = loadUsers(userIds);
        Map<Long, Team> teamById = loadTeams(userById.values());
        Set<Long> supervisorIds = loadSupervisorIds(userIds);
        Map<Long, Tenant> tenantById = loadTenants(conversations);

        Map<Long, ConversationFacts> result = new HashMap<>();
        for (Conversation conversation : conversations) {
            result.put(conversation.getId(),
                    build(conversation, ticketById, userById, teamById, supervisorIds, tenantById));
        }
        return result;
    }

    /**
     * 加载工单会话事实。
     *
     * <p>工单查不到时把状态与接单人都置 null，由领域规则判定为只读，避免脏数据放行发送。</p>
     *
     * @param conversation 工单会话
     * @return 工单会话事实
     */
    private ConversationFacts loadTicket(Conversation conversation) {
        Ticket ticket = conversation.getTicketId() == null
                ? null
                : ticketMapper.selectById(conversation.getTicketId());
        return new ConversationFacts(
                ConversationType.TICKET,
                conversation.getParticipantAId(),
                conversation.getParticipantBId(),
                conversation.getTicketAssigneeId(),
                ticket == null ? null : ticket.getAssigneeId(),
                ticket == null ? null : TicketStatus.from(ticket.getStatus()),
                true,
                true);
    }

    /**
     * 加载直聊会话事实。
     *
     * <p>任一方账号不存在或停用即视为不活跃；关系在双方都活跃时才继续判定。</p>
     *
     * @param conversation 直聊会话
     * @return 直聊会话事实
     */
    private ConversationFacts loadDirect(Conversation conversation) {
        SysUser first = sysUserMapper.selectById(conversation.getParticipantAId());
        SysUser second = sysUserMapper.selectById(conversation.getParticipantBId());
        boolean active = isActive(first) && isActive(second);
        boolean relationValid = active && relationResolver.isValid(first, second);
        return new ConversationFacts(
                ConversationType.DIRECT,
                conversation.getParticipantAId(),
                conversation.getParticipantBId(),
                null,
                null,
                null,
                active,
                relationValid);
    }

    /**
     * 加载平台会话事实。
     *
     * <p>
     * 平台会话的两名参与方分属平台租户与企业租户，租户内查询只能读到企业联系人，
     * 因此这里不比对双方账号，只判定「租户启用 且 企业联系人可用」：
     * 租户停用后企业侧无法登录，会话冻结为只读，历史对双方仍可读。
     * </p>
     *
     * @param conversation 平台会话
     * @return 平台会话事实
     */
    private ConversationFacts loadPlatform(Conversation conversation) {
        Map<Long, SysUser> userById = loadUsers(participantIds(conversation));
        Tenant tenant = conversation.getTenantId() == null
                ? null
                : tenantMapper.selectById(conversation.getTenantId());
        boolean active = isTenantActive(tenant) && isActive(tenantParticipant(conversation, userById));
        return new ConversationFacts(
                ConversationType.PLATFORM,
                conversation.getParticipantAId(),
                conversation.getParticipantBId(),
                null,
                null,
                null,
                active,
                active);
    }

    /**
     * 用已批量加载的数据构造一条会话事实。
     *
     * @param conversation   会话
     * @param ticketById     工单映射
     * @param userById       用户映射
     * @param teamById       团队映射
     * @param supervisorIds  管理至少一个团队的用户 ID 集合
     * @param tenantById     租户映射，仅 PLATFORM 会话使用
     * @return 判定事实
     */
    private ConversationFacts build(Conversation conversation, Map<Long, Ticket> ticketById,
            Map<Long, SysUser> userById, Map<Long, Team> teamById, Set<Long> supervisorIds,
            Map<Long, Tenant> tenantById) {
        ConversationType type = ConversationType.valueOf(conversation.getType());
        if (type == ConversationType.TICKET) {
            Ticket ticket = ticketById.get(conversation.getTicketId());
            return new ConversationFacts(
                    ConversationType.TICKET,
                    conversation.getParticipantAId(),
                    conversation.getParticipantBId(),
                    conversation.getTicketAssigneeId(),
                    ticket == null ? null : ticket.getAssigneeId(),
                    ticket == null ? null : TicketStatus.from(ticket.getStatus()),
                    true,
                    true);
        }
        if (type == ConversationType.PLATFORM) {
            Tenant tenant = conversation.getTenantId() == null
                    ? null
                    : tenantById.get(conversation.getTenantId());
            boolean active = isTenantActive(tenant)
                    && isActive(tenantParticipant(conversation, userById));
            return new ConversationFacts(
                    ConversationType.PLATFORM,
                    conversation.getParticipantAId(),
                    conversation.getParticipantBId(),
                    null,
                    null,
                    null,
                    active,
                    active);
        }
        SysUser first = userById.get(conversation.getParticipantAId());
        SysUser second = userById.get(conversation.getParticipantBId());
        boolean active = isActive(first) && isActive(second);
        boolean relationValid = active
                && relationResolver.isValid(first, second, teamById, supervisorIds);
        return new ConversationFacts(
                ConversationType.DIRECT,
                conversation.getParticipantAId(),
                conversation.getParticipantBId(),
                null,
                null,
                null,
                active,
                relationValid);
    }

    /**
     * 取平台会话中属于当前租户的一方（企业联系人）。
     *
     * <p>
     * 当前租户的账号查询天然只会返回本租户那一方，另一方（平台管理员）在映射里必然缺失。
     * </p>
     *
     * @param conversation 平台会话
     * @param userById     用户映射
     * @return 企业联系人账号，查不到时为 null
     */
    private SysUser tenantParticipant(Conversation conversation, Map<Long, SysUser> userById) {
        SysUser first = userById.get(conversation.getParticipantAId());
        return first != null ? first : userById.get(conversation.getParticipantBId());
    }

    /**
     * 取会话两名参与方的 ID 集合。
     *
     * @param conversation 会话
     * @return 参与方 ID 集合，不会为空
     */
    private Set<Long> participantIds(Conversation conversation) {
        return Stream.of(conversation.getParticipantAId(), conversation.getParticipantBId())
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    /**
     * 批量加载平台会话所属租户。
     *
     * @param conversations 当前页会话
     * @return 租户 ID 到租户实体的映射；没有平台会话时返回空 Map
     */
    private Map<Long, Tenant> loadTenants(List<Conversation> conversations) {
        Set<Long> tenantIds = conversations.stream()
                .filter(item -> ConversationType.PLATFORM.name().equals(item.getType()))
                .map(Conversation::getTenantId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (tenantIds.isEmpty()) {
            return Map.of();
        }
        return tenantMapper.selectByIds(tenantIds).stream()
                .collect(Collectors.toMap(Tenant::getId, item -> item));
    }

    /**
     * 批量加载工单。
     *
     * @param ticketIds 工单 ID 集合
     * @return 工单 ID 到实体的映射
     */
    private Map<Long, Ticket> loadTickets(Set<Long> ticketIds) {
        if (ticketIds.isEmpty()) {
            return Map.of();
        }
        return ticketMapper.selectByIds(ticketIds).stream()
                .collect(Collectors.toMap(Ticket::getId, item -> item));
    }

    /**
     * 批量加载用户。
     *
     * @param userIds 用户 ID 集合
     * @return 用户 ID 到实体的映射
     */
    private Map<Long, SysUser> loadUsers(Set<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return sysUserMapper.selectByIds(userIds).stream()
                .collect(Collectors.toMap(SysUser::getId, item -> item));
    }

    /**
     * 批量加载用户所属团队。
     *
     * @param users 用户集合
     * @return 团队 ID 到实体的映射
     */
    private Map<Long, Team> loadTeams(java.util.Collection<SysUser> users) {
        Set<Long> teamIds = users.stream()
                .map(SysUser::getTeamId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (teamIds.isEmpty()) {
            return Map.of();
        }
        return teamMapper.selectByIds(teamIds).stream()
                .collect(Collectors.toMap(Team::getId, item -> item));
    }

    /**
     * 批量查询给定用户中哪些人管理了至少一个团队。
     *
     * @param userIds 用户 ID 集合
     * @return 主管用户 ID 集合
     */
    private Set<Long> loadSupervisorIds(Set<Long> userIds) {
        if (userIds.isEmpty()) {
            return Set.of();
        }
        return teamMapper.selectList(Wrappers.<Team>lambdaQuery()
                        .select(Team::getSupervisorId)
                        .in(Team::getSupervisorId, userIds))
                .stream()
                .map(Team::getSupervisorId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }

    /**
     * 判断账号是否启用。
     *
     * @param user 账号，可为 null
     * @return true 表示存在且 status=1
     */
    private boolean isActive(SysUser user) {
        return user != null && Integer.valueOf(1).equals(user.getStatus());
    }

    /**
     * 判断租户是否处于启用状态。
     *
     * @param tenant 租户，可为 null
     * @return true 表示存在且 status=ACTIVE
     */
    private boolean isTenantActive(Tenant tenant) {
        return tenant != null && TenantResolver.STATUS_ACTIVE.equals(tenant.getStatus());
    }
}
