package com.servicedesk.service.ai.agent.tool;

import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.dto.request.ticket.TicketAssignRequest;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Team;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TeamMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.TicketService;
import com.servicedesk.service.support.TicketAccessGuard;
import com.servicedesk.service.support.TicketScopeResolver;
import com.servicedesk.vo.TicketDetailVO;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * Agent 派单写工具（{@code assign_ticket}，接口文档附录 A.19）。
 *
 * <p>
 * 属于 Agent 工具层，写操作，仅 {@code SUPERVISOR} / {@code ADMIN} 可用。挂起前在
 * {@link #prepare} 中做数据范围、工单状态与目标工程师预校验并生成人类可读影响说明；确认后由
 * {@link #execute} 按工单当前版本组装 {@link TicketAssignRequest} 并调用
 * {@link TicketService#assign}，完整复用工单状态、团队、工程师校验与 {@code ASSIGN} 时间线事件。
 * </p>
 *
 * <p>
 * 关键约束：派单版本号必须取确认执行时的最新值，避免等待确认期间工单被他人修改后误覆盖；
 * 越权工单统一按「未找到」拦截并记 {@code BLOCKED}；模型传入的 {@code operatorId}/{@code tenantId}
 * 等身份参数无效。
 * </p>
 */
@Slf4j
@Component
@Order(5)
@RequiredArgsConstructor
public class AssignTicketTool implements AgentTool {

    /** 工具名，与接口文档附录 A.19 一致 */
    public static final String TOOL_NAME = "assign_ticket";

    /** 越权、不存在与跨租户统一的未找到文案 */
    private static final String NOT_FOUND_SUMMARY = "未找到该工单。";

    /** 工单 Mapper，用于挂起前定位工单与执行时读取最新版本号 */
    private final TicketMapper ticketMapper;

    /** 用户 Mapper，用于校验目标工程师并回填显示名 */
    private final SysUserMapper sysUserMapper;

    /** 团队 Mapper，用于回填目标工程师所属团队名 */
    private final TeamMapper teamMapper;

    /** 数据范围解析器，把当前登录用户翻译成工单可见范围 */
    private final TicketScopeResolver ticketScopeResolver;

    /** 访问守卫，负责越权与不存在统一判定 */
    private final TicketAccessGuard ticketAccessGuard;

    /** 工单业务服务，确认后执行真实派单并复用全部既有规则 */
    private final TicketService ticketService;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "把待派单工单指派给指定工程师；仅主管与管理员可用。"
                + "该操作不会立即执行，需等待用户确认。";
    }

    @Override
    public String parametersSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "ticketId": {"type": "integer", "description": "工单 ID，必填"},
                    "assigneeId": {"type": "integer", "description": "目标工程师用户 ID，必填"}
                  },
                  "required": ["ticketId", "assigneeId"]
                }
                """;
    }

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public Set<Role> allowedRoles() {
        return Set.of(Role.SUPERVISOR, Role.ADMIN);
    }

    @Override
    public AgentToolResult prepare(AgentToolContext context, JsonNode arguments) {
        String validationError = validateArguments(arguments);
        if (validationError != null) {
            return AgentToolResult.failed("参数校验失败（400）：" + validationError, validationError);
        }
        long ticketId = arguments.get("ticketId").asLong();
        long assigneeId = arguments.get("assigneeId").asLong();
        Ticket ticket;
        TicketScope scope;
        try {
            scope = ticketScopeResolver.resolve(context.operator());
            ticket = ticketAccessGuard.requireVisible(ticketId, scope, context.operator());
        } catch (BusinessException e) {
            if (e.getCode() == 404) {
                log.warn("Agent派单工具越权被拦截，runId={}，stepNo={}，ticketId={}，operatorId={}",
                        context.runId(), context.stepNo(), ticketId, context.operator().id());
                return AgentToolResult.blocked(NOT_FOUND_SUMMARY, "工单不在当前用户数据范围内");
            }
            throw e;
        }
        TicketStatus status = TicketStatus.from(ticket.getStatus());
        if (status != TicketStatus.NEW) {
            String reason = "当前状态 " + status.name() + " 不可派单";
            return AgentToolResult.failed("派单失败：" + reason, reason);
        }
        SysUser assignee = sysUserMapper.selectById(assigneeId);
        String engineerError = validateEngineer(assignee, scope, context.operator());
        if (engineerError != null) {
            return AgentToolResult.failed("派单失败：" + engineerError, engineerError);
        }
        Team team = assignee.getTeamId() == null ? null : teamMapper.selectById(assignee.getTeamId());
        String teamName = team == null || team.getName() == null || team.getName().isBlank() ? "未知团队"
                : team.getName();
        String summary = "将把工单 " + ticket.getTicketNo() + " 派给工程师『" + displayName(assignee) + "』（团队："
                + teamName + "）";
        return AgentToolResult.ok(summary);
    }

    @Override
    public AgentToolResult execute(AgentToolContext context, JsonNode arguments) {
        String validationError = validateArguments(arguments);
        if (validationError != null) {
            return AgentToolResult.failed("参数校验失败（400）：" + validationError, validationError);
        }
        long ticketId = arguments.get("ticketId").asLong();
        long assigneeId = arguments.get("assigneeId").asLong();
        Ticket ticket = ticketMapper.selectById(ticketId);
        if (ticket == null) {
            return AgentToolResult.failed("派单失败：工单不存在", "工单不存在");
        }
        TicketAssignRequest request = new TicketAssignRequest();
        request.setAssigneeId(assigneeId);
        request.setVersion(ticket.getVersion() == null ? 0 : ticket.getVersion());
        try {
            TicketDetailVO detail = ticketService.assign(ticketId, request);
            SysUser assignee = sysUserMapper.selectById(assigneeId);
            String target = assignee == null ? "工程师" : "工程师『" + displayName(assignee) + "』";
            return AgentToolResult.ok("已将工单 " + detail.getTicketNo() + " 派给" + target + "。");
        } catch (BusinessException e) {
            log.warn("Agent派单失败，runId={}，stepNo={}，ticketId={}，reason={}", context.runId(),
                    context.stepNo(), ticketId, e.getMessage());
            return AgentToolResult.failed("派单失败：" + e.getMessage(), e.getMessage());
        } catch (RuntimeException e) {
            log.error("Agent派单异常，runId={}，stepNo={}，ticketId={}", context.runId(), context.stepNo(), ticketId, e);
            return AgentToolResult.failed("派单失败，请稍后重试。", "派单异常");
        }
    }

    /**
     * 校验必填参数格式，返回可读错误或 null。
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
        JsonNode assigneeIdNode = arguments.get("assigneeId");
        if (assigneeIdNode == null || !assigneeIdNode.isIntegralNumber() || assigneeIdNode.asLong() <= 0) {
            return "assigneeId 必须为正整数";
        }
        return null;
    }

    /**
     * 按派单既有规则预校验目标工程师，返回可读错误或 null。
     *
     * @param assignee 目标工程师实体，可为 null
     * @param scope    当前用户数据范围
     * @param operator 当前登录用户
     * @return 错误信息；可派单返回 null
     */
    private String validateEngineer(SysUser assignee, TicketScope scope, LoginUser operator) {
        if (assignee == null || !Integer.valueOf(1).equals(assignee.getStatus())) {
            return "工程师不存在或已停用";
        }
        if (!Role.ENGINEER.name().equals(assignee.getRole())) {
            return "只能派给工程师";
        }
        if (assignee.getTeamId() == null) {
            return "该工程师未加入团队，无法派单";
        }
        if (Role.from(operator.role()) == Role.SUPERVISOR
                && !scope.visibility().teamIds().contains(assignee.getTeamId())) {
            return "只能派给本团队工程师";
        }
        return null;
    }

    /**
     * 读取用户显示名，缺失时返回「未知」。
     *
     * @param user 用户实体，可为 null
     * @return 显示名
     */
    private String displayName(SysUser user) {
        if (user == null || user.getDisplayName() == null || user.getDisplayName().isBlank()) {
            return "未知";
        }
        return user.getDisplayName();
    }
}
