package com.servicedesk.service;

import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.vo.EngineerVO;

import java.util.List;

/**
 * 可派工程师查询服务，对应接口文档 3.7。
 *
 * <p>
 * 属于业务层。只读，不参与派单判定：派单时仍由 {@code TicketServiceImpl#assign}
 * 重新校验角色、状态与团队归属，候选人列表仅用于生成前端下拉选项。
 * </p>
 */
public interface EngineerService {

  /**
   * 查询当前用户可派单的工程师候选人。
   *
   * <p>
   * 事务边界：只读，不加事务。主管按 {@code team.supervisor_id = 当前用户} 裁剪到所管理团队；
   * 管理员不限制团队；两种角色都只返回启用中且已加入团队的 {@code ENGINEER}。
   * </p>
   *
   * <p>
   * 幂等性：纯查询，不写任何数据；账号停用后下一次请求立即生效，不做缓存。
   * </p>
   *
   * @return 工程师列表，按团队 ID、用户 ID 升序；无候选人时为空列表
   * @throws BusinessException 当前角色不是主管或管理员时抛出 403；未登录抛出 401
   */
  List<EngineerVO> listAssignable();
}
