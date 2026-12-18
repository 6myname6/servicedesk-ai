package com.servicedesk.entity.enums;

import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Agent 枚举契约测试。
 *
 * <p>
 * 属于枚举字典测试。运行状态、步骤类型与步骤状态直接写入 {@code agent_run.status}、
 * {@code agent_step.type} 与 {@code agent_step.status}，改名或删值会让历史轨迹无法归类，
 * 因此这里用字面量锁住取值；新增枚举时同步修改本测试与三份契约文档。
 * </p>
 */
class AgentEnumTest {

    /**
     * 运行状态四个取值与字典一致。
     */
    @Test
    @DisplayName("运行状态：四个取值与字典一致")
    void shouldKeepRunStatusValues() {
        List<String> names = Arrays.stream(AgentRunStatus.values()).map(Enum::name).toList();

        assertThat(names).containsExactlyInAnyOrder("RUNNING", "SUCCESS", "FAILED", "NEED_CONFIRM");
    }

    /**
     * 步骤类型两个取值与字典一致。
     */
    @Test
    @DisplayName("步骤类型：两个取值与字典一致")
    void shouldKeepStepTypeValues() {
        List<String> names = Arrays.stream(AgentStepType.values()).map(Enum::name).toList();

        assertThat(names).containsExactlyInAnyOrder("LLM", "TOOL");
    }

    /**
     * 步骤状态三个取值与字典一致。
     */
    @Test
    @DisplayName("步骤状态：三个取值与字典一致")
    void shouldKeepStepStatusValues() {
        List<String> names = Arrays.stream(AgentStepStatus.values()).map(Enum::name).toList();

        assertThat(names).containsExactlyInAnyOrder("OK", "FAILED", "BLOCKED");
    }
}
