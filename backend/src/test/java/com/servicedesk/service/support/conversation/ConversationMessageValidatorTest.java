package com.servicedesk.service.support.conversation;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.conversation.ConversationMessageSendRequest;
import com.servicedesk.entity.enums.MessageType;
import com.servicedesk.storage.FileStorageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.when;

/**
 * 私信载荷校验的单元测试。
 *
 * <p>
 * 属于业务支撑层测试，用 Mockito 隔离存储前缀。按失败原因分组：
 * 类型非法、字段互斥、长度、图片域名，最后验证成功归一化。
 * </p>
 */
@ExtendWith(MockitoExtension.class)
class ConversationMessageValidatorTest {

  /** 本系统 COS 公网前缀，必须以 / 结尾。 */
  private static final String COS_PREFIX = "https://cos.example.com/";

  /** 文件存储替身。 */
  @Mock
  private FileStorageService fileStorageService;

  /** 被测校验器。 */
  @InjectMocks
  private ConversationMessageValidator validator;

  @Test
  @DisplayName("文本消息：去空白并归一化")
  void shouldNormalizeText() {
    ConversationPayload payload =
        validator.validate(request("text", "  你好  ", null));

    assertThat(payload.type()).isEqualTo(MessageType.TEXT);
    assertThat(payload.content()).isEqualTo("你好");
    assertThat(payload.imageUrl()).isNull();
  }

  @Test
  @DisplayName("文本消息：正文为空白返回 400")
  void shouldRejectBlankText() {
    BusinessException exception = catchThrowableOfType(
        () -> validator.validate(request("TEXT", "   ", null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
  }

  @Test
  @DisplayName("文本消息：超过 1000 字返回 400")
  void shouldRejectTooLongText() {
    BusinessException exception = catchThrowableOfType(
        () -> validator.validate(request("TEXT", "a".repeat(1001), null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
  }

  @Test
  @DisplayName("文本消息：携带图片地址返回 400")
  void shouldRejectTextWithImage() {
    BusinessException exception = catchThrowableOfType(
        () -> validator.validate(request("TEXT", "你好", COS_PREFIX + "a.jpg")),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
  }

  @Test
  @DisplayName("图片消息：本系统 COS 地址通过")
  void shouldAcceptImage() {
    when(fileStorageService.publicUrlPrefix()).thenReturn(COS_PREFIX);

    ConversationPayload payload =
        validator.validate(request("IMAGE", null, COS_PREFIX + "a.jpg"));

    assertThat(payload.type()).isEqualTo(MessageType.IMAGE);
    assertThat(payload.content()).isNull();
    assertThat(payload.imageUrl()).isEqualTo(COS_PREFIX + "a.jpg");
  }

  @Test
  @DisplayName("图片消息：携带正文返回 400")
  void shouldRejectImageWithText() {
    BusinessException exception = catchThrowableOfType(
        () -> validator.validate(request("IMAGE", "说明", COS_PREFIX + "a.jpg")),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
  }

  @Test
  @DisplayName("图片消息：缺少地址返回 400")
  void shouldRejectImageWithoutUrl() {
    BusinessException exception = catchThrowableOfType(
        () -> validator.validate(request("IMAGE", null, null)),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
  }

  @Test
  @DisplayName("图片消息：外部地址返回 400")
  void shouldRejectExternalImage() {
    when(fileStorageService.publicUrlPrefix()).thenReturn(COS_PREFIX);

    BusinessException exception = catchThrowableOfType(
        () -> validator.validate(request("IMAGE", null, "https://evil.example.com/a.jpg")),
        BusinessException.class);

    assertThat(exception.getCode()).isEqualTo(400);
  }

  @Test
  @DisplayName("类型为空或非法返回 400")
  void shouldRejectInvalidType() {
    BusinessException blank = catchThrowableOfType(
        () -> validator.validate(request("  ", "你好", null)),
        BusinessException.class);
    BusinessException illegal = catchThrowableOfType(
        () -> validator.validate(request("VOICE", "你好", null)),
        BusinessException.class);

    assertThat(blank.getCode()).isEqualTo(400);
    assertThat(illegal.getCode()).isEqualTo(400);
    assertThat(illegal.getMessage()).contains("VOICE");
  }

  /**
   * 构造发送入参。
   *
   * @param type     消息类型
   * @param content  正文
   * @param imageUrl 图片地址
   * @return 发送入参
   */
  private ConversationMessageSendRequest request(String type, String content, String imageUrl) {
    ConversationMessageSendRequest request = new ConversationMessageSendRequest();
    request.setType(type);
    request.setContent(content);
    request.setImageUrl(imageUrl);
    return request;
  }
}
