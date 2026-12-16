package com.servicedesk.security;

import java.util.Arrays;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.env.Environment;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.EmailCodeScene;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 邮箱验证码投递器，生产走真实 SMTP，开发/测试可用固定验证码开关跳过发信。
 *
 * <p>
 * 属于鉴权基础设施层。本类只负责「把验证码送到邮箱」，不生成、不存储、不校验验证码；
 * 固定码开关只影响投递，验证码仍由业务层写入缓存，因此冷却、场景隔离、
 * 次数限制与错误作废在生产与开发环境行为一致。
 * </p>
 *
 * <p>
 * 邮件通道依赖 {@code spring.mail.host}：未配置时自动装配不产生 {@link JavaMailSender}，
 * 此时真实发送返回 503，应用仍可正常启动，不会因缺少邮件服务器拖垮其他接口。
 * </p>
 *
 * <p>
 * 安全约定：验证码只出现在邮件正文，日志与响应都不得出现；发送失败只记录邮箱与场景，
 * 不记录验证码与邮件正文。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailCodeSender {

  /** 邮件主题，固定文案，不含收件人任何信息。 */
  private static final String SUBJECT = "【智维工单】邮箱验证码";

  /** 验证码配置，提供固定码开关、固定码与有效期。 */
  private final EmailCodeProperties emailCodeProperties;

  /** 邮件发送器；未配置 spring.mail.host 时取不到实例。 */
  private final ObjectProvider<JavaMailSender> mailSenderProvider;

  /** 环境信息，用于读取激活 profile 与发件人地址。 */
  private final Environment environment;

  /**
   * 启动期校验：生产环境禁止开启固定验证码。
   *
   * <p>
   * 放在启动期而不是每次发送时判断：一旦误把开发配置带上线，应该在启动阶段就失败，
   * 而不是等到用户点「获取验证码」才发现所有人都能用 123456 登录。
   * </p>
   *
   * @throws IllegalStateException 生产 profile 与固定码开关同时生效时抛出，阻止应用启动
   */
  @PostConstruct
  void assertFixedCodeDisabledInProd() {
    boolean prodProfile = Arrays.asList(environment.getActiveProfiles()).contains("prod");
    if (prodProfile && emailCodeProperties.devFixedEnabled()) {
      throw new IllegalStateException("生产环境禁止开启邮箱验证码固定码开关 app.email-code.dev-fixed-enabled");
    }
  }

  /**
   * 投递一封验证码邮件。
   *
   * @param email 收件邮箱（已归一化为小写）
   * @param code  6 位数字验证码，只写入正文，不写日志
   * @param scene 使用场景，决定邮件文案
   * @throws BusinessException 邮件通道不可用或发送失败时抛 503，调用方需释放发送冷却
   */
  public void send(String email, String code, EmailCodeScene scene) {
    if (emailCodeProperties.devFixedEnabled()) {
      // 不打印验证码本身，只说明走的是固定码通道
      log.debug("开发固定验证码已开启，跳过真实发信, email={}, scene={}", email, scene);
      return;
    }

    JavaMailSender mailSender = mailSenderProvider.getIfAvailable();
    if (mailSender == null) {
      log.error("邮箱验证码发送失败：未配置邮件服务器, email={}, scene={}", email, scene);
      throw new BusinessException(503, "服务暂时不可用，请稍后重试");
    }

    SimpleMailMessage message = new SimpleMailMessage();
    String from = environment.getProperty("spring.mail.username", "");
    if (!from.isBlank()) {
      message.setFrom(from);
    }
    message.setTo(email);
    message.setSubject(SUBJECT);
    message.setText(buildText(scene, code));

    try {
      mailSender.send(message);
    } catch (MailException e) {
      log.error("邮箱验证码发送失败, email={}, scene={}, 原因={}", email, scene, e.getMessage());
      throw new BusinessException(503, "服务暂时不可用，请稍后重试");
    }
    log.info("邮箱验证码已发送, email={}, scene={}", email, scene);
  }

  /**
   * 拼接邮件正文。
   *
   * @param scene 使用场景
   * @param code  6 位数字验证码
   * @return 纯文本正文
   */
  private String buildText(EmailCodeScene scene, String code) {
    String action = scene == EmailCodeScene.REGISTER ? "注册智维工单账号" : "登录智维工单";
    int minutes = Math.max(1, emailCodeProperties.expireSeconds() / 60);
    return "您正在" + action + "，验证码：" + code + "，"
        + minutes + " 分钟内有效且仅可使用一次。\n"
        + "如非本人操作，请忽略本邮件，并注意不要将验证码转发给他人。";
  }
}
