package com.servicedesk.service.ai.agent.tool;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.WarrantyStatus;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 设备查询只读工具（{@code get_device}，接口文档附录 A.19）。
 *
 * <p>
 * 属于 Agent 工具层，只读、可直接执行。按当前租户（持久层租户条件注入）与序列号查询设备，
 * 返回型号、保修到期日、按注入 {@link Clock} 实时计算的保修状态（已过保 / 保修中 / 未登记）
 * 与所属客户名称；不返回联系人、电话等敏感字段。
 * </p>
 *
 * <p>
 * IO 与口径：每次调用最多 2 次单表查询（设备、客户），不写库。序列号不存在或跨租户统一返回
 * 同一段「未找到」文案，不泄露设备是否存在；数据库异常返回 {@code FAILED} observation。
 * </p>
 *
 * <p>
 * 依赖方向：只依赖 {@link DeviceMapper}、{@link CustomerMapper} 与 {@link Clock}，
 * 不依赖业务 Service，不信任模型参数中的身份字段。
 * </p>
 */
@Slf4j
@Component
@Order(2)
@RequiredArgsConstructor
public class GetDeviceTool implements AgentTool {

    /** 工具名，与接口文档附录 A.19 一致 */
    public static final String TOOL_NAME = "get_device";

    /** 设备 Mapper，按序列号查询当前租户设备 */
    private final DeviceMapper deviceMapper;

    /** 客户 Mapper，回填设备所属客户名称 */
    private final CustomerMapper customerMapper;

    /** 业务时钟，保修状态按注入时钟的当天计算，禁止无参 now() */
    private final Clock clock;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "按设备序列号查询设备档案，返回型号、保修到期日、保修状态（已过保/保修中/未登记）与所属客户名称。";
    }

    @Override
    public String parametersSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "serialNo": {"type": "string", "description": "设备序列号"}
                  },
                  "required": ["serialNo"]
                }
                """;
    }

    @Override
    public boolean isWrite() {
        return false;
    }

    @Override
    public Set<Role> allowedRoles() {
        return Set.of(Role.REPORTER, Role.ENGINEER, Role.SUPERVISOR, Role.ADMIN);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
        JsonNode serialNoNode = arguments.get("serialNo");
        String serialNo = serialNoNode != null && serialNoNode.isTextual() ? serialNoNode.asText().strip() : "";
        if (serialNo.isEmpty()) {
            return AgentToolResult.failed("参数校验失败（400）：serialNo 不能为空", "serialNo 为空");
        }
        try {
            List<Device> devices = deviceMapper.selectList(
                    Wrappers.<Device>lambdaQuery().eq(Device::getSerialNo, serialNo));
            if (devices.isEmpty()) {
                return AgentToolResult.ok(notFoundSummary(serialNo));
            }
            Device device = devices.get(0);
            Customer customer = device.getCustomerId() == null ? null
                    : customerMapper.selectById(device.getCustomerId());
            LocalDate today = LocalDate.now(clock);
            WarrantyStatus warrantyStatus = WarrantyStatus.of(device.getWarrantyEnd(), today);
            String summary = "设备型号：" + displayOrUnknown(device.getModel())
                    + "；序列号：" + device.getSerialNo()
                    + "；保修到期日：" + (device.getWarrantyEnd() == null ? "未登记" : device.getWarrantyEnd())
                    + "；保修状态：" + warrantyLabel(warrantyStatus)
                    + "；所属客户：" + (customer == null ? "未知" : customer.getName());
            return AgentToolResult.ok(summary);
        } catch (RuntimeException e) {
            // 租户上下文缺失或数据库异常统一转为 FAILED observation，不向上抛 500
            log.warn("设备查询工具执行失败，runId={}，stepNo={}", context.runId(), context.stepNo(), e);
            return AgentToolResult.failed("设备查询暂不可用，请稍后重试。", "设备查询失败");
        }
    }

    /**
     * 构造与「不存在」一致的未找到文案，跨租户与不存在共用。
     *
     * @param serialNo 序列号
     * @return 未找到摘要
     */
    private String notFoundSummary(String serialNo) {
        return "未找到序列号为 " + serialNo + " 的设备。";
    }

    /**
     * 把保修状态翻译为中文展示文案。
     *
     * @param status 保修状态枚举
     * @return 中文状态文案：已过保 / 保修中 / 未登记
     */
    private String warrantyLabel(WarrantyStatus status) {
        return switch (status) {
            case IN_WARRANTY -> "保修中";
            case EXPIRED -> "已过保";
            case UNKNOWN -> "未登记";
        };
    }

    /**
     * 空值归一为「未知」，避免摘要出现 null。
     *
     * @param value 原值，可为 null
     * @return 去空白后的值；空白返回「未知」
     */
    private String displayOrUnknown(String value) {
        if (value == null) {
            return "未知";
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? "未知" : stripped;
    }
}
