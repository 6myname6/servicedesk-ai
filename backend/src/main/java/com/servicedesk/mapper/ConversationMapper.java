package com.servicedesk.mapper;

import java.util.List;

import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import com.baomidou.mybatisplus.annotation.InterceptorIgnore;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.servicedesk.entity.Conversation;

/**
 * 私信会话 Mapper，继承 {@link BaseMapper} 获得单表 CRUD 能力。
 *
 * <p>
 * 属于持久化层，走 MySQL。会话唯一键为 {@code conversation_key}，
 * 懒创建并发冲突由该唯一索引兜底。
 * </p>
 *
 * <p>
 * 两个跨租户方法只服务于平台会话（开发文档 7.23.7）：平台管理员的消息页要一屏看到
 * 所有企业的会话，租户条件会把结果裁成平台自己那一条，因此显式
 * {@code @InterceptorIgnore(tenantLine = "true")} 并用手写条件限定「类型 + 参与方」。
 * 其余会话读写仍走租户内自动注入，禁止扩大豁免范围。
 * </p>
 */
public interface ConversationMapper extends BaseMapper<Conversation> {

    /**
     * 按 ID 跨租户查询会话，供平台侧定位会话所属租户。
     *
     * @param id 会话 ID
     * @return 会话，不存在时为 null
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM conversation WHERE id = #{id}")
    Conversation selectByIdAcrossTenants(@Param("id") Long id);

    /**
     * 跨租户统计指定用户的平台会话数。
     *
     * <p>
     * 与 {@link #selectPlatformPage} 配套手写分页，而不是返回 {@code IPage}：
     * 分页插件会为自定义语句生成 {@code _mpCount} 计数语句，该语句不在
     * {@code @InterceptorIgnore} 的注册表里，计数会被追加 {@code tenant_id = 平台租户}，
     * 结果恒为 0。拆成「计数 + 列表」两条语句可让豁免对两者都生效。
     * </p>
     *
     * @param userId 当前平台管理员用户 ID
     * @return 会话总数
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT COUNT(*) FROM conversation "
            + "WHERE type = 'PLATFORM' "
            + "AND (participant_a_id = #{userId} OR participant_b_id = #{userId})")
    long countPlatform(@Param("userId") Long userId);

    /**
     * 跨租户分页查询指定用户的平台会话。
     *
     * <p>
     * 不按 {@code last_message_at} 过滤：平台侧新建但还没发消息的会话也要出现在列表里，
     * 排序用「最后消息时间，缺失时取创建时间」保证新建会话在顶部。
     * </p>
     *
     * @param userId 当前平台管理员用户 ID
     * @param offset 偏移量，由调用方按页码换算
     * @param size   每页条数
     * @return 当前页会话
     */
    @InterceptorIgnore(tenantLine = "true")
    @Select("SELECT * FROM conversation "
            + "WHERE type = 'PLATFORM' "
            + "AND (participant_a_id = #{userId} OR participant_b_id = #{userId}) "
            + "ORDER BY COALESCE(last_message_at, created_at) DESC, id DESC "
            + "LIMIT #{offset}, #{size}")
    List<Conversation> selectPlatformPage(@Param("userId") Long userId,
            @Param("offset") long offset, @Param("size") long size);
}
