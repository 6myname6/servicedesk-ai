package com.servicedesk.entity.kb;

import java.time.LocalDateTime;

import lombok.Data;

/**
 * 知识分块检索投影（只读）。
 *
 * <p>
 * 与知识分块写入对象分开：{@link #score} 是检索现场算出的分数，不是持久化字段。
 * 放进写入对象会让写库路径带上一列无意义数据，也会误导后来者以为它能持久化。
 * </p>
 *
 * <p>
 * 字段由 {@code QdrantKbStore} 的两路召回回填：向量召回给余弦相似度，
 * 关键词召回给 BM25 分数；RRF 融合只使用名次，对外展示仍取本对象的原始分数。
 * </p>
 */
@Data
public class KbChunkHit {

    /** 分块 ID（Qdrant point UUID 字符串），作为引用定位依据（Citation.chunkId） */
    private String id;

    /** 文章 ID，跨库逻辑外键，回 MySQL 补标题时使用 */
    private Long articleId;

    /** 块序号，从 1 起 */
    private Integer chunkNo;

    /** 章节标题，可空 */
    private String heading;

    /** 块正文，首行是「文章标题 > 章节标题」前缀，对外做片段时要先剥掉 */
    private String content;

    /** 相似度：向量路为余弦相似度，关键词路为 BM25 分数 */
    private Double score;

    /** 创建时间，仅排障使用，不对外暴露 */
    private LocalDateTime createdAt;
}
