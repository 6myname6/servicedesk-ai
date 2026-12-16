package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

/**
 * 发送邮箱验证码响应，对应接口文档 1.4.3。
 *
 * <p>
 * 属于接口出参层。只回传有效期与冷却时间供前端做倒计时，
 * 验证码本身不得出现在响应中。
 * </p>
 */
@Getter
@Builder
public class EmailCodeVO {

  /** 验证码有效期（秒），来自 app.email-code.expire-seconds。 */
  private final int expiresIn;

  /** 同一邮箱再次发送的冷却时间（秒），来自 app.email-code.cooldown-seconds。 */
  private final int cooldownSeconds;
}
