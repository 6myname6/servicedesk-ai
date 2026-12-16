package com.servicedesk.mapper;

import com.servicedesk.support.TenantTestSupport;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.entity.LlmCall;
import com.servicedesk.entity.kb.KbArticle;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 持久化层集成测试，覆盖 {@code kb_article} 与 {@code llm_call} 两张表。
 *
 * <p>
 * 属于持久化层测试，跑真实 MySQL（表由 {@code backend/sql/V11__ai_kb_and_llm.sql} 建立），
 * 使用 {@code @Transactional} 回滚，不污染数据库。断言集中在数据库默认值、可空列、
 * 枚举字符串与成本精度，不重复验证 MyBatis-Plus 自身能力。
 * </p>
 */
@SpringBootTest
@Transactional
class AiPersistenceMapperTest extends TenantTestSupport {

  /** 知识文章 Mapper，被测对象。 */
  @Autowired
  private KbArticleMapper kbArticleMapper;

  /** 模型调用计量 Mapper，被测对象。 */
  @Autowired
  private LlmCallMapper llmCallMapper;

  /**
   * 上传文档场景：file_url 正常落库，数据库默认值把 chunk_count 置 0、version 置 1。
   */
  @Test
  @DisplayName("知识文章：上传文档的 file_url 与默认值可正确读写")
  void shouldPersistUploadedArticle() {
    KbArticle article = new KbArticle();
    article.setTitle("空压机异响排查手册");
    article.setCategory("HARDWARE");
    article.setContent("");
    article.setSource("设备手册");
    article.setFileUrl("https://oss.example.com/kb/202611/manual.pdf");
    article.setStatus("PARSING");

    kbArticleMapper.insert(article);

    KbArticle saved = kbArticleMapper.selectById(article.getId());
    assertThat(saved).isNotNull();
    assertThat(saved.getTitle()).isEqualTo("空压机异响排查手册");
    assertThat(saved.getFileUrl()).isEqualTo("https://oss.example.com/kb/202611/manual.pdf");
    assertThat(saved.getStatus()).isEqualTo("PARSING");
    assertThat(saved.getChunkCount()).isZero();
    assertThat(saved.getVersion()).isEqualTo(1);
    assertThat(saved.getCreatedAt()).isNotNull();
  }

  /**
   * 手工文章场景：file_url 为 null，状态可更新为 READY，失败原因能被显式清空。
   */
  @Test
  @DisplayName("知识文章：手工文章 file_url 为空，状态与失败原因可更新")
  void shouldUpdateManualArticle() {
    KbArticle article = new KbArticle();
    article.setTitle("皮带张紧度调整经验");
    article.setContent("先断电，再测张紧度。");
    article.setSource("自写");
    article.setStatus("PENDING");
    article.setErrorMessage("上次索引失败");
    kbArticleMapper.insert(article);

    kbArticleMapper.update(null, Wrappers.<KbArticle>lambdaUpdate()
        .eq(KbArticle::getId, article.getId())
        .set(KbArticle::getStatus, "READY")
        .set(KbArticle::getChunkCount, 3)
        .set(KbArticle::getErrorMessage, null));

    KbArticle saved = kbArticleMapper.selectById(article.getId());
    assertThat(saved.getFileUrl()).isNull();
    assertThat(saved.getStatus()).isEqualTo("READY");
    assertThat(saved.getChunkCount()).isEqualTo(3);
    assertThat(saved.getErrorMessage()).isNull();
  }

  /**
   * 成功调用：scene、model、双 token、耗时、成本与缓存标记逐列核对。
   */
  @Test
  @DisplayName("模型调用：成功调用的 token、成本与缓存标记可正确落库")
  void shouldPersistSuccessfulLlmCall() {
    LlmCall call = new LlmCall();
    call.setTraceId("trace-classify-001");
    call.setUserId(1L);
    call.setScene("CLASSIFY");
    call.setModel("qwen-plus");
    call.setPromptTokens(120);
    call.setCompletionTokens(45);
    call.setLatencyMs(830);
    call.setCost(new BigDecimal("0.001234"));
    call.setCacheHit(1);
    call.setStatus("OK");

    llmCallMapper.insert(call);

    LlmCall saved = llmCallMapper.selectById(call.getId());
    assertThat(saved).isNotNull();
    assertThat(saved.getTraceId()).isEqualTo("trace-classify-001");
    assertThat(saved.getUserId()).isEqualTo(1L);
    assertThat(saved.getScene()).isEqualTo("CLASSIFY");
    assertThat(saved.getModel()).isEqualTo("qwen-plus");
    assertThat(saved.getPromptTokens()).isEqualTo(120);
    assertThat(saved.getCompletionTokens()).isEqualTo(45);
    assertThat(saved.getLatencyMs()).isEqualTo(830);
    assertThat(saved.getCost()).isEqualByComparingTo("0.001234");
    assertThat(saved.getCacheHit()).isEqualTo(1);
    assertThat(saved.getStatus()).isEqualTo("OK");
    assertThat(saved.getCreatedAt()).isNotNull();
  }

  /**
   * 失败调用：userId 可空，status=FAILED 且错误原因保留。
   */
  @Test
  @DisplayName("模型调用：失败调用允许 userId 为空并保留失败原因")
  void shouldPersistFailedLlmCall() {
    LlmCall call = new LlmCall();
    call.setTraceId("trace-embedding-001");
    call.setScene("EMBEDDING");
    call.setModel("text-embedding-v4");
    call.setLatencyMs(5000);
    call.setStatus("FAILED");
    call.setErrorMessage("请求超时");

    llmCallMapper.insert(call);

    LlmCall saved = llmCallMapper.selectById(call.getId());
    assertThat(saved.getUserId()).isNull();
    assertThat(saved.getStatus()).isEqualTo("FAILED");
    assertThat(saved.getErrorMessage()).isEqualTo("请求超时");
    assertThat(saved.getCacheHit()).isZero();
  }
}
