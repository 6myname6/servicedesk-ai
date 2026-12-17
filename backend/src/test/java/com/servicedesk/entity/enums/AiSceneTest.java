package com.servicedesk.entity.enums;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 场景枚举契约测试。
 *
 * <p>
 * 属于枚举字典测试。枚举名直接写入 {@code llm_call.scene}，改名或删值会让历史数据
 * 无法归类，因此这里用字面量锁住八个取值；新增场景时同步修改本测试与三份契约文档。
 * </p>
 */
class AiSceneTest {

  /**
   * 八个场景名与字典一致；顺序不算契约，所以用无序断言。
   */
  @Test
  @DisplayName("场景枚举：八个取值与字典一致")
  void shouldKeepContractValues() {
    List<String> names = Arrays.stream(AiScene.values())
        .map(Enum::name)
        .toList();

    assertThat(names).containsExactlyInAnyOrder(
        "CLASSIFY", "SUGGEST", "RAG", "AGENT", "NL2SQL", "SUMMARY", "EMBEDDING", "PREPROCESS");
  }
}
