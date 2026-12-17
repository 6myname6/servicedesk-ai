package com.servicedesk.service.ai.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.servicedesk.entity.Device;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.service.ai.impl.PromptLoader.Section;
import com.servicedesk.vo.CitationVO;

/**
 * 知识推荐提示词组装器测试。
 *
 * <p>
 * 属于纯单测：system 段用替身，user 段只验证拼装规则——编号顺序、空值处理与设备型号，
 * 不启动 Spring，也不连库。
 * </p>
 */
class SuggestPromptLoaderTest {

    /** 提示词装载器替身 */
    private PromptLoader promptLoader;

    /** 设备 Mapper 替身 */
    private DeviceMapper deviceMapper;

    /** 被测对象 */
    private SuggestPromptLoader suggestPromptLoader;

    /**
     * 组装被测对象，system 段固定返回占位文本。
     */
    @BeforeEach
    void setUp() {
        promptLoader = mock(PromptLoader.class);
        deviceMapper = mock(DeviceMapper.class);
        suggestPromptLoader = new SuggestPromptLoader(promptLoader, deviceMapper);
        when(promptLoader.loadSection(AiScene.SUGGEST, Section.SYSTEM)).thenReturn("SYSTEM");
    }

    /**
     * 正常拼装：工单三要素齐全，引用按编号顺序排列。
     */
    @Test
    @DisplayName("提示词：工单信息与编号引用按顺序拼装")
    void shouldBuildUserPromptWithOrderedCitations() {
        String prompt = suggestPromptLoader.user(ticket(), List.of(
                citation("空压机异响排查手册", "3.2 轴承检查", "轴承间隙超过 0.1mm 时应更换"),
                citation("SLA 管理办法", null, "P1：30 分钟响应，4 小时解决")));

        assertThat(prompt).startsWith("【工单信息】");
        assertThat(prompt).contains("标题：空压机异响");
        assertThat(prompt).contains("描述：运行时有金属摩擦声");
        assertThat(prompt).contains("设备：未关联设备");
        assertThat(prompt).contains("【参考资料】");
        assertThat(prompt).contains("[1] 空压机异响排查手册 > 3.2 轴承检查\n轴承间隙超过 0.1mm 时应更换");
        assertThat(prompt).contains("[2] SLA 管理办法\nP1：30 分钟响应，4 小时解决");
        assertThat(prompt).doesNotContain("null");
        assertThat(prompt.indexOf("[1]")).isLessThan(prompt.indexOf("[2]"));
    }

    /**
     * 章节为空时只输出文章标题，不拼出 {@code 标题 > null}。
     */
    @Test
    @DisplayName("提示词：章节为空时不拼分隔符")
    void shouldSkipSeparatorWhenHeadingMissing() {
        String prompt = suggestPromptLoader.user(ticket(), List.of(citation("手册", null, "片段")));

        assertThat(prompt).contains("[1] 手册\n片段");
        assertThat(prompt).doesNotContain(" > null").doesNotContain("null");
    }

    /**
     * 工单关联设备时取设备档案里的型号。
     */
    @Test
    @DisplayName("提示词：关联设备时输出设备型号")
    void shouldFillDeviceModel() {
        Ticket ticket = ticket();
        ticket.setDeviceId(9L);
        Device device = new Device();
        device.setModel("AC-200");
        when(deviceMapper.selectById(9L)).thenReturn(device);

        String prompt = suggestPromptLoader.user(ticket, List.of(citation("手册", null, "片段")));

        assertThat(prompt).contains("设备：AC-200");
    }

    /**
     * 设备已删除时退化为「未关联设备」，不抛异常。
     */
    @Test
    @DisplayName("提示词：设备不存在时按未关联设备处理")
    void shouldFallbackWhenDeviceMissing() {
        Ticket ticket = ticket();
        ticket.setDeviceId(9L);
        when(deviceMapper.selectById(9L)).thenReturn(null);

        String prompt = suggestPromptLoader.user(ticket, List.of(citation("手册", null, "片段")));

        assertThat(prompt).contains("设备：未关联设备");
    }

    /**
     * system 段直接来自装载器，不在组装器里重新拼。
     */
    @Test
    @DisplayName("提示词：system 段原样取自装载器")
    void shouldReturnSystemFromLoader() {
        assertThat(suggestPromptLoader.system()).isEqualTo("SYSTEM");
    }

    /**
     * 造一张工单，未关联设备。
     *
     * @return 工单实体
     */
    private Ticket ticket() {
        Ticket ticket = new Ticket();
        ticket.setId(1L);
        ticket.setTitle("空压机异响");
        ticket.setDescription("运行时有金属摩擦声");
        return ticket;
    }

    /**
     * 造一条引用。
     *
     * @param title   文章标题
     * @param heading 章节标题，可为 null
     * @param snippet 片段
     * @return 引用对象
     */
    private CitationVO citation(String title, String heading, String snippet) {
        return CitationVO.builder()
                .articleId(11L)
                .title(title)
                .chunkId("chunk-1101")
                .heading(heading)
                .snippet(snippet)
                .score(0.87)
                .build();
    }
}
