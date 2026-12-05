package com.servicedesk.service.ai.impl;

import java.util.Locale;

import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.service.support.KbDocumentTextExtractor;
import com.servicedesk.storage.FileStorageService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识库索引服务实现（K-02a 解析段）。
 *
 * <p>
 * 属于业务实现层，由 {@code kbIndexExecutor} 线程调用，因此有三条硬约束：
 * </p>
 *
 * <ul>
 * <li>入口自己吞掉所有异常并转成 {@code FAILED}，异常外抛会让状态永久停在 PARSING；</li>
 * <li>所有状态写入都带 {@code status = 期望值} 条件，受影响行数为 0 表示任务过期，直接放弃；</li>
 * <li>不读取 {@code UserContext}：ThreadLocal 不跨线程，异步任务里没有登录人。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KbIndexServiceImpl implements KbIndexService {

    /** error_message 列宽 1024，截断留余量，避免多字节字符写入报错。 */
    private static final int ERROR_MESSAGE_MAX_LENGTH = 512;

    /** 文章 Mapper，只操作 MySQL 的 kb_article。 */
    private final KbArticleMapper kbArticleMapper;

    /** 对象存储，用于取回上传的原始文档。 */
    private final FileStorageService fileStorageService;

    /** 文档正文抽取器。 */
    private final KbDocumentTextExtractor textExtractor;

    /**
     * 上传文档的异步入口：解析原文件正文后推进到 INDEXING。
     *
     * <p>
     * 本方法不向调用线程抛异常。业务异常的消息可直接展示给用户，原样落库；
     * 未知异常只写日志，对外用固定话术，避免把 Tika 或存储的细节暴露给用户。
     * </p>
     *
     * @param articleId 文章 ID
     */
    @Override
    public void parseAndIndex(Long articleId) {
        try {
            parseAndMarkIndexing(articleId);
        } catch (BusinessException e) {
            markFailed(articleId, e.getMessage());
        } catch (RuntimeException e) {
            // NPE 等异常的 getMessage() 可能为 null，直接落库会让 FAILED 没有可读原因
            log.error("知识库文档解析异常，articleId={}", articleId, e);
            markFailed(articleId, "文档解析异常，请稍后重建索引");
        }
    }

    /**
     * 重建入口：对已有正文做分块与向量写入，成功后置 READY。
     *
     * <p>
     * 重建复用库里已有的正文，不重新下载解析原文件；S4 接入前保留空实现。
     * </p>
     *
     * @param id 文章 ID
     */
    @Override
    public void index(Long id) {
        throw new UnsupportedOperationException("S4 未接入：分块与向量写入尚未实现");
    }

    /**
     * 把 PARSING 的文章置为 FAILED 并记录原因。
     *
     * <p>
     * 同样带状态条件：补偿任务重投的旧任务晚到时，不能把已经 READY 的文章打回失败。
     * </p>
     *
     * @param articleId 文章 ID
     * @param reason    面向用户的中文原因，超长会被截断
     */
    private void markFailed(Long articleId, String reason) {
        int affected = kbArticleMapper.update(null, new LambdaUpdateWrapper<KbArticle>()
                .eq(KbArticle::getId, articleId)
                .eq(KbArticle::getStatus, KbArticleStatus.PARSING.name())
                .set(KbArticle::getStatus, KbArticleStatus.FAILED.name())
                .set(KbArticle::getErrorMessage, truncate(reason)));
        log.warn("知识文档解析失败，articleId={}，reason={}，affected={}", articleId, reason, affected);
    }

    /**
     * 截断失败原因，避免超出 error_message 列宽导致更新失败。
     *
     * @param reason 原始原因
     * @return 不超过 512 字符的原因
     */
    private String truncate(String reason) {
        if (reason == null || reason.length() <= ERROR_MESSAGE_MAX_LENGTH) {
            return reason;
        }
        return reason.substring(0, ERROR_MESSAGE_MAX_LENGTH);
    }

    /**
     * 解析正文并推进到 INDEXING。
     *
     * <p>
     * 最终写入用条件更新而不是先查后写：查与写之间用户可能删除或重建，
     * 只有把状态条件写进 WHERE 才能保证不覆盖别人的结果。
     * </p>
     *
     * @param articleId 文章 ID
     */
    private void parseAndMarkIndexing(Long articleId) {
        KbArticle article = kbArticleMapper.selectById(articleId);
        if (article == null) {
            log.warn("解析任务跳过：文章已删除，articleId={}", articleId);
            return;
        }
        if (!KbArticleStatus.PARSING.name().equals(article.getStatus())) {
            log.info("解析任务跳过：状态已变化，articleId={},status={}", articleId, article.getStatus());
            return;
        }
        String fileUrl = article.getFileUrl();
        if (fileUrl == null || fileUrl.isBlank()) {
            throw new BusinessException(400, "缺少原始文件，请重新上传");
        }
        byte[] bytes = fileStorageService.downloadByUrl(fileUrl);
        String text = textExtractor.extract(extensionOf(fileUrl), bytes);
        if (text == null || text.isBlank()) {
            throw new BusinessException(400, "文档没有可提取的文本，扫描件请先做OCR");
        }
        int affected = kbArticleMapper.update(null, new LambdaUpdateWrapper<KbArticle>()
                .eq(KbArticle::getId, articleId)
                .eq(KbArticle::getStatus, KbArticleStatus.PARSING.name())
                .set(KbArticle::getStatus, KbArticleStatus.INDEXING.name())
                .set(KbArticle::getContent, text)
                .set(KbArticle::getErrorMessage, null));
        if (affected == 0) {
            log.warn("解析结果被丢弃：状态已变化，articleId={}", articleId);
            return;
        }
        log.info("知识文档解析完成，articleId={},chars={}", articleId, text.length());
    }

    /**
     * 从文件 URL 取小写扩展名。
     *
     * @param fileUrl 原始文件地址
     * @return 小写扩展名；取不到返回空串，由抽取器按不支持类型处理
     */
    private String extensionOf(String fileUrl) {
        int dot = fileUrl.lastIndexOf('.');
        if (dot < 0 || dot == fileUrl.length() - 1) {
            return "";
        }
        return fileUrl.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

}
