package com.servicedesk.dto.request.conversation;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 发送私信入参，对应接口文档 3.5（工单入口）与 3.10（会话入口）。
 *
 * <p>
 * 属于接口入参层，只做格式校验。消息分 {@code TEXT} / {@code IMAGE} 二选一：
 * 文本必填 {@code content}、图片必填 {@code imageUrl}，字段互斥、图片地址域名、
 * 会话是否只读等语义校验全部由业务层判定（开发文档 7.23）。
 * </p>
 */
@Data
public class ConversationMessageSendRequest {

  /** 消息类型：TEXT / IMAGE，必填。 */
  @NotBlank(message = "消息类型不能为空")
  private String type;

  /** 文本正文：TEXT 必填，去空白后 1-1000 字；IMAGE 不能传。 */
  @Size(max = 1000, message = "消息不能超过 1000 字")
  private String content;

  /** 图片地址：IMAGE 必填，4.1 上传 {@code bizType=MESSAGE} 返回的 COS 地址；TEXT 不能传。 */
  @Size(max = 512, message = "图片地址不能超过 512 位")
  private String imageUrl;
}
