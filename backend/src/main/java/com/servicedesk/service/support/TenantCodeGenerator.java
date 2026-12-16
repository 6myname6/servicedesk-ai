package com.servicedesk.service.support;

import java.util.Locale;
import java.util.UUID;

import org.springframework.stereotype.Component;

/**
 * 企业编码生成器。
 *
 * <p>
 * 属于业务支撑层，只负责「按企业名称生成一个候选编码」，不查库、不校验唯一性。
 * 唯一性由调用方查重 + {@code tenant.uk_code} 兜底，冲突时重新生成。
 * </p>
 *
 * <p>
 * 规则：取名称中的 ASCII 字母数字作为可读前缀（最长 20 位），不足 3 位时回退为
 * {@code t + 时间戳}，再追加 4 位随机后缀。例如 {@code Acme 售后 → acme-3f9c}、
 * {@code 售后一组 → t1f4pnz7z0-8ab1}。结果满足 {@code ^[a-z0-9-]{3,32}$}。
 * </p>
 */
@Component
public class TenantCodeGenerator {

    /** 可读前缀最大长度，给分隔符与随机后缀留出空间。 */
    private static final int MAX_PREFIX_LENGTH = 20;

    /** 随机后缀长度。 */
    private static final int SUFFIX_LENGTH = 4;

    /** 编码允许的最大长度，与 {@code tenant.code} 列宽一致。 */
    private static final int MAX_CODE_LENGTH = 32;

    /**
     * 按企业名称生成候选编码。
     *
     * @param name 企业名称，可为空
     * @return 满足 {@code ^[a-z0-9-]{3,32}$} 的候选编码
     */
    public String generate(String name) {
        String readable = toReadablePrefix(name);
        String prefix = readable.length() >= 3 ? readable
                : "t" + Long.toString(System.currentTimeMillis(), 36);
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, SUFFIX_LENGTH);
        String code = prefix + "-" + suffix;
        return code.length() > MAX_CODE_LENGTH ? code.substring(0, MAX_CODE_LENGTH) : code;
    }

    /**
     * 把企业名称归一化为可读前缀：只保留小写字母与数字，其余折叠为短横线。
     *
     * @param name 企业名称
     * @return 长度不超过 20、首尾无短横线的前缀，可能为空串
     */
    private String toReadablePrefix(String name) {
        if (name == null) {
            return "";
        }
        String normalized = name.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "-")
                .replaceAll("^-+|-+$", "");
        if (normalized.length() > MAX_PREFIX_LENGTH) {
            normalized = normalized.substring(0, MAX_PREFIX_LENGTH).replaceAll("-+$", "");
        }
        return normalized;
    }
}
