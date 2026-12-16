package com.servicedesk.service.support;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.support.TenantTestSupport;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * 知识库索引补偿扫描的集成测试（K-02）。
 *
 * <p>
 * 属于补偿任务测试：走真实 MySQL 与真实 {@link Clock}（用例内按当前时刻倒推造数据，
 * 不改系统时间、不使用无参 {@code LocalDateTime.now()}）；线程池与索引服务用
 * {@link MockitoBean} 替身，避免真的起线程。
 * </p>
 *
 * <p>
 * 重点守住：只捞 PARSING / INDEXING、只捞超时文章、续租后按状态重投对应入口、
 * 以及线程池满时任务不炸且不丢状态。
 * </p>
 */
@SpringBootTest
@Transactional
class KbIndexRecoverJobTest extends TenantTestSupport {

    /** 与实现保持一致的超时窗口，用于造「刚更新」与「已超时」两类数据。 */
    private static final int STALE_MINUTE = 30;

    /** 被测任务。 */
    @Autowired
    private KbIndexRecoverJob recoverJob;

    /** 文章 Mapper。 */
    @Autowired
    private KbArticleMapper kbArticleMapper;

    /** 业务时钟，与实现共用同一个 Bean。 */
    @Autowired
    private Clock clock;

    /** 索引服务替身，用于断言重投到了哪个入口。 */
    @MockitoBean
    private KbIndexService kbIndexService;

    /** 线程池替身，避免用例真的异步执行。 */
    @MockitoBean
    private ThreadPoolExecutor kbIndexExecutor;

    /**
     * 每个用例前清空文章表，保证「扫到几条」可以精确断言。
     */
    @BeforeEach
    void setUp() {
        kbArticleMapper.delete(Wrappers.<KbArticle>lambdaQuery().isNotNull(KbArticle::getId));
    }

    /**
     * 超时的 PARSING 文章重投解析入口，并推进 updated_at。
     */
    @Test
    @DisplayName("补偿：超时的 PARSING 重投解析任务")
    void shouldResubmitStaleParsing() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, STALE_MINUTE + 10);

        recoverJob.recoverStaleArticles();

        ArgumentCaptor<Runnable> captor = ArgumentCaptor.forClass(Runnable.class);
        verify(kbIndexExecutor).execute(captor.capture());
        captor.getValue().run();
        restoreTenantContext();
        verify(kbIndexService).parseAndIndex(article.getId());

        KbArticle saved = kbArticleMapper.selectById(article.getId());
        assertThat(saved.getStatus()).isEqualTo("PARSING");
        assertThat(saved.getUpdatedAt()).isAfter(LocalDateTime.now(clock).minusMinutes(STALE_MINUTE));
    }

    /**
     * 超时的 INDEXING 文章重投索引入口。
     */
    @Test
    @DisplayName("补偿：超时的 INDEXING 重投索引任务")
    void shouldResubmitStaleIndexing() {
        KbArticle article = insertArticle(KbArticleStatus.INDEXING, STALE_MINUTE + 10);

        recoverJob.recoverStaleArticles();

        ArgumentCaptor<Runnable> captor = ArgumentCaptor.forClass(Runnable.class);
        verify(kbIndexExecutor).execute(captor.capture());
        captor.getValue().run();
        verify(kbIndexService).index(article.getId());
        verify(kbIndexService, never()).parseAndIndex(any());
    }

    /**
     * 刚更新过的 PARSING 不重投，避免把正常执行中的任务重复投递。
     */
    @Test
    @DisplayName("补偿：未超时的文章不处理")
    void shouldSkipFreshArticle() {
        insertArticle(KbArticleStatus.PARSING, 1);

        recoverJob.recoverStaleArticles();

        verifyNoInteractions(kbIndexExecutor);
    }

    /**
     * READY 与 FAILED 是终态，补偿扫描不碰。
     */
    @Test
    @DisplayName("补偿：终态文章不处理")
    void shouldSkipTerminalStatus() {
        insertArticle(KbArticleStatus.READY, STALE_MINUTE + 10);
        insertArticle(KbArticleStatus.FAILED, STALE_MINUTE + 10);

        recoverJob.recoverStaleArticles();

        verifyNoInteractions(kbIndexExecutor);
    }

    /**
     * 线程池满时不抛异常，状态保持原样，下一轮窗口再试。
     */
    @Test
    @DisplayName("补偿：线程池满时不抛异常")
    void shouldNotThrowWhenPoolRejected() {
        KbArticle article = insertArticle(KbArticleStatus.PARSING, STALE_MINUTE + 10);
        doThrow(new RejectedExecutionException("full")).when(kbIndexExecutor).execute(any());

        assertThatCode(() -> recoverJob.recoverStaleArticles()).doesNotThrowAnyException();
        restoreTenantContext();

        assertThat(kbArticleMapper.selectById(article.getId()).getStatus()).isEqualTo("PARSING");
        verify(kbIndexService, never()).parseAndIndex(any());
    }

    /**
     * 造一条指定状态的过期文章。
     *
     * @param status     初始状态
     * @param minutesAgo 最后更新于多少分钟前
     * @return 已落库的文章
     */
    private KbArticle insertArticle(KbArticleStatus status, int minutesAgo) {
        LocalDateTime updatedAt = LocalDateTime.now(clock).minusMinutes(minutesAgo);
        KbArticle article = new KbArticle();
        article.setTitle("补偿测试文档");
        article.setContent("正文");
        article.setStatus(status.name());
        article.setChunkCount(0);
        article.setVersion(1);
        article.setCreatedAt(updatedAt);
        article.setUpdatedAt(updatedAt);
        kbArticleMapper.insert(article);
        return article;
    }
}
