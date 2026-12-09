package com.servicedesk.service.support.conversation;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.TeamMapper;

import lombok.RequiredArgsConstructor;

/**
 * 组织直聊关系判定：回答「这两个人现在还能不能私信」。
 *
 * <p>
 * 属于业务支撑层。规则来自开发文档 7.23.1：工程师 ↔ 所属团队主管、主管 ↔ 管理员。
 * 主管身份以 {@code team.supervisor_id} 为准，不以 {@code role} 为准；
 * 角色只用来确认另一方是不是 {@code ADMIN}。
 * </p>
 *
 * <p>
 * 只做判定，不写库、不抛业务异常：是否停用、是否是本人由调用方先处理。
 * 提供批量版本供会话列表使用，避免逐条会话查团队。
 * </p>
 */
@Component
@RequiredArgsConstructor
public class ConversationRelationResolver {

    /** 团队 Mapper，用于确认主管身份与工程师的直属主管。 */
    private final TeamMapper teamMapper;

    /**
     * 判断两名用户之间的关系是否仍成立（单条版本）。
     *
     * <p>对称判定：谁在左边不影响结果；同一人、空账号一律不成立。</p>
     *
     * @param first  参与方 A
     * @param second 参与方 B
     * @return true 表示仍是「工程师 ↔ 主管」或「主管 ↔ 管理员」
     */
    public boolean isValid(SysUser first, SysUser second) {
        if (!comparable(first, second)) {
            return false;
        }
        Map<Long, Team> teamById = new HashMap<>();
        putTeam(first, teamById);
        putTeam(second, teamById);
        Set<Long> supervisorIds = findSupervisorIds(Set.of(first.getId(), second.getId()));
        return isValid(first, second, teamById, supervisorIds);
    }

    /**
     * 判断两名用户之间的关系是否仍成立（批量版本）。
     *
     * <p>
     * 团队与主管集合由调用方批量查好后传入，会话列表一次判定多条会话时避免 N+1。
     * </p>
     *
     * @param first         参与方 A
     * @param second        参与方 B
     * @param teamById      团队 ID 到团队的映射，可缺少当事人团队
     * @param supervisorIds 管理至少一个团队的用户 ID 集合
     * @return true 表示关系成立
     */
    public boolean isValid(SysUser first, SysUser second, Map<Long, Team> teamById,
            Set<Long> supervisorIds) {
        if (!comparable(first, second)) {
            return false;
        }
        return isEngineerWithSupervisor(first, second, teamById)
                || isEngineerWithSupervisor(second, first, teamById)
                || isSupervisorWithAdmin(first, second, supervisorIds)
                || isSupervisorWithAdmin(second, first, supervisorIds);
    }

    /**
     * 判断当前用户能否向目标用户发起直聊。
     *
     * <p>发起前双方都必须启用；关系失效后只能读历史，不能再建新会话。</p>
     *
     * @param operator 当前登录用户
     * @param target   目标用户
     * @return true 表示可以发起
     */
    public boolean canStart(SysUser operator, SysUser target) {
        return isActive(operator) && isActive(target) && isValid(operator, target);
    }

    /**
     * 判断两个账号是否具备比较前提。
     *
     * @param first  参与方 A
     * @param second 参与方 B
     * @return true 表示两者都不为空、ID 都不为空且不是同一人
     */
    private boolean comparable(SysUser first, SysUser second) {
        return first != null && second != null
                && first.getId() != null && second.getId() != null
                && !Objects.equals(first.getId(), second.getId());
    }

    /**
     * 判断「工程师 → 其所属团队主管」。
     *
     * @param engineer   角色必须是 ENGINEER 且已加入团队
     * @param supervisor 候选主管
     * @param teamById   团队映射
     * @return true 表示 supervisor 正是 engineer 所在团队的主管
     */
    private boolean isEngineerWithSupervisor(SysUser engineer, SysUser supervisor,
            Map<Long, Team> teamById) {
        if (!Role.ENGINEER.name().equals(engineer.getRole()) || engineer.getTeamId() == null) {
            return false;
        }
        Team team = teamById.get(engineer.getTeamId());
        return team != null && Objects.equals(team.getSupervisorId(), supervisor.getId());
    }

    /**
     * 判断「团队主管 → 管理员」。
     *
     * <p>
     * 这里不要求 supervisor 的角色是 SUPERVISOR，只要求该账号至少管理一个团队；
     * 管理员侧必须是 ADMIN。两个纯管理员之间不成立。
     * </p>
     *
     * @param supervisor    候选主管
     * @param admin         候选管理员
     * @param supervisorIds 管理至少一个团队的用户 ID 集合
     * @return true 表示 supervisor 管理至少一个团队且 admin 角色为 ADMIN
     */
    private boolean isSupervisorWithAdmin(SysUser supervisor, SysUser admin,
            Set<Long> supervisorIds) {
        return Role.ADMIN.name().equals(admin.getRole())
                && supervisorIds.contains(supervisor.getId());
    }

    /**
     * 加载账号所属团队并放入映射。
     *
     * @param user     账号
     * @param teamById 团队映射
     */
    private void putTeam(SysUser user, Map<Long, Team> teamById) {
        if (user.getTeamId() == null) {
            return;
        }
        Team team = teamMapper.selectById(user.getTeamId());
        if (team != null) {
            teamById.put(team.getId(), team);
        }
    }

    /**
     * 查询给定用户中哪些人管理了至少一个团队。
     *
     * @param userIds 用户 ID 集合
     * @return 主管用户 ID 集合
     */
    private Set<Long> findSupervisorIds(Collection<Long> userIds) {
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
}
