package com.servicedesk.entity.kb;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;

import lombok.Data;

import java.time.LocalDateTime;

/**
 * 知识文章实体，对应表 {@code kb_article}。
 *
 * <p>
 * 属于持久化层。字段与 {@code docs/数据库设计.md} 4.9 一一对应，下划线转驼峰由
 * MyBatis-Plus 完成；向量分块 {@code kb_chunk} 不在本表，它落在 PostgreSQL。
 * </p>
 *
 * <p>
 * 手工文章与上传文档的差异只体现在 {@link #fileUrl}：上传文档保留 COS 原文件地址，
 * 手工文章为 {@code null}。上传接口先插入 {@code status=PARSING}、{@link #content} 为空串的记录，
 * 解析完成后由异步任务回填正文与状态，因此 {@code content} 在数据库层是 NOT NULL。
 * </p>
 *
 * <p>
 * {@link #version} 是内容版本（正文每改一次加一），<b>不是乐观锁版本号</b>，
 * 不要加 {@code @Version}，否则 MyBatis-Plus 会拼出错误的条件更新。
 * </p>
 */
@Data
@TableName("kb_article")
public class KbArticle {

  /** 主键，数据库自增。 */
  @TableId(type = IdType.AUTO)
  private Long id;

  /** 所属租户 ID，逻辑外键 tenant.id；由租户拦截器自动注入，客户端不可写入。 */
  private Long tenantId;

  /** 标题，必填，长度不超过 255。 */
  private String title;

  /** 分类，可空，复用 6 类故障分类（HARDWARE/SOFTWARE/...）。 */
  private String category;

  /** 正文，必填；上传文档在解析完成前为空串，解析后写入 Markdown 或纯文本。 */
  private String content;

  /** 来源说明，可空：手册 / 历史工单 / 自写。 */
  private String source;

  /** 原始文件 COS 地址，可空；手工文章为 null，上传文档保留原文件地址。 */
  private String fileUrl;

  /** 索引状态：PENDING / PARSING / INDEXING / READY / FAILED，默认 PENDING。 */
  private String status;

  /** 失败原因，可空；仅 FAILED 时有值，重建成功后清空。 */
  private String errorMessage;

  /** 分块数，默认 0；索引完成后回写，用于页面展示。 */
  private Integer chunkCount;

  /** 内容版本，默认 1；正文或分类变更后加一，不代表乐观锁。 */
  private Integer version;

  /** 创建时间，数据库默认值填充。 */
  private LocalDateTime createdAt;

  /** 更新时间，数据库 ON UPDATE 维护。 */
  private LocalDateTime updatedAt;
}
