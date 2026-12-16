package com.servicedesk.support;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.common.tenant.TenantLineHandler;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.LongValue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租户条件注入器的单元测试。
 *
 * <p>
 * 属于持久层横切能力的测试，不启动 Spring 容器。覆盖三件事：注入的列名固定为
 * {@code tenant_id}；只有 {@code tenant} 表被忽略（它没有该列，且登录阶段需要跨租户查询）；
 * 注入值取自 {@link TenantContext}，上下文缺失时必须抛异常而不是放行全表。
 * </p>
 */
class TenantLineHandlerTest {

  /** 被测注入器，无状态，可直接复用。 */
  private final TenantLineHandler handler = new TenantLineHandler();

  /**
   * 每个用例结束后清理线程上下文。
   */
  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  /**
   * 列名必须是下划线风格，与所有业务表的物理列保持一致。
   */
  @Test
  @DisplayName("列名：固定为 tenant_id")
  void shouldUseTenantIdColumn() {
    assertThat(handler.getTenantIdColumn()).isEqualTo("tenant_id");
  }

  /**
   * 租户根表自身没有 tenant_id 列，必须跳过注入；表名比较忽略大小写。
   */
  @Test
  @DisplayName("忽略表：仅 tenant 表被忽略，且忽略大小写")
  void shouldIgnoreOnlyTenantTable() {
    assertThat(handler.ignoreTable("tenant")).isTrue();
    assertThat(handler.ignoreTable("TENANT")).isTrue();
  }

  /**
   * 业务表一律参与注入，避免出现未加租户条件却放行的表。
   */
  @Test
  @DisplayName("忽略表：业务表不忽略")
  void shouldNotIgnoreBusinessTables() {
    assertThat(handler.ignoreTable("sys_user")).isFalse();
    assertThat(handler.ignoreTable("ticket")).isFalse();
    assertThat(handler.ignoreTable("kb_article")).isFalse();
  }

  /**
   * 注入值应等于当前上下文中的租户 ID。
   */
  @Test
  @DisplayName("租户取值：与上下文中的租户 ID 一致")
  void shouldTakeTenantIdFromContext() {
    TenantContext.set(3003L, "TENANT", "acme");

    Expression expression = handler.getTenantId();

    assertThat(expression).isInstanceOf(LongValue.class);
    assertThat(((LongValue) expression).getValue()).isEqualTo(3003L);
  }

  /**
   * 上下文缺失时必须抛 500：拦截器漏配要立刻暴露，不能悄悄查出全表数据。
   */
  @Test
  @DisplayName("租户取值：上下文缺失时抛 500")
  void shouldThrowWhenContextMissing() {
    assertThatThrownBy(handler::getTenantId)
        .isInstanceOf(BusinessException.class)
        .extracting("code").isEqualTo(500);
  }
}
