package com.servicedesk.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.MethodOrderer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Tenant;
import com.servicedesk.mapper.SysUserMapper;

/**
 * 测试造数基类的零残留验证（T050）。
 *
 * <p>
 * 属于测试支撑层测试。用两个有先后顺序的用例证明：
 * 第一个用例通过 {@link TenantTestSupport} 创建的租户与账号，在用例结束后被清理干净，
 * 第二个用例既查不到它们，原始表计数也为 0，避免测试数据污染开发库。
 * </p>
 *
 * <p>
 * 这里用 {@link JdbcTemplate} 裸 SQL 断言而不是 Mapper：Mapper 会带租户条件，
 * 即使残留也查不到，无法证明「真的删了」。
 * </p>
 */
@SpringBootTest
@Transactional
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TenantTestDataIsolationTest extends TenantTestSupport {

    /** 第一个用例创建的租户编码，供第二个用例断言。 */
    private static String createdTenantCode;

    /** 第一个用例创建的账号登录名，供第二个用例断言。 */
    private static String createdUsername;

    /** 账号 Mapper，用于在临时租户下造账号。 */
    @Autowired
    private SysUserMapper sysUserMapper;

    /** 裸 SQL 模板，用于绕过租户条件统计残留。 */
    @Autowired
    private JdbcTemplate jdbcTemplate;

    /**
     * 用例一：创建临时租户与该租户下的账号。
     */
    @Test
    @Order(1)
    @DisplayName("用例一：创建临时租户与账号")
    void shouldCreateTenantAndAccount() {
        Tenant extra = insertExtraTenant("seq", "ACTIVE");
        createdTenantCode = extra.getCode();
        createdUsername = "seq_" + Long.toString(System.nanoTime(), 36);

        SysUser user = new SysUser();
        user.setUsername(createdUsername);
        user.setPasswordHash("$2a$10$test");
        user.setDisplayName("零残留用例账号");
        user.setRole("ADMIN");
        user.setStatus(1);
        runAsTenant(extra, () -> sysUserMapper.insert(user));

        assertThat(countTenant(createdTenantCode)).isEqualTo(1);
        assertThat(countUser(createdUsername)).isEqualTo(1);
    }

    /**
     * 用例二：看不到上一用例的租户与账号，且相关表计数归零。
     */
    @Test
    @Order(2)
    @DisplayName("用例二：上一用例的租户与账号已清理，计数归零")
    void shouldNotSeeDataFromPreviousCase() {
        assertThat(createdTenantCode).isNotBlank();
        assertThat(createdUsername).isNotBlank();

        assertThat(countTenant(createdTenantCode)).isZero();
        assertThat(countUser(createdUsername)).isZero();
    }

    /**
     * 统计指定编码的租户数量，不带租户条件。
     *
     * @param code 企业编码
     * @return 记录数
     */
    private int countTenant(String code) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM tenant WHERE code = ?", Integer.class, code);
        return count == null ? 0 : count;
    }

    /**
     * 统计指定登录名的账号数量，不带租户条件。
     *
     * @param username 登录名
     * @return 记录数
     */
    private int countUser(String username) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM sys_user WHERE username = ?", Integer.class, username);
        return count == null ? 0 : count;
    }
}
