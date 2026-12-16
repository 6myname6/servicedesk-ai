package com.servicedesk.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 邮箱验证码配置项，对应 {@code application.yml} 中的 {@code app.email-code} 前缀。
 *
 * <p>
 * 属于鉴权基础设施层的配置。通过启动类的 {@code @ConfigurationPropertiesScan} 注册，无需额外注解；
 * 有效期、冷却与频控阈值全部外部化，便于按运营需要调整而不改代码。
 * </p>
 *
 * @param expireSeconds     验证码有效期（秒），默认与接口文档 1.4 的 300 一致
 * @param cooldownSeconds   同一邮箱再次发送的冷却时间（秒）
 * @param hourlyLimit       同一租户内同一邮箱每小时最多发送次数
 * @param dailyLimit        同一租户内同一邮箱每天最多发送次数
 * @param maxVerifyAttempts 同一验证码允许的最大错误次数，达到即作废
 * @param devFixedEnabled   是否开启开发/测试固定验证码；开启后不真实发信，生产必须为 false
 * @param devFixedCode      固定验证码，仅在 {@code devFixedEnabled=true} 时使用，禁止进日志与响应
 */
@ConfigurationProperties(prefix = "app.email-code")
public record EmailCodeProperties(
        int expireSeconds,
        int cooldownSeconds,
        int hourlyLimit,
        int dailyLimit,
        int maxVerifyAttempts,
        boolean devFixedEnabled,
        String devFixedCode) {
}
