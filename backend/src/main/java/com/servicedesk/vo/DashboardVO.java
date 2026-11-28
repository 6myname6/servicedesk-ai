package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 工作台聚合视图，对应接口文档 8.3 与附录 A.22。
 *
 * <p>
 * 属于接口出参层。一次返回工作台五个区块：指标卡、SLA 告警、我的待办、
 * 近 7 天趋势与状态分布。所有区块由业务层按当前登录角色的数据范围裁剪，
 * 前端不再二次过滤。
 * </p>
 */
@Getter
@Builder
public class DashboardVO {

  /** 四张指标卡所需的计数与比率。 */
  private final Kpis kpis;

  /** SLA 告警，按剩余分钟升序，最多 10 条。 */
  private final List<SlaAlert> slaAlerts;

  /** 我的待办，按角色取数，最多 10 条。 */
  private final List<TodoItem> todos;

  /** 近 7 天（含今天）新建 / 解决趋势，按日期升序。 */
  private final List<TrendPoint> trend;

  /** 当前未终结工单按状态计数，按状态字典顺序。 */
  private final List<StatusCount> statusDistribution;

  /**
   * 工作台指标卡数据。
   *
   * @param pendingCount      当前待处理数：NEW / ASSIGNED / ACCEPTED / IN_PROGRESS
   * @param newToday          今日新建数
   * @param dueSoonCount      即将超时数：解决剩余 (0,30] 分钟
   * @param breachedCount     已超时数：解决剩余 ≤0
   * @param resolvedToday     今日解决数
   * @param resolvedYesterday 昨日解决数，用于环比文案
   * @param slaRate           本月 SLA 达成率，0-1；分母为 0 时为 null
   * @param slaMetCount       本月按时解决数
   * @param slaTotalCount     本月已解决总数
   */
  public record Kpis(long pendingCount, long newToday, long dueSoonCount, long breachedCount,
      long resolvedToday, long resolvedYesterday, BigDecimal slaRate, long slaMetCount,
      long slaTotalCount) {
  }

  /**
   * SLA 告警条目。
   *
   * @param id               工单 ID
   * @param ticketNo         工单号
   * @param title            标题
   * @param urgency          紧急度
   * @param status           状态
   * @param assigneeName     处理人显示名，未派单为 null
   * @param remainingMinutes 解决剩余分钟，负数表示已超时
   * @param deadline         解决截止时间
   */
  public record SlaAlert(Long id, String ticketNo, String title, String urgency, String status,
      String assigneeName, long remainingMinutes, LocalDateTime deadline) {
  }

  /**
   * 我的待办条目。
   *
   * @param id       工单 ID
   * @param ticketNo 工单号
   * @param title    标题
   * @param urgency  紧急度
   * @param meta     一句上下文，例如「待派单」「待验收 · 张工」
   */
  public record TodoItem(Long id, String ticketNo, String title, String urgency, String meta) {
  }

  /**
   * 趋势点。
   *
   * @param date     日期 yyyy-MM-dd
   * @param created  当日新建数
   * @param resolved 当日解决数
   */
  public record TrendPoint(String date, long created, long resolved) {
  }

  /**
   * 状态分布条目。
   *
   * @param status 状态编码
   * @param count  数量
   */
  public record StatusCount(String status, long count) {
  }
}
