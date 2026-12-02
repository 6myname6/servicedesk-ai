package com.servicedesk.common.config;

import java.util.List;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.dto.request.ai.TicketClassifyRequest;
import com.servicedesk.service.ai.AiClassifyService;
import com.servicedesk.service.ai.impl.ClassifyCache;
import com.servicedesk.vo.ClassificationResultVO;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实模型连通性烟测，默认跳过，不参与 {@code mvn test} 的常规回归。
 *
 * <p>
 * 验证三件事：Key 与 base-url 可用、qwen-plus 能返回文本、
 * text-embedding-v4 返回的向量维度确实是 1024（与 {@code kb_chunk} 对齐）；
 * 另加一条建单分类的端到端调用，确认 prompt 在真实模型上能稳定产出可解析的 JSON。
 * 需要外网与真实 Key，因此用环境变量显式开启：
 * </p>
 *
 * <pre>{@code
 * AI_LIVE_TEST=true mvn -Dtest=AiModelLiveSmokeTest test
 * }</pre>
 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AI_LIVE_TEST", matches = "true")
class AiModelLiveSmokeTest {

  /** 文本模型。 */
  @Autowired
  private ChatModel chatModel;

  /** 向量模型。 */
  @Autowired
  private EmbeddingModel embeddingModel;

  /** 建单分类服务，用于验证真实 prompt 的输出质量。 */
  @Autowired
  private AiClassifyService aiClassifyService;

  /** 分类缓存，仅用于计算并清理本用例写入的键。 */
  @Autowired
  private ClassifyCache classifyCache;

  /** Redis 模板，仅用于清理本用例写入的缓存键。 */
  @Autowired
  private StringRedisTemplate stringRedisTemplate;

  /**
   * 调用一次文本模型与一次向量模型，断言返回非空且维度为 1024。
   */
  @Test
  @DisplayName("真实调用：文本模型可用，向量维度为 1024")
  void shouldCallRealModels() {
    String answer = chatModel.chat("只回复两个字：收到");
    assertThat(answer).isNotBlank();

    Response<Embedding> embedding = embeddingModel.embed("空压机开机后金属摩擦异响");
    assertThat(embedding.content().dimension()).isEqualTo(1024);
  }

  /**
   * 用两条真实报修内容跑一次分类，断言输出可解析且取值在字典内。
   *
   * <p>
   * 不断言具体分类与紧急度，避免模型措辞变化让烟测变成随机失败；
   * 这里守的是「JSON 可解析、枚举合法、摘要非空」，也就是接口契约本身。
   * </p>
   */
  @Test
  @DisplayName("真实调用：建单分类输出可解析且枚举合法")
  void shouldClassifyRealTicket() {
    UserContext.set(new LoginUser(1L, "live_smoke", "烟测账号", "REPORTER", null));
    String title = "空压机运行异响";
    String description = "开机 10 分钟后出现金属摩擦声，压力表指针波动。";
    String cacheKey = classifyCache.buildKey(title, description, null, List.of());
    try {
      ClassificationResultVO result = aiClassifyService.classify(
          request(title, description));
      ClassificationResultVO complaint = aiClassifyService.classify(
          request("售后电话一直无人接听", "连续三天打了五次售后电话都没人回复，希望尽快联系我。"));

      assertThat(result.category()).isIn(
          "HARDWARE", "SOFTWARE", "CONSUMABLE", "INSTALL", "COMPLAINT", "OTHER");
      assertThat(result.urgency()).isIn("P0", "P1", "P2", "P3");
      assertThat(result.summary()).isNotBlank();
      assertThat(result.confidence()).isBetween(0D, 1D);
      assertThat(complaint.category()).isNotNull();
      assertThat(complaint.urgency()).isNotNull();
    } finally {
      stringRedisTemplate.delete(cacheKey);
      UserContext.clear();
    }
  }

  /**
   * 组装一条分类入参。
   *
   * @param title       标题
   * @param description 描述
   * @return 分类入参
   */
  private TicketClassifyRequest request(String title, String description) {
    TicketClassifyRequest request = new TicketClassifyRequest();
    request.setTitle(title);
    request.setDescription(description);
    return request;
  }
}
