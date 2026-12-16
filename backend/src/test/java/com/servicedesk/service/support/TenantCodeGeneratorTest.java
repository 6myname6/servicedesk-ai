package com.servicedesk.service.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 企业编码生成器的单元测试。
 *
 * <p>
 * 属于业务支撑层测试。只验证生成规则：格式合法、长度可控、ASCII 名称保留可读前缀、
 * 中文或空名称回退为时间戳前缀。唯一性由 Service 查重与数据库唯一索引保证，不在本类断言。
 * </p>
 */
class TenantCodeGeneratorTest {

    /** 编码格式，与 {@code tenant.code} 列约束一致。 */
    private static final String CODE_PATTERN = "^[a-z0-9-]{3,32}$";

    /** 被测生成器。 */
    private final TenantCodeGenerator generator = new TenantCodeGenerator();

    /**
     * 英文名保留可读前缀。
     */
    @Test
    @DisplayName("生成：ASCII 名称保留可读前缀并追加随机后缀")
    void shouldKeepReadablePrefix() {
        String code = generator.generate("Acme 售后");

        assertThat(code).matches("^acme-[0-9a-f]{4}$");
        assertThat(code).matches(CODE_PATTERN);
    }

    /**
     * 纯中文名回退到时间戳前缀。
     */
    @Test
    @DisplayName("生成：纯中文名称回退为 t + 时间戳前缀")
    void shouldFallbackToTimestampPrefixForChineseName() {
        String code = generator.generate("售后一组");

        assertThat(code).matches("^t[0-9a-z]+-[0-9a-f]{4}$");
        assertThat(code).matches(CODE_PATTERN);
    }

    /**
     * 名称为空时同样能生成合法编码。
     */
    @Test
    @DisplayName("生成：名称为空时仍返回合法编码")
    void shouldGenerateWhenNameMissing() {
        assertThat(generator.generate(null)).matches(CODE_PATTERN);
        assertThat(generator.generate("  ")).matches(CODE_PATTERN);
    }

    /**
     * 超长名称截断后仍不超过列宽。
     */
    @Test
    @DisplayName("生成：超长名称截断后不超过 32 位")
    void shouldLimitLengthForLongName() {
        String code = generator.generate("abcdefghijklmnopqrstuvwxyz0123456789");

        assertThat(code).hasSizeLessThanOrEqualTo(32);
        assertThat(code).matches(CODE_PATTERN);
    }
}
