package com.servicedesk.dto.request.kb;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 知识文章列表查询条件，对应接口文档 6.1。
 *
 * <p>
 * 属于接口入参层，通过 queryString 绑定。三个筛选条件都为空即不过滤；
 * {@code status} 不在这里校验，交给 Service 用 {@code KbArticleStatus.from} 统一归一化，
 * 避免 DTO 里出现第二套枚举口径。
 * </p>
 */
@Data
public class KbArticleQueryRequest {

  /** 关键字，模糊匹配标题，可为空。 */
  private String keyword;

  /** 分类，精确匹配，可为空。 */
  private String category;

  /** 索引状态，可为空；取值 PENDING/PARSING/INDEXING/READY/FAILED。 */
  private String status;

  /** 页码，从 1 开始，默认 1。 */
  @Min(value = 1, message = "页码不能小于 1")
  private Integer page = 1;

  /** 每页条数，默认 10；上限与分页插件的 maxLimit 保持一致，超出直接 400。 */
  @Min(value = 1, message = "每页条数不能小于 1")
  @Max(value = 100, message = "每页条数不能超过 100")
  private Integer size = 10;
}
