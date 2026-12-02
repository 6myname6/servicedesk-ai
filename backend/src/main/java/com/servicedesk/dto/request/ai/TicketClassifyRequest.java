package com.servicedesk.dto.request.ai;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * 建单分类定级入参，对应接口文档 7.1。
 *
 * <p>
 * 属于接口入参层，只做格式校验。图片是否为本系统存储、设备是否存在，
 * 由服务层与网关自行判定并按「无图 / 未选设备」降级，不在这里阻断。
 * </p>
 */
@Data
public class TicketClassifyRequest {

  /** 标题，必填，≤128，与建单接口 2.2 保持一致。 */
  @NotBlank(message = "标题不能为空")
  @Size(max = 128, message = "标题不能超过 128 位")
  private String title;

  /** 问题描述，必填，≤5000，与建单接口 2.2 保持一致。 */
  @NotBlank(message = "描述不能为空")
  @Size(max = 5000, message = "描述不能超过 5000 位")
  private String description;

  /**
   * 本系统存储的图片地址，可空，最多 5 张。
   *
   * <p>
   * 网关会逐张做 COS 域名白名单与 HEAD 预检，不可用的图片按无图处理，不影响分类结果。
   * </p>
   */
  @Size(max = 5, message = "图片最多 5 张")
  private List<@Size(max = 512, message = "图片地址不能超过 512 位") String> imageUrls;

  /** 已知设备 ID，可空；存在时以其型号为准，不存在时按未选择设备处理。 */
  private Long deviceId;
}
