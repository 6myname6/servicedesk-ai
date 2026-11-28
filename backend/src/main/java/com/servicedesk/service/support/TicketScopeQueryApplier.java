package com.servicedesk.service.support;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.servicedesk.domain.ticket.TicketScope;
import com.servicedesk.entity.Ticket;
import com.servicedesk.entity.enums.TicketStatus;

/**
 * 工单数据范围查询条件装配器。
 *
 * <p>
 * 属于业务支撑层。把 {@link TicketScope} 翻译成 MyBatis-Plus 的 where 条件，
 * 列表、工作台聚合等所有需要「按当前用户裁剪工单」的查询共用本类，
 * 避免各写一套导致「列表看不到、工作台却统计进去」的口径分裂。
 * </p>
 *
 * <p>
 * 关键约束：主管的待派单池（{@code NEW} 且 {@code team_id} 为空）必须与团队条件
 * 组成一个 OR 组，否则会和调用方追加的 {@code mine}、{@code escalated} 等条件
 * 串成错误的优先级。主管未管理任何团队时只保留待派单池，不能退化为不过滤。
 * </p>
 */
public final class TicketScopeQueryApplier {

  /**
   * 工具类禁止实例化。
   */
  private TicketScopeQueryApplier() {
  }

  /**
   * 把数据范围追加到工单查询条件上。
   *
   * @param wrapper 工单查询包装器，不能为 null
   * @param scope   当前用户的数据范围，不能为 null
   */
  public static void apply(LambdaQueryWrapper<Ticket> wrapper, TicketScope scope) {
    TicketScope.Visibility visibility = scope.visibility();
    if (visibility.unrestricted()) {
      return;
    }
    if (visibility.reporterId() != null) {
      wrapper.eq(Ticket::getReporterId, visibility.reporterId());
      return;
    }
    if (visibility.assigneeId() != null) {
      wrapper.eq(Ticket::getAssigneeId, visibility.assigneeId());
      return;
    }
    if (visibility.teamIds().isEmpty()) {
      wrapper.isNull(Ticket::getTeamId).eq(Ticket::getStatus, TicketStatus.NEW.name());
      return;
    }
    wrapper.and(w -> w.in(Ticket::getTeamId, visibility.teamIds())
        .or(x -> x.isNull(Ticket::getTeamId).eq(Ticket::getStatus, TicketStatus.NEW.name())));
  }
}
