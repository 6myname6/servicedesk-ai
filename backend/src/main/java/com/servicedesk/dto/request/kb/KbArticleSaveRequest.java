package com.servicedesk.dto.request.kb;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 知识文章新增/修改入参，对应接口文档 6.2 与 6.4。
 *
 * <p>
 * 属于接口入参层。两个接口字段完全一致，因此共用一份 DTO，避免两处重复校验注解；
 * 正文不设长度上限（库中为 LONGTEXT），只校验必填。
 * </p>
 */
@Data
public class KbArticleSaveRequest {

  /** 标题，必填，长度不超过 255。 */
  @NotBlank(message = "标题不能为空")
  @Size(max = 255, message = "标题不能超过 255 个字符")
  private String title;

  /** 分类，可空，长度不超过 32；空串由 Service 转成 null 后落库。 */
  @Size(max = 32, message = "分类不能超过 32 个字符")
  private String category;

  /** 正文，必填，Markdown 或纯文本。 */
  @NotBlank(message = "正文不能为空")
  private String content;

  /** 来源说明，可空，长度不超过 255。 */
  @Size(max = 255, message = "来源不能超过 255 个字符")
  private String source;
}
