package com.servicedesk.dto.request.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 发送邮箱验证码请求，对应 {@code POST /api/auth/email/code}。
 *
 * <p>
 * 属于接口入参层，只做格式校验；企业是否存在、租户是否停用、邮箱是否已注册、
 * 频控是否超限统一由 Service 判断。
 * </p>
 */
@Data
public class SendEmailCodeRequest {

  /** 企业编码，3-32 位，只允许小写字母、数字与短横线。 */
  @NotBlank(message = "企业编码不能为空")
  @Size(min = 3, max = 32, message = "企业编码长度需在 3-32 位")
  @Pattern(regexp = "^[a-z0-9-]+$", message = "企业编码只能包含小写字母、数字与短横线")
  private String tenantCode;

  /** 接收验证码的邮箱，最长 64 位。 */
  @NotBlank(message = "邮箱不能为空")
  @Size(max = 64, message = "邮箱长度不能超过 64 位")
  @Email(message = "邮箱格式不正确")
  private String email;

  /** 使用场景：REGISTER 注册 / LOGIN 登录，取值校验在 Service 内完成。 */
  @NotBlank(message = "验证码场景不能为空")
  private String scene;
}
