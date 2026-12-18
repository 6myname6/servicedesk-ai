package com.servicedesk.service.ai.impl;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.common.api.AiCallContext;
import com.servicedesk.common.api.AiChatResult;
import com.servicedesk.common.config.AiProperties;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.ai.TicketClassifyRequest;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.service.ai.AiGateway;
import com.servicedesk.vo.ClassificationResultVO;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 建单分类服务的单元测试（需求 AI-01）。
 *
 * <p>
 * 不启动 Spring、不调用真实模型与 Redis：网关、设备 Mapper、提示词装载、缓存、计量全部用
 * Mockito 替身，解析器用真实实现，从而覆盖「模型输出 → 对外结果」的完整链路。
 * 断言只针对对外契约（分类、紧急度、置信度、needReview、异常码）。
 * </p>
 */
class AiClassifyServiceImplTest {

  /** 固定的 system 提示词替身内容。 */
  private static final String SYSTEM_PROMPT = "你是工单分类助手";

  /** 固定的缓存键替身。 */
  private static final String CACHE_KEY = "ai:classify:test";

  /** 标准可解析输出：置信度 0.82，高于阈值 0.65。 */
  private static final String VALID_OUTPUT = """
      {"category":"HARDWARE","urgency":"P1","deviceModel":"AC-2000",
       "summary":"空压机开机后出现金属摩擦异响。","confidence":0.82,"reason":"描述含金属摩擦声。"}
      """;

  /** 低置信度输出：0.4 低于阈值 0.65。 */
  private static final String LOW_CONFIDENCE_OUTPUT = """
      {"category":"CONSUMABLE","urgency":"P2","summary":"疑似耗材不足。","confidence":0.4}
      """;

  /** 文本模型替身。 */
  private AiGateway aiGateway;

  /** 设备 Mapper 替身。 */
  private DeviceMapper deviceMapper;

  /** 提示词装载器替身。 */
  private PromptLoader promptLoader;

  /** 缓存替身。 */
  private ClassifyCache classifyCache;

  /** 计量记录器替身。 */
  private LlmCallRecorder llmCallRecorder;

  /** 被测服务。 */
  private AiClassifyServiceImpl service;

  /**
   * 组装被测对象并设置默认打桩：提示词固定、缓存默认未命中。
   */
  @BeforeEach
  void setUp() {
    aiGateway = mock(AiGateway.class);
    deviceMapper = mock(DeviceMapper.class);
    promptLoader = mock(PromptLoader.class);
    classifyCache = mock(ClassifyCache.class);
    llmCallRecorder = mock(LlmCallRecorder.class);

    AiProperties properties = new AiProperties(
        new AiProperties.Chat("http://localhost:1", "key", "qwen-plus", 0.2,
            Duration.ofSeconds(30), 0, false),
        new AiProperties.Vision("qwen-vl-plus", 0.2, Duration.ofSeconds(30)),
        new AiProperties.Embedding("http://localhost:1", "key", "text-embedding-v4", 1024,
            Duration.ofSeconds(30), 0, 10, false),
        new AiProperties.Rag(20, 0.65),
        new AiProperties.Memory(3, 0.6, 500),
        new AiProperties.Stream(Duration.ofSeconds(70)),
        new AiProperties.Timeout(Duration.ofSeconds(60), Duration.ofSeconds(60), Duration.ofSeconds(60),
            Duration.ofSeconds(60), Duration.ofSeconds(2)),
        new AiProperties.Classify(0.65),
        new AiProperties.Agent(5, Duration.ofSeconds(60), 12000, 2, 200000,
            Duration.ofMinutes(5), 2000, 800, 10));

    service = new AiClassifyServiceImpl(aiGateway, properties, deviceMapper, promptLoader,
        new ClassifyResultParser(new ObjectMapper()), classifyCache, llmCallRecorder);

    when(promptLoader.loadSection(AiScene.CLASSIFY, PromptLoader.Section.SYSTEM)).thenReturn(SYSTEM_PROMPT);
    when(classifyCache.buildKey(anyString(), anyString(), nullable(String.class), anyList()))
        .thenReturn(CACHE_KEY);
    when(classifyCache.findCachedOutput(CACHE_KEY)).thenReturn(Optional.empty());
    UserContext.set(new LoginUser(7L, "rep1", "报修人", "REPORTER", null));
  }

  /**
   * 清理线程上下文，避免用户身份串到其他用例。
   */
  @AfterEach
  void tearDown() {
    UserContext.clear();
  }

  /**
   * 纯文本场景走文本模型，结果按阈值判定为无需人工确认。
   */
  @Test
  @DisplayName("分类：纯文本走文本模型，高置信度不需人工确认")
  void shouldClassifyText() {
    when(aiGateway.chat(any(), eq(SYSTEM_PROMPT), anyString()))
        .thenReturn(resultOf(VALID_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, null));

    assertThat(vo.category()).isEqualTo("HARDWARE");
    assertThat(vo.urgency()).isEqualTo("P1");
    assertThat(vo.deviceModel()).isEqualTo("AC-2000");
    assertThat(vo.confidence()).isEqualTo(0.82);
    assertThat(vo.needReview()).isFalse();
    verify(aiGateway).chat(any(), eq(SYSTEM_PROMPT), contains("标题：空压机运行异响"));
    verify(aiGateway, never()).chatWithImages(any(), anyString(), anyString(), anyList());
    verify(classifyCache).saveCachedOutput(CACHE_KEY, VALID_OUTPUT);
  }

  /**
   * 置信度低于 0.65 时标记需人工确认，字段仍照常返回。
   */
  @Test
  @DisplayName("分类：置信度低于阈值标记需人工确认")
  void shouldMarkNeedReviewWhenConfidenceLow() {
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenReturn(resultOf(LOW_CONFIDENCE_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, null));

    assertThat(vo.category()).isEqualTo("CONSUMABLE");
    assertThat(vo.confidence()).isEqualTo(0.4);
    assertThat(vo.needReview()).isTrue();
  }

  /**
   * 带图请求走视觉模型，图片地址原样透传。
   */
  @Test
  @DisplayName("分类：带图请求走视觉模型")
  void shouldClassifyWithImages() {
    List<String> images = List.of("https://cos.example.com/ticket/1.jpg",
        "https://cos.example.com/ticket/2.jpg");
    when(aiGateway.chatWithImages(any(), anyString(), anyString(), anyList()))
        .thenReturn(resultOf(VALID_OUTPUT));

    ClassificationResultVO vo = service.classify(request(images, null));

    assertThat(vo.category()).isEqualTo("HARDWARE");
    verify(aiGateway).chatWithImages(any(), eq(SYSTEM_PROMPT), anyString(), eq(images));
    verify(aiGateway, never()).chat(any(), anyString(), anyString());
  }

  /**
   * 首次输出不可解析时做一次修复重试，成功后返回重试结果。
   */
  @Test
  @DisplayName("分类：首次输出不可解析，修复重试后成功")
  void shouldRetryOnceWhenOutputUnparsable() {
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenReturn(resultOf("抱歉，我无法判断这个问题。"))
        .thenReturn(resultOf(VALID_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, null));

    assertThat(vo.category()).isEqualTo("HARDWARE");
    verify(aiGateway, times(2)).chat(any(), anyString(), anyString());
    verify(classifyCache).saveCachedOutput(CACHE_KEY, VALID_OUTPUT);
  }

  /**
   * 两次都不可解析时返回降级结果，不抛异常、不写缓存。
   */
  @Test
  @DisplayName("分类：两次解析失败返回降级结果")
  void shouldDegradeWhenBothAttemptsFail() {
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenReturn(resultOf("不是 JSON"))
        .thenReturn(resultOf("仍然不是 JSON"));

    ClassificationResultVO vo = service.classify(request(null, null));

    assertThat(vo.category()).isEqualTo("OTHER");
    assertThat(vo.urgency()).isEqualTo("P2");
    assertThat(vo.summary()).isEmpty();
    assertThat(vo.confidence()).isZero();
    assertThat(vo.needReview()).isTrue();
    assertThat(vo.reason()).contains("人工确认");
    verify(classifyCache, never()).saveCachedOutput(anyString(), anyString());
  }

  /**
   * 网关的 503 原样向上抛，由调用方提示稍后重试。
   */
  @Test
  @DisplayName("分类：网关 503 原样抛出")
  void shouldPropagateGatewayFailure() {
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenThrow(new BusinessException(503, "AI响应超时，请稍后重试"));

    assertThatThrownBy(() -> service.classify(request(null, null)))
        .isInstanceOf(BusinessException.class)
        .satisfies(e -> assertThat(((BusinessException) e).getCode()).isEqualTo(503));
    verify(classifyCache, never()).saveCachedOutput(anyString(), anyString());
  }

  /**
   * 携带设备 ID 时以设备档案的型号为准，覆盖模型自述的型号。
   */
  @Test
  @DisplayName("分类：设备存在时以设备档案型号为准")
  void shouldUseDeviceModelFromArchive() {
    Device device = new Device();
    device.setId(9001L);
    device.setModel("AC-2000");
    when(deviceMapper.selectById(9001L)).thenReturn(device);
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenReturn(resultOf(VALID_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, 9001L));

    assertThat(vo.deviceModel()).isEqualTo("AC-2000");
    verify(aiGateway).chat(any(), eq(SYSTEM_PROMPT), contains("设备型号：AC-2000"));
  }

  /**
   * 设备不存在时按未选择设备处理，不阻断分类。
   */
  @Test
  @DisplayName("分类：设备不存在不阻塞")
  void shouldIgnoreMissingDevice() {
    when(deviceMapper.selectById(9001L)).thenReturn(null);
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenReturn(resultOf(LOW_CONFIDENCE_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, 9001L));

    assertThat(vo.category()).isEqualTo("CONSUMABLE");
    verify(aiGateway).chat(any(), eq(SYSTEM_PROMPT), contains("设备型号：未知（报修人未选择设备）"));
  }

  /**
   * 缓存命中时不再调用模型，但仍返回解析后的结果并落一条命中计量。
   */
  @Test
  @DisplayName("分类：缓存命中不调用模型")
  void shouldReuseCachedOutput() {
    when(classifyCache.findCachedOutput(CACHE_KEY)).thenReturn(Optional.of(VALID_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, null));

    assertThat(vo.category()).isEqualTo("HARDWARE");
    verifyNoInteractions(aiGateway);
    verify(llmCallRecorder).recordCacheHit(any(AiCallContext.class), eq("qwen-plus"));
  }

  /**
   * 缓存内容不可解析时忽略缓存，回到正常模型调用。
   */
  @Test
  @DisplayName("分类：缓存内容损坏时回源模型")
  void shouldIgnoreBrokenCache() {
    when(classifyCache.findCachedOutput(CACHE_KEY)).thenReturn(Optional.of("缓存里的脏数据"));
    when(aiGateway.chat(any(), anyString(), anyString()))
        .thenReturn(resultOf(VALID_OUTPUT));

    ClassificationResultVO vo = service.classify(request(null, null));

    assertThat(vo.category()).isEqualTo("HARDWARE");
    verify(aiGateway).chat(any(), anyString(), anyString());
  }

  /**
   * 组装一次分类入参，标题与描述固定，图片与设备按用例传入。
   *
   * @param imageUrls 图片地址，可为 null
   * @param deviceId  设备 ID，可为 null
   * @return 分类入参
   */
  private TicketClassifyRequest request(List<String> imageUrls, Long deviceId) {
    TicketClassifyRequest request = new TicketClassifyRequest();
    request.setTitle("空压机运行异响");
    request.setDescription("开机 10 分钟后金属摩擦声，压力表波动。");
    request.setImageUrls(imageUrls);
    request.setDeviceId(deviceId);
    return request;
  }

  /**
   * 构造一次模型返回。
   *
   * @param output 模型输出文本
   * @return 带固定 token 与耗时的返回对象
   */
  private AiChatResult resultOf(String output) {
    return new AiChatResult(output, "qwen-plus", 120, 40, 800L, "trace-test");
  }
}
