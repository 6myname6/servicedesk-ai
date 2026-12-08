package com.servicedesk.entity.kb;

import java.time.LocalDateTime;

import lombok.Data;

/**
 * 知识分块检索投影（只读）。
 *
 * <p>
 * 与 {@link KbChunk} 分开：{@link #score} 是检索 SQL 现场算出的相似度，不是表字段。
 * 放进实体会让写库路径带上一列无意义数据，也会误导后来者以为它能持久化。
 * </p>
 *
 * <p>
 * 字段由 {@code KbChunkMapper} 的两条检索语句回填，向量召回给余弦相似度、
 * 关键词召回给 trigram 相似度，两者都是 0-1，才可共用同一套阈值口径。
 * </p>
 */
@Data
public class KbChunkHit {

    /** 分块 ID，作为引用定位依据（Citation.chunkId） */
    private Long id;

    /** 文章 ID，跨库逻辑外键，回 MySQL 补标题时使用 */
    private Long articleId;

    /** 块序号，从 1 起 */
    private Integer chunkNo;

    /** 章节标题，可空 */
    private String heading;

    /** 块正文，首行是「文章标题 > 章节标题」前缀，对外做片段时要先剥掉 */
    private String content;

    /** 相似度 0-1：向量为余弦相似度，关键词为 trigram similarity */
    private Double score;

    /** 创建时间，仅排障使用，不对外暴露 */
    private LocalDateTime createdAt;
}
