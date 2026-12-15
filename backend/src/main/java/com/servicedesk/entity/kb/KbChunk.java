package com.servicedesk.entity.kb;

import java.time.LocalDateTime;

import lombok.Data;

/**
 * 知识分块实体，对应 PostgreSQL 表 {@code kb_chunk}（pgvector）。
 *
 * <p>
 * 字段与 {@code docs/数据库设计.md} 4.10 一一对应。与 {@link KbArticle} 不同，
 * 它不在 MySQL：文章与分块分属两库，{@link #articleId} 是跨库逻辑外键，
 * 不建物理外键，删文章时由索引流程按 {@code article_id} 清理本表。
 * </p>
 *
 * <p>
 * 不加 MyBatis-Plus 的 {@code @TableName} / {@code @TableId}：本实体由独立的 PG 会话
 * （{@code com.servicedesk.pg.mapper.KbChunkMapper}）读写，不参与 BaseMapper 的单表 CRUD，
 * 加上注解只会误导后来者以为可以直接 {@code insert(entity)}。
 * </p>
 */
@Data
public class KbChunk {

    /** 主键，PG {@code BIGSERIAL} 自增。 */
    private Long id;

    /** 所属租户 ID，跨库逻辑外键 MySQL tenant.id；检索 SQL 必须显式过滤。 */
    private Long tenantId;

    /** 文章 ID，跨库逻辑外键，指向 MySQL 的 {@code kb_article.id}。 */
    private Long articleId;

    /** 块序号，从 1 起，与租户、文章共同组成唯一键 {@code uk_tenant_article_chunk}。 */
    private Integer chunkNo;

    /** 所属章节标题，可空；块正文首行已经带了「文章标题 > 章节标题」前缀。 */
    private String heading;

    /** 块正文，入库前已拼好标题前缀，是 Embedding 与关键词召回的匹配对象。 */
    private String content;

    /** 估算 token 数，只用于分块调参与排障，不参与检索计算。 */
    private Integer tokenCount;

    /**
     * 1024 维向量，以 {@code "[0.1,0.2,...]"} 文本形式传递给 PG，
     * 由 SQL 中的 {@code CAST(... AS vector)} 转换；索引建好前允许为 null。
     */
    private String embedding;

    /** 是否参与检索：1 有效 / 0 失效，默认 1。重建时先删旧块，正常不会出现 0。 */
    private Integer isActive;

    /** 创建时间，由数据库默认值 {@code CURRENT_TIMESTAMP} 填充，应用侧不写。 */
    private LocalDateTime createdAt;
}
