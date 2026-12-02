package com.servicedesk.vo;

/**
 * 建单分类结果，对应接口文档附录 A.15 ClassificationResult。
 *
 * <p>
 * 属于接口出参层，不落库。{@code needReview} 由服务端按置信度阈值计算，
 * 前端只负责展示「AI 不确定，请人工确认」，不重复判断阈值。
 * </p>
 *
 * @param category    故障分类，取值见 {@code TicketCategory}
 * @param urgency     紧急度，取值见 {@code Urgency}
 * @param deviceModel 设备型号，未知时为 null
 * @param summary     一句话摘要，降级时为空串
 * @param confidence  置信度 0-1，降级时为 0
 * @param reason      判断依据，降级时为人工确认提示
 * @param needReview  置信度低于阈值时为 true
 */
public record ClassificationResultVO(
    String category,
    String urgency,
    String deviceModel,
    String summary,
    double confidence,
    String reason,
    boolean needReview) {
}
