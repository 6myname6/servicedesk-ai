package com.servicedesk.service.support;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.huaban.analysis.jieba.JiebaSegmenter;
import com.huaban.analysis.jieba.JiebaSegmenter.SegMode;
import com.huaban.analysis.jieba.SegToken;

/**
 * BM25 稀疏向量编码器：中文分词、词项映射与词频统计。
 *
 * <p>
 * 属于检索支撑组件。Qdrant 的 BM25 通过稀疏向量 + {@code modifier: idf} 实现，
 * 服务端不做中文分词，因此写入与查询必须在客户端共用同一分词器、同一词项映射与同一 TF 计算，
 * 否则两端口径不一致会导致关键词召回为空。
 * </p>
 *
 * <p>
 * 词项到 sparse index 的映射使用 FNV-1a 32 位稳定哈希，同一词在任意进程与任意时刻都落到同一 index；
 * 输出按 index 升序排列，保证同一输入得到完全一致的稀疏向量。
 * </p>
 */
@Component
public class Bm25SparseEncoder {

    /** 标点、符号与空白组成的词项过滤正则，这类词项不携带检索语义。 */
    private static final Pattern PUNCTUATION = Pattern.compile("^[\\p{P}\\p{S}\\s]+$");

    /** FNV-1a 32 位偏移基数。 */
    private static final int FNV_OFFSET_BASIS = 0x811c9dc5;

    /** FNV-1a 32 位质数。 */
    private static final int FNV_PRIME = 0x01000193;

    /** 中文分词器，写入与查询共用同一实例。 */
    private final JiebaSegmenter segmenter = new JiebaSegmenter();

    /**
     * 把文本编码为 BM25 稀疏向量。
     *
     * <p>
     * 先按搜索模式分词，过滤纯标点与空白，统一转小写后按词项累计词频；
     * 空文本或分词后无有效词项时返回空稀疏向量，调用方据此跳过关键词路。
     * </p>
     *
     * @param text 原始文本，可为 null
     * @return 稀疏向量，indices 与 values 一一对应且按 index 升序
     */
    public SparseVector encode(String text) {
        if (text == null || text.isBlank()) {
            return SparseVector.empty();
        }
        Map<Integer, Float> weights = new TreeMap<>();
        for (SegToken token : segmenter.process(text, SegMode.SEARCH)) {
            String word = normalize(token.word);
            if (word.isEmpty() || PUNCTUATION.matcher(word).matches()) {
                continue;
            }
            weights.merge(stableIndex(word), 1F, Float::sum);
        }
        if (weights.isEmpty()) {
            return SparseVector.empty();
        }
        List<Integer> indices = new ArrayList<>(weights.size());
        List<Float> values = new ArrayList<>(weights.size());
        weights.forEach((index, value) -> {
            indices.add(index);
            values.add(value);
        });
        return new SparseVector(List.copyOf(indices), List.copyOf(values));
    }

    /**
     * 归一化词项：去首尾空白并转小写，避免英文大小写与空格造成词项分裂。
     *
     * @param word 分词结果，可为 null
     * @return 归一化后的词项；空值返回空串
     */
    private String normalize(String word) {
        return word == null ? "" : word.strip().toLowerCase(Locale.ROOT);
    }

    /**
     * 计算词项的稳定 sparse index：FNV-1a 哈希后取非负 31 位。
     *
     * @param word 归一化后的词项
     * @return 非负整数 index
     */
    private int stableIndex(String word) {
        int hash = FNV_OFFSET_BASIS;
        for (int i = 0; i < word.length(); i++) {
            hash ^= word.charAt(i);
            hash *= FNV_PRIME;
        }
        return hash & 0x7fffffff;
    }

    /**
     * 稀疏向量结果：indices 与 values 等长且一一对应。
     *
     * @param indices 词项映射后的 sparse index，按升序排列
     * @param values  对应词频（TF），与 indices 等长
     */
    public record SparseVector(List<Integer> indices, List<Float> values) {

        /** 空稀疏向量常量，表示文本中没有可召回词项。 */
        private static final SparseVector EMPTY = new SparseVector(List.of(), List.of());

        /**
         * 取空稀疏向量。
         *
         * @return 空稀疏向量
         */
        public static SparseVector empty() {
            return EMPTY;
        }

        /**
         * 是否为空稀疏向量。
         *
         * @return true 表示没有任何词项
         */
        public boolean isEmpty() {
            return indices.isEmpty();
        }
    }
}
