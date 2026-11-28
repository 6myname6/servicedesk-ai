package com.servicedesk.controller;

import com.servicedesk.common.api.Result;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.RequiredRole;
import com.servicedesk.service.EngineerService;
import com.servicedesk.vo.EngineerVO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 可派工程师接口，对应接口文档 3.7。
 *
 * <p>
 * 属于接口层，只做参数接收与响应包装：当前用户的可派范围由业务层按角色与团队计算，
 * Controller 不重复判定。角色限制由 {@link RequiredRole} 在拦截器中完成。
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
@RequestMapping("/engineers")
@RequiredRole({ Role.SUPERVISOR, Role.ADMIN })
public class EngineerController {

  /** 可派工程师查询服务。 */
  private final EngineerService engineerService;

  /**
   * 查询当前用户可派单的工程师候选人。
   *
   * @return 工程师列表，按团队 ID、用户 ID 升序；无候选人时为空数组
   */
  @GetMapping
  public Result<List<EngineerVO>> list() {
    log.debug("收到可派工程师列表请求");
    return Result.success(engineerService.listAssignable());
  }
}
