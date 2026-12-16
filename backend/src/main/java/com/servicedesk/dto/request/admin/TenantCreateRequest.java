package com.servicedesk.dto.request.admin;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 开通租户的入参，对应接口文档 10.2 与契约 C2。
 *
 * <p>
 * 属于接口入参层，只做格式校验；企业编码是否重复、是否为平台保留编码
 * 由 Service 判断并返回 409。
 * </p>
 */
@Data
public class TenantCreateRequest {

    /**
     * 企业编码，可空。
     *
     * <p>
     * 平台页面不再让用户填写：不传时由服务端按企业名称生成并保证唯一，
     * 创建后不可修改。保留该字段是为了运维脚本 / 内部工具需要指定固定编码的场景；
     * 一旦传入，仍按格式校验并检查唯一性。
     * </p>
     */
    @Pattern(regexp = "^[a-z0-9-]{3,32}$", message = "企业编码只能是小写字母、数字或短横线，长度 3-32 位")
    private String code;

    /** 企业名称，不超过 64 位。 */
    @NotBlank(message = "企业名称不能为空")
    @Size(max = 64, message = "企业名称不能超过 64 位")
    private String name;

    /** 联系人，可为空，不超过 32 位。 */
    @Size(max = 32, message = "联系人不能超过 32 位")
    private String contactName;

    /** 联系邮箱，可为空，填写时校验格式。 */
    @Email(message = "联系邮箱格式不正确")
    @Size(max = 64, message = "联系邮箱不能超过 64 位")
    private String contactEmail;

    /** 备注，可为空，不超过 255 位。 */
    @Size(max = 255, message = "备注不能超过 255 位")
    private String remark;

    /** 首个管理员登录名，3-32 位。 */
    @NotBlank(message = "管理员登录名不能为空")
    @Size(min = 3, max = 32, message = "管理员登录名长度需在 3-32 位")
    private String adminUsername;

    /**
     * 首个管理员初始密码，8-32 位且必须同时包含字母与数字。
     *
     * <p>明文只在本次请求内出现，落库前 BCrypt 编码，禁止写入日志。</p>
     */
    @NotBlank(message = "管理员密码不能为空")
    @Pattern(regexp = "^(?=.*[A-Za-z])(?=.*\\d).{8,32}$", message = "管理员密码需为 8-32 位且同时包含字母与数字")
    private String adminPassword;

    /** 首个管理员姓名，不超过 32 位。 */
    @NotBlank(message = "管理员姓名不能为空")
    @Size(max = 32, message = "管理员姓名不能超过 32 位")
    private String adminDisplayName;
}
