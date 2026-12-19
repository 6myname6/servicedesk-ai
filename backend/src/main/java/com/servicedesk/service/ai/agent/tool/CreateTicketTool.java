package com.servicedesk.service.ai.agent.tool;

import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.ticket.TicketCreateRequest;
import com.servicedesk.entity.Customer;
import com.servicedesk.entity.Device;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketCategory;
import com.servicedesk.entity.enums.Urgency;
import com.servicedesk.mapper.CustomerMapper;
import com.servicedesk.mapper.DeviceMapper;
import com.servicedesk.service.TicketService;
import com.servicedesk.vo.TicketDetailVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 建单写工具（{@code create_ticket}，接口文档附录 A.19）。
 *
 * <p>
 * 属于 Agent 工具层，写操作。挂起前在 {@link #prepare} 中做参数与客户/设备归属预校验并生成
 * 人类可读影响说明；确认后由 {@link #execute} 组装 {@link TicketCreateRequest} 调用
 * {@link TicketService#create}，完整复用既有客户/设备校验、工单号生成、SLA 双 deadline、
 * {@code NEW} 状态与建单事件，不绕过任何业务规则。
 * </p>
 *
 * <p>
 * 身份口径：报修人取服务端 {@code UserContext}，模型传入的 {@code userId}/{@code reporterId}
 * 已在注册表归一化时丢弃；不向模型暴露附件与状态字段。业务校验失败返回 {@code FAILED} 摘要，
 * 不抛 500，也不产生半张工单（建单由 {@code TicketService} 事务保证）。
 * </p>
 */
@Slf4j
@Component
@Order(4)
@RequiredArgsConstructor
public class CreateTicketTool implements AgentTool {

    /** 工具名，与接口文档附录 A.19 一致 */
    public static final String TOOL_NAME = "create_ticket";

    /** 标题最大长度，与工单表字段及建单入参一致 */
    private static final int TITLE_MAX_LENGTH = 128;

    /** 描述最大长度，与工单表字段及建单入参一致 */
    private static final int DESCRIPTION_MAX_LENGTH = 5000;

    /** 客户 Mapper，用于挂起前校验客户并生成影响说明 */
    private final CustomerMapper customerMapper;

    /** 设备 Mapper，用于挂起前校验设备归属并生成影响说明 */
    private final DeviceMapper deviceMapper;

    /** 工单业务服务，确认后执行真实建单并复用全部既有规则 */
    private final TicketService ticketService;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "为客户创建报修工单；需提供客户 ID、标题与问题描述，可选设备、分类与紧急度。"
                + "该操作不会立即执行，需等待用户确认。";
    }

    @Override
    public String parametersSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "customerId": {"type": "integer", "description": "客户 ID，必填"},
                    "deviceId": {"type": "integer", "description": "设备 ID，可选，必须属于该客户"},
                    "title": {"type": "string", "description": "工单标题，必填"},
                    "description": {"type": "string", "description": "问题描述，必填"},
                    "category": {
                      "type": "string",
                      "enum": ["HARDWARE", "SOFTWARE", "CONSUMABLE", "INSTALL", "COMPLAINT", "OTHER"],
                      "description": "故障分类，可选，缺省 OTHER"
                    },
                    "urgency": {
                      "type": "string",
                      "enum": ["P0", "P1", "P2", "P3"],
                      "description": "紧急度，可选，缺省 P2"
                    }
                  },
                  "required": ["customerId", "title", "description"]
                }
                """;
    }

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public Set<Role> allowedRoles() {
        return Set.of(Role.REPORTER, Role.ENGINEER, Role.SUPERVISOR, Role.ADMIN);
    }

    @Override
    public AgentToolResult prepare(AgentToolContext context, JsonNode arguments) {
        String validationError = validateArguments(arguments);
        if (validationError != null) {
            return AgentToolResult.failed("参数校验失败（400）：" + validationError, validationError);
        }
        long customerId = arguments.get("customerId").asLong();
        Customer customer = customerMapper.selectById(customerId);
        if (customer == null) {
            return AgentToolResult.failed("参数校验失败（400）：客户不存在", "客户不存在");
        }
        Device device = null;
        if (arguments.has("deviceId")) {
            long deviceId = arguments.get("deviceId").asLong();
            device = deviceMapper.selectById(deviceId);
            if (device == null || !Long.valueOf(customerId).equals(device.getCustomerId())) {
                return AgentToolResult.failed("参数校验失败（400）：设备不存在或不属于该客户",
                        "设备不存在或不属于该客户");
            }
        }
        String urgency;
        try {
            urgency = Urgency.fromOrDefault(text(arguments, "urgency")).name();
        } catch (BusinessException e) {
            return AgentToolResult.failed("参数校验失败（400）：" + e.getMessage(), e.getMessage());
        }
        StringBuilder summary = new StringBuilder("将为客户『").append(customer.getName()).append("』创建 ")
                .append(urgency).append(" 工单，标题：").append(text(arguments, "title"))
                .append("，设备：").append(device == null ? "无" : device.getSerialNo());
        return AgentToolResult.ok(summary.toString());
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
        String validationError = validateArguments(arguments);
        if (validationError != null) {
            return AgentToolResult.failed("参数校验失败（400）：" + validationError, validationError);
        }
        TicketCreateRequest request = new TicketCreateRequest();
        request.setCustomerId(arguments.get("customerId").asLong());
        if (arguments.has("deviceId")) {
            request.setDeviceId(arguments.get("deviceId").asLong());
        }
        request.setTitle(text(arguments, "title"));
        request.setDescription(text(arguments, "description"));
        if (arguments.has("category")) {
            request.setCategory(text(arguments, "category"));
        }
        if (arguments.has("urgency")) {
            request.setUrgency(text(arguments, "urgency"));
        }
        try {
            TicketDetailVO detail = ticketService.create(request);
            return AgentToolResult.ok("已创建工单 " + detail.getTicketNo() + "。");
        } catch (BusinessException e) {
            log.warn("Agent建单失败，runId={}，stepNo={}，reason={}", context.runId(), context.stepNo(),
                    e.getMessage());
            return AgentToolResult.failed("建单失败：" + e.getMessage(), e.getMessage());
        } catch (RuntimeException e) {
            log.error("Agent建单异常，runId={}，stepNo={}", context.runId(), context.stepNo(), e);
            return AgentToolResult.failed("建单失败，请稍后重试。", "建单异常");
        }
    }

    /**
     * 校验必填字段与格式，返回可读错误或 null。
     *
     * <p>
     * 注册表已做 Schema 校验，这里再校验一次用于防御直接调用与保证空白/长度口径与建单接口一致。
     * </p>
     *
     * @param arguments 归一化后的入参 JSON
     * @return 错误信息；校验通过返回 null
     */
    private String validateArguments(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            return "参数格式错误：应为 JSON 对象";
        }
        JsonNode customerIdNode = arguments.get("customerId");
        if (customerIdNode == null || !customerIdNode.isIntegralNumber() || customerIdNode.asLong() <= 0) {
            return "customerId 必须为正整数";
        }
        JsonNode deviceIdNode = arguments.get("deviceId");
        if (deviceIdNode != null && (!deviceIdNode.isIntegralNumber() || deviceIdNode.asLong() <= 0)) {
            return "deviceId 必须为正整数";
        }
        String title = text(arguments, "title");
        if (title.isEmpty()) {
            return "标题不能为空";
        }
        if (title.length() > TITLE_MAX_LENGTH) {
            return "标题不能超过 " + TITLE_MAX_LENGTH + " 位";
        }
        String description = text(arguments, "description");
        if (description.isEmpty()) {
            return "描述不能为空";
        }
        if (description.length() > DESCRIPTION_MAX_LENGTH) {
            return "描述不能超过 " + DESCRIPTION_MAX_LENGTH + " 位";
        }
        try {
            TicketCategory.fromOrDefault(text(arguments, "category"));
            Urgency.fromOrDefault(text(arguments, "urgency"));
        } catch (BusinessException e) {
            return e.getMessage();
        }
        return null;
    }

    /**
     * 读取文本字段并去首尾空白；缺失或非文本返回空串。
     *
     * @param arguments 入参 JSON
     * @param fieldName 字段名
     * @return 去空白后的文本
     */
    private String text(JsonNode arguments, String fieldName) {
        JsonNode node = arguments == null ? null : arguments.get(fieldName);
        return node != null && node.isTextual() ? node.asText().strip() : "";
    }
}
