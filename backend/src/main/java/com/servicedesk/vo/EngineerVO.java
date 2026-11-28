package com.servicedesk.vo;

import lombok.Builder;
import lombok.Getter;

/**
 * 可派工程师视图，对应接口文档 3.7。
 *
 * <p>
 * 属于接口出参层。只暴露派单弹窗必需的四个字段，刻意不返回登录名、手机号、邮箱等
 * 账号信息：主管能查候选人，但不等于能看用户档案。
 * </p>
 */
@Getter
@Builder
public class EngineerVO {

  /** 工程师用户 ID，派单时作为 {@code assigneeId}。 */
  private final Long id;

  /** 显示名。 */
  private final String displayName;

  /** 所属团队 ID，非空。 */
  private final Long teamId;

  /** 所属团队名。 */
  private final String teamName;
}
