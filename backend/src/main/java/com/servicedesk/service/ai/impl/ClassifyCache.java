package com.servicedesk.service.ai.impl;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import com.servicedesk.common.tenant.TenantContext;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 分类结果缓存：同一段报修内容 24 小时内不重复调用模型。
 *
 * <p>
 * 属于 AI 场景内部的支撑组件。缓存的是<b>模型原始输出文本</b>而不是解析后的对象：
 * 阈值或字典调整后重新解析即可，不会被历史缓存锁死；每次命中都会重新做字典校验。
 * </p>
 *
 * <p>
 * key 除标题与描述外还包含设备型号与图片地址。同一段文字换一张图、换一个设备，
 * 结论可能完全不同，只按「标题 + 描述」做 key 会把上一次的结论错误复用到新输入上。
 * </p>
 *
 * <p>
 * 缓存是加速手段而非正确性依赖：Redis 读写失败只记 warn 并降级为「本次不走缓存」，
 * 不阻塞分类，也不影响建单。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ClassifyCache {
    /** 缓存 key 前缀，与其他 Redis 命名空间隔离 */
    private static final String AI_CLASSIFY_KEY_PREFIX = "ai:classify:";

    /** 缓存有效期，与 AI 工程基线的 24 小时一致，避免 key 无限堆积 */
    private static final Duration TTL = Duration.ofHours(24);

    /** 拼接 key 时的字段分隔符，避免 ("ab","c") 与 ("a","bc") 拼出同一个 key */
    private static final char FIELD_SEPARATOR = '\u0001';

    /** Redis 字符串模板，只存文本，不序列化对象 */
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 按输入内容生成缓存 key。
     *
     * <p>
     * 用 SHA-256 摘要而不是原文：描述最长 5000 字，直接当 key 会让 Redis 体积失控；
     * 摘要也天然规避了用户输入里的控制字符。
     * </p>
     *
     * <p>
     * key 带租户段：相同文字在不同租户下可能对应不同设备档案与字典口径，
     * 共享缓存会把 A 租户的分类结论复用到 B 租户。形状为
     * {@code ai:classify:{tenantId}:{hash}}。
     * </p>
     *
     * @param title       标题
     * @param description 描述
     * @param deviceModel 设备型号，来自设备档案或空
     * @param imageUrls   图片地址，可为 null 或空
     * @return 带前缀的缓存 key
     */
    public String buildKey(String title, String description, String deviceModel, List<String> imageUrls) {
        StringBuilder sb = new StringBuilder()
                .append(title == null ? "" : title).append(FIELD_SEPARATOR)
                .append(description == null ? "" : description).append(FIELD_SEPARATOR)
                .append(deviceModel == null ? "" : deviceModel);
        if (imageUrls != null && !imageUrls.isEmpty()) {
            sb.append(FIELD_SEPARATOR).append(String.join(",", imageUrls));
        }
        return AI_CLASSIFY_KEY_PREFIX + TenantContext.getRequiredId() + ':' + sha256(sb.toString());
    }

    /**
     * 读取缓存的模型原始输出。
     *
     * @param key 缓存 key
     * @return 命中的原始输出；未命中或 Redis 不可用时为空
     */
    public Optional<String> findCachedOutput(String key) {
        try {
            return Optional.ofNullable(stringRedisTemplate.opsForValue().get(key));
        } catch (Exception e) {
            // Redis 挂掉只是变慢，不能让它把分类接口一起带崩
            log.warn("分类缓存读取失败，本次跳过缓存", e);
            return Optional.empty();
        }
    }

    /**
     * 写入模型原始输出，TTL 24 小时。
     *
     * @param key       缓存 key
     * @param rawOutput 模型原始输出文本，调用方保证已可解析
     */
    public void saveCachedOutput(String key, String rawOutput) {
        try {
            stringRedisTemplate.opsForValue().set(key, rawOutput, TTL);
        } catch (Exception e) {
            // 写失败只影响下一次是否复用，本次结果照常返回，因此不向上抛
            log.warn("分类缓存写入失败，本次结果照常返回", e);
        }
    }

    /**
     * 计算 SHA-256 十六进制摘要。
     *
     * @param value 待摘要文本
     * @return 小写十六进制摘要
     */
    private String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 是 JDK 必备算法，缺失说明运行环境被裁剪过，属于系统级故障
            throw new IllegalStateException("SHA-256不可用", e);
        }
    }
}
