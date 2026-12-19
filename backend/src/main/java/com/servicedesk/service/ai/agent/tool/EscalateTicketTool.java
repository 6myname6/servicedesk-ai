package com.servicedesk.service.ai.agent.tool;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.TicketEvent;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketEventType;
import com.servicedesk.mapper.TicketEventMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.support.TicketAccessGuard;
import com.servicedesk.service.support.TicketScopeResolver;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 工单升级写工具（{@code escalate_ticket}，接口文档附录 A.19）。
 *
 * <p>
 * 属于 Agent 工具层，写操作，仅 {@code ENGINEER} / {@code SUPERVISOR} / {@code ADMIN} 可用。
 * 挂起前在 {@link #prepare} 中校验数据范围并生成影响说明；确认后由 {@link #execute} 按既有
 * {@code ticket_event} 规则追加一条 {@code ESCALATE} 事件：{@code operator_id} 为当前用户，
 * {@code content} 含升级原因，{@code metadata} 记录 {@code escalationType=MANUAL} 与原因，
 * 不新增或修改工单状态，也不触碰 SLA 自动升级的 {@code *_escalated_at} 字段。
 * </p>
 *
 * <p>
 * 越权与跨租户统一按「未找到」拦截并返回 {@code BLOCKED}，不泄露工单存在性；
 * 时间由注入的 {@link Clock} 取得，禁止无参 {@code LocalDateTime.now()}。
 * </p>
 */
@Slf4j
@Component
@Order(6)
@RequiredArgsConstructor
public class EscalateTicketTool implements AgentTool {

    /** 工具名，与接口文档附录 A.19 一致 */
    public static final String TOOL_NAME = "escalate_ticket";

    /** 越权、不存在与跨租户统一的未找到文案 */
    private static final String NOT_FOUND_SUMMARY = "未找到该工单。";

    /** 工单 Mapper，用于定位工单与生成影响说明 */
    private final TicketMapper ticketMapper;

    /** 工单事件 Mapper，用于追加 {@code ESCALATE} 时间线事件 */
    private final TicketEventMapper ticketEventMapper;

    /** 数据范围解析器，把当前登录用户翻译成工单可见范围 */
    private final TicketScopeResolver ticketScopeResolver;

    /** 访问守卫，负责越权与不存在统一判定 */
    private final TicketAccessGuard ticketAccessGuard;

    /** JSON 解析器，用于序列化事件 metadata */
    private final ObjectMapper objectMapper;

    /** 业务时钟，用于写入事件发生时间 */
    private final Clock clock;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "为当前用户可见的工单记录一次人工升级及原因，不改变工单状态；"
                + "仅工程师、主管与管理员可用。该操作不会立即执行，需等待用户确认。";
    }

    @Override
    public String parametersSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "ticketId": {"type": "integer", "description": "工单 ID，必填"},
                    "reason": {"type": "string", "description": "升级原因，必填，不能为空白"}
                  },
                  "required": ["ticketId", "reason"]
                }
                """;
    }

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public Set<Role> allowedRoles() {
        return Set.of(Role.ENGINEER, Role.SUPERVISOR, Role.ADMIN);
    }

    @Override
    public AgentToolResult prepare(AgentToolContext context, JsonNode arguments) {
        String validationError = validateArguments(arguments);
        if (validationError != null) {
            return AgentToolResult.failed("参数校验失败（400）：" + validationError, validationError);
        }
        long ticketId = arguments.get("ticketId").asLong();
        Ticket ticket;
        try {
            TicketScope scope = ticketScopeResolver.resolve(context.operator());
            ticket = ticketAccessGuard.requireVisible(ticketId, scope, context.operator());
        } catch (BusinessException e) {
            if (e.getCode() == 404) {
                log.warn("Agent升级工具越权被拦截，runId={}，stepNo={}，ticketId={}，operatorId={}",
                        context.runId(), context.stepNo(), ticketId, context.operator().id());
                return AgentToolResult.blocked(NOT_FOUND_SUMMARY, "工单不在当前用户数据范围内");
            }
            throw e;
        }
        String reason = text(arguments, "reason");
        return AgentToolResult.ok("将为工单 " + ticket.getTicketNo() + " 记录升级，原因：" + reason);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
        String validationError = validateArguments(arguments);
        if (validationError != null) {
            return AgentToolResult.failed("参数校验失败（400）：" + validationError, validationError);
        }
        long ticketId = arguments.get("ticketId").asLong();
        Ticket ticket;
        try {
            TicketScope scope = ticketScopeResolver.resolve(context.operator());
            ticket = ticketAccessGuard.requireVisible(ticketId, scope, context.operator());
        } catch (BusinessException e) {
            if (e.getCode() == 404) {
                log.warn("Agent升级执行越权被拦截，runId={}，stepNo={}，ticketId={}，operatorId={}",
                        context.runId(), context.stepNo(), ticketId, context.operator().id());
                return AgentToolResult.blocked(NOT_FOUND_SUMMARY, "工单不在当前用户数据范围内");
            }
            throw e;
        }
        String reason = text(arguments, "reason");
        LocalDateTime now = LocalDateTime.now(clock).withNano(0);
        TicketEvent event = new TicketEvent();
        event.setTicketId(ticketId);
        event.setType(TicketEventType.ESCALATE.name());
        event.setOperatorId(context.operator().id());
        event.setContent("人工升级：" + reason);
        event.setMetadata(buildMetadata(reason));
        event.setCreatedAt(now);
        try {
            ticketEventMapper.insert(event);
        } catch (RuntimeException e) {
            log.error("Agent升级事件写入失败，runId={}，stepNo={}，ticketId={}", context.runId(), context.stepNo(),
                    ticketId, e);
            return AgentToolResult.failed("升级失败，请稍后重试。", "升级事件写入失败");
        }
        return AgentToolResult.ok("已为工单 " + ticket.getTicketNo() + " 记录升级：" + reason + "。");
    }

    /**
     * 校验必填参数，返回可读错误或 null。
     *
     * @param arguments 归一化后的入参 JSON
     * @return 错误信息；校验通过返回 null
     */
    private String validateArguments(JsonNode arguments) {
        if (arguments == null || !arguments.isObject()) {
            return "参数格式错误：应为 JSON 对象";
        }
        JsonNode ticketIdNode = arguments.get("ticketId");
        if (ticketIdNode == null || !ticketIdNode.isIntegralNumber() || ticketIdNode.asLong() <= 0) {
            return "ticketId 必须为正整数";
        }
        if (text(arguments, "reason").isEmpty()) {
            return "reason 不能为空";
        }
        return null;
    }

    /**
     * 构造 ESCALATE 事件 metadata：标记人工升级类型与原因。
     *
     * @param reason 升级原因
     * @return JSON 文本；序列化异常时退回最小可读 JSON
     */
    private String buildMetadata(String reason) {
        ObjectNode metadata = objectMapper.createObjectNode();
        metadata.put("escalationType", "MANUAL");
        metadata.put("reason", reason);
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (JsonProcessingException e) {
            log.warn("Agent升级事件metadata序列化失败，退回最简结构");
            return "{\"escalationType\":\"MANUAL\"}";
        }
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
