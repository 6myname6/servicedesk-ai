package com.servicedesk.controller;

import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.ai.TicketClassifyRequest;
import com.servicedesk.service.ai.AiClassifyService;
import com.servicedesk.vo.ClassificationResultVO;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 建单辅助接口，当前仅含分类定级（接口文档 7.1）。
 *
 * <p>
 * 属于接口层，只做参数接收、{@code @Valid} 校验与响应包装。权限为登录用户，
 * 因此不标注 {@code @RequiredRole}：报修人在建单页就要用到预填能力。
 * </p>
 *
 * <p>
 * 路径不含 {@code /api}：{@code server.servlet.context-path} 在进入 DispatcherServlet
 * 前已被剥离。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai/tickets")
public class AiClassifyController {

  /** 建单分类定级服务。 */
  private final AiClassifyService aiClassifyService;

  /**
   * 根据标题、描述与图片识别分类、紧急度、设备型号并生成摘要。
   *
   * @param request 分类入参，标题与描述必填，图片最多 5 张
   * @return 分类结果，见接口文档附录 A.15
   */
  @PostMapping("/classify")
  public Result<ClassificationResultVO> classify(@RequestBody @Valid TicketClassifyRequest request) {
    // 日志只记长度与数量，不打印报修正文，避免业务内容进日志
    log.debug("收到建单分类请求, titleLength={}, descriptionLength={}, imageCount={}, deviceId={}",
        request.getTitle().length(), request.getDescription().length(),
        request.getImageUrls() == null ? 0 : request.getImageUrls().size(), request.getDeviceId());
    return Result.success(aiClassifyService.classify(request));
  }
}
