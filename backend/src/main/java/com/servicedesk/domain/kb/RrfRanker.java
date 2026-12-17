package com.servicedesk.domain.kb;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.servicedesk.entity.kb.KbChunkHit;

/**
 * 倒数排名融合（RRF）：把向量召回与关键词召回合成一个有序列表。
 *
 * <p>
 * 属于领域层的纯规则，不依赖 Spring、不访问数据库，边界由单测覆盖。
 * 只用名次、不用原始分数，避免「余弦相似度」与「trigram 相似度」量纲不同带来的权重调参；
 * 公式为 {@code score = Σ 1 / (k + rank)}，rank 从 1 起。
 * </p>
 *
 * <p>
 * 同一分块在两路都命中时分数叠加，得到比单路命中更高的优先级；
 * 融合分数只用于排序，对外展示的仍是 {@link KbChunkHit#getScore()} 里的原始相似度。
 * </p>
 */
public final class RrfRanker {

    /** 平滑常数，取论文默认值 60：越大越弱化头部名次之间的差距 */
    private static final int SMOOTHING = 60;

    /**
     * 工具类不允许实例化。
     */
    private RrfRanker() {
    }

    /**
     * 融合两路召回结果。
     *
     * <p>
     * 排序用稳定排序，分数相同时保持「先出现在向量路」的顺序，保证同一输入的结果可复现。
     * </p>
     *
     * @param vectorHits  向量召回，按相似度倒序
     * @param keywordHits 关键词召回，按相似度倒序
     * @param topK        最终保留条数
     * @return 融合后的分块，按 RRF 分数倒序；同一分块只出现一次
     */
    public static List<KbChunkHit> merge(List<KbChunkHit> vectorHits, List<KbChunkHit> keywordHits, int topK) {
        Map<String, Double> scores = new LinkedHashMap<>();
        Map<String, KbChunkHit> hits = new LinkedHashMap<>();
        accumulate(vectorHits, scores, hits);
        accumulate(keywordHits, scores, hits);
        List<String> ordered = new ArrayList<>(scores.keySet());
        ordered.sort((left, right) -> Double.compare(scores.get(right), scores.get(left)));
        List<KbChunkHit> result = new ArrayList<>();
        for (String id : ordered) {
            if (result.size() >= topK) {
                break;
            }
            result.add(hits.get(id));
        }
        return result;
    }

    /**
     * 累加单路召回的名次分数，同时保留先出现的命中对象（两路字段一致）。
     *
     * @param source 单路召回结果，按名次倒序
     * @param scores 分块 ID → RRF 分数
     * @param hits   分块 ID → 命中对象
     */
    private static void accumulate(List<KbChunkHit> source, Map<String, Double> scores, Map<String, KbChunkHit> hits) {
        for (int i = 0; i < source.size(); i++) {
            KbChunkHit hit = source.get(i);
            scores.merge(hit.getId(), 1.0 / (SMOOTHING + i + 1), Double::sum);
            hits.putIfAbsent(hit.getId(), hit);
        }
    }
}
