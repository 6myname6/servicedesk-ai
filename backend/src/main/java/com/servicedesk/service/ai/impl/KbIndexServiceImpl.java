package com.servicedesk.service.ai.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.stereotype.Service;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.entity.kb.KbChunk;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.pg.mapper.KbChunkMapper;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.service.support.KbChunker;
import com.servicedesk.service.support.KbChunker.Draft;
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
    private final AiProperties aiProperties;
    private final AiGateway aiGateway;
    private final KbChunkMapper kbChunkMapper;
    private final KbChunker kbChunker;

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
            markFailed(articleId, KbArticleStatus.PARSING, e.getMessage());
            return;
        } catch (RuntimeException e) {
            // NPE 等异常的 getMessage() 可能为 null，直接落库会让 FAILED 没有可读原因
            log.error("知识库文档解析异常，articleId={}", articleId, e);
            markFailed(articleId, KbArticleStatus.PARSING, "文档解析异常，请稍后重建索引");
            return;
        }
        // 解析已把状态推到 INDEXING，同线程接着跑索引：一次上传一个任务，不二次投递就不会丢任务
        index(articleId);
    }

    /**
     * 重建入口：对已有正文做分块与向量写入，成功后置 READY。
     *
     * <p>
     * 重建复用库里已有的正文，不重新下载解析原文件。与解析入口一样不向线程池抛异常，
     * 失败按 {@code INDEXING} 条件回写 FAILED，不会覆盖解析阶段的失败原因。
     * </p>
     *
     * @param id 文章 ID
     */
    @Override
    public void index(Long id) {
        try {
            indexChunks(id);
        } catch (BusinessException e) {
            markFailed(id, KbArticleStatus.INDEXING, e.getMessage());
        } catch (RuntimeException e) {
            log.error("知识库索引构建异常，articleId={}", id, e);
            markFailed(id, KbArticleStatus.INDEXING, "索引构建异常，请稍后重建");
        }
    }

    /**
     * 分块、向量化并落库。
     *
     * <p>
     * 顺序不能换：Embedding 是最慢且最容易失败的一步，放在删旧块之前，
     * 失败时旧块仍在，检索侧最多命中旧内容，不会出现「文章 READY 但零分块」。
     * </p>
     *
     * @param articleId 文章 ID
     */
    private void indexChunks(Long articleId) {
        KbArticle article = kbArticleMapper.selectById(articleId);
        if (article == null) {
            log.warn("索引任务跳过：文章已删除，articleId={}", articleId);
            return;
        }
        if (!KbArticleStatus.INDEXING.name().equals(article.getStatus())) {
            log.info("索引任务跳过：状态已变化，articleId={}，status={}", articleId, article.getStatus());
            return;
        }
        String content = article.getContent();
        if (content == null || content.isBlank()) {
            throw new BusinessException(400, "正文为空，请补充内容后重建索引");
        }
        List<Draft> drafts = kbChunker.split(article.getTitle(), content);
        if (drafts.isEmpty()) {
            throw new BusinessException(400, "正文没有可索引内容，请补充内容后重建索引");
        }
        List<KbChunk> chunks = toChunks(article, drafts);
        kbChunkMapper.deleteByArticleId(articleId);
        for (List<KbChunk> batch : partition(chunks, aiProperties.embedding().batchSize())) {
            kbChunkMapper.insertBatch(batch);
        }
        int affected = kbArticleMapper.update(null, new LambdaUpdateWrapper<KbArticle>()
                .eq(KbArticle::getId, articleId)
                .eq(KbArticle::getStatus, KbArticleStatus.INDEXING.name())
                .set(KbArticle::getStatus, KbArticleStatus.READY.name())
                .set(KbArticle::getChunkCount, chunks.size())
                .set(KbArticle::getErrorMessage, null));
        if (affected == 0) {
            kbChunkMapper.deleteByArticleId(articleId);
            log.warn("索引结果被丢弃：状态已变化，articleId={}", articleId);
            return;
        }

        log.info("知识库索引完成，articleId={}，chunks={}", articleId, chunks.size());
    }

    /**
     * 分批向量化并转成待入库的分块。
     *
     * <p>
     * 所有批次复用同一个 {@link AiCallContext}：一次重建在 {@code llm_call} 里是同一 traceId，
     * 排障时能把多批调用串起来。租户归属从文章复制：分块表在 PG，不经过
     * {@code TenantLineHandler}，必须显式写入，否则租户隔离与检索过滤都无从谈起。
     * </p>
     *
     * @param article 已确认处于 INDEXING 的文章，带租户与 ID
     * @param drafts  分块草稿
     * @return 带向量的分块
     */
    private List<KbChunk> toChunks(KbArticle article, List<Draft> drafts) {
        Long articleId = article.getId();
        Long tenantId = article.getTenantId();
        AiCallContext context = AiCallContext.of(AiScene.EMBEDDING, null);
        int batchSize = aiProperties.embedding().batchSize();
        List<KbChunk> chunks = new ArrayList<>(drafts.size());
        for (List<Draft> batch : partition(drafts, batchSize)) {
            AiEmbeddingResult result = aiGateway.embed(context, batch.stream().map(Draft::content).toList());
            if (result.vectors().size() != batch.size()) {
                throw new BusinessException(503, "向量服务返回数量异常，请稍后重建索引");
            }
            for (int i = 0; i < batch.size(); i++) {
                KbChunker.Draft draft = batch.get(i);
                KbChunk chunk = new KbChunk();
                chunk.setTenantId(tenantId);
                chunk.setArticleId(articleId);
                chunk.setChunkNo(draft.chunkNo());
                chunk.setHeading(draft.heading());
                chunk.setContent(draft.content());
                chunk.setTokenCount(draft.tokenCount());
                chunk.setEmbedding(toVectorLiteral(result.vectors().get(i)));
                chunk.setIsActive(1);
                chunks.add(chunk);
            }
        }
        return chunks;
    }

    /**
     * 按固定大小切批，最后一批允许不足。
     *
     * @param source 原列表
     * @param size   批大小
     * @param <T>    元素类型
     * @return 分批结果；source 为空时返回空列表
     */
    private static <T> List<List<T>> partition(List<T> source, int size) {
        List<List<T>> batches = new ArrayList<>();
        for (int i = 0; i < source.size(); i += size) {
            batches.add(source.subList(i, Math.min(i + size, source.size())));
        }
        return batches;
    }

    /**
     * 把 float 向量转成 pgvector 文本字面量。
     *
     * <p>
     * 不做定点格式化：pgvector 的 {@code vector_in} 用 {@code strtod} 解析，
     * 直接输出 {@code Float#toString} 的 {@code 1.0E-4} 也能识别，省掉一次 BigDecimal 开销。
     * </p>
     *
     * @param vector 1024 维向量
     * @return 形如 {@code [0.1,0.2]} 的字面量
     */
    private String toVectorLiteral(float[] vector) {
        StringBuilder builder = new StringBuilder(vector.length * 12).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(vector[i]);
        }
        return builder.append(']').toString();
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
    private void markFailed(Long articleId, KbArticleStatus expectedStatus, String reason) {
        int affected = kbArticleMapper.update(null, new LambdaUpdateWrapper<KbArticle>()
                .eq(KbArticle::getId, articleId)
                .eq(KbArticle::getStatus, expectedStatus.name())
                .set(KbArticle::getStatus, KbArticleStatus.FAILED.name())
                .set(KbArticle::getErrorMessage, truncate(reason)));
        log.warn("知识文档解析失败，articleId={}，expected={},reason={}，affected={}", articleId, expectedStatus, reason,
                affected);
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
