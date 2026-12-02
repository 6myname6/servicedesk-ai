package com.servicedesk.service.ai.impl;

import java.util.Optional;

import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.servicedesk.entity.enums.TicketCategory;
import com.servicedesk.entity.enums.Urgency;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 分类结果解析器：把模型输出文本转成可信的枚举与数值。
 *
 * <p>
 * 属于 AI 场景内部的支撑组件，只做「取 JSON → 校验字典 → 归一化数值」，
 * 不调用模型、不读写库、不判阈值。解析失败返回 {@link Optional#empty()}，
 * 由 {@link AiClassifyServiceImpl} 决定重试还是降级。
 * </p>
 *
 * <p>
 * 两条硬规则：
 * </p>
 * <ul>
 * <li>字典外的分类或紧急度一律判失败，<b>不静默回退 OTHER</b>，
 * 否则错误分类会伪装成正常结果，分类统计永远发现不了模型跑偏；</li>
 * <li>置信度截断到 0-1，缺失按 0 处理，让服务层必然标记人工确认。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ClassifyResultParser {
    /** 摘要最大长度，超出截断，与提示词中「summary 不超过 60 字」的要求保持一致 */
    private static final int SUMMARY_MAX_LENGTH = 60;

    /** 判断依据最大保留长度 */
    private static final int REASON_MAX_LENGTH = 512;

    /** 设备型号最大保留长度，与 device.model 列宽一致 */
    private static final int DEVICE_MODEL_MAX_LENGTH = 64;

    /** JSON 工具，由 Spring Boot 自动配置注入 */
    private final ObjectMapper objectMapper;

    /**
     * 解析成功后的归一化结果，仅供分类服务内部使用。
     *
     * @param category    故障分类，已通过字典校验
     * @param urgency     紧急度，已通过字典校验
     * @param deviceModel 设备型号，模型未给出时为 null
     * @param summary     一句话摘要，可为 null
     * @param confidence  置信度，已截断到 0-1
     * @param reason      判断依据，可为 null
     */
    public record ParsedClassification(TicketCategory category, Urgency urgency, String deviceModel, String summary,
            double confidence, String reason) {
    }

    /**
     * 解析一次模型输出。
     *
     * @param rawOutput 模型返回的原始文本，可为 null
     * @return 解析成功时返回归一化结果；文本为空、不是 JSON、分类或紧急度不在字典内时返回空
     */
    public Optional<ParsedClassification> parse(String rawOutput) {
        if (rawOutput == null || rawOutput.isBlank()) {
            log.warn("分类结果为空，按解析失败处理");
            return Optional.empty();
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(extractJson(rawOutput));
        } catch (Exception e) {
            // 只记异常类型：Jackson 的 message 会回显模型输出片段，属于业务内容，不进日志
            log.warn("分类结果不是合法JSON，按解析失败处理，error={}", e.getClass().getSimpleName());
            return Optional.empty();
        }
        if (root == null || !root.isObject()) {
            log.warn("分类结果不是JSON对象，按解析失败处理");
            return Optional.empty();
        }
        TicketCategory category = parseCategory(text(root, "category"));
        Urgency urgency = parseUrgency(text(root, "urgency"));
        // 任一字典字段非法就整体判失败，返回半成品会让调用方误以为解析成功
        if (category == null || urgency == null) {
            return Optional.empty();
        }
        double confidence = normalizeConfidence(root.get("confidence"));
        return Optional.of(new ParsedClassification(
                category,
                urgency,
                truncate(text(root, "deviceModel"), DEVICE_MODEL_MAX_LENGTH),
                truncate(text(root, "summary"), SUMMARY_MAX_LENGTH),
                confidence,
                truncate(text(root, "reason"), REASON_MAX_LENGTH)));
    }

    /**
     * 按最大长度截断字符串。
     *
     * @param value 原始文本，可为 null
     * @param max   最大保留长度
     * @return 截断后的文本；null 原样返回
     */
    private String truncate(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        return value.substring(0, max);
    }

    /**
     * 归一化置信度到 0-1。
     *
     * @param jsonNode 置信度节点，可为 null 或非数值
     * @return 截断到 [0, 1] 的置信度；缺失或非数值按 0 处理，从而触发人工确认
     */
    private double normalizeConfidence(JsonNode jsonNode) {
        if (jsonNode == null || !jsonNode.isNumber()) {
            return 0D;
        }
        double value = jsonNode.asDouble();
        if (value < 0D) {
            return 0D;
        }
        if (value > 1D) {
            return 1D;
        }
        return value;
    }

    /**
     * 解析紧急度，复用枚举字典的严格解析。
     *
     * @param text 模型给出的紧急度文本
     * @return 紧急度枚举；空值或不在字典内返回 null
     */
    private Urgency parseUrgency(String text) {
        try {
            return Urgency.from(text);
        } catch (RuntimeException e) {
            log.warn("分类结果中的urgency不在字典内，解析失败");
            return null;
        }
    }

    /**
     * 解析故障分类，复用枚举字典的严格解析。
     *
     * @param text 模型给出的分类文本
     * @return 分类枚举；空值或不在字典内返回 null
     */
    private TicketCategory parseCategory(String text) {
        try {
            return TicketCategory.from(text);
        } catch (RuntimeException e) {
            log.warn("分类结果中的category不在字典内，解析失败");
            return null;
        }
    }

    /**
     * 读取字符串字段并去掉首尾空白。
     *
     * @param root  JSON 根节点
     * @param field 字段名
     * @return 字段文本；缺失、null 或非文本时返回 null
     */
    private String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull() || !node.isTextual()) {
            return null;
        }
        String value = node.asText().trim();
        return value.isEmpty() ? null : value;
    }

    /**
     * 从模型输出中截取 JSON 片段。
     *
     * <p>
     * 兼容两种常见脏输出：Markdown 代码块包裹、JSON 后追加解释文字。
     * 本场景的输出是扁平对象（没有嵌套），因此取第一个 <code>{</code> 到第一个
     * <code>}</code> 即可；如果将来字段里出现嵌套对象，这里必须改成配对扫描。
     * </p>
     *
     * @param rawOutput 模型原始输出
     * @return 可能为 JSON 的片段；找不到花括号时原样返回，交给 Jackson 报错
     */
    private String extractJson(String rawOutput) {
        String text = rawOutput.trim();
        int start = text.indexOf('{');
        int end = text.indexOf('}');
        if (start < 0 || end <= start) {
            return text;
        }
        return text.substring(start, end + 1);
    }
}
