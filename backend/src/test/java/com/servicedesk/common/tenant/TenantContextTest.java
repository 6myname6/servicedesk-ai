package com.servicedesk.common.tenant;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.common.exception.BusinessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 租户上下文的单元测试。
 *
 * <p>
 * 属于多租户横切能力的测试，不启动 Spring 容器：直接验证 ThreadLocal 的写入、读取、
 * 清理，以及缺失时 fail-closed 的异常语义。上下文是持久层注入租户条件的唯一来源，
 * 一旦放行「缺失时返回 null」，就会退化成全表查询。
 * </p>
 */
class TenantContextTest {

  /** 测试用租户 ID。 */
  private static final Long TENANT_ID = 1001L;

  /** 测试用租户类型。 */
  private static final String TENANT_TYPE = "TENANT";

  /** 测试用企业编码。 */
  private static final String TENANT_CODE = "acme";

  /**
   * 每个用例结束后清理，避免当前线程残留上下文影响后续用例。
   */
  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  /**
   * 写入后应能读到 ID、类型与编码三个字段。
   */
  @Test
  @DisplayName("写入后读取：三个字段与写入值一致")
  void shouldReadWhatWasSet() {
    TenantContext.set(TENANT_ID, TENANT_TYPE, TENANT_CODE);

    assertThat(TenantContext.get()).isEqualTo(TENANT_ID);
    assertThat(TenantContext.getType()).isEqualTo(TENANT_TYPE);
    assertThat(TenantContext.getCode()).isEqualTo(TENANT_CODE);
  }

  /**
   * 上下文存在时 {@code getRequiredId} 直接返回 ID，不抛异常。
   */
  @Test
  @DisplayName("必需租户 ID：上下文存在时返回写入值")
  void shouldReturnRequiredIdWhenPresent() {
    TenantContext.set(TENANT_ID, TENANT_TYPE, TENANT_CODE);

    assertThat(TenantContext.getRequiredId()).isEqualTo(TENANT_ID);
  }

  /**
   * 上下文缺失时 {@code getRequiredId} 必须抛 500，禁止返回 null 放行。
   */
  @Test
  @DisplayName("必需租户 ID：上下文缺失时抛 500")
  void shouldThrowWhenRequiredIdMissing() {
    assertThatThrownBy(TenantContext::getRequiredId)
        .isInstanceOf(BusinessException.class)
        .extracting("code").isEqualTo(500);
  }

  /**
   * 缺失时普通读取返回 null，供「是否有租户」的判断使用，不与必需方法混淆。
   */
  @Test
  @DisplayName("普通读取：上下文缺失时返回 null")
  void shouldReturnNullWhenMissing() {
    assertThat(TenantContext.get()).isNull();
    assertThat(TenantContext.getType()).isNull();
    assertThat(TenantContext.getCode()).isNull();
  }

  /**
   * 清理后三个字段都应不可见，且必需方法重新抛异常。
   */
  @Test
  @DisplayName("清理后读取：全部字段为空且必需方法抛 500")
  void shouldClearAllFields() {
    TenantContext.set(TENANT_ID, TENANT_TYPE, TENANT_CODE);

    TenantContext.clear();

    assertThat(TenantContext.get()).isNull();
    assertThat(TenantContext.getType()).isNull();
    assertThat(TenantContext.getCode()).isNull();
    assertThatThrownBy(TenantContext::getRequiredId)
        .isInstanceOf(BusinessException.class)
        .extracting("code").isEqualTo(500);
  }

  /**
   * 重复写入以最后一次为准，模拟同一线程依次处理不同租户的请求。
   */
  @Test
  @DisplayName("重复写入：以最后一次写入为准")
  void shouldOverwritePreviousTenant() {
    TenantContext.set(TENANT_ID, TENANT_TYPE, TENANT_CODE);

    TenantContext.set(2002L, "PLATFORM", "platform");

    assertThat(TenantContext.get()).isEqualTo(2002L);
    assertThat(TenantContext.getType()).isEqualTo("PLATFORM");
    assertThat(TenantContext.getCode()).isEqualTo("platform");
  }
}
