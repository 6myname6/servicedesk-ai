package com.servicedesk.service.ai.impl;

import java.util.Optional;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.entity.enums.TicketCategory;
import com.servicedesk.entity.enums.Urgency;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 分类结果解析器的单元测试。
 *
 * <p>
 * 属于 AI 场景内部组件的测试：不启动 Spring、不调用模型，只验证「模型文本 → 可信结果」的边界。
 * 覆盖合法 JSON、Markdown 包裹、解释性前后缀、字典外取值、置信度越界与非法 JSON。
 * </p>
 */
class ClassifyResultParserTest {

  /** 被测解析器，ObjectMapper 用真实实现，不引入 Spring 上下文。 */
  private final ClassifyResultParser parser = new ClassifyResultParser(new ObjectMapper());

  /**
   * 标准 JSON 应被完整解析，枚举按字典转成对象。
   */
  @Test
  @DisplayName("解析：合法 JSON 返回分类、紧急度与摘要")
  void shouldParseValidJson() {
    String raw = """
        {"category":"HARDWARE","urgency":"P1","deviceModel":"AC-2000",
         "summary":"空压机开机后出现金属摩擦异响。","confidence":0.82,"reason":"描述含金属摩擦声。"}
        """;

    Optional<ClassifyResultParser.ParsedClassification> parsed = parser.parse(raw);

    assertThat(parsed).isPresent();
    ClassifyResultParser.ParsedClassification result = parsed.get();
    assertThat(result.category()).isEqualTo(TicketCategory.HARDWARE);
    assertThat(result.urgency()).isEqualTo(Urgency.P1);
    assertThat(result.deviceModel()).isEqualTo("AC-2000");
    assertThat(result.summary()).isEqualTo("空压机开机后出现金属摩擦异响。");
    assertThat(result.confidence()).isEqualTo(0.82);
    assertThat(result.reason()).isEqualTo("描述含金属摩擦声。");
  }

  /**
   * 模型常把 JSON 包在 Markdown 代码块里，应剥离后仍能解析。
   */
  @Test
  @DisplayName("解析：Markdown 代码块包裹的 JSON 可解析")
  void shouldParseFencedJson() {
    String raw = """
        ```json
        {"category":"SOFTWARE","urgency":"P2","summary":"系统报错。","confidence":0.7}
        ```
        """;

    Optional<ClassifyResultParser.ParsedClassification> parsed = parser.parse(raw);

    assertThat(parsed).isPresent();
    assertThat(parsed.get().category()).isEqualTo(TicketCategory.SOFTWARE);
    assertThat(parsed.get().deviceModel()).isNull();
  }

  /**
   * JSON 前后带解释性文字时，截取最外层花括号内的内容。
   */
  @Test
  @DisplayName("解析：JSON 前后带解释文字仍可解析")
  void shouldParseJsonWithSurroundingText() {
    String raw = "我的判断如下：{\"category\":\"OTHER\",\"urgency\":\"P3\",\"confidence\":0.5} 如需补充请告知。";

    Optional<ClassifyResultParser.ParsedClassification> parsed = parser.parse(raw);

    assertThat(parsed).isPresent();
    assertThat(parsed.get().category()).isEqualTo(TicketCategory.OTHER);
    assertThat(parsed.get().urgency()).isEqualTo(Urgency.P3);
  }

  /**
   * 分类不在六类字典内属于不可信结果，必须整体判失败，不能静默回退 OTHER。
   */
  @Test
  @DisplayName("解析：分类不在字典内按失败处理")
  void shouldRejectUnknownCategory() {
    String raw = "{\"category\":\"NETWORK\",\"urgency\":\"P1\",\"confidence\":0.9}";

    assertThat(parser.parse(raw)).isEmpty();
  }

  /**
   * 紧急度不在 P0-P3 内同样判失败。
   */
  @Test
  @DisplayName("解析：紧急度不在字典内按失败处理")
  void shouldRejectUnknownUrgency() {
    String raw = "{\"category\":\"HARDWARE\",\"urgency\":\"P9\",\"confidence\":0.9}";

    assertThat(parser.parse(raw)).isEmpty();
  }

  /**
   * 置信度超出 0-1 时截断到边界，避免前端进度条与阈值判断出现异常值。
   */
  @Test
  @DisplayName("解析：置信度越界截断到 0-1")
  void shouldClampConfidence() {
    Optional<ClassifyResultParser.ParsedClassification> tooHigh = parser
        .parse("{\"category\":\"HARDWARE\",\"urgency\":\"P1\",\"confidence\":1.6}");
    Optional<ClassifyResultParser.ParsedClassification> tooLow = parser
        .parse("{\"category\":\"HARDWARE\",\"urgency\":\"P1\",\"confidence\":-0.3}");

    assertThat(tooHigh).isPresent();
    assertThat(tooHigh.get().confidence()).isEqualTo(1.0);
    assertThat(tooLow).isPresent();
    assertThat(tooLow.get().confidence()).isZero();
  }

  /**
   * 置信度缺失按 0 处理，服务层据此标记需人工确认。
   */
  @Test
  @DisplayName("解析：置信度缺失按 0 处理")
  void shouldDefaultMissingConfidenceToZero() {
    Optional<ClassifyResultParser.ParsedClassification> parsed = parser
        .parse("{\"category\":\"HARDWARE\",\"urgency\":\"P1\"}");

    assertThat(parsed).isPresent();
    assertThat(parsed.get().confidence()).isZero();
  }

  /**
   * 摘要超过 60 字时截断，避免前端建议卡片被超长文本撑破。
   */
  @Test
  @DisplayName("解析：摘要超过 60 字截断")
  void shouldTruncateLongSummary() {
    String longSummary = "异".repeat(80);
    String raw = "{\"category\":\"HARDWARE\",\"urgency\":\"P1\",\"confidence\":0.8,\"summary\":\""
        + longSummary + "\"}";

    Optional<ClassifyResultParser.ParsedClassification> parsed = parser.parse(raw);

    assertThat(parsed).isPresent();
    assertThat(parsed.get().summary()).hasSize(60);
  }

  /**
   * 摘要恰好 60 字属于合法长度，不能被多截一个字。
   */
  @Test
  @DisplayName("解析：摘要恰好 60 字不截断")
  void shouldKeepExactLengthSummary() {
    String summary = "异".repeat(60);
    String raw = "{\"category\":\"HARDWARE\",\"urgency\":\"P1\",\"confidence\":0.8,\"summary\":\""
        + summary + "\"}";

    Optional<ClassifyResultParser.ParsedClassification> parsed = parser.parse(raw);

    assertThat(parsed).isPresent();
    assertThat(parsed.get().summary()).hasSize(60).isEqualTo(summary);
  }

  /**
   * 非 JSON 文本、空文本、缺少必填字段都属于解析失败。
   */
  @Test
  @DisplayName("解析：非 JSON、空文本、缺字段均按失败处理")
  void shouldRejectUnparsableOutput() {
    assertThat(parser.parse("抱歉，我无法判断这个问题。")).isEmpty();
    assertThat(parser.parse("   ")).isEmpty();
    assertThat(parser.parse(null)).isEmpty();
    assertThat(parser.parse("{\"urgency\":\"P1\",\"confidence\":0.9}")).isEmpty();
  }
}
