package com.servicedesk.service.ai.agent.tool;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.support.TicketAccessGuard;
import com.servicedesk.service.support.TicketScopeResolver;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * 工单查询只读工具（{@code get_ticket}，接口文档附录 A.19）。
 *
 * <p>
 * 属于 Agent 工具层，只读、可直接执行。先按当前租户（持久层租户条件注入）与工单号定位，
 * 再用 {@link TicketScopeResolver} 解析数据范围并经 {@link TicketAccessGuard} 校验可见性，
 * 返回工单状态、处理人与按注入 {@link Clock} 计算的 SLA 剩余时间。
 * </p>
 *
 * <p>
 * 越权口径：工单不在当前用户数据范围内时返回 {@code BLOCKED}，对外文案与「未找到」逐字一致，
 * 不泄露工单存在性；工单确实不存在（含跨租户不可见）返回 {@code OK} + 同一段「未找到」文案。
 * </p>
 *
 * <p>
 * IO 与依赖：单次调用最多 4 次单表查询（工单、主管团队、访问守卫、处理人），不写库；
 * 只依赖 Mapper 与数据范围组件，不依赖业务 Service，不信任模型参数中的身份字段。
 * </p>
 */
@Slf4j
@Component
@Order(3)
@RequiredArgsConstructor
public class GetTicketTool implements AgentTool {

    /** 工具名，与接口文档附录 A.19 一致 */
    public static final String TOOL_NAME = "get_ticket";

    /** SLA 截止时间展示格式 */
    private static final DateTimeFormatter DEADLINE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 工单 Mapper，按工单号查询当前租户工单 */
    private final TicketMapper ticketMapper;

    /** 用户 Mapper，回填处理人显示名 */
    private final SysUserMapper sysUserMapper;

    /** 数据范围解析器，把当前登录用户翻译成工单可见范围 */
    private final TicketScopeResolver ticketScopeResolver;

    /** 访问守卫，负责越权与不存在的统一判定 */
    private final TicketAccessGuard ticketAccessGuard;

    /** 业务时钟，SLA 剩余时间按注入时钟计算 */
    private final Clock clock;

    @Override
    public String name() {
        return TOOL_NAME;
    }

    @Override
    public String description() {
        return "按工单号查询工单，返回状态、处理人与 SLA 剩余时间；仅返回当前用户数据范围内的工单。";
    }

    @Override
    public String parametersSchema() {
        return """
                {
                  "type": "object",
                  "properties": {
                    "ticketNo": {"type": "string", "description": "工单号，例如 TK20261027000002"}
                  },
                  "required": ["ticketNo"]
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
        JsonNode ticketNoNode = arguments.get("ticketNo");
        String ticketNo = ticketNoNode != null && ticketNoNode.isTextual() ? ticketNoNode.asText().strip() : "";
        if (ticketNo.isEmpty()) {
            return AgentToolResult.failed("参数校验失败（400）：ticketNo 不能为空", "ticketNo 为空");
        }
        try {
            List<Ticket> tickets = ticketMapper.selectList(
                    Wrappers.<Ticket>lambdaQuery().eq(Ticket::getTicketNo, ticketNo));
            if (tickets.isEmpty()) {
                return AgentToolResult.ok(notFoundSummary(ticketNo));
            }
            Ticket ticket = tickets.get(0);
            TicketScope scope = ticketScopeResolver.resolve(context.operator());
            try {
                ticketAccessGuard.requireVisible(ticket.getId(), scope, context.operator());
            } catch (BusinessException e) {
                if (e.getCode() == 404) {
                    log.warn("Agent工单查询越权被拦截，runId={}，stepNo={}，ticketId={}，operatorId={}",
                            context.runId(), context.stepNo(), ticket.getId(), context.operator().id());
                    return AgentToolResult.blocked(notFoundSummary(ticketNo), "工单不在当前用户数据范围内");
                }
                throw e;
            }
            return AgentToolResult.ok(buildSummary(ticket));
        } catch (RuntimeException e) {
            log.warn("工单查询工具执行失败，runId={}，stepNo={}", context.runId(), context.stepNo(), e);
            return AgentToolResult.failed("工单查询暂不可用，请稍后重试。", "工单查询失败");
        }
    }

    /**
     * 构造与「不存在」一致的未找到文案，越权与不存在共用。
     *
     * @param ticketNo 工单号
     * @return 未找到摘要
     */
    private String notFoundSummary(String ticketNo) {
        return "未找到工单号为 " + ticketNo + " 的工单。";
    }

    /**
     * 拼装工单结果摘要：状态、处理人与 SLA 剩余时间。
     *
     * @param ticket 已确认存在且在数据范围内的工单
     * @return 结果摘要
     */
    private String buildSummary(Ticket ticket) {
        LocalDateTime now = LocalDateTime.now(clock);
        StringBuilder summary = new StringBuilder("工单号：").append(ticket.getTicketNo());
        if (ticket.getTitle() != null && !ticket.getTitle().isBlank()) {
            summary.append("；标题：").append(ticket.getTitle());
        }
        summary.append("；状态：").append(statusLabel(ticket.getStatus()));
        summary.append("；处理人：").append(assigneeName(ticket.getAssigneeId()));
        appendSla(summary, ticket, now);
        return summary.toString();
    }

    /**
     * 追加 SLA 剩余时间；终态工单不再展示倒计时，改为展示截止时间与已结束标记。
     *
     * @param summary 摘要构造器
     * @param ticket  工单
     * @param now     本次计算的统一时刻
     */
    private void appendSla(StringBuilder summary, Ticket ticket, LocalDateTime now) {
        if (ticket.getResolveDeadline() == null) {
            summary.append("；SLA 剩余时间：未设置");
            return;
        }
        boolean terminal = ticket.getStatus() != null
                && TicketStatus.TERMINAL_NAMES.contains(ticket.getStatus());
        if (terminal) {
            summary.append("；SLA 解决截止：").append(ticket.getResolveDeadline().format(DEADLINE_FORMATTER))
                    .append("（工单已结束）");
            return;
        }
        long remainingMinutes = Duration.between(now, ticket.getResolveDeadline()).toMinutes();
        if (remainingMinutes >= 0) {
            summary.append("；SLA 剩余时间：").append(remainingMinutes).append(" 分钟");
        } else {
            summary.append("；SLA 已超时：").append(-remainingMinutes).append(" 分钟");
        }
    }

    /**
     * 查询处理人显示名；未派单返回「未派单」，用户缺失返回「未知」。
     *
     * @param assigneeId 处理人 ID，可为 null
     * @return 处理人显示名文案
     */
    private String assigneeName(Long assigneeId) {
        if (assigneeId == null) {
            return "未派单";
        }
        SysUser assignee = sysUserMapper.selectById(assigneeId);
        if (assignee == null || assignee.getDisplayName() == null || assignee.getDisplayName().isBlank()) {
            return "未知";
        }
        return assignee.getDisplayName();
    }

    /**
     * 把工单状态名翻译为中文文案，未知取值原样返回。
     *
     * @param status 状态字符串，可为 null
     * @return 中文状态文案
     */
    private String statusLabel(String status) {
        if (status == null) {
            return "未知";
        }
        return switch (status) {
            case "NEW" -> "新建";
            case "ASSIGNED" -> "已派单";
            case "ACCEPTED" -> "已接单";
            case "IN_PROGRESS" -> "处理中";
            case "RESOLVED" -> "已解决";
            case "CLOSED" -> "已完成";
            case "REJECTED" -> "不通过";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }
}
