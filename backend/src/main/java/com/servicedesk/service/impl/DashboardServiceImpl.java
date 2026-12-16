package com.servicedesk.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.entity.SysUser;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.entity.enums.TicketStatus;
import com.servicedesk.mapper.SysUserMapper;
import com.servicedesk.mapper.TicketMapper;
import com.servicedesk.service.DashboardService;
import com.servicedesk.service.support.TicketScopeQueryApplier;
import com.servicedesk.service.support.TicketScopeResolver;
import com.servicedesk.vo.DashboardVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 工作台聚合服务实现（R-02）。
 *
 * <p>
 * 属于业务实现层。数据范围与工单列表共用 {@link TicketScopeQueryApplier}，保证
 * 「卡片有数字、列表点进去 404」不会出现；所有指标口径见开发文档 7.18。
 * </p>
 *
 * <p>
 * 查询策略：先按范围取一次未终结工单，用于待处理数、超时数、告警、待办与状态分布；
 * 再分别聚合今日 / 昨日解决数、本月 SLA 达成率与近 7 天趋势。所有时间只取一次 {@code now}。
 * </p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DashboardServiceImpl implements DashboardService {

  /** SLA 告警最多返回条数。 */
  private static final int ALERT_LIMIT = 10;

  /** 待办最多返回条数。 */
  private static final int TODO_LIMIT = 10;

  /** 报修人「最近提交」最多取数条数。 */
  private static final int RECENT_LIMIT = 10;

  /** 即将超时的阈值：解决剩余分钟不超过该值且大于 0。 */
  private static final long DUE_SOON_MINUTES = 30L;

  /** 趋势天数，含今天。 */
  private static final int TREND_DAYS = 7;

  /** 工单 Mapper。 */
  private final TicketMapper ticketMapper;

  /** 用户 Mapper，用于批量回填处理人显示名。 */
  private final SysUserMapper sysUserMapper;

  /** 数据范围解析器。 */
  private final TicketScopeResolver ticketScopeResolver;

  /** 业务时钟，所有「今日 / 本月」口径都以它为准。 */
  private final Clock clock;

  /**
   * 查询当前登录用户的工作台聚合数据。
   *
   * @return 工作台聚合数据
   */
  @Override
  public DashboardVO getDashboard() {
    LoginUser operator = UserContext.getRequired();
    TicketScope scope = ticketScopeResolver.resolve(operator);
    LocalDateTime now = LocalDateTime.now(clock).withNano(0);
    LocalDate today = now.toLocalDate();

    List<Ticket> openTickets = loadOpenTickets(scope);
    Map<Long, String> assigneeNames = loadAssigneeNames(openTickets);

    DashboardVO.Kpis kpis = buildKpis(scope, openTickets, now, today);
    List<DashboardVO.SlaAlert> alerts = buildAlerts(openTickets, assigneeNames, now);
    List<DashboardVO.TodoItem> todos = buildTodos(operator, scope, openTickets, assigneeNames);
    List<DashboardVO.TrendPoint> trend = buildTrend(scope, today);
    List<DashboardVO.StatusCount> distribution = buildDistribution(openTickets);

    log.info("工作台聚合完成, operatorId={}, role={}, pending={}, alerts={}, todos={}",
        operator.id(), operator.role(), kpis.pendingCount(), alerts.size(), todos.size());
    return DashboardVO.builder()
        .kpis(kpis)
        .slaAlerts(alerts)
        .todos(todos)
        .trend(trend)
        .statusDistribution(distribution)
        .build();
  }

  /**
   * 按数据范围查询全部未终结工单，只取聚合需要的列。
   *
   * @param scope 数据范围
   * @return 未终结工单，可能为空
   */
  private List<Ticket> loadOpenTickets(TicketScope scope) {
    LambdaQueryWrapper<Ticket> wrapper = scoped(scope)
        .notIn(Ticket::getStatus, TicketStatus.TERMINAL_NAMES)
        .select(Ticket::getId, Ticket::getTicketNo, Ticket::getTitle, Ticket::getUrgency,
            Ticket::getStatus, Ticket::getReporterId, Ticket::getAssigneeId,
            Ticket::getResolveDeadline, Ticket::getCreatedAt);
    return ticketMapper.selectList(wrapper);
  }

  /**
   * 组装指标卡。
   *
   * @param scope       数据范围
   * @param openTickets 未终结工单
   * @param now         本次请求的统一时刻
   * @param today       今天
   * @return 指标卡
   */
  private DashboardVO.Kpis buildKpis(TicketScope scope, List<Ticket> openTickets,
      LocalDateTime now, LocalDate today) {
    LocalDateTime todayStart = today.atStartOfDay();
    LocalDateTime yesterdayStart = today.minusDays(1).atStartOfDay();
    LocalDateTime monthStart = today.withDayOfMonth(1).atStartOfDay();

    long newToday = ticketMapper.selectCount(scoped(scope).ge(Ticket::getCreatedAt, todayStart));
    long resolvedToday = ticketMapper.selectCount(scoped(scope).ge(Ticket::getResolvedAt, todayStart));
    long resolvedYesterday = ticketMapper.selectCount(scoped(scope)
        .ge(Ticket::getResolvedAt, yesterdayStart)
        .lt(Ticket::getResolvedAt, todayStart));

    long dueSoon = 0;
    long breached = 0;
    for (Ticket ticket : openTickets) {
      if (ticket.getResolveDeadline() == null) {
        continue;
      }
      long remaining = remainingMinutes(ticket, now);
      if (remaining <= 0) {
        breached++;
      } else if (remaining <= DUE_SOON_MINUTES) {
        dueSoon++;
      }
    }

    List<Ticket> endedThisMonth = ticketMapper.selectList(scoped(scope)
        .in(Ticket::getStatus, List.of(TicketStatus.RESOLVED.name(), TicketStatus.CLOSED.name()))
        .ge(Ticket::getResolvedAt, monthStart)
        .select(Ticket::getResolvedAt, Ticket::getResolveDeadline));
    long slaTotal = endedThisMonth.size();
    long slaMet = endedThisMonth.stream().filter(this::isResolvedOnTime).count();
    BigDecimal slaRate = slaTotal == 0 ? null
        : BigDecimal.valueOf(slaMet).divide(BigDecimal.valueOf(slaTotal), 4, RoundingMode.HALF_UP);

    return new DashboardVO.Kpis(openTickets.size(), newToday, dueSoon, breached,
        resolvedToday, resolvedYesterday, slaRate, slaMet, slaTotal);
  }

  /**
   * 组装 SLA 告警，按剩余分钟升序取前 10 条。
   *
   * @param openTickets   未终结工单
   * @param assigneeNames 处理人显示名
   * @param now           本次请求的统一时刻
   * @return 告警列表
   */
  private List<DashboardVO.SlaAlert> buildAlerts(List<Ticket> openTickets,
      Map<Long, String> assigneeNames, LocalDateTime now) {
    return openTickets.stream()
        .filter(ticket -> ticket.getResolveDeadline() != null)
        .sorted(Comparator.comparingLong((Ticket ticket) -> remainingMinutes(ticket, now))
            .thenComparing(Ticket::getId))
        .limit(ALERT_LIMIT)
        .map(ticket -> new DashboardVO.SlaAlert(
            ticket.getId(),
            ticket.getTicketNo(),
            ticket.getTitle(),
            ticket.getUrgency(),
            ticket.getStatus(),
            ticket.getAssigneeId() == null ? null : assigneeNames.get(ticket.getAssigneeId()),
            remainingMinutes(ticket, now),
            ticket.getResolveDeadline()))
        .toList();
  }

  /**
   * 按角色组装我的待办。
   *
   * @param operator      当前登录用户
   * @param scope         数据范围
   * @param openTickets   未终结工单
   * @param assigneeNames 处理人显示名
   * @return 待办列表，最多 10 条
   */
  private List<DashboardVO.TodoItem> buildTodos(LoginUser operator, TicketScope scope,
      List<Ticket> openTickets, Map<Long, String> assigneeNames) {
    Role role = Role.from(operator.role());
    return switch (role) {
      case ADMIN, SUPERVISOR -> buildAssignOrAcceptTodos(openTickets, assigneeNames);
      case ENGINEER -> buildEngineerTodos(operator, openTickets);
      case REPORTER -> buildReporterTodos(operator, scope, openTickets);
      // 平台账号没有租户内待办，正常在 RoleInterceptor 就被拦下，这里只做兜底
      case PLATFORM_ADMIN -> List.of();
    };
  }

  /**
   * 主管 / 管理员待办：待派单 + 待验收。
   *
   * @param openTickets   未终结工单
   * @param assigneeNames 处理人显示名
   * @return 待办列表
   */
  private List<DashboardVO.TodoItem> buildAssignOrAcceptTodos(List<Ticket> openTickets,
      Map<Long, String> assigneeNames) {
    return openTickets.stream()
        .filter(ticket -> TicketStatus.NEW.name().equals(ticket.getStatus())
            || TicketStatus.RESOLVED.name().equals(ticket.getStatus()))
        .sorted(todoComparator())
        .limit(TODO_LIMIT)
        .map(ticket -> new DashboardVO.TodoItem(
            ticket.getId(),
            ticket.getTicketNo(),
            ticket.getTitle(),
            ticket.getUrgency(),
            supervisorMeta(ticket, assigneeNames)))
        .toList();
  }

  /**
   * 工程师待办：待接单 + 我处理中。
   *
   * @param operator    当前登录用户
   * @param openTickets 未终结工单
   * @return 待办列表
   */
  private List<DashboardVO.TodoItem> buildEngineerTodos(LoginUser operator, List<Ticket> openTickets) {
    return openTickets.stream()
        .filter(ticket -> Objects.equals(operator.id(), ticket.getAssigneeId()))
        .filter(ticket -> TicketStatus.ASSIGNED.name().equals(ticket.getStatus())
            || TicketStatus.ACCEPTED.name().equals(ticket.getStatus())
            || TicketStatus.IN_PROGRESS.name().equals(ticket.getStatus()))
        .sorted(todoComparator())
        .limit(TODO_LIMIT)
        .map(ticket -> new DashboardVO.TodoItem(
            ticket.getId(),
            ticket.getTicketNo(),
            ticket.getTitle(),
            ticket.getUrgency(),
            engineerMeta(ticket.getStatus())))
        .toList();
  }

  /**
   * 报修人待办：待我验收 + 我最近提交。
   *
   * @param operator    当前登录用户
   * @param scope       数据范围
   * @param openTickets 未终结工单
   * @return 待办列表
   */
  private List<DashboardVO.TodoItem> buildReporterTodos(LoginUser operator, TicketScope scope,
      List<Ticket> openTickets) {
    List<Ticket> pendingAcceptance = openTickets.stream()
        .filter(ticket -> Objects.equals(operator.id(), ticket.getReporterId()))
        .filter(ticket -> TicketStatus.RESOLVED.name().equals(ticket.getStatus()))
        .sorted(todoComparator())
        .toList();

    List<DashboardVO.TodoItem> result = new ArrayList<>();
    Set<Long> added = new HashSet<>();
    for (Ticket ticket : pendingAcceptance) {
      if (result.size() >= TODO_LIMIT) {
        return result;
      }
      result.add(new DashboardVO.TodoItem(ticket.getId(), ticket.getTicketNo(), ticket.getTitle(),
          ticket.getUrgency(), "待我验收"));
      added.add(ticket.getId());
    }

    if (result.size() >= TODO_LIMIT) {
      return result;
    }
    List<Ticket> recent = ticketMapper.selectList(scoped(scope)
        .select(Ticket::getId, Ticket::getTicketNo, Ticket::getTitle, Ticket::getUrgency,
            Ticket::getCreatedAt)
        .orderByDesc(Ticket::getCreatedAt)
        .orderByDesc(Ticket::getId)
        .last("LIMIT " + RECENT_LIMIT));
    for (Ticket ticket : recent) {
      if (result.size() >= TODO_LIMIT) {
        break;
      }
      if (!added.add(ticket.getId())) {
        continue;
      }
      result.add(new DashboardVO.TodoItem(ticket.getId(), ticket.getTicketNo(), ticket.getTitle(),
          ticket.getUrgency(), "我最近提交"));
    }
    return result;
  }

  /**
   * 组装近 7 天新建 / 解决趋势。
   *
   * @param scope 数据范围
   * @param today 今天
   * @return 按日期升序的趋势点
   */
  private List<DashboardVO.TrendPoint> buildTrend(TicketScope scope, LocalDate today) {
    LocalDate startDate = today.minusDays(TREND_DAYS - 1L);
    LocalDateTime start = startDate.atStartOfDay();
    List<Ticket> tickets = ticketMapper.selectList(scoped(scope)
        .and(w -> w.ge(Ticket::getCreatedAt, start).or().ge(Ticket::getResolvedAt, start))
        .select(Ticket::getCreatedAt, Ticket::getResolvedAt));

    Map<LocalDate, long[]> stats = new HashMap<>();
    for (Ticket ticket : tickets) {
      if (ticket.getCreatedAt() != null && !ticket.getCreatedAt().isBefore(start)) {
        stats.computeIfAbsent(ticket.getCreatedAt().toLocalDate(), key -> new long[2])[0]++;
      }
      if (ticket.getResolvedAt() != null && !ticket.getResolvedAt().isBefore(start)) {
        stats.computeIfAbsent(ticket.getResolvedAt().toLocalDate(), key -> new long[2])[1]++;
      }
    }

    List<DashboardVO.TrendPoint> points = new ArrayList<>(TREND_DAYS);
    for (int i = 0; i < TREND_DAYS; i++) {
      LocalDate date = startDate.plusDays(i);
      long[] counts = stats.getOrDefault(date, new long[2]);
      points.add(new DashboardVO.TrendPoint(date.toString(), counts[0], counts[1]));
    }
    return points;
  }

  /**
   * 组装状态分布，按状态字典顺序返回未终结状态（含 0 值，保证图例稳定）。
   *
   * @param openTickets 未终结工单
   * @return 状态分布
   */
  private List<DashboardVO.StatusCount> buildDistribution(List<Ticket> openTickets) {
    Map<String, Long> counts = openTickets.stream()
        .collect(Collectors.groupingBy(Ticket::getStatus, Collectors.counting()));
    return Arrays.stream(TicketStatus.values())
        .filter(status -> !status.isTerminal())
        .map(status -> new DashboardVO.StatusCount(status.name(),
            counts.getOrDefault(status.name(), 0L)))
        .toList();
  }

  /**
   * 批量回填处理人显示名，避免逐条查询。
   *
   * @param tickets 工单列表
   * @return 用户 ID 到显示名的映射，无处理人时为空 Map
   */
  private Map<Long, String> loadAssigneeNames(List<Ticket> tickets) {
    Set<Long> assigneeIds = tickets.stream()
        .map(Ticket::getAssigneeId)
        .filter(Objects::nonNull)
        .collect(Collectors.toSet());
    if (assigneeIds.isEmpty()) {
      return Map.of();
    }
    return sysUserMapper.selectBatchIds(assigneeIds).stream()
        .collect(Collectors.toMap(SysUser::getId, SysUser::getDisplayName));
  }

  /**
   * 组装带数据范围的工单查询。
   *
   * @param scope 数据范围
   * @return 查询包装器
   */
  private LambdaQueryWrapper<Ticket> scoped(TicketScope scope) {
    LambdaQueryWrapper<Ticket> wrapper = Wrappers.lambdaQuery();
    TicketScopeQueryApplier.apply(wrapper, scope);
    return wrapper;
  }

  /**
   * 计算解决剩余分钟。
   *
   * @param ticket 工单
   * @param now    本次请求的统一时刻
   * @return 剩余分钟，负数表示已超时
   */
  private long remainingMinutes(Ticket ticket, LocalDateTime now) {
    return Duration.between(now, ticket.getResolveDeadline()).toMinutes();
  }

  /**
   * 判断已解决工单是否在解决截止时间前完成。
   *
   * @param ticket 工单
   * @return true 表示按时解决
   */
  private boolean isResolvedOnTime(Ticket ticket) {
    return ticket.getResolvedAt() != null
        && ticket.getResolveDeadline() != null
        && !ticket.getResolvedAt().isAfter(ticket.getResolveDeadline());
  }

  /**
   * 主管 / 管理员待办排序：紧急度优先，其次创建时间倒序。
   *
   * @return 比较器
   */
  private Comparator<Ticket> todoComparator() {
    return Comparator.<Ticket>comparingInt(ticket -> urgencyRank(ticket.getUrgency()))
        .thenComparing(Ticket::getCreatedAt,
            Comparator.nullsLast(Comparator.<LocalDateTime>reverseOrder()))
        .thenComparing(Ticket::getId, Comparator.reverseOrder());
  }

  /**
   * 紧急度排序权重，P0 最优先。
   *
   * @param urgency 紧急度
   * @return 排序权重，未知值排最后
   */
  private int urgencyRank(String urgency) {
    if (urgency == null) {
      return 9;
    }
    return switch (urgency) {
      case "P0" -> 0;
      case "P1" -> 1;
      case "P2" -> 2;
      case "P3" -> 3;
      default -> 9;
    };
  }

  /**
   * 主管 / 管理员待办的上下文文案。
   *
   * @param ticket        工单
   * @param assigneeNames 处理人显示名
   * @return 待派单 / 待验收 · 处理人
   */
  private String supervisorMeta(Ticket ticket, Map<Long, String> assigneeNames) {
    if (TicketStatus.NEW.name().equals(ticket.getStatus())) {
      return "待派单";
    }
    String assignee = ticket.getAssigneeId() == null ? null : assigneeNames.get(ticket.getAssigneeId());
    return assignee == null ? "待验收" : "待验收 · " + assignee;
  }

  /**
   * 工程师待办的上下文文案。
   *
   * @param status 工单状态
   * @return 待接单 / 已接单，待开始 / 处理中
   */
  private String engineerMeta(String status) {
    return switch (status) {
      case "ASSIGNED" -> "待接单";
      case "ACCEPTED" -> "已接单，待开始";
      default -> "处理中";
    };
  }
}
