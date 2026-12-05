package com.servicedesk.vo;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 知识文章视图对象，对应接口文档附录 A.13。
 *
 * <p>
 * 属于接口出参层，字段与 A.13 一一对应。列表接口不返回正文：{@code content}
 * 标了 NON_NULL，列表装配时不赋值即可从 JSON 中消失，详情接口赋值后正常输出，
 * 这样前端只需要一套类型。{@code errorMessage} 不能忽略 null，接口样例要求显式输出。
 * </p>
 */
@Getter
@Builder
public class KbArticleVO {

  /** 文章 ID。 */
  private final Long id;

  /** 标题。 */
  private final String title;

  /** 分类，可空。 */
  private final String category;

  /** 正文；列表接口不返回，值为 null 时序列化阶段被忽略。 */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private final String content;

  /** 来源说明，可空。 */
  private final String source;

  /** 原始文件 COS 地址，手工文章为 null。 */
  private final String fileUrl;

  /** 索引状态，取值见 {@code KbArticleStatus}。 */
  private final String status;

  /** 失败原因，非 FAILED 时为 null。 */
  private final String errorMessage;

  /** 分块数。 */
  private final Integer chunkCount;

  /** 内容版本，正文/分类变更后加一，不是乐观锁版本号。 */
  private final Integer version;

  /** 创建时间，序列化为 ISO 8601。 */
  private final LocalDateTime createdAt;

  /** 更新时间，序列化为 ISO 8601。 */
  private final LocalDateTime updatedAt;
}
