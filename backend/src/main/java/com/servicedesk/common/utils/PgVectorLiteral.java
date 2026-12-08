package com.servicedesk.common.utils;

/**
 * pgvector 文本字面量转换。
 *
 * <p>
 * 属于公共工具：索引写入与检索查询都要把 {@code float[]} 转成 {@code [v1,v2,...]}，
 * 两处各写一份会在维度或格式调整时漂移。
 * </p>
 */
public final class PgVectorLiteral {

    /**
     * 工具类不允许实例化。
     */
    private PgVectorLiteral() {
    }

    /**
     * 把向量转成 pgvector 可解析的字面量。
     *
     * <p>
     * 直接输出 {@code Float#toString}：pgvector 的 {@code vector_in} 用 {@code strtod} 解析，
     * 接受 {@code 1.0E-4} 这类科学计数法，不需要额外做定点格式化。
     * </p>
     *
     * @param vector 向量，长度必须与列的维度（1024）一致
     * @return 形如 {@code [0.1,0.2]} 的字符串
     */
    public static String of(float[] vector) {
        StringBuilder sb = new StringBuilder(vector.length * 12).append('[');
        for (int i = 0; i < vector.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(vector[i]);
        }
        return sb.append(']').toString();
    }
}
