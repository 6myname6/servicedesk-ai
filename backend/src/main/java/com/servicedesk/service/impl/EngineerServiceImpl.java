package com.servicedesk.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.service.EngineerService;
import com.servicedesk.service.support.TicketScopeResolver;
import com.servicedesk.vo.EngineerVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 可派工程师查询服务实现。
 *
 * <p>
 * 属于业务实现层。范围规则与派单保持一致：主管只看到自己管理的团队，管理员不受团队限制；
 * 团队范围复用 {@link TicketScopeResolver}，避免「候选人列表能看到、派单却 400」的口径分裂。
 * </p>
 *
 * <p>
 * 关键约束：候选人的过滤条件必须覆盖派单校验的全部前置条件
 * （`role=ENGINEER`、`status=1`、`team_id` 非空），否则下拉里会出现选不中的工程师。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EngineerServiceImpl implements EngineerService {

  /** 启用状态，与 sys_user.status 的取值一致。 */
  private static final int STATUS_ENABLED = 1;

  /** 用户 Mapper。 */
  private final SysUserMapper sysUserMapper;

  /** 团队 Mapper，用于批量回填团队名。 */
  private final TeamMapper teamMapper;

  /** 工单数据范围解析器，复用主管管理的团队集合。 */
  private final TicketScopeResolver ticketScopeResolver;

  /**
   * 查询当前用户可派单的工程师候选人。
   *
   * @return 工程师列表，按团队 ID、用户 ID 升序；无候选人时为空列表
   * @throws BusinessException 当前角色不是主管或管理员时抛出 403
   */
  @Override
  public List<EngineerVO> listAssignable() {
    LoginUser operator = UserContext.getRequired();
    Role role = Role.from(operator.role());
    if (role != Role.SUPERVISOR && role != Role.ADMIN) {
      log.warn("可派工程师查询被拒绝：角色不符, operatorId={}, role={}", operator.id(), role);
      throw new BusinessException(403, "没有访问权限");
    }

    LambdaQueryWrapper<SysUser> wrapper = Wrappers.<SysUser>lambdaQuery()
        .eq(SysUser::getRole, Role.ENGINEER.name())
        .eq(SysUser::getStatus, STATUS_ENABLED)
        .isNotNull(SysUser::getTeamId)
        .orderByAsc(SysUser::getTeamId)
        .orderByAsc(SysUser::getId);

    if (role == Role.SUPERVISOR) {
      Set<Long> teamIds = ticketScopeResolver.resolve(operator).visibility().teamIds();
      if (teamIds.isEmpty()) {
        log.info("可派工程师查询：主管未管理任何团队, operatorId={}", operator.id());
        return List.of();
      }
      wrapper.in(SysUser::getTeamId, teamIds);
    }

    List<SysUser> engineers = sysUserMapper.selectList(wrapper);
    if (engineers.isEmpty()) {
      log.info("可派工程师查询：无候选人, operatorId={}, role={}", operator.id(), role);
      return List.of();
    }

    Map<Long, String> teamNames = loadTeamNames(engineers);
    List<EngineerVO> result = engineers.stream()
        .map(user -> EngineerVO.builder()
            .id(user.getId())
            .displayName(user.getDisplayName())
            .teamId(user.getTeamId())
            .teamName(teamNames.get(user.getTeamId()))
            .build())
        .toList();
    log.info("可派工程师查询成功, operatorId={}, role={}, count={}", operator.id(), role, result.size());
    return result;
  }

  /**
   * 一次查询回填团队名，避免逐条查询造成 N+1。
   *
   * @param engineers 已筛出的工程师列表，非空
   * @return 团队 ID 到团队名的映射
   */
  private Map<Long, String> loadTeamNames(List<SysUser> engineers) {
    List<Long> teamIds = engineers.stream()
        .map(SysUser::getTeamId)
        .distinct()
        .toList();
    List<Team> teams = teamMapper.selectBatchIds(teamIds);
    return teams.stream().collect(Collectors.toMap(Team::getId, Team::getName));
  }
}
