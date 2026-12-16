package com.servicedesk.mapper;

import java.util.Collection;
import java.util.List;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.dto.projection.TenantUserCount;
import com.servicedesk.entity.SysUser;

/**
 * 用户账号 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 与分页能力。
 *
 * <p>
 * 属于持久化层。接口由启动类上的 {@code @MapperScan("com.servicedesk.mapper")} 生成代理，
 * 无需再加 {@code @Mapper}。没有自定义 SQL 时不要建同名 XML。
 * </p>
 *
 * <p>
 * 两个自定义方法服务于平台侧租户管理，必须显式标注
 * {@code @InterceptorIgnore(tenantLine = "true")}：平台账号的租户上下文是 platform，
 * 若不跳过注入，新建管理员会被写到平台租户下，统计也只能数到平台自己的账号。
 * 豁免范围仅限这两个方法，业务侧的租户内查询仍走自动注入。
 * </p>
 */
public interface SysUserMapper extends BaseMapper<SysUser> {

    /**
     * 为新开通的租户写入首个管理员账号。
     *
     * <p>
     * 为什么手写 INSERT 而不是 {@code insert(entity)}：{@code BaseMapper.insert}
     * 会被租户拦截器追加 {@code tenant_id = 当前上下文}，此处上下文是平台租户，
     * 写入的账号会挂错租户。因此这里显式带 {@code tenant_id} 并跳过注入。
     * </p>
     *
     * @param tenantId    新租户 ID
     * @param username    登录名
     * @param passwordHash BCrypt 密文，禁止传明文
     * @param displayName 显示名
     * @param role        角色，固定 ADMIN
     * @param status      状态，1 启用
     * @return 影响行数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Insert("INSERT INTO sys_user (tenant_id, username, password_hash, display_name, role, status) "
            + "VALUES (#{tenantId}, #{username}, #{passwordHash}, #{displayName}, #{role}, #{status})")
    int insertTenantAdmin(@Param("tenantId") Long tenantId,
            @Param("username") String username,
            @Param("passwordHash") String passwordHash,
            @Param("displayName") String displayName,
            @Param("role") String role,
            @Param("status") Integer status);

    /**
     * 按租户分组统计账号数。
     *
     * <p>
     * 平台侧跨租户统计必须显式 {@code GROUP BY tenant_id} 并跳过租户注入，
     * 否则只能统计到当前平台租户；本方法只返回聚合数，不返回任何账号明细。
     * </p>
     *
     * @param tenantIds 租户 ID 列表，调用方保证非空且不超过一页的记录数
     * @return 每个租户的账号数，没有账号的租户不会出现在结果里
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            <script>
            SELECT tenant_id AS tenantId, COUNT(*) AS userCount
            FROM sys_user
            WHERE tenant_id IN
            <foreach collection='tenantIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            GROUP BY tenant_id
            </script>
            """)
    List<TenantUserCount> countUsersByTenantIds(@Param("tenantIds") List<Long> tenantIds);

    /**
     * 跨租户按 ID 批量查询账号，仅供会话参与方展示使用。
     *
     * <p>
     * 平台会话的两名参与方分属平台租户与企业租户，租户内查询必然取不到另一方，
     * 导致对方姓名与消息发送者姓名缺失。因此这里跳过租户注入，按用户 ID 取回展示信息；
     * 只用于「把已有会话的参与方 ID 翻译成姓名」，不得用于任何数据范围判定。
     * </p>
     *
     * @param userIds 用户 ID 集合，调用方保证非空
     * @return 命中的账号，顺序不保证
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("""
            <script>
            SELECT id, tenant_id, username, display_name, role, team_id, status
            FROM sys_user
            WHERE id IN
            <foreach collection='userIds' item='id' open='(' separator=',' close=')'>#{id}</foreach>
            </script>
            """)
    List<SysUser> selectByIdsAcrossTenants(@Param("userIds") Collection<Long> userIds);

    /**
     * 查询平台侧的企业对接账号：平台租户中 {@code id} 最小的启用平台管理员。
     *
     * <p>
     * 企业侧发起平台会话时使用（开发文档 7.23.7）。企业租户的上下文里查不到平台账号，
     * 因此跳过租户注入，并用 {@code tenant.type = 'PLATFORM'} 把范围钉死在平台租户，
     * 避免误命中任何企业租户内的同名角色数据。
     * </p>
     *
     * @return 平台管理员账号，平台管理员全部停用或不存在时为 null
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT u.id, u.tenant_id, u.username, u.display_name, u.role, u.team_id, u.status "
            + "FROM sys_user u JOIN tenant t ON t.id = u.tenant_id "
            + "WHERE u.role = 'PLATFORM_ADMIN' AND t.type = 'PLATFORM' AND u.status = 1 "
            + "ORDER BY u.id ASC LIMIT 1")
    SysUser selectFirstPlatformAdmin();
}
