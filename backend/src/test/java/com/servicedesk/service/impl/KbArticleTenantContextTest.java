package com.servicedesk.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.entity.enums.KbArticleStatus;
import com.servicedesk.entity.kb.KbArticle;
import com.servicedesk.mapper.KbArticleMapper;
import com.servicedesk.service.KbArticleService;
import com.servicedesk.service.ai.KbIndexService;
import com.servicedesk.storage.FileStorageService;
import com.servicedesk.storage.StoredFile;
import com.servicedesk.support.TenantTestSupport;
import com.servicedesk.vo.KbArticleVO;

/**
 * 知识文章异步索引的租户上下文传递测试。
 *
 * <p>
 * 属于业务层测试：索引任务跑在独立的 {@code kbIndexExecutor} 线程池里，
 * 普通 {@code ThreadPoolExecutor} 不会继承调用线程的 {@code ThreadLocal}，
 * 若提交时不做快照，池线程内的 MySQL 读写会被租户注入器按「上下文缺失」拒绝。
 * </p>
 *
 * <p>
 * 因此这里不验证解析/索引的具体业务结果，只守住一件事：
 * 上传与重建投递的任务，在池线程执行时能读到提交线程的租户 ID。
 * 索引服务与对象存储用替身，避免用例依赖真实 COS、Tika 与 PG。
 * </p>
 */
@SpringBootTest
@Transactional
class KbArticleTenantContextTest extends TenantTestSupport {

    /** 被测服务。 */
    @Autowired
    private KbArticleService kbArticleService;

    /** 文章 Mapper，用于造数与断言落库结果。 */
    @Autowired
    private KbArticleMapper kbArticleMapper;

    /** 对象存储替身，上传只关心返回的 URL。 */
    @MockitoBean
    private FileStorageService fileStorageService;

    /** 索引服务替身，池线程内只记录租户上下文，不落库。 */
    @MockitoBean
    private KbIndexService kbIndexService;

    /**
     * 固定对象存储返回，并补上操作人上下文：写操作日志会读取当前登录用户。
     */
    @BeforeEach
    void setUp() {
        UserContext.set(new LoginUser(1L, "ut_kb_tenant", "知识库租户测试账号", "ADMIN", null));
        when(fileStorageService.upload(anyString(), anyString(), any(), any(byte[].class)))
                .thenReturn(new StoredFile("tenants/kb/202612/a.pdf", "https://cos.example.com/kb/202612/a.pdf"));
    }

    /**
     * 清理操作人上下文，避免池线程与后续用例复用。
     */
    @AfterEach
    void tearDown() {
        UserContext.clear();
    }

    /**
     * 上传文档：异步解析任务必须带着提交线程的租户上下文执行。
     */
    @Test
    @DisplayName("上传：异步索引任务在池线程内持有提交线程的租户上下文")
    void shouldCarryTenantContextOnUpload() throws InterruptedException {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Long> observedTenantId = new AtomicReference<>();
        doAnswer(invocation -> {
            observedTenantId.set(TenantContext.get());
            latch.countDown();
            return null;
        }).when(kbIndexService).parseAndIndex(anyLong());
        Long expectedTenantId = TenantContext.get();
        MockMultipartFile file = new MockMultipartFile("file", "手册.pdf", "application/pdf",
                "空压机维护".getBytes());

        KbArticleVO created = kbArticleService.upload(file, null, null, null);

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(observedTenantId.get()).isEqualTo(expectedTenantId);
        assertThat(kbArticleMapper.selectById(created.getId()).getTenantId()).isEqualTo(expectedTenantId);
    }

    /**
     * 重建索引：异步任务同样必须带着提交线程的租户上下文执行。
     */
    @Test
    @DisplayName("重建：异步索引任务在池线程内持有提交线程的租户上下文")
    void shouldCarryTenantContextOnRebuild() throws InterruptedException {
        KbArticle article = insertPendingArticle();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<Long> observedTenantId = new AtomicReference<>();
        doAnswer(invocation -> {
            observedTenantId.set(TenantContext.get());
            latch.countDown();
            return null;
        }).when(kbIndexService).index(anyLong());
        Long expectedTenantId = TenantContext.get();

        kbArticleService.rebuild(article.getId());

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(observedTenantId.get()).isEqualTo(expectedTenantId);
    }

    /**
     * 造一条可重建的文章：PENDING 状态、正文非空。
     *
     * @return 已落库的文章
     */
    private KbArticle insertPendingArticle() {
        KbArticle article = new KbArticle();
        article.setTitle("空压机维护手册");
        article.setContent("## 保养步骤");
        article.setStatus(KbArticleStatus.PENDING.name());
        article.setChunkCount(0);
        article.setVersion(1);
        kbArticleMapper.insert(article);
        return article;
    }
}
