package com.servicedesk.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.common.tenant.TenantResolver;
import com.servicedesk.dto.request.auth.ChangePasswordRequest;
import com.servicedesk.dto.request.auth.EmailCodeLoginRequest;
import com.servicedesk.dto.request.auth.EmailRegisterRequest;
import com.servicedesk.dto.request.auth.LoginRequest;
import com.servicedesk.dto.request.auth.SendEmailCodeRequest;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Tenant;
import com.servicedesk.entity.enums.EmailCodeScene;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.security.ActiveLoginStore;
import com.servicedesk.security.EmailCodeProperties;
import com.servicedesk.security.EmailCodeSender;
import com.servicedesk.security.EmailCodeStore;
import com.servicedesk.security.JwtUtil;
import com.servicedesk.security.LoginRateLimiter;
import com.servicedesk.security.TokenBlackList;
import com.servicedesk.service.AuthService;
import com.servicedesk.vo.EmailCodeVO;
import com.servicedesk.vo.LoginVO;
import com.servicedesk.vo.UserVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.util.Locale;

/**
 * 认证服务实现。
 *
 * <p>
 * 属于业务实现层。三条安全约定：
 * </p>
 * <ul>
 * <li>用户不存在与密码错误返回同一提示，避免用户名枚举；</li>
 * <li>停用账号在登录阶段就拦住，不让其拿到新 token；</li>
 * <li>当前用户信息以数据库为准，防止 token 载荷中的角色/团队与最新数据不一致。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthServiceImpl implements AuthService {

    /** 启用状态的取值，对应 sys_user.status。 */
    private static final int STATUS_ENABLED = 1;

    /** 平台管理员角色，只允许出现在平台租户。 */
    private static final String ROLE_PLATFORM_ADMIN = "PLATFORM_ADMIN";

    /** 用户账号 Mapper。 */
    private final SysUserMapper sysUserMapper;

    /** 团队 Mapper，仅用于回填 teamName。 */
    private final TeamMapper teamMapper;

    /** 客户 Mapper，仅用于回填 customerName；客户联系人账号才有值。 */
    private final CustomerMapper customerMapper;

    /** JWT 工具。 */
    private final JwtUtil jwtUtil;

    /** 登出黑名单。 */
    private final TokenBlackList tokenBlackList;

    /** 有效登录指纹存储，保证同一账号同一时刻只保留一处登录。 */
    private final ActiveLoginStore activeLoginStore;

    /** 密码编码器。 */
    private final PasswordEncoder passwordEncoder;
    /** 登录频控器，按账号与客户端 IP 两个维度限制失败次数。 */
    private final LoginRateLimiter loginRateLimiter;
    /** 租户解析器，按企业编码定位租户并校验状态。 */
    private final TenantResolver tenantResolver;

    /** 邮箱验证码存储，负责验证码写入与原子校验消费。 */
    private final EmailCodeStore emailCodeStore;

    /** 邮箱验证码投递器，生产走 SMTP，开发/测试可跳过真实发信。 */
    private final EmailCodeSender emailCodeSender;

    /** 邮箱验证码配置，提供有效期、冷却时间与固定码开关。 */
    private final EmailCodeProperties emailCodeProperties;

    /** 验证码随机源；SecureRandom 线程安全，作为静态常量复用，避免每次调用重新播种。 */
    private static final SecureRandom CODE_RANDOM = new SecureRandom();

    /**
     * 用户名密码登录。
     *
     * <p>
     * 执行顺序：账号锁定检查 → IP 锁定检查 → 查库 → 校验密码 → 校验状态 → 签发 token
     * → 绑定有效登录指纹。两次锁定检查都放在查库之前，被限流的请求不消耗数据库连接。
     * </p>
     *
     * @param request  登录请求
     * @param clientIp 客户端 IP，用于 IP 维度失败限流
     * @return token、有效期与用户信息
     * @throws BusinessException 用户名不存在或密码错误抛 401；账号停用抛 403；
     *                           账号或 IP 失败次数过多抛 429；频控或登录指纹依赖不可用抛 503
     */
    @Override
    public LoginVO login(LoginRequest request, String clientIp) {
        String username = request.getUsername();
        // 先解析租户并写入上下文：后续查账号、限流计数、回填团队/客户名都自动限定在本租户
        Tenant tenant = tenantResolver.requireActiveByCode(request.getTenantCode());
        TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
        try {
            try {
                loginRateLimiter.checkUserLocked(username);
                loginRateLimiter.checkIpLocked(clientIp);
            } catch (BusinessException e) {
                throw e;
            } catch (DataAccessException e) {
                log.error("登录频控不可用, tenantCode={}, username={}, ip={}", tenant.getCode(), username, clientIp, e);
                throw new BusinessException(503, "服务暂时不可用，请稍后重试");
            }

            SysUser user = sysUserMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                    .eq(SysUser::getUsername, username));

            if (user == null) {
                log.warn("登录失败：用户名或密码错误, tenantCode={}, username={}, ip={}",
                        tenant.getCode(), username, clientIp);
                recordFailureQuietly(username, clientIp);
                throw new BusinessException(401, "企业编码或账号密码错误");
            }
            if (!passwordEncoder.matches(request.getPassword(), user.getPasswordHash())) {
                log.warn("登录失败：密码错误, tenantCode={}, userId={}, username={}, ip={}",
                        tenant.getCode(), user.getId(), username, clientIp);
                recordFailureQuietly(username, clientIp);
                throw new BusinessException(401, "企业编码或账号密码错误");
            }

            // 检查账号状态
            if (user.getStatus() == null || user.getStatus() != STATUS_ENABLED) {
                log.warn("登录被拒绝：账号已停用, tenantCode={}, userId={}, username={}",
                        tenant.getCode(), user.getId(), user.getUsername());
                throw new BusinessException(403, "账号已停用，请联系管理员");
            }

            LoginVO loginVO = issueLogin(user, tenant);
            loginRateLimiter.clearOnSuccess(user.getUsername());
            log.info("登录成功, tenantCode={}, userId={}, username={}, role={}",
                    tenant.getCode(), user.getId(), user.getUsername(), user.getRole());
            return loginVO;
        } finally {
            // 登录接口不在鉴权拦截器范围内，必须在本方法内清理，避免线程复用时串租户
            TenantContext.clear();
        }
    }

    /**
     * 签发 token 并绑定有效登录指纹，供用户名密码登录、邮箱验证码登录与邮箱注册三条入口共用。
     *
     * <p>
     * 三条入口的登录后行为必须完全一致：角色与租户类型校验、token 载荷、有效登录指纹、
     * 返回结构都在这里统一，避免各自复制一份后出现「密码登录会顶号、验证码登录不会」这类漂移。
     * </p>
     *
     * @param user   已通过身份与状态校验的账号
     * @param tenant 已校验为启用中的租户
     * @return token、有效期与用户信息
     * @throws BusinessException 角色与租户类型不匹配时 401；有效登录指纹写入失败时 503
     */
    private LoginVO issueLogin(SysUser user, Tenant tenant) {
        assertRoleMatchesTenant(user, tenant);

        LoginUser loginUser = new LoginUser(
                user.getId(), user.getUsername(), user.getDisplayName(), user.getRole(), user.getTeamId());

        String token = jwtUtil.generate(loginUser, tenant.getId(), tenant.getType(), tenant.getCode());
        try {
            activeLoginStore.bind(user.getId(), token);
        } catch (DataAccessException e) {
            log.error("登录失败：有效登录指纹写入失败, userId={}", user.getId(), e);
            throw new BusinessException(503, "服务暂时不可用，请稍后重试");
        }

        return LoginVO.builder()
                .token(token)
                .expiresIn(jwtUtil.getExpireSeconds())
                .user(toUserVO(user))
                .build();
    }

    /**
     * 发送邮箱验证码。
     *
     * <p>
     * 执行顺序：解析租户（不存在或停用统一 400）→ 平台租户拒绝注册 → 场景校验
     * → 场景分支（REGISTER 查重、LOGIN 查账号是否可投递）→ 抢占 60 秒冷却 → 生成码 → 投递 → 写缓存。
     * 冷却先于投递：并发双击时只有第一次能继续，避免一次点击收到两封邮件。
     * </p>
     *
     * <p>
     * 防枚举：LOGIN 场景下邮箱未注册或账号停用同样返回成功，只是不投递、不写缓存；
     * 冷却位仍然抢占，保证「已注册」与「未注册」在同一邮箱连发两次时都表现为 429，
     * 不会通过第二次请求的状态差异反推邮箱是否存在。
     * </p>
     *
     * @param request 发送请求
     * @return 验证码有效期与冷却时间
     * @throws BusinessException 企业不存在或停用、平台租户注册、场景非法抛 400；
     *                           REGISTER 邮箱已注册抛 409；冷却中抛 429；依赖不可用抛 503
     */
    @Override
    public EmailCodeVO sendEmailCode(SendEmailCodeRequest request) {
        Tenant tenant = tenantResolver.requireActiveByCodeForEmailAuth(request.getTenantCode());
        TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
        try {
            EmailCodeScene scene = EmailCodeScene.from(request.getScene());
            String email = request.getEmail().trim().toLowerCase(Locale.ROOT);

            if (scene == EmailCodeScene.REGISTER) {
                if (TenantResolver.TYPE_PLATFORM.equals(tenant.getType())) {
                    log.warn("发送邮箱验证码被拒绝：平台租户不支持注册, tenantCode={}", tenant.getCode());
                    throw new BusinessException(400, "平台租户不支持注册");
                }
                if (sysUserMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getEmail, email))) {
                    log.warn("发送注册验证码被拒绝：邮箱已被注册, tenantCode={}, email={}", tenant.getCode(), email);
                    throw new BusinessException(409, "邮箱已被注册");
                }
            }

            // 登录场景先判定该邮箱是否真的需要投递，但结果不影响响应，避免暴露邮箱是否存在
            boolean deliverable = true;
            if (scene == EmailCodeScene.LOGIN) {
                SysUser user = sysUserMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                        .eq(SysUser::getEmail, email));
                deliverable = user != null && user.getStatus() != null && user.getStatus() == STATUS_ENABLED;
            }

            // 先看小时与天配额：超限直接 429，既不占冷却也不投递
            try {
                if (emailCodeStore.countHourly(tenant.getId(), email) >= emailCodeProperties.hourlyLimit()
                        || emailCodeStore.countDaily(tenant.getId(), email) >= emailCodeProperties.dailyLimit()) {
                    log.warn("发送邮箱验证码被限流：超出配额, tenantCode={}, email={}", tenant.getCode(), email);
                    throw new BusinessException(429, "验证码发送过于频繁，请稍后再试");
                }
            } catch (DataAccessException e) {
                log.error("发送邮箱验证码失败：Redis 不可用, tenantCode={}, email={}", tenant.getCode(), email, e);
                throw new BusinessException(503, "服务暂时不可用，请稍后重试");
            }

            boolean cooldownClaimed;
            try {
                cooldownClaimed = emailCodeStore.claimCooldown(tenant.getId(), email);
            } catch (DataAccessException e) {
                log.error("发送邮箱验证码失败：Redis 不可用, tenantCode={}, email={}", tenant.getCode(), email, e);
                throw new BusinessException(503, "服务暂时不可用，请稍后重试");
            }
            if (!cooldownClaimed) {
                log.warn("发送邮箱验证码被限流：冷却中, tenantCode={}, email={}", tenant.getCode(), email);
                throw new BusinessException(429, "验证码发送过于频繁，请稍后再试");
            }

            if (!deliverable) {
                // 未投递也计入配额：否则「已注册」与「未注册」在小时/天窗口的第 6、11 次会出现状态差异
                try {
                    emailCodeStore.increaseHourly(tenant.getId(), email);
                    emailCodeStore.increaseDaily(tenant.getId(), email);
                } catch (DataAccessException e) {
                    log.error("发送邮箱验证码失败：配额计数写入失败, tenantCode={}, email={}", tenant.getCode(), email, e);
                    throw new BusinessException(503, "服务暂时不可用，请稍后重试");
                }
                log.info("邮箱验证码未投递：登录场景账号不存在或已停用, tenantCode={}, email={}",
                        tenant.getCode(), email);
                return EmailCodeVO.builder()
                        .expiresIn(emailCodeProperties.expireSeconds())
                        .cooldownSeconds(emailCodeProperties.cooldownSeconds())
                        .build();
            }

            String code = emailCodeProperties.devFixedEnabled()
                    ? emailCodeProperties.devFixedCode()
                    : String.valueOf(100000 + CODE_RANDOM.nextInt(900000));
            try {
                emailCodeSender.send(email, code, scene);
            } catch (RuntimeException e) {
                // 投递失败不能让用户白等 60 秒：释放冷却后原样抛出（发信器已把失败转成 503）
                emailCodeStore.releaseCooldown(tenant.getId(), email);
                throw e;
            }
            try {
                emailCodeStore.save(scene, tenant.getId(), email, code);
                emailCodeStore.increaseHourly(tenant.getId(), email);
                emailCodeStore.increaseDaily(tenant.getId(), email);
            } catch (DataAccessException e) {
                emailCodeStore.releaseCooldown(tenant.getId(), email);
                log.error("发送邮箱验证码失败：验证码或配额写入缓存失败, tenantCode={}, email={}",
                        tenant.getCode(), email, e);
                throw new BusinessException(503, "服务暂时不可用，请稍后重试");
            }
            log.info("邮箱验证码已发送, tenantCode={}, scene={}, email={}", tenant.getCode(), scene, email);
            return EmailCodeVO.builder()
                    .expiresIn(emailCodeProperties.expireSeconds())
                    .cooldownSeconds(emailCodeProperties.cooldownSeconds())
                    .build();
        } finally {
            // 公开接口不进鉴权拦截器，必须在本方法内清理上下文
            TenantContext.clear();
        }
    }

    /**
     * 邮箱验证码登录。
     *
     * <p>
     * 执行顺序：解析租户（401/403）→ 原子校验并消费 LOGIN 验证码 → 查账号 → 状态校验 → 签发 token。
     * 校验码放在查库之前：验证码不存在、错误、过期、已用、超限都直接 400，
     * 不会因为多查一次库而产生可观测的耗时差异。
     * </p>
     *
     * <p>
     * 防枚举：验证码无效与邮箱未注册返回同一提示「验证码无效或已过期」。
     * 由于验证码只会投递给已注册且启用的账号，正常情况下未注册邮箱根本取不到码，
     * 这里的兜底只为覆盖「码签发后账号被删除」的极端情况。
     * </p>
     *
     * @param request 登录请求
     * @return token、有效期与用户信息
     * @throws BusinessException 企业编码不存在抛 401、企业停用抛 403；验证码无效抛 400；
     *                           账号停用抛 403；依赖不可用抛 503
     */
    @Override
    public LoginVO loginByEmail(EmailCodeLoginRequest request) {
        Tenant tenant = tenantResolver.requireActiveByCode(request.getTenantCode());
        TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
        try {
            String email = request.getEmail().trim().toLowerCase(Locale.ROOT);

            int verifyResult;
            try {
                verifyResult = emailCodeStore.tryConsume(
                        EmailCodeScene.LOGIN, tenant.getId(), email, request.getCode());
            } catch (DataAccessException e) {
                log.error("邮箱验证码登录失败：Redis 不可用, tenantCode={}, email={}", tenant.getCode(), email, e);
                throw new BusinessException(503, "服务暂时不可用，请稍后重试");
            }
            if (verifyResult != EmailCodeStore.RESULT_OK) {
                // 只记录结果码，不记录验证码原文；四种失败原因对调用方完全一致
                log.warn("邮箱验证码登录失败：验证码无效, tenantCode={}, email={}, result={}",
                        tenant.getCode(), email, verifyResult);
                throw new BusinessException(400, "验证码无效或已过期");
            }

            SysUser user = sysUserMapper.selectOne(Wrappers.<SysUser>lambdaQuery()
                    .eq(SysUser::getEmail, email));
            if (user == null) {
                log.warn("邮箱验证码登录失败：邮箱未注册, tenantCode={}, email={}", tenant.getCode(), email);
                throw new BusinessException(400, "验证码无效或已过期");
            }
            if (user.getStatus() == null || user.getStatus() != STATUS_ENABLED) {
                log.warn("邮箱验证码登录被拒绝：账号已停用, tenantCode={}, userId={}",
                        tenant.getCode(), user.getId());
                throw new BusinessException(403, "账号已停用，请联系管理员");
            }

            LoginVO loginVO = issueLogin(user, tenant);
            log.info("邮箱验证码登录成功, tenantCode={}, userId={}", tenant.getCode(), user.getId());
            return loginVO;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 邮箱验证码注册。
     *
     * <p>
     * 执行顺序：解析租户（400 口径）→ 平台租户拒绝 → 邮箱唯一 → 用户名唯一 → 消费 REGISTER 验证码
     * → 写库 → 复用 {@link #issueLogin} 直接返回登录态。唯一性校验放在消费验证码之前：
     * 用户名填重复时不让用户白白重拿一次验证码。
     * </p>
     *
     * <p>
     * 事务边界：账号插入在一个事务内，失败不留半条记录；验证码在 Redis 中已消费、不随事务回滚，
     * 因此写库失败后用户需要重新获取验证码，这是「验证码单次使用」的必然代价。
     * </p>
     *
     * @param request 注册请求
     * @return token、有效期与用户信息
     * @throws BusinessException 企业不存在或停用、平台租户抛 400；邮箱或用户名重复抛 409；
     *                           验证码无效抛 400；依赖不可用抛 503
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public LoginVO register(EmailRegisterRequest request) {
        Tenant tenant = tenantResolver.requireActiveByCodeForEmailAuth(request.getTenantCode());
        TenantContext.set(tenant.getId(), tenant.getType(), tenant.getCode());
        try {
            if (TenantResolver.TYPE_PLATFORM.equals(tenant.getType())) {
                log.warn("邮箱注册被拒绝：平台租户不支持注册, tenantCode={}", tenant.getCode());
                throw new BusinessException(400, "平台租户不支持注册");
            }

            String email = request.getEmail().trim().toLowerCase(Locale.ROOT);
            String username = request.getUsername().trim();

            if (sysUserMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getEmail, email))) {
                log.warn("邮箱注册失败：邮箱已被注册, tenantCode={}, email={}", tenant.getCode(), email);
                throw new BusinessException(409, "邮箱已被注册");
            }
            if (sysUserMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getUsername, username))) {
                log.warn("邮箱注册失败：用户名已存在, tenantCode={}, username={}", tenant.getCode(), username);
                throw new BusinessException(409, "用户名已存在");
            }

            int verifyResult;
            try {
                verifyResult = emailCodeStore.tryConsume(
                        EmailCodeScene.REGISTER, tenant.getId(), email, request.getCode());
            } catch (DataAccessException e) {
                log.error("邮箱注册失败：Redis 不可用, tenantCode={}, email={}", tenant.getCode(), email, e);
                throw new BusinessException(503, "服务暂时不可用，请稍后重试");
            }
            if (verifyResult != EmailCodeStore.RESULT_OK) {
                log.warn("邮箱注册失败：验证码无效, tenantCode={}, email={}, result={}",
                        tenant.getCode(), email, verifyResult);
                throw new BusinessException(400, "验证码无效或已过期");
            }

            SysUser user = new SysUser();
            // 租户只取服务端解析结果；角色固定报修人、团队/客户为空，接口不接收这三项
            user.setTenantId(tenant.getId());
            user.setUsername(username);
            user.setPasswordHash(passwordEncoder.encode(request.getPassword()));
            user.setDisplayName(request.getDisplayName().trim());
            user.setRole(Role.REPORTER.name());
            user.setEmail(email);
            user.setStatus(STATUS_ENABLED);
            try {
                sysUserMapper.insert(user);
            } catch (DuplicateKeyException e) {
                // 并发注册时先查后写会同时通过，最终由唯一索引兜底；回查一次决定提示哪一项重复
                boolean emailTaken = sysUserMapper.exists(Wrappers.<SysUser>lambdaQuery().eq(SysUser::getEmail, email));
                log.warn("邮箱注册失败：唯一键冲突, tenantCode={}, email={}, username={}",
                        tenant.getCode(), email, username);
                throw new BusinessException(409, emailTaken ? "邮箱已被注册" : "用户名已存在");
            }

            LoginVO loginVO = issueLogin(user, tenant);
            log.info("邮箱注册成功, tenantCode={}, userId={}, username={}",
                    tenant.getCode(), user.getId(), username);
            return loginVO;
        } finally {
            TenantContext.clear();
        }
    }

    /**
     * 校验账号角色与租户类型一致。
     *
     * <p>
     * 平台租户只允许 {@code PLATFORM_ADMIN}，普通租户不允许该角色。两者都是服务端数据，
     * 出现不一致说明数据被绕过接口直接改过；统一按登录凭证错误处理，不向调用方暴露内部状态。
     * </p>
     *
     * @param user   用户实体
     * @param tenant 已校验为启用中的租户
     * @throws BusinessException 角色与租户类型不匹配时抛出 401
     */
    private void assertRoleMatchesTenant(SysUser user, Tenant tenant) {
        boolean isPlatformRole = ROLE_PLATFORM_ADMIN.equals(user.getRole());
        boolean isPlatformTenant = TenantResolver.TYPE_PLATFORM.equals(tenant.getType());
        if (isPlatformRole != isPlatformTenant) {
            log.warn("登录被拒绝：账号角色与租户类型不匹配, tenantCode={}, userId={}, role={}, tenantType={}",
                    tenant.getCode(), user.getId(), user.getRole(), tenant.getType());
            throw new BusinessException(401, "企业编码或账号密码错误");
        }
    }

    /**
     * 登出，解绑有效登录指纹并把 token 加入黑名单，TTL 为 token 剩余有效期。
     *
     * <p>
     * 先解绑再拉黑：解绑成功后即使黑名单写入失败，token 也会因指纹不存在而失效；
     * 解绑只删除与当前 token 匹配的指纹，不会误删同账号刚登录的新登录态。
     * </p>
     *
     * @param token 当前请求携带的 JWT
     * @throws BusinessException Redis 不可用时抛 503，前端可重试登出
     */
    @Override
    public void logout(String token) {
        Long userId = UserContext.getUserId();
        try {
            activeLoginStore.unbind(userId, token);
            tokenBlackList.addBlackList(token);
        } catch (DataAccessException e) {
            log.error("登出失败：Redis 不可用, userId={}", userId, e);
            throw new BusinessException(503, "服务暂时不可用，请稍后重试");
        }
        log.info("用户登出, userId={}", userId);
    }

    /**
     * 查询当前登录用户。
     *
     * @return 最新用户信息
     * @throws BusinessException 未登录抛 401；账号已被删除抛 401
     */
    @Override
    public UserVO currentUser() {
        Long userId = UserContext.getUserId();
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null) {
            log.warn("当前用户查询失败：账号已被删除, userId={}", userId);
            throw new BusinessException(401, "登录已失效，请重新登录");
        }
        return toUserVO(user);
    }

    /**
     * 修改当前登录用户的密码。
     *
     * <p>
     * 只认 {@code UserContext} 里的用户 ID，请求体不接收 userId：
     * 否则任何登录用户都能改别人的密码。旧密码校验放在写库前，
     * 失败时不产生任何 UPDATE，也不重置登录失败计数——那是登录链路的职责。
     * </p>
     *
     * @param request 改密入参，原密码与新密码均必填
     * @throws BusinessException 未登录或账号已删除抛 401；原密码不正确、新旧密码相同抛 400
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public void changePassword(ChangePasswordRequest request) {
        Long userId = UserContext.getRequired().id();
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null) {
            log.warn("修改密码失败：账号已被删除, userId={}", userId);
            throw new BusinessException(401, "登录已失效，请重新登录");
        }
        if (!passwordEncoder.matches(request.getOldPassword(), user.getPasswordHash())) {
            log.warn("修改密码失败：原密码不正确, userId={}", userId);
            throw new BusinessException(400, "原密码不正确");
        }
        if (request.getOldPassword().equals(request.getNewPassword())) {
            log.warn("修改密码失败：新旧密码相同, userId={}", userId);
            throw new BusinessException(400, "新密码不能与原密码相同");
        }

        user.setPasswordHash(passwordEncoder.encode(request.getNewPassword()));
        sysUserMapper.updateById(user);
        // 只记用户与结果，不记任何密码内容（明文或哈希）
        log.info("修改密码成功, userId={}", userId);
    }

    /**
     * 记录一次登录失败，Redis 不可用时只告警不阻断。
     *
     * <p>
     * 记账不是登录的必要条件：若让 Redis 异常向上冒泡，用户明明只是输错密码却会收到
     * 500「服务端错误」，既误导用户也让排查时的日志与事实不符。
     * 因此安全判定 {@code checkUserLocked} 采取 fail-closed（503 拒绝），
     * 记账则采取 fail-open（放行 + 告警）。
     * </p>
     *
     * @param username 登录名，允许是不存在的账号
     * @param clientIp 客户端 IP
     */
    private void recordFailureQuietly(String username, String clientIp) {
        try {
            loginRateLimiter.recordFailure(username, clientIp);
        } catch (DataAccessException e) {
            log.warn("记录登录失败次数失败，降级放行, username={}, ip={}", username, clientIp, e);
        }
    }

    /**
     * 实体转视图对象，并回填团队名与客户名。
     *
     * <p>
     * 团队与客户互斥，最多只有一次关联查询：内部账号查团队，客户联系人查客户。
     * 关联记录被删时名称给 null，不让「客户档案被清理」把整次登录变成 500。
     * </p>
     *
     * @param user 用户实体
     * @return 不含密码字段的用户视图
     */
    private UserVO toUserVO(SysUser user) {
        String teamName = null;
        if (user.getTeamId() != null) {
            Team team = teamMapper.selectById(user.getTeamId());
            teamName = team == null ? null : team.getName();
        }
        String customerName = null;
        if (user.getCustomerId() != null) {
            Customer customer = customerMapper.selectById(user.getCustomerId());
            customerName = customer == null ? null : customer.getName();
        }
        return UserVO.builder()
                .id(user.getId())
                .tenantId(TenantContext.get())
                .tenantCode(TenantContext.getCode())
                .username(user.getUsername())
                .displayName(user.getDisplayName())
                .role(user.getRole())
                .teamId(user.getTeamId())
                .teamName(teamName)
                .customerId(user.getCustomerId())
                .customerName(customerName)
                .phone(user.getPhone())
                .email(user.getEmail())
                .status(user.getStatus())
                .build();
    }
}
