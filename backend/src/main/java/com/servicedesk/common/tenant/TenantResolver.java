package com.servicedesk.common.tenant;

import java.time.Duration;
import java.util.List;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.Tenant;
import com.servicedesk.mapper.TenantMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 租户解析器：企业编码与租户状态的唯一入口。
 *
 * <p>
 * 属于多租户横切能力。登录按企业编码解析租户，请求拦截按租户 ID 校验状态；
 * 状态结果缓存到 Redis，避免每个请求都回查数据库。
 * </p>
 *
 * <p>
 * 错误语义：编码不存在与账号密码错误统一 401，避免枚举；租户存在但停用返回 403；
 * 已登录请求发现租户停用返回 401，让前端清理登录态。
 * </p>
 *
 * <p>
 * 缓存降级：读缓存失败只记 warn 并回查数据库，因为数据库才是事实来源；
 * 写缓存失败同样只记 warn，不影响请求。这样 Redis 故障只影响性能，不放大为全站不可用。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TenantResolver {

    /** 租户状态缓存键前缀，值为 {@code 类型:状态}，例如 {@code TENANT:ACTIVE}。 */
    private static final String STATUS_KEY_PREFIX = "tenant:status:";

    /** 状态缓存有效期；停用与启用会在业务侧主动失效，这里只兜底。 */
    private static final Duration STATUS_TTL = Duration.ofMinutes(5);

    /** 租户类型：平台自身。 */
    public static final String TYPE_PLATFORM = "PLATFORM";

    /** 租户类型：企业租户。 */
    public static final String TYPE_TENANT = "TENANT";

    /** 状态：启用。 */
    public static final String STATUS_ACTIVE = "ACTIVE";

    /** 状态：停用。 */
    public static final String STATUS_SUSPENDED = "SUSPENDED";

    /** 租户表 Mapper；该表在租户拦截器忽略清单内，此处查询不带租户条件。 */
    private final TenantMapper tenantMapper;

    /** Redis 模板。 */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 按企业编码查询租户，不校验状态。
     *
     * @param code 企业编码
     * @return 租户，不存在时返回 null
     */
    public Tenant findByCode(String code) {
        return tenantMapper.selectOne(
                Wrappers.<Tenant>lambdaQuery()
                        .eq(Tenant::getCode, code)
                        .last("LIMIT 1"));
    }

    /**
     * 登录用：按企业编码解析启用中的租户。
     *
     * @param code 企业编码
     * @return 启用中的租户，不会为 null
     * @throws BusinessException 编码不存在时 401，租户停用时 403
     */
    public Tenant requireActiveByCode(String code) {
        Tenant tenant = findByCode(code);
        if (tenant == null) {
            throw new BusinessException(401, "企业编码或账号密码错误");
        }
        if (!STATUS_ACTIVE.equals(tenant.getStatus())) {
            throw new BusinessException(403, "企业已停用，请联系平台管理员");
        }
        return tenant;
    }

    /**
     * 发送验证码与邮箱注册用：按企业编码解析启用中的租户。
     *
     * <p>
     * 与 {@link #requireActiveByCode} 的区别只在错误码：公开的自助入口不返回 401/403，
     * 编码不存在与租户停用统一 400，避免调用方把「企业编码写错」误当成登录态问题，
     * 也避免两种结果拼出「哪个编码真实存在」的探测口径。
     * </p>
     *
     * @param code 企业编码
     * @return 启用中的租户，不会为 null
     * @throws BusinessException 编码不存在或租户停用时统一 400
     */
    public Tenant requireActiveByCodeForEmailAuth(String code) {
        Tenant tenant = findByCode(code);
        if (tenant == null || !STATUS_ACTIVE.equals(tenant.getStatus())) {
            throw new BusinessException(400, "企业不存在或已停用");
        }
        return tenant;
    }

    /**
     * 请求拦截用：按租户 ID 校验状态，返回租户类型。
     *
     * <p>
     * 命中缓存时不查库；未命中或缓存不可用时回查数据库并回填。
     * </p>
     *
     * @param tenantId 租户 ID
     * @return 租户类型：PLATFORM / TENANT
     * @throws BusinessException 租户不存在或已停用时 401
     */
    public String requireActiveTypeById(Long tenantId) {
        String cached = readStatusCache(tenantId);
        if (cached == null) {
            Tenant tenant = tenantMapper.selectById(tenantId);
            if (tenant == null) {
                throw new BusinessException(401, "企业已停用，请联系平台管理员");
            }
            cached = tenant.getType() + ":" + tenant.getStatus();
            writeStatusCache(tenantId, cached);
        }
        String[] parts = cached.split(":", 2);
        if (parts.length != 2 || !STATUS_ACTIVE.equals(parts[1])) {
            throw new BusinessException(401, "企业已停用，请联系平台管理员");
        }
        return parts[0];
    }

    /**
     * 查询全部启用中的企业租户 ID，供定时任务按租户遍历。
     *
     * <p>
     * 平台租户没有业务数据，不返回，避免定时任务空跑。返回列表只含 ID，不缓存：
     * 定时任务每轮查询一次可接受，且租户开通 / 停用能立即生效。
     * </p>
     *
     * @return 启用中的企业租户 ID 列表，可能为空
     */
    public List<Long> listActiveTenantIds() {
        return tenantMapper.selectList(Wrappers.<Tenant>lambdaQuery()
                        .select(Tenant::getId)
                        .eq(Tenant::getType, TYPE_TENANT)
                        .eq(Tenant::getStatus, STATUS_ACTIVE))
                .stream()
                .map(Tenant::getId)
                .toList();
    }

    /**
     * 失效租户状态缓存，启用 / 停用租户后由业务侧调用。
     *
     * @param tenantId 租户 ID
     */
    public void evictStatus(Long tenantId) {
        try {
            stringRedisTemplate.delete(STATUS_KEY_PREFIX + tenantId);
        } catch (RuntimeException e) {
            log.warn("失效租户状态缓存失败，tenantId={}，原因={}", tenantId, e.getMessage());
        }
    }

    /**
     * 读取状态缓存，失败时降级为未命中。
     *
     * @param tenantId 租户 ID
     * @return {@code 类型:状态}，未命中或异常时返回 null
     */
    private String readStatusCache(Long tenantId) {
        try {
            return stringRedisTemplate.opsForValue().get(STATUS_KEY_PREFIX + tenantId);
        } catch (RuntimeException e) {
            log.warn("读取租户状态缓存失败，降级查库，tenantId={}，原因={}", tenantId, e.getMessage());
            return null;
        }
    }

    /**
     * 写入状态缓存，失败时只记日志。
     *
     * @param tenantId 租户 ID
     * @param value    {@code 类型:状态}
     */
    private void writeStatusCache(Long tenantId, String value) {
        try {
            stringRedisTemplate.opsForValue()
                    .set(STATUS_KEY_PREFIX + tenantId, value, STATUS_TTL);
        } catch (RuntimeException e) {
            log.warn("写入租户状态缓存失败，tenantId={}，原因={}", tenantId, e.getMessage());
        }
    }
}
