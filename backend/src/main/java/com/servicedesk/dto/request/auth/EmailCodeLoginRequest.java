package com.servicedesk.dto.request.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 邮箱验证码登录请求，对应 {@code POST /api/auth/login/email}。
 *
 * <p>
 * 属于接口入参层，只做格式校验；验证码是否正确、账号是否存在与是否停用由 Service 判断。
 * </p>
 */
@Data
public class EmailCodeLoginRequest {

  /** 企业编码，3-32 位，只允许小写字母、数字与短横线。 */
  @NotBlank(message = "企业编码不能为空")
  @Size(min = 3, max = 32, message = "企业编码长度需在 3-32 位")
  @Pattern(regexp = "^[a-z0-9-]+$", message = "企业编码只能包含小写字母、数字与短横线")
  private String tenantCode;

  /** 已注册邮箱，最长 64 位。 */
  @NotBlank(message = "邮箱不能为空")
  @Size(max = 64, message = "邮箱长度不能超过 64 位")
  @Email(message = "邮箱格式不正确")
  private String email;

  /** 6 位数字验证码，仅 LOGIN 场景签发的可用。 */
  @NotBlank(message = "验证码不能为空")
  @Pattern(regexp = "^\\d{6}$", message = "验证码为 6 位数字")
  private String code;
}
