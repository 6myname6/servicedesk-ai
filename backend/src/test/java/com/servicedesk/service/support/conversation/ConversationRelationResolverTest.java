package com.servicedesk.service.support.conversation;

import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.mapper.TeamMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 组织直聊关系判定的单元测试。
 *
 * <p>
 * 属于业务支撑层测试，用 Mockito 替身隔离团队表，守三条契约：
 * 工程师 ↔ 所属团队主管成立、主管 ↔ 管理员成立、其他组合不成立。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationRelationResolverTest {

  /** 工程师用户 ID。 */
  private static final Long ENGINEER_ID = 2L;

  /** 主管用户 ID。 */
  private static final Long SUPERVISOR_ID = 3L;

  /** 管理员用户 ID。 */
  private static final Long ADMIN_ID = 1L;

  /** 团队 ID。 */
  private static final Long TEAM_ID = 1L;

  /** 团队 Mapper 替身。 */
  @Mock
  private TeamMapper teamMapper;

  /** 被测关系判定器。 */
  @InjectMocks
  private ConversationRelationResolver resolver;

  /**
   * 初始化 MyBatis-Plus 表元数据。
   *
   * <p>{@code LambdaQueryWrapper} 在构建 {@code select} 条件时依赖实体表缓存，
   * 纯单测没有 Spring 上下文，必须显式初始化一次。</p>
   */
  @BeforeAll
  static void initTableInfo() {
    TableInfoHelper.initTableInfo(
        new MapperBuilderAssistant(new MybatisConfiguration(), ""), Team.class);
  }

  @Test
  @DisplayName("工程师与其所属团队主管：关系成立")
  void shouldAcceptEngineerWithTeamSupervisor() {
    when(teamMapper.selectById(TEAM_ID)).thenReturn(buildTeam(TEAM_ID, SUPERVISOR_ID));

    boolean valid = resolver.isValid(
        buildUser(ENGINEER_ID, "ENGINEER", TEAM_ID, 1),
        buildUser(SUPERVISOR_ID, "SUPERVISOR", null, 1));

    assertThat(valid).isTrue();
  }

  @Test
  @DisplayName("管理团队的账号与管理员：关系成立")
  void shouldAcceptSupervisorWithAdmin() {
    when(teamMapper.selectList(any())).thenReturn(List.of(buildTeam(10L, SUPERVISOR_ID)));

    boolean valid = resolver.isValid(
        buildUser(SUPERVISOR_ID, "SUPERVISOR", null, 1),
        buildUser(ADMIN_ID, "ADMIN", null, 1));

    assertThat(valid).isTrue();
  }

  @Test
  @DisplayName("两个纯管理员：不成立")
  void shouldRejectTwoAdmins() {
    when(teamMapper.selectList(any())).thenReturn(List.of());

    boolean valid = resolver.isValid(
        buildUser(ADMIN_ID, "ADMIN", null, 1),
        buildUser(9L, "ADMIN", null, 1));

    assertThat(valid).isFalse();
  }

  @Test
  @DisplayName("同一人：不成立且不查库")
  void shouldRejectSameUser() {
    SysUser user = buildUser(ENGINEER_ID, "ENGINEER", TEAM_ID, 1);

    assertThat(resolver.isValid(user, user)).isFalse();
    verifyNoInteractions(teamMapper);
  }

  @Test
  @DisplayName("工程师未加入团队：不成立")
  void shouldRejectEngineerWithoutTeam() {
    boolean valid = resolver.isValid(
        buildUser(ENGINEER_ID, "ENGINEER", null, 1),
        buildUser(SUPERVISOR_ID, "SUPERVISOR", null, 1));

    assertThat(valid).isFalse();
  }

  @Test
  @DisplayName("发起直聊：任一方停用时不成立")
  void shouldRejectInactiveTarget() {
    boolean canStart = resolver.canStart(
        buildUser(ENGINEER_ID, "ENGINEER", TEAM_ID, 1),
        buildUser(SUPERVISOR_ID, "SUPERVISOR", null, 0));

    assertThat(canStart).isFalse();
    verifyNoInteractions(teamMapper);
  }

  @Test
  @DisplayName("发起直聊：双方启用且关系成立时通过")
  void shouldAllowActivePair() {
    when(teamMapper.selectById(TEAM_ID)).thenReturn(buildTeam(TEAM_ID, SUPERVISOR_ID));

    boolean canStart = resolver.canStart(
        buildUser(ENGINEER_ID, "ENGINEER", TEAM_ID, 1),
        buildUser(SUPERVISOR_ID, "SUPERVISOR", null, 1));

    assertThat(canStart).isTrue();
  }

  /**
   * 构造账号。
   *
   * @param id     用户 ID
   * @param role   角色
   * @param teamId 所属团队 ID，可为 null
   * @param status 状态：1 启用 / 0 停用
   * @return 账号实体
   */
  private SysUser buildUser(Long id, String role, Long teamId, int status) {
    SysUser user = new SysUser();
    user.setId(id);
    user.setRole(role);
    user.setTeamId(teamId);
    user.setStatus(status);
    return user;
  }

  /**
   * 构造团队。
   *
   * @param id           团队 ID
   * @param supervisorId 主管用户 ID
   * @return 团队实体
   */
  private Team buildTeam(Long id, Long supervisorId) {
    Team team = new Team();
    team.setId(id);
    team.setSupervisorId(supervisorId);
    return team;
  }
}
