package com.servicedesk.dto.request.conversation;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 会话列表查询条件，对应接口文档 3.8。
 *
 * <p>
 * 属于接口入参层，通过 queryString 绑定。范围不接受参数：只返回当前登录用户参与的会话，
 * 由服务端按参与方裁剪（开发文档 7.23.4）。
 * </p>
 */
@Data
public class ConversationQueryRequest {

  /** 页码，从 1 开始，默认 1。 */
  @Min(value = 1, message = "页码不能小于 1")
  private Integer page = 1;

  /** 每页条数，默认 20，最大 100；超出直接 400 而不是静默截断。 */
  @Min(value = 1, message = "每页条数不能小于 1")
  @Max(value = 100, message = "每页条数不能超过 100")
  private Integer size = 20;
}
