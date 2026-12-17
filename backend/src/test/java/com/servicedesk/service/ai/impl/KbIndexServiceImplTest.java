package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiEmbeddingResult;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.service.support.KbDocumentTextExtractor;
import com.servicedesk.service.support.QdrantKbStore;
import com.servicedesk.storage.FileStorageService;
import com.servicedesk.support.TenantTestSupport;

/**
 * 知识库索引服务的集成测试（K-02）。
 *
 * <p>
 * 属于业务层测试：启动完整上下文并走真实 MySQL，数据由用例自建并依赖 {@code @Transactional}
 * 回滚；对象存储、文档抽取器、AI 网关与 Qdrant 知识分块存储用 {@link MockitoBean} 替身，
 * 避免用例依赖真实 COS、真实模型和真实向量库。Qdrant 通路由 {@code QdrantKbStoreTest} 单独守。
 * </p>
 *
 * <p>
 * 重点守住五件事：状态条件更新（过期任务放弃）、正文与状态同一条语句写入、
 * 失败原因写入 {@code error_message}、异步任务绝不向调用线程抛异常、
 * 以及「解析 → 索引」串联后向量失败要落在 FAILED 而不是卡在 INDEXING。
 * </p>
 */
@SpringBootTest
@Transactional
class KbIndexServiceImplTest extends TenantTestSupport {

    /** 上传文档的 COS 地址，扩展名决定走哪种抽取器。 */
    private static final String FILE_URL = "https://cos.example.com/kb/202612/abc.pdf";

    /** 与 {@code kb_chunk.embedding vector(1024)} 一致，替身向量不能换维度。 */
    private static final int DIMENSIONS = 1024;

    /** 被测服务。 */
    @Autowired
    private KbIndexService kbIndexService;

    /** 文章 Mapper，用于造数与断言落库结果。 */
    @Autowired
    private KbArticleMapper kbArticleMapper;

    /** 对象存储替身。 */
    @MockitoBean
    private FileStorageService fileStorageService;

    /** 文档抽取器替身。 */
    @MockitoBean
    private KbDocumentTextExtractor textExtractor;

    /** AI 网关替身，向量成功/失败都在用例里显式给出。 */
    @MockitoBean
    private AiGateway aiGateway;

    /** Qdrant 知识分块存储替身，避免业务单测依赖真实 Qdrant。 */
    @MockitoBean
    private QdrantKbStore qdrantKbStore;

    /**
     * 每个用例前清空文章表，避免开发库种子数据影响断言。
     */
    @BeforeEach
    void setUp() {
        kbArticleMapper.delete(Wrappers.<KbArticle>lambdaQuery().isNotNull(KbArticle::getId));
    }

    /**
     * 上传文档全链路：解析写正文进 INDEXING，紧接着索引落块并回写 READY。
     */
    @Test
    @DisplayName("解析：正文入库后串联索引，最终 READY 且回写分块数")
    void shouldWriteContentThenIndexToReady() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, "", FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL)).thenReturn(new byte[] { 1, 2, 3 });
        when(textExtractor.extract(eq("pdf"), any(byte[].class))).thenReturn("空压机维护步骤");
        stubEmbeddingSuccess(1);

        kbIndexService.parseAndIndex(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("READY");
        assertThat(saved.getContent()).isEqualTo("空压机维护步骤");
        assertThat(saved.getChunkCount()).isEqualTo(1);
        assertThat(saved.getErrorMessage()).isNull();
        verify(qdrantKbStore).deleteByArticle(testTenant().getId(), article.getId());
        verify(qdrantKbStore).upsertBatch(anyList());
    }

    /**
     * 状态不是 PARSING 时不下载、不更新，重建与重复投递不会被旧任务覆盖。
     */
    @Test
    @DisplayName("解析：状态不是 PARSING 时静默跳过")
    void shouldSkipWhenStatusIsNotParsing() {
        KbArticle article = insertArticle(KbArticleStatus.READY, "既有正文", FILE_URL);

        kbIndexService.parseAndIndex(article.getId());

        verifyNoInteractions(fileStorageService);
        verifyNoInteractions(aiGateway);
        assertThat(kbArticleMapper.selectById(article.getId()).getStatus()).isEqualTo("READY");
    }

    /**
     * 文章已被删除时静默返回，不抛异常。
     */
    @Test
    @DisplayName("解析：文章不存在时静默返回")
    void shouldSkipWhenArticleMissing() {
        assertThatCode(() -> kbIndexService.parseAndIndex(999_999L)).doesNotThrowAnyException();
        verifyNoInteractions(fileStorageService);
    }

    /**
     * 对象存储返回 404 时落 FAILED，原因沿用业务异常的中文提示。
     */
    @Test
    @DisplayName("解析：原始文件缺失落 FAILED 并保留原因")
    void shouldMarkFailedWhenFileMissing() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, "", FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL))
                .thenThrow(new BusinessException(404, "原始文件已不存在，请重新上传"));

        kbIndexService.parseAndIndex(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).isEqualTo("原始文件已不存在，请重新上传");
        assertThat(saved.getContent()).isEmpty();
    }

    /**
     * 抽取结果为空（扫描件）时落 FAILED，提示需要 OCR。
     */
    @Test
    @DisplayName("解析：正文为空落 FAILED 并提示扫描件")
    void shouldMarkFailedWhenTextBlank() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, "", FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL)).thenReturn(new byte[] { 1 });
        when(textExtractor.extract(eq("pdf"), any(byte[].class))).thenReturn("   ");

        kbIndexService.parseAndIndex(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).contains("没有可提取的文本");
    }

    /**
     * 缺少原始文件地址时直接落 FAILED，不调用存储。
     */
    @Test
    @DisplayName("解析：缺少 fileUrl 落 FAILED")
    void shouldMarkFailedWhenFileUrlMissing() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, "", null);

        kbIndexService.parseAndIndex(article.getId());

        verifyNoInteractions(fileStorageService);
        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).contains("缺少原始文件");
    }

    /**
     * 未知异常不向调用线程外抛，对外使用固定话术，堆栈只进日志。
     */
    @Test
    @DisplayName("解析：未知异常不外抛，落 FAILED 并用固定话术")
    void shouldSwallowUnexpectedException() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, "", FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL)).thenThrow(new IllegalStateException());

        assertThatCode(() -> kbIndexService.parseAndIndex(article.getId())).doesNotThrowAnyException();

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).isEqualTo("文档解析异常，请稍后重建索引");
        verify(textExtractor, never()).extract(any(), any());
    }

    /**
     * 解析成功但向量服务 503：链路整体落 FAILED，不会停在 INDEXING 等补偿扫描。
     */
    @Test
    @DisplayName("解析：向量服务不可用落 FAILED，不停在 INDEXING")
    void shouldMarkFailedWhenEmbeddingUnavailableAfterParse() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, "", FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL)).thenReturn(new byte[] { 1 });
        when(textExtractor.extract(eq("pdf"), any(byte[].class))).thenReturn("空压机维护步骤");
        when(aiGateway.embed(any(AiCallContext.class), anyList()))
                .thenThrow(new BusinessException(503, "AI 服务暂时不可用，请稍后重试"));

        kbIndexService.parseAndIndex(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).isEqualTo("AI 服务暂时不可用，请稍后重试");
        verify(qdrantKbStore, never()).upsertBatch(anyList());
    }

    /**
     * 重建正常路径：分块、向量、先删后写、回写 READY 与分块数。
     */
    @Test
    @DisplayName("重建：分块落库并回写 READY 与分块数")
    void shouldIndexChunksAndMarkReady() {
        KbArticle article = insertArticle(KbArticleStatus.INDEXING, "空压机维护步骤", null);
        stubEmbeddingSuccess(1);

        kbIndexService.index(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("READY");
        assertThat(saved.getChunkCount()).isEqualTo(1);
        verify(qdrantKbStore).deleteByArticle(testTenant().getId(), article.getId());
        verify(qdrantKbStore).upsertBatch(anyList());
    }

    /**
     * 正文为空时无法建索引：落 FAILED，不调用模型、不写分块。
     */
    @Test
    @DisplayName("重建：正文为空落 FAILED，不调用向量服务")
    void shouldMarkFailedWhenContentBlankOnRebuild() {
        KbArticle article = insertArticle(KbArticleStatus.INDEXING, "   ", null);

        kbIndexService.index(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).contains("正文为空");
        verifyNoInteractions(aiGateway);
        verify(qdrantKbStore, never()).upsertBatch(anyList());
    }

    /**
     * 状态不是 INDEXING 时直接跳过，防止补偿任务重投把 READY 打回流程。
     */
    @Test
    @DisplayName("重建：状态不是 INDEXING 时静默跳过")
    void shouldSkipRebuildWhenStatusIsNotIndexing() {
        KbArticle article = insertArticle(KbArticleStatus.PENDING, "草稿正文", null);

        kbIndexService.index(article.getId());

        assertThat(kbArticleMapper.selectById(article.getId()).getStatus()).isEqualTo("PENDING");
        verifyNoInteractions(aiGateway);
        verifyNoInteractions(qdrantKbStore);
    }

    /**
     * 让向量替身返回指定条数的 1024 维结果。
     *
     * @param count 期望返回的向量条数，必须与待嵌入文本条数一致
     */
    private void stubEmbeddingSuccess(int count) {
        List<float[]> vectors = java.util.stream.IntStream.range(0, count)
                .mapToObj(i -> vector())
                .toList();
        when(aiGateway.embed(any(AiCallContext.class), anyList()))
                .thenReturn(new AiEmbeddingResult(vectors, "text-embedding-v4", 10, 5L, "trace-test"));
    }

    /**
     * 生成一条 1024 维向量，数值无业务含义。
     *
     * @return 定长向量
     */
    private float[] vector() {
        float[] vector = new float[DIMENSIONS];
        java.util.Arrays.fill(vector, 0.01F);
        return vector;
    }

    /**
     * 造一条文章记录。
     *
     * @param status  初始状态
     * @param content 正文，上传文档在解析前为空串
     * @param fileUrl 原始文件地址，手工文章为 null
     * @return 已落库的文章
     */
    private KbArticle insertArticle(KbArticleStatus status, String content, String fileUrl) {
        KbArticle article = new KbArticle();
        article.setTitle("空压机手册");
        article.setContent(content);
        article.setFileUrl(fileUrl);
        article.setStatus(status.name());
        article.setChunkCount(0);
        article.setVersion(1);
        kbArticleMapper.insert(article);
        return article;
    }
}
