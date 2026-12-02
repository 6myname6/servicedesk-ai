package com.servicedesk.service.ai;

import com.servicedesk.dto.request.ai.TicketClassifyRequest;
import com.servicedesk.vo.ClassificationResultVO;

/**
 * 建单分类定级服务，对应需求 AI-01 与接口文档 7.1。
 *
 * <p>
 * 属于业务服务层。职责是「把一次分类请求编排成一次模型调用」：取证设备型号、装载提示词、
 * 选择文本或视觉通道、解析并校验输出、按阈值标记需人工确认。不做工单落库，
 * 建单仍由 {@code TicketService} 负责。
 * </p>
 */
public interface AiClassifyService {

  /**
   * 对建单内容做分类、定级与摘要。
   *
   * <p>
   * 非幂等：模型输出可能随采样变化；带图请求可能触发视觉模型调用并产生费用。
   * </p>
   *
   * @param request 分类入参，标题与描述必填
   * @return 分类结果；模型输出不可解析时返回降级结果（分类 OTHER、紧急度 P2、需人工确认）
   * @throws com.servicedesk.common.exception.BusinessException 未登录 401、AI 未配置或调用失败 503
   */
  ClassificationResultVO classify(TicketClassifyRequest request);
}
