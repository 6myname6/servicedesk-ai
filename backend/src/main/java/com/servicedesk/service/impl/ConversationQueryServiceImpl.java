package com.servicedesk.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.domain.conversation.ConversationKeys;
import com.servicedesk.dto.request.conversation.ConversationMessageQueryRequest;
import com.servicedesk.dto.request.conversation.ConversationQueryRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.ConversationMessage;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.ConversationMapper;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.ConversationQueryService;
import com.servicedesk.service.support.conversation.ConversationAccessGuard;
import com.servicedesk.service.support.conversation.ConversationAssembler;
import com.servicedesk.service.support.conversation.ConversationFactsLoader;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ContactVO;
import com.servicedesk.vo.ConversationMessageVO;
import com.servicedesk.vo.ConversationVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 私信查询服务实现（F-06 / F-07），对应接口文档 3.6、3.8、3.9、3.11。
 *
 * <p>
 * 属于业务实现层，只读。三条约束：
 * </p>
 * <ul>
 * <li>会话与消息只按参与方判定，非参与方统一 404；</li>
 * <li>列表的只读标记走批量事实加载，禁止逐条查工单、账号与团队；</li>
 * <li>联系人按开发文档 7.23.1 的关系白名单生成，不返回登录名、手机号、邮箱。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ConversationQueryServiceImpl implements ConversationQueryService {

    /** 工单不存在或非对话双方的统一提示。 */
    private static final String MSG_TICKET_NOT_FOUND = "工单不存在";

    /** 未派单时读写私信的提示。 */
    private static final String MSG_NOT_ASSIGNED = "工单尚未派单";

    /** 会话访问守卫，负责 404。 */
    private final ConversationAccessGuard accessGuard;

    /** 会话 Mapper。 */
    private final ConversationMapper conversationMapper;

    /** 消息 Mapper。 */
    private final ConversationMessageMapper messageMapper;

    /** 会话创建器，按工单定位已存在的会话。 */
    private final ConversationWriter conversationWriter;

    /** 事实批量加载器。 */
    private final ConversationFactsLoader factsLoader;

    /** 出参装配器。 */
    private final ConversationAssembler assembler;

    /** 工单 Mapper。 */
    private final TicketMapper ticketMapper;

    /** 用户 Mapper。 */
    private final SysUserMapper sysUserMapper;

    /** 团队 Mapper。 */
    private final TeamMapper teamMapper;

    /**
     * 查询当前用户的会话列表。
     *
     * @param query 分页参数
     * @return 按最后消息时间倒序的会话分页
     */
    @Override
    public PageResult<ConversationVO> pageConversations(ConversationQueryRequest query) {
        Long currentUserId = UserContext.getUserId();
        Page<Conversation> page = new Page<>(query.getPage(), query.getSize());
        Page<Conversation> result = conversationMapper.selectPage(page,
                new LambdaQueryWrapper<Conversation>()
                        .and(wrapper -> wrapper.eq(Conversation::getParticipantAId, currentUserId)
                                .or().eq(Conversation::getParticipantBId, currentUserId))
                        .isNotNull(Conversation::getLastMessageAt)
                        .orderByDesc(Conversation::getLastMessageAt)
                        .orderByDesc(Conversation::getId));

        List<Conversation> records = result.getRecords();
        Map<Long, ConversationFacts> facts = factsLoader.loadAll(records);
        Map<Long, ConversationMessage> lastMessages = loadLastMessages(records);
        Set<Long> peerIds = records.stream()
                .map(item -> peerIdOf(item, currentUserId))
                .collect(Collectors.toSet());
        Map<Long, SysUser> peers = loadConversationPeers(records, currentUserId, peerIds);
        Set<Long> ticketIds = records.stream()
                .filter(item -> ConversationType.TICKET.name().equals(item.getType()))
                .map(Conversation::getTicketId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, Ticket> tickets = loadTickets(ticketIds);

        return PageResult.from(result, item -> assembler.toConversationVO(
                item,
                currentUserId,
                peers.get(peerIdOf(item, currentUserId)),
                // DIRECT 会话没有工单：ticketIds 为空时 loadTickets 返回 Map.of()，
                // 对 null 键调 get 会直接抛 NPE，必须先判断 ticketId
                item.getTicketId() == null ? null : tickets.get(item.getTicketId()),
                facts.get(item.getId()),
                lastMessages.get(item.getId())));
    }

    /**
     * 按会话 ID 查询消息。
     *
     * @param conversationId 会话 ID
     * @param query          分页参数
     * @return 消息分页
     */
    @Override
    public PageResult<ConversationMessageVO> pageMessages(Long conversationId,
            ConversationMessageQueryRequest query) {
        LoginUser operator = UserContext.getRequired();
        ConversationAccessGuard.Access access = accessGuard.requireParticipant(conversationId, operator);
        return pageMessages(access.conversation(), query);
    }

    /**
     * 按工单入口查询消息。
     *
     * @param ticketId 工单 ID
     * @param query    分页参数
     * @return 消息分页；未派单或尚无会话时为空分页
     */
    @Override
    public PageResult<ConversationMessageVO> pageTicketMessages(Long ticketId,
            ConversationMessageQueryRequest query) {
        LoginUser operator = UserContext.getRequired();
        Ticket ticket = ticketMapper.selectById(ticketId);
        boolean participant = ticket != null
                && (Objects.equals(ticket.getReporterId(), operator.id())
                || Objects.equals(ticket.getAssigneeId(), operator.id()));
        if (!participant) {
            log.warn("工单私信读取越权被拒绝, ticketId={}, operatorId={}", ticketId, operator.id());
            throw new BusinessException(404, MSG_TICKET_NOT_FOUND);
        }
        if (ticket.getAssigneeId() == null) {
            log.warn("工单私信读取被拒绝：尚未派单, ticketId={}, operatorId={}",
                    ticketId, operator.id());
            throw new BusinessException(409, MSG_NOT_ASSIGNED);
        }
        Conversation conversation = conversationWriter.findTicket(ticketId, ticket.getAssigneeId());
        if (conversation == null) {
            return emptyMessagePage(query);
        }
        return pageMessages(conversation, query);
    }

    /**
     * 查询当前用户可发起私信的对象。
     *
     * @return 可联系人列表
     */
    @Override
    public List<ContactVO> listContacts() {
        LoginUser operator = UserContext.getRequired();
        Role role = Role.from(operator.role());
        Map<String, Long> conversationIds = loadConversationIds(operator.id());
        List<ContactVO> contacts = new ArrayList<>();
        Set<Long> directPeers = new HashSet<>();
        switch (role) {
            case REPORTER -> addTicketContacts(contacts, conversationIds, operator.id(), true);
            case ENGINEER -> {
                addTicketContacts(contacts, conversationIds, operator.id(), false);
                addEngineerSupervisor(contacts, directPeers, conversationIds, operator.id());
            }
            case SUPERVISOR -> {
                addTeamEngineers(contacts, directPeers, conversationIds, operator.id());
                addAdmins(contacts, directPeers, conversationIds, operator.id());
            }
            case ADMIN -> {
                addTeamSupervisors(contacts, directPeers, conversationIds, operator.id());
                addPlatformContact(contacts, conversationIds, operator.id());
            }
        }
        return contacts;
    }

    /**
     * 查询指定会话的消息分页。
     *
     * @param conversation 已确认可读的会话
     * @param query        分页参数
     * @return 消息分页
     */
    private PageResult<ConversationMessageVO> pageMessages(Conversation conversation,
            ConversationMessageQueryRequest query) {
        Page<ConversationMessage> page = new Page<>(query.getPage(), query.getSize());
        Page<ConversationMessage> result = messageMapper.selectPage(page,
                new LambdaQueryWrapper<ConversationMessage>()
                        .eq(ConversationMessage::getConversationId, conversation.getId())
                        .orderByDesc(ConversationMessage::getCreatedAt)
                        .orderByDesc(ConversationMessage::getId));
        return assembler.toMessagePage(result, conversation.getTicketId(),
                loadSenderNames(result.getRecords(),
                        ConversationType.PLATFORM.name().equals(conversation.getType())));
    }

    /**
     * 构造空消息分页。
     *
     * @param query 分页参数
     * @return total=0 的分页结果
     */
    private PageResult<ConversationMessageVO> emptyMessagePage(ConversationMessageQueryRequest query) {
        return assembler.toMessagePage(
                new Page<ConversationMessage>(query.getPage(), query.getSize()), null, Map.of());
    }

    /**
     * 批量加载最后一条消息。
     *
     * @param conversations 会话列表
     * @return 会话 ID 到最后一条消息的映射     */
    private Map<Long, ConversationMessage> loadLastMessages(List<Conversation> conversations) {
        if (conversations.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = conversations.stream().map(Conversation::getId).toList();
        return messageMapper.selectLastByConversationIds(ids).stream()
                .collect(Collectors.toMap(ConversationMessage::getConversationId, item -> item));
    }

    /**
     * 批量加载消息发送者姓名。
     *
     * @param messages    消息列表
     * @param crossTenant 是否允许跨租户补名：平台会话的发送者可能属于平台租户
     * @return 用户 ID 到显示名的映射
     */
    private Map<Long, String> loadSenderNames(List<ConversationMessage> messages,
            boolean crossTenant) {
        if (messages.isEmpty()) {
            return Map.of();
        }
        Set<Long> senderIds = messages.stream()
                .map(ConversationMessage::getSenderId)
                .collect(Collectors.toSet());
        Map<Long, SysUser> senders = new HashMap<>(loadUsers(senderIds));
        fillAcrossTenants(senders, senderIds, crossTenant);
        return senders.values().stream()
                .collect(Collectors.toMap(SysUser::getId, SysUser::getDisplayName));
    }

    /**
     * 批量加载会话列表中的对方账号。
     *
     * <p>
     * 平台会话的对方（平台管理员）不在当前企业租户下，租户内查询必然取不到，
     * 只在平台会话上按用户 ID 跨租户补一次展示名，其余会话仍走租户内查询。
     * </p>
     *
     * @param conversations  当前页会话
     * @param currentUserId  当前用户 ID
     * @param peerIds        全部对方用户 ID
     * @return 用户 ID 到账号的映射
     */
    private Map<Long, SysUser> loadConversationPeers(List<Conversation> conversations,
            Long currentUserId, Set<Long> peerIds) {
        Map<Long, SysUser> peers = new HashMap<>(loadUsers(peerIds));
        Set<Long> platformPeerIds = conversations.stream()
                .filter(item -> ConversationType.PLATFORM.name().equals(item.getType()))
                .map(item -> peerIdOf(item, currentUserId))
                .filter(id -> !peers.containsKey(id))
                .collect(Collectors.toSet());
        fillAcrossTenants(peers, platformPeerIds, true);
        return peers;
    }

    /**
     * 把租户内查不到的账号按跨租户查询补齐。
     *
     * @param target    已有的用户映射，原地补写
     * @param userIds   需要的用户 ID 集合
     * @param crossTenant true 表示允许跨租户补名
     */
    private void fillAcrossTenants(Map<Long, SysUser> target, Set<Long> userIds,
            boolean crossTenant) {
        if (!crossTenant || userIds.isEmpty()) {
            return;
        }
        Set<Long> missing = userIds.stream()
                .filter(id -> id != null && !target.containsKey(id))
                .collect(Collectors.toSet());
        if (missing.isEmpty()) {
            return;
        }
        sysUserMapper.selectByIdsAcrossTenants(missing)
                .forEach(user -> target.put(user.getId(), user));
    }

    /**
     * 加载与当前用户相关的全部会话键与 ID。
     *
     * @param userId 当前用户 ID
     * @return 会话唯一键到会话 ID 的映射
     */
    private Map<String, Long> loadConversationIds(Long userId) {
        List<Conversation> conversations = conversationMapper.selectList(
                new LambdaQueryWrapper<Conversation>()
                        .and(wrapper -> wrapper.eq(Conversation::getParticipantAId, userId)
                                .or().eq(Conversation::getParticipantBId, userId)));
        return conversations.stream().collect(Collectors.toMap(
                Conversation::getConversationKey, Conversation::getId, (first, second) -> first));
    }

    /**
     * 添加工单联系人：报修人看接单工程师，工程师看报修人。
     *
     * @param contacts        结果列表
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     * @param asReporter      true 表示当前用户是报修人
     */
    private void addTicketContacts(List<ContactVO> contacts, Map<String, Long> conversationIds,
            Long userId, boolean asReporter) {
        List<Ticket> tickets = ticketMapper.selectList(new LambdaQueryWrapper<Ticket>()
                .eq(asReporter ? Ticket::getReporterId : Ticket::getAssigneeId, userId)
                .isNotNull(Ticket::getAssigneeId)
                .notIn(Ticket::getStatus, TicketStatus.TERMINAL_NAMES)
                .orderByDesc(Ticket::getCreatedAt)
                .orderByDesc(Ticket::getId));
        if (tickets.isEmpty()) {
            return;
        }
        Set<Long> peerIds = tickets.stream()
                .map(item -> asReporter ? item.getAssigneeId() : item.getReporterId())
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, SysUser> peers = loadUsers(peerIds);
        Map<Long, Team> teams = loadTeams(peers.values());
        for (Ticket ticket : tickets) {
            Long peerId = asReporter ? ticket.getAssigneeId() : ticket.getReporterId();
            SysUser peer = peers.get(peerId);
            if (peer == null) {
                continue;
            }
            Long conversationId = conversationIds.get(
                    ConversationKeys.ofTicket(ticket.getId(), ticket.getAssigneeId()));
            contacts.add(assembler.toContactVO(ConversationType.TICKET.name(), peer, ticket,
                    teamName(peer.getTeamId(), teams), conversationId));
        }
    }

    /**
     * 工程师添加所属团队主管。
     *
     * @param contacts        结果列表
     * @param directPeers     已添加的直聊对象
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     */
    private void addEngineerSupervisor(List<ContactVO> contacts, Set<Long> directPeers,
            Map<String, Long> conversationIds, Long userId) {
        SysUser engineer = sysUserMapper.selectById(userId);
        if (engineer == null || engineer.getTeamId() == null) {
            return;
        }
        Team team = teamMapper.selectById(engineer.getTeamId());
        if (team == null || team.getSupervisorId() == null) {
            return;
        }
        SysUser supervisor = sysUserMapper.selectById(team.getSupervisorId());
        addDirect(contacts, directPeers, supervisor, team.getName(), conversationIds, userId);
    }

    /**
     * 主管添加所管团队的工程师。
     *
     * @param contacts        结果列表
     * @param directPeers     已添加的直聊对象
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     */
    private void addTeamEngineers(List<ContactVO> contacts, Set<Long> directPeers,
            Map<String, Long> conversationIds, Long userId) {
        List<Team> teams = teamMapper.selectList(new LambdaQueryWrapper<Team>()
                .eq(Team::getSupervisorId, userId));
        if (teams.isEmpty()) {
            return;
        }
        Set<Long> teamIds = teams.stream().map(Team::getId).collect(Collectors.toSet());
        Map<Long, Team> teamById = teams.stream()
                .collect(Collectors.toMap(Team::getId, item -> item));
        List<SysUser> engineers = sysUserMapper.selectList(new LambdaQueryWrapper<SysUser>()
                .in(SysUser::getTeamId, teamIds)
                .eq(SysUser::getRole, Role.ENGINEER.name())
                .eq(SysUser::getStatus, 1)
                .orderByAsc(SysUser::getId));
        for (SysUser engineer : engineers) {
            addDirect(contacts, directPeers, engineer, teamName(engineer.getTeamId(), teamById),
                    conversationIds, userId);
        }
    }

    /**
     * 主管添加全部启用管理员。
     *
     * @param contacts        结果列表
     * @param directPeers     已添加的直聊对象
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     */
    private void addAdmins(List<ContactVO> contacts, Set<Long> directPeers,
            Map<String, Long> conversationIds, Long userId) {
        List<SysUser> admins = sysUserMapper.selectList(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getRole, Role.ADMIN.name())
                .eq(SysUser::getStatus, 1)
                .orderByAsc(SysUser::getId));
        for (SysUser admin : admins) {
            addDirect(contacts, directPeers, admin, null, conversationIds, userId);
        }
    }

    /**
     * 管理员添加平台管理员联系人。
     *
     * <p>
     * 只有企业联系人（租户首个 ADMIN）能主动联系平台，其余管理员不出现该入口；
     * 平台管理员账号属于平台租户，需按用户 ID 跨租户取展示名（开发文档 7.23.7）。
     * </p>
     *
     * @param contacts        结果列表
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     */
    private void addPlatformContact(List<ContactVO> contacts, Map<String, Long> conversationIds,
            Long userId) {
        SysUser contact = firstAdmin();
        if (contact == null || !Objects.equals(contact.getId(), userId)) {
            return;
        }
        SysUser platformAdmin = sysUserMapper.selectFirstPlatformAdmin();
        if (platformAdmin == null) {
            return;
        }
        Long conversationId = conversationIds.get(
                ConversationKeys.ofPlatform(platformAdmin.getId(), userId));
        contacts.add(assembler.toContactVO(ConversationType.PLATFORM.name(), platformAdmin, null,
                null, conversationId));
    }

    /**
     * 查询当前租户的首个管理员（企业联系人）。
     *
     * @return 企业联系人账号，租户内没有管理员时为 null
     */
    private SysUser firstAdmin() {
        return sysUserMapper.selectList(new LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getRole, Role.ADMIN.name())
                        .orderByAsc(SysUser::getId)
                        .last("LIMIT 1"))
                .stream()
                .findFirst()
                .orElse(null);
    }

    /**
     * 管理员添加各团队主管。
     *
     * @param contacts        结果列表
     * @param directPeers     已添加的直聊对象
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     */
    private void addTeamSupervisors(List<ContactVO> contacts, Set<Long> directPeers,
            Map<String, Long> conversationIds, Long userId) {
        List<Team> teams = teamMapper.selectList(new LambdaQueryWrapper<Team>()
                .isNotNull(Team::getSupervisorId));
        if (teams.isEmpty()) {
            return;
        }
        Set<Long> supervisorIds = teams.stream()
                .map(Team::getSupervisorId)
                .collect(Collectors.toSet());
        Map<Long, SysUser> supervisors = loadUsers(supervisorIds);
        Map<Long, Team> supervisorTeams = loadTeams(supervisors.values());
        for (Team team : teams) {
            SysUser supervisor = supervisors.get(team.getSupervisorId());
            if (supervisor == null || Objects.equals(supervisor.getId(), userId)) {
                continue;
            }
            addDirect(contacts, directPeers, supervisor,
                    teamName(supervisor.getTeamId(), supervisorTeams), conversationIds, userId);
        }
    }

    /**
     * 添加一条直聊联系人，按对方 ID 去重。
     *
     * @param contacts        结果列表
     * @param directPeers     已添加的直聊对象
     * @param peer            对方账号
     * @param teamName        对方团队名，可为 null
     * @param conversationIds 已有会话映射
     * @param userId          当前用户 ID
     */
    private void addDirect(List<ContactVO> contacts, Set<Long> directPeers, SysUser peer,
            String teamName, Map<String, Long> conversationIds, Long userId) {
        if (peer == null || !Integer.valueOf(1).equals(peer.getStatus())
                || !directPeers.add(peer.getId())) {
            return;
        }
        Long conversationId = conversationIds.get(
                ConversationKeys.ofDirect(userId, peer.getId()));
        contacts.add(assembler.toContactVO(ConversationType.DIRECT.name(), peer, null,
                teamName, conversationId));
    }

    /**
     * 批量加载用户。
     *
     * @param userIds 用户 ID 集合
     * @return 用户 ID 到实体的映射
     */
    private Map<Long, SysUser> loadUsers(Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return sysUserMapper.selectByIds(userIds).stream()
                .collect(Collectors.toMap(SysUser::getId, item -> item));
    }

    /**
     * 批量加载团队。
     *
     * @param users 用户集合
     * @return 团队 ID 到实体的映射
     */
    private Map<Long, Team> loadTeams(Collection<SysUser> users) {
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
     * 取团队名。
     *
     * @param teamId 团队 ID，可为 null
     * @param teams  团队映射
     * @return 团队名，无团队时为 null
     */
    private String teamName(Long teamId, Map<Long, Team> teams) {
        if (teamId == null) {
            return null;
        }
        Team team = teams.get(teamId);
        return team == null ? null : team.getName();
    }

    /**
     * 取会话中与当前用户相对的另一方 ID。
     *
     * @param conversation  会话
     * @param currentUserId 当前用户 ID
     * @return 对方用户 ID
     */
    private Long peerIdOf(Conversation conversation, Long currentUserId) {
        return conversation.getParticipantAId().equals(currentUserId)
                ? conversation.getParticipantBId()
                : conversation.getParticipantAId();
    }
}
