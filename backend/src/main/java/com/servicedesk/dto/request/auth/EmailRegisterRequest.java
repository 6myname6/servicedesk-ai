package com.servicedesk.dto.request.auth;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 邮箱注册请求，对应 {@code POST /api/auth/register}。
 *
 * <p>
 * 属于接口入参层。注册的唯一入口是邮箱验证码，不接受角色、团队与客户字段：
 * 角色固定为报修人、团队为空，全部由 Service 决定，避免客户端自选权限。
 * </p>
 */
@Data
public class EmailRegisterRequest {

  /** 企业编码，3-32 位；平台租户不接受注册。 */
  @NotBlank(message = "企业编码不能为空")
  @Size(min = 3, max = 32, message = "企业编码长度需在 3-32 位")
  @Pattern(regexp = "^[a-z0-9-]+$", message = "企业编码只能包含小写字母、数字与短横线")
  private String tenantCode;

  /** 注册邮箱，租户内唯一，最长 64 位。 */
  @NotBlank(message = "邮箱不能为空")
  @Size(max = 64, message = "邮箱长度不能超过 64 位")
  @Email(message = "邮箱格式不正确")
  private String email;

  /** 6 位数字验证码，必须是 REGISTER 场景签发。 */
  @NotBlank(message = "验证码不能为空")
  @Pattern(regexp = "^\\d{6}$", message = "验证码为 6 位数字")
  private String code;

  /** 登录名，3-32 位，租户内唯一。 */
  @NotBlank(message = "用户名不能为空")
  @Size(min = 3, max = 32, message = "用户名长度需在 3-32 位")
  private String username;

  /** 密码，8-32 位，且必须同时包含字母与数字。 */
  @NotBlank(message = "密码不能为空")
  @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*\\d).{8,32}$", message = "密码需为 8-32 位且同时包含字母与数字")
  private String password;

  /** 显示名，最长 32 位。 */
  @NotBlank(message = "显示名不能为空")
  @Size(max = 32, message = "显示名长度不能超过 32 位")
  private String displayName;
}
