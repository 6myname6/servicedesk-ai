package com.servicedesk.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.common.api.Result;
import com.servicedesk.dto.request.admin.LlmCallQueryRequest;
import com.servicedesk.entity.enums.Role;
import com.servicedesk.security.RequiredRole;
import com.servicedesk.service.LlmCallQueryService;
import com.servicedesk.vo.LlmCallVO;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;

/**
 * 模型调用记录接口，对应接口文档 9.14。
 *
 * <p>
 * 属于接口层，只做参数接收与响应包装。整个控制器只对管理员开放：
 * {@code llm_call} 没有团队字段，无法按主管的数据范围过滤，
 * 对主管开放等于放开全量 AI 调用明细与错误信息。
 * </p>
 *
 * <p>
 * 路径不含 {@code /api}：{@code server.servlet.context-path} 在进入 DispatcherServlet
 * 前已被剥离。
 * </p>
 */
@RestController
@RequiredArgsConstructor
@RequestMapping("/admin/llm-calls")
@RequiredRole(Role.ADMIN)
public class LlmCallAdminController {

  /** 调用记录查询服务。 */
  private final LlmCallQueryService llmCallQueryService;

  /**
   * 分页查询模型调用记录。
   *
   * @param query 查询条件，含场景、模型、状态、链路、发起人与时间范围
   * @return 分页结果，按调用时间倒序，不含成本字段
   */
  @GetMapping
  public Result<PageResult<LlmCallVO>> page(@Valid LlmCallQueryRequest query) {
    return Result.success(llmCallQueryService.page(query));
  }
}
