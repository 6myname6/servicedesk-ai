package com.servicedesk.dto.request.conversation;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 会话消息分页查询条件，对应接口文档 3.6 与 3.9。
 *
 * <p>
 * 属于接口入参层，通过 queryString 绑定。消息按 {@code createdAt} 倒序返回，
 * 前端翻转后正序展示；能否读取由服务端按会话参与方判定（开发文档 7.23.4）。
 * </p>
 */
@Data
public class ConversationMessageQueryRequest {

  /** 页码，从 1 开始，默认 1。 */
  @Min(value = 1, message = "页码不能小于 1")
  private Integer page = 1;

  /** 每页条数，默认 20，最大 100；超出直接 400 而不是静默截断。 */
  @Min(value = 1, message = "每页条数不能小于 1")
  @Max(value = 100, message = "每页条数不能超过 100")
  private Integer size = 20;
}
