package com.servicedesk.service.ai.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.service.support.KbDocumentTextExtractor;
import com.servicedesk.storage.FileStorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 知识库索引服务解析段的集成测试（K-02a）。
 *
 * <p>
 * 属于业务层测试：启动完整上下文并走真实 MySQL，数据由用例自建并依赖 {@code @Transactional}
 * 回滚；对象存储与文档抽取器用 {@link MockitoBean} 替身，避免依赖真实 COS 与二进制夹具。
 * 每个用例前清空文章表，保证「有没有被更新」可以精确断言。
 * </p>
 *
 * <p>
 * 重点守住四件事：状态条件更新（过期任务放弃）、正文与状态同一条语句写入、
 * 失败原因写入 {@code error_message}、以及异步任务绝不向调用线程抛异常。
 * </p>
 */
@SpringBootTest
@Transactional
class KbIndexServiceImplTest {

    /** 上传文档的 COS 地址，扩展名决定走哪种抽取器。 */
    private static final String FILE_URL = "https://cos.example.com/kb/202612/abc.pdf";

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

    /**
     * 每个用例前清空文章表，避免开发库种子数据影响断言。
     */
    @BeforeEach
    void setUp() {
        kbArticleMapper.delete(Wrappers.<KbArticle>lambdaQuery().isNotNull(KbArticle::getId));
    }

    /**
     * 正常解析：正文入库、状态推进到 INDEXING、失败原因清空。
     */
    @Test
    @DisplayName("解析：正文与状态同时写入，状态为 INDEXING")
    void shouldWriteContentAndMoveToIndexing() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL)).thenReturn(new byte[] { 1, 2, 3 });
        when(textExtractor.extract(eq("pdf"), any(byte[].class))).thenReturn("空压机维护步骤");

        kbIndexService.parseAndIndex(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("INDEXING");
        assertThat(saved.getContent()).isEqualTo("空压机维护步骤");
        assertThat(saved.getErrorMessage()).isNull();
    }

    /**
     * 状态不是 PARSING 时不下载、不更新，重建与重复投递不会被旧任务覆盖。
     */
    @Test
    @DisplayName("解析：状态不是 PARSING 时静默跳过")
    void shouldSkipWhenStatusIsNotParsing() {
        KbArticle article = insertArticle(KbArticleStatus.READY, FILE_URL);

        kbIndexService.parseAndIndex(article.getId());

        verifyNoInteractions(fileStorageService);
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
        KbArticle article = insertArticle(KbArticleStatus.PARSING, FILE_URL);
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
        KbArticle article = insertArticle(KbArticleStatus.PARSING, FILE_URL);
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
        KbArticle article = insertArticle(KbArticleStatus.PARSING, null);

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
        KbArticle article = insertArticle(KbArticleStatus.PARSING, FILE_URL);
        when(fileStorageService.downloadByUrl(FILE_URL)).thenThrow(new IllegalStateException());

        assertThatCode(() -> kbIndexService.parseAndIndex(article.getId())).doesNotThrowAnyException();

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("FAILED");
        assertThat(saved.getErrorMessage()).isEqualTo("文档解析异常，请稍后重建索引");
        verify(textExtractor, never()).extract(any(), any());
    }

    /**
     * 造一条上传文档记录，正文为空串，与上传接口落库口径一致。
     *
     * @param status  初始状态
     * @param fileUrl 原始文件地址，可为 null
     * @return 已落库的文章
     */
    private KbArticle insertArticle(KbArticleStatus status, String fileUrl) {
        KbArticle article = new KbArticle();
        article.setTitle("空压机手册");
        article.setContent("");
        article.setFileUrl(fileUrl);
        article.setStatus(status.name());
        article.setChunkCount(0);
        article.setVersion(1);
        kbArticleMapper.insert(article);
        return article;
    }
}
