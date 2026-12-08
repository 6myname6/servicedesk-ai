package com.servicedesk.service.ai.impl;

import java.util.List;

import org.springframework.stereotype.Component;

import com.servicedesk.entity.Device;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.AiScene;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.service.ai.impl.PromptLoader.Section;
import com.servicedesk.vo.CitationVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 知识推荐场景的提示词组装器（接口 7.2）。
 *
 * <p>
 * 属于 AI 场景内部的支撑组件：system 段来自 {@code prompts/suggest.md}，
 * user 段由工单信息与检索引用在代码里拼装。放在这里而不是 Service，
 * 是为了让「提示词长什么样」与「推荐怎么编排」两件事分开，改动互不影响。
 * </p>
 *
 * <p>
 * user 段不做模板占位符替换：引用是列表，模板里写死的 {@code [1] {title}} 只能覆盖第一条，
 * 且文章标题与工单标题会同名串值；直接拼装反而更短、更不容易错。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SuggestPromptLoader {

    /** 工单未关联设备时的展示值，避免把字面量 null 拼进提示词 */
    private static final String NO_DEVICE = "未关联设备";

    /** 提示词装载器，只负责读文件 */
    private final PromptLoader promptLoader;

    /** 设备 Mapper，只用于把工单上的设备 ID 折算成型号 */
    private final DeviceMapper deviceMapper;

    /**
     * 取 system 段。
     *
     * @return 角色与输出约束
     */
    public String system() {
        return promptLoader.loadSection(AiScene.SUGGEST, Section.SYSTEM);
    }

    /**
     * 拼 user 段：工单信息 + 带编号的参考资料。
     *
     * <p>
     * 编号从 1 起、顺序与 citations 一致，模型回答里的 {@code [n]} 才能被前端对上引用。
     * 片段取 {@link CitationVO#getSnippet()} 而不是整块正文，控制提示词长度。
     * </p>
     *
     * @param ticket    工单实体
     * @param citations 检索到的引用，非空
     * @return 用户提示词
     */
    public String user(Ticket ticket, List<CitationVO> citations) {
        StringBuilder builder = new StringBuilder("【工单信息】\n");
        builder.append("标题：").append(nullToEmpty(ticket.getTitle())).append('\n');
        builder.append("描述：").append(nullToEmpty(ticket.getDescription())).append('\n');
        builder.append("设备：").append(resolveDeviceModel(ticket.getDeviceId())).append("\n\n");
        builder.append("【参考资料】\n");
        for (int i = 0; i < citations.size(); i++) {
            CitationVO citation = citations.get(i);
            builder.append('[').append(i + 1).append("] ").append(nullToEmpty(citation.getTitle()));
            if (citation.getHeading() != null && !citation.getHeading().isBlank()) {
                builder.append(" > ").append(citation.getHeading());
            }
            builder.append('\n').append(nullToEmpty(citation.getSnippet())).append('\n');
        }
        return builder.toString().strip();
    }

    /**
     * 把设备 ID 折算成型号。
     *
     * <p>
     * 设备可能已被删除或本来就没选，此时统一按「未关联设备」传给模型，不抛 404——
     * 工单本身能看，设备信息只是提示词的辅助上下文。
     * </p>
     *
     * @param deviceId 设备 ID，可为 null
     * @return 设备型号；取不到时返回固定文案
     */
    private String resolveDeviceModel(Long deviceId) {
        if (deviceId == null) {
            return NO_DEVICE;
        }
        Device device = deviceMapper.selectById(deviceId);
        if (device == null || device.getModel() == null || device.getModel().isBlank()) {
            log.warn("知识推荐读取设备型号失败，按未关联设备处理，deviceId={}", deviceId);
            return NO_DEVICE;
        }
        return device.getModel();
    }

    /**
     * null 转空串，避免字符串拼接出现字面量 {@code null}。
     *
     * @param value 原值
     * @return 原值或空串
     */
    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
