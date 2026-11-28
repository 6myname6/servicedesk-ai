package com.servicedesk.service;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.vo.DashboardVO;

/**
 * 工作台聚合服务，对应接口文档 8.3（R-02）。
 *
 * <p>
 * 属于业务层。只读，不写任何数据；四角色共用同一个接口，数据范围在业务层裁剪，
 * 前端不再按角色二次过滤。
 * </p>
 */
public interface DashboardService {

  /**
   * 查询当前登录用户的工作台聚合数据。
   *
   * <p>
   * 事务边界：只读，不加事务。所有「今日」「本月」口径以注入的 {@code Clock} 为准，
   * 一次请求只取一次当前时间，避免跨零点出现两种口径。
   * </p>
   *
   * <p>
   * 幂等性：纯查询；数据随时间推进自然变化，不写库。
   * </p>
   *
   * @return 工作台聚合数据，告警与待办最多各 10 条
   * @throws BusinessException 未登录时抛出 401；角色非法时抛出 401
   */
  DashboardVO getDashboard();
}
