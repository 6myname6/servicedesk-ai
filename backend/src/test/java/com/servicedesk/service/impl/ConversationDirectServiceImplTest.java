package com.servicedesk.service.impl;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.conversation.ConversationFacts;
import com.servicedesk.dto.request.conversation.ConversationDirectRequest;
import com.servicedesk.entity.Conversation;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.enums.ConversationType;
import com.servicedesk.mapper.ConversationMessageMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.service.support.conversation.ConversationAssembler;
import com.servicedesk.service.support.conversation.ConversationFactsLoader;
import com.servicedesk.service.support.conversation.ConversationRelationResolver;
import com.servicedesk.service.support.conversation.ConversationWriter;
import com.servicedesk.vo.ConversationVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 组织直聊服务的单元测试。
 *
 * <p>
 * 属于业务实现层测试。守四条分支：联系自己 400、目标不可用 404、
 * 不在白名单 404、成功时幂等创建并回填最后消息。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationDirectServiceImplTest {

  /** 当前用户 ID。 */
  private static final Long OPERATOR_ID = 2L;

  /** 目标用户 ID。 */
  private static final Long TARGET_ID = 3L;

  /** 用户 Mapper 替身。 */
  @Mock
  private SysUserMapper sysUserMapper;

  /** 关系判定器替身。 */
  @Mock
  private ConversationRelationResolver relationResolver;

  /** 会话创建器替身。 */
  @Mock
  private ConversationWriter conversationWriter;

  /** 事实加载器替身。 */
  @Mock
  private ConversationFactsLoader factsLoader;

  /** 消息 Mapper 替身。 */
  @Mock
  private ConversationMessageMapper messageMapper;

  /** 被测服务。 */
  private ConversationDirectServiceImpl service;

  /**
   * 每个用例前重建服务并写入登录态。
   */
  @BeforeEach
  void setUp() {
    service = new ConversationDirectServiceImpl(sysUserMapper, relationResolver,
        conversationWriter, factsLoader, messageMapper, new ConversationAssembler());
    UserContext.set(new LoginUser(OPERATOR_ID, "eng1", "张工", "ENGINEER", 1L));
  }

  /**
   * 每个用例后清理登录态。
   */
  @AfterEach
  void tearDown() {
    UserContext.clear();
  }

  @Test
  @DisplayName("联系自己：400")
  void shouldRejectSelf() {
    SysUser operator = buildUser(OPERATOR_ID, "张工", "ENGINEER");
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(operator);

    BusinessException exception = catchThrowableOfType(
        () -> service.startDirect(request(OPERATOR_ID)), BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
    verifyNoInteractions(conversationWriter);
  }

  @Test
  @DisplayName("目标不存在或停用：404")
  void shouldRejectInactiveTarget() {
    when(sysUserMapper.selectById(OPERATOR_ID))
        .thenReturn(buildUser(OPERATOR_ID, "张工", "ENGINEER"));
    when(sysUserMapper.selectById(TARGET_ID)).thenReturn(null);

    BusinessException exception = catchThrowableOfType(
        () -> service.startDirect(request(TARGET_ID)), BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    verifyNoInteractions(conversationWriter);
  }

  @Test
  @DisplayName("不在关系白名单：404")
  void shouldRejectWhenRelationInvalid() {
    SysUser operator = buildUser(OPERATOR_ID, "张工", "ENGINEER");
    SysUser target = buildUser(TARGET_ID, "李工", "ENGINEER");
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(operator);
    when(sysUserMapper.selectById(TARGET_ID)).thenReturn(target);
    when(relationResolver.canStart(operator, target)).thenReturn(false);

    BusinessException exception = catchThrowableOfType(
        () -> service.startDirect(request(TARGET_ID)), BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(404);
    verifyNoInteractions(conversationWriter);
  }

  @Test
  @DisplayName("成功：返回已有或新建会话，并回填最后消息")
  void shouldReturnConversation() {
    SysUser operator = buildUser(OPERATOR_ID, "张工", "ENGINEER");
    SysUser target = buildUser(TARGET_ID, "王主管", "SUPERVISOR");
    Conversation conversation = new Conversation();
    conversation.setId(45L);
    conversation.setType(ConversationType.DIRECT.name());
    conversation.setParticipantAId(OPERATOR_ID);
    conversation.setParticipantBId(TARGET_ID);
    ConversationFacts facts = new ConversationFacts(ConversationType.DIRECT, OPERATOR_ID,
        TARGET_ID, null, null, null, true, true);
    when(sysUserMapper.selectById(OPERATOR_ID)).thenReturn(operator);
    when(sysUserMapper.selectById(TARGET_ID)).thenReturn(target);
    when(relationResolver.canStart(operator, target)).thenReturn(true);
    when(conversationWriter.getOrCreateDirect(operator, target)).thenReturn(conversation);
    when(factsLoader.load(conversation)).thenReturn(facts);
    when(messageMapper.selectLastByConversationIds(List.of(45L))).thenReturn(List.of());

    ConversationVO vo = service.startDirect(request(TARGET_ID));

    assertThat(vo.getId()).isEqualTo(45L);
    assertThat(vo.getType()).isEqualTo(ConversationType.DIRECT.name());
    assertThat(vo.getPeerId()).isEqualTo(TARGET_ID);
    assertThat(vo.getPeerName()).isEqualTo("王主管");
    assertThat(vo.isReadonly()).isFalse();
    assertThat(vo.getLastMessage()).isNull();
    verify(conversationWriter).getOrCreateDirect(operator, target);
  }

  /**
   * 构造发起入参。
   *
   * @param targetUserId 目标用户 ID
   * @return 入参
   */
  private ConversationDirectRequest request(Long targetUserId) {
    ConversationDirectRequest request = new ConversationDirectRequest();
    request.setTargetUserId(targetUserId);
    return request;
  }

  /**
   * 构造账号。
   *
   * @param id          用户 ID
   * @param displayName 显示名
   * @param role        角色
   * @return 账号实体
   */
  private SysUser buildUser(Long id, String displayName, String role) {
    SysUser user = new SysUser();
    user.setId(id);
    user.setDisplayName(displayName);
    user.setRole(role);
    user.setStatus(1);
    return user;
  }
}
