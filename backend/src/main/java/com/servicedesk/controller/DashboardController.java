package com.servicedesk.controller;

import com.servicedesk.common.api.Result;
import com.servicedesk.service.DashboardService;
import com.servicedesk.vo.DashboardVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作台聚合接口，对应接口文档 8.3（R-02）。
 *
 * <p>
 * 属于接口层。登录即可访问，数据范围由业务层按当前角色裁剪，Controller 不判角色；
 * 五个区块一次返回，避免前端首屏发多个请求。
 * </p>
 *
 * <p>
 * 路径不含 {@code /api}：{@code server.servlet.context-path} 在进入 DispatcherServlet
 * 前已被剥离。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/dashboard")
public class DashboardController {

  /** 工作台聚合服务。 */
  private final DashboardService dashboardService;

  /**
   * 查询当前登录用户的工作台聚合数据。
   *
   * @return 工作台聚合，见接口文档附录 A.22
   */
  @GetMapping
  public Result<DashboardVO> getDashboard() {
    log.debug("收到工作台聚合请求");
    return Result.success(dashboardService.getDashboard());
  }
}
