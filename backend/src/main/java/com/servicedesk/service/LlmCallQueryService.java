package com.servicedesk.service;

import com.servicedesk.common.api.PageResult;
import com.servicedesk.dto.request.admin.LlmCallQueryRequest;
import com.servicedesk.vo.LlmCallVO;

/**
 * 模型调用记录查询服务，对应接口文档 9.14。
 *
 * <p>
 * 属于业务接口层。只读，不写 {@code llm_call}；写入仍由
 * {@code LlmCallRecorder} 负责，读写职责分开。
 * </p>
 */
public interface LlmCallQueryService {

  /**
   * 分页查询模型调用记录。
   *
   * <p>
   * 事务边界：只读，不加事务。时间条件不传时默认近 7 天，
   * 避免百万级计量表被全量分页扫描。
   * </p>
   *
   * @param query 查询条件，分页参数已带默认值
   * @return 分页结果，按调用时间倒序，不含成本字段
   * @throws com.servicedesk.common.exception.BusinessException 场景、状态非法或开始时间晚于结束时间抛 400
   */
  PageResult<LlmCallVO> page(LlmCallQueryRequest query);
}
