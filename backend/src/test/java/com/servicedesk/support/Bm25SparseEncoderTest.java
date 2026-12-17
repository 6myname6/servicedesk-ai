package com.servicedesk.support;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.service.support.Bm25SparseEncoder;
import com.servicedesk.service.support.Bm25SparseEncoder.SparseVector;

/**
 * BM25 稀疏向量编码器单元测试：不启动 Spring，不访问外部依赖。
 *
 * <p>
 * 守住四件事：空输入返回空稀疏向量、同一文本多次编码结果完全一致、
 * 同一词项在不同文本中映射到同一 index、词频按出现次数累计。
 * </p>
 */
class Bm25SparseEncoderTest {

    /** 被测编码器。 */
    private final Bm25SparseEncoder encoder = new Bm25SparseEncoder();

    /**
     * 空值、空白与纯标点输入不产生词项。
     */
    @Test
    @DisplayName("编码：空输入与纯标点返回空稀疏向量")
    void shouldReturnEmptyForBlankInput() {
        assertThat(encoder.encode(null).isEmpty()).isTrue();
        assertThat(encoder.encode("   ").isEmpty()).isTrue();
        assertThat(encoder.encode("，。！？").isEmpty()).isTrue();
    }

    /**
     * 同一文本重复编码必须得到完全一致的 indices 与 values。
     */
    @Test
    @DisplayName("编码：同一文本多次编码结果稳定")
    void shouldEncodeStablyForSameText() {
        SparseVector first = encoder.encode("空压机轴承间隙超标时应更换轴承");
        SparseVector second = encoder.encode("空压机轴承间隙超标时应更换轴承");

        assertThat(first.isEmpty()).isFalse();
        assertThat(first.indices()).containsExactlyElementsOf(second.indices());
        assertThat(first.values()).containsExactlyElementsOf(second.values());
    }

    /**
     * 同一词项在不同文本中必须映射到同一 index，且输出按 index 升序。
     */
    @Test
    @DisplayName("编码：同一词项映射到同一 index 且按 index 升序")
    void shouldMapSameTermToSameIndex() {
        SparseVector left = encoder.encode("空压机 轴承");
        SparseVector right = encoder.encode("轴承 空压机");

        assertThat(left.indices()).isEqualTo(right.indices());
        assertThat(left.indices()).isSorted();
        assertThat(left.indices()).containsExactlyElementsOf(right.indices());
    }

    /**
     * 同一词项重复出现时词频累计为 2。
     */
    @Test
    @DisplayName("编码：同一词项重复出现时词频累计")
    void shouldAccumulateTermFrequency() {
        SparseVector once = encoder.encode("空压机");
        SparseVector twice = encoder.encode("空压机 空压机");

        assertThat(once.indices()).hasSize(1);
        assertThat(twice.indices()).containsExactly(once.indices().get(0));
        assertThat(twice.values()).containsExactly(2F);
    }
}
