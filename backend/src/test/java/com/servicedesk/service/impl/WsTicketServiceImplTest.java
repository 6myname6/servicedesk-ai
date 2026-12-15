package com.servicedesk.service.impl;

import com.servicedesk.common.config.WsProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.security.WsTicketStore;
import com.servicedesk.vo.WsTicketVO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * WebSocket 票据服务的单元测试。
 *
 * <p>
 * 属于业务实现层测试。重点守：签发给当前登录用户、有效期取配置、
 * Redis 不可用按 503 处理。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class WsTicketServiceImplTest {

  /** 当前用户 ID。 */
  private static final Long USER_ID = 2L;

  /** 票据存储替身。 */
  @Mock
  private WsTicketStore wsTicketStore;

  /** 被测服务。 */
  private WsTicketServiceImpl service;

  /**
   * 每个用例前重建服务并写入登录态。
   */
  @BeforeEach
  void setUp() {
    service = new WsTicketServiceImpl(wsTicketStore, new WsProperties(List.of("*"), 60));
    UserContext.set(new LoginUser(USER_ID, "eng1", "张工", "ENGINEER", 1L));
  }

  /**
   * 每个用例后清理登录态。
   */
  @AfterEach
  void tearDown() {
    UserContext.clear();
  }

  @Test
  @DisplayName("签发票据：返回票据与配置的 60 秒有效期")
  void shouldIssueTicketForCurrentUser() {
    when(wsTicketStore.issue(USER_ID)).thenReturn("wst_abc");

    WsTicketVO ticket = service.createTicket();

    assertThat(ticket.getTicket()).isEqualTo("wst_abc");
    assertThat(ticket.getExpiresIn()).isEqualTo(60L);
    verify(wsTicketStore).issue(USER_ID);
  }

  @Test
  @DisplayName("签发票据：Redis 不可用返回 503")
  void shouldReturn503WhenRedisUnavailable() {
    when(wsTicketStore.issue(USER_ID))
        .thenThrow(new DataAccessResourceFailureException("redis down"));

    BusinessException error = catchThrowableOfType(service::createTicket, BusinessException.class);

    assertThat(error.getCode()).isEqualTo(503);
  }
}
