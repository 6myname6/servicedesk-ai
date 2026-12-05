package com.servicedesk.entity.enums;

import com.servicedesk.common.exception.BusinessException;

import java.util.Locale;

/**
 * 知识文章索引状态（5 个），枚举名即 {@code kb_article.status} 的存储值。
 *
 * <p>
 * 属于枚举字典层。取值与开发文档 12.1、数据库设计 4.9 保持一致；状态机为
 * {@code PENDING → PARSING → INDEXING → READY}，任一阶段失败进入 {@code FAILED}，
 * {@code READY} 重建索引时回到 {@code INDEXING}。业务代码禁止用字符串字面量代替本枚举。
 * </p>
 *
 * <p>
 * CRUD 只负责把状态置回起点：手工新建、正文或分类变更后统一为 {@link #PENDING}；
 * 其余流转由索引流程（K-02）驱动。
 * </p>
 */
public enum KbArticleStatus {

    /** 待解析：手工新建或正文/分类变更后的初始状态，尚未进入索引流程。 */
    PENDING,
    /** 解析中：文档类文章正在抽取正文，此阶段正文可能为空。 */
    PARSING,
    /** 索引中：分块与向量正在写入，重复触发重建应返回 409。 */
    INDEXING,
    /** 已就绪：可被检索命中。 */
    READY,
    /** 失败：保留 error_message 说明原因，编辑或重建后可再次进入流程。 */
    FAILED;

    /**
     * 严格解析列表筛选传入的状态值。
     *
     * <p>
     * 只做归一化（trim + 转大写），不静默回退：非法值直接 400，
     * 避免前端以为筛选生效、实际却拿到全量数据。
     * </p>
     *
     * @param raw 请求参数，可为 null 或空白
     * @return 对应的状态枚举
     * @throws BusinessException 为空或不在字典内时抛出 400
     */
    public static KbArticleStatus from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BusinessException(400, "知识库文章状态不能为空");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (KbArticleStatus status : values()) {
            if (status.name().equals(normalized)) {
                return status;
            }
        }
        throw new BusinessException(400, "知识库文章状态不合法: " + normalized);
    }
}
