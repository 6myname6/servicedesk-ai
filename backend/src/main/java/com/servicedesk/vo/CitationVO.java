package com.servicedesk.vo;

import lombok.Builder;
import lombok.Data;

/**
 * 知识引用（接口文档附录 A.14）。
 *
 * <p>
 * 属于响应对象，只由检索结果生成，不解析模型输出——模型在正文里写出的编号
 * 不会凭空多出一条引用。
 * </p>
 */
@Data
@Builder
public class CitationVO {

    /** 文章 ID，前端据此跳转到文章详情 */
    private Long articleId;

    /** 文章标题，跨库从 {@code kb_article} 补全 */
    private String title;

    /** 分块 ID（Qdrant point UUID 字符串），用于定位到具体章节 */
    private String chunkId;

    /** 章节标题，可空；为 null 时前端只展示文章标题 */
    private String heading;

    /** 片段，已剥掉块首的标题前缀，最长 120 字 */
    private String snippet;

    /** 相似度 0-1，保留四位小数；取原始相似度而非 RRF 分数 */
    private Double score;
}
