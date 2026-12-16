package com.servicedesk.service;

import com.servicedesk.dto.request.auth.ChangePasswordRequest;
import com.servicedesk.dto.request.auth.EmailCodeLoginRequest;
import com.servicedesk.dto.request.auth.EmailRegisterRequest;
import com.servicedesk.dto.request.auth.LoginRequest;
import com.servicedesk.dto.request.auth.SendEmailCodeRequest;
import com.servicedesk.vo.EmailCodeVO;
import com.servicedesk.vo.LoginVO;
import com.servicedesk.vo.UserVO;

/**
 * 认证服务，负责登录、登出、当前用户查询与自助改密。
 *
 * <p>
 * 属于业务层。接口不暴露 token 解析细节，登出所需的 token 原文由 Controller 从请求头提取后传入。
 * 改密只处理「本人改本人」，管理员重置密码仍走用户管理（M-01），两条路径不共用。
 * </p>
 */
public interface AuthService {

  /**
   * 用户名密码登录。
   *
   * <p>
   * 客户端 IP 由接口层解析后传入，而不是在服务层从请求上下文读取：
   * 服务层不依赖 Servlet API，便于单测；同时让「限流按哪个 IP 计数」这件事在调用处可见。
   * </p>
   *
   * @param request  登录请求，包含用户名与明文密码
   * @param clientIp 客户端 IP，用于 IP 维度失败限流，不能为空白
   * @return token、有效期与用户信息
   * @throws com.servicedesk.common.exception.BusinessException 用户名或密码错误抛 401，账号停用抛 403，
   *                                                           账号或 IP 失败次数过多抛 429，Redis 不可用抛 503
   */
  LoginVO login(LoginRequest request, String clientIp);

  /**
   * 发送邮箱验证码，用于邮箱注册或邮箱验证码登录。
   *
   * <p>
   * 业务规则见开发文档 7.10.1：验证码 6 位、5 分钟有效、单次使用；
   * 同一邮箱 60 秒冷却、每小时 5 次、每天 10 次；REGISTER 场景邮箱已注册返回 409，
   * LOGIN 场景为防枚举，邮箱未注册或账号停用也返回 200 但不实际投递。
   * </p>
   *
   * @param request 发送请求，包含企业编码、邮箱与场景
   * @return 验证码有效期与冷却时间
   * @throws com.servicedesk.common.exception.BusinessException 企业不存在或停用、场景非法抛 400；
   *                                                            REGISTER 邮箱已注册抛 409；频控超限抛 429；
   *                                                            Redis 或邮件通道不可用抛 503
   */
  EmailCodeVO sendEmailCode(SendEmailCodeRequest request);

  /**
   * 邮箱验证码登录。
   *
   * <p>
   * 验证码错误、过期、已使用、尝试超限与邮箱未注册统一返回同一个 400，不区分原因；
   * 登录成功后的 token 签发与有效登录指纹绑定与用户名密码登录完全一致。
   * </p>
   *
   * @param request 登录请求，包含企业编码、邮箱与验证码
   * @return token、有效期与用户信息
   * @throws com.servicedesk.common.exception.BusinessException 企业编码不存在抛 401、企业停用抛 403；
   *                                                            验证码无效或邮箱未注册抛 400；账号停用抛 403；
   *                                                            依赖不可用抛 503
   */
  LoginVO loginByEmail(EmailCodeLoginRequest request);

  /**
   * 邮箱验证码注册，注册成功后直接返回 token。
   *
   * <p>
   * 业务规则见开发文档 7.10.3：唯一自助注册入口；角色固定 {@code REPORTER}、团队为空、状态启用，
   * 不接受客户端自选角色或团队；邮箱与用户名在租户内唯一，冲突返回 409。
   * 校验顺序为「租户 → 平台租户 → 唯一性 → 验证码 → 写库」，用户名重复时不浪费验证码。
   * </p>
   *
   * @param request 注册请求，包含企业编码、邮箱、验证码、用户名、密码与显示名
   * @return token、有效期与用户信息
   * @throws com.servicedesk.common.exception.BusinessException 企业不存在或停用、平台租户抛 400；
   *                                                            邮箱或用户名重复抛 409；
   *                                                            验证码无效抛 400；依赖不可用抛 503
   */
  LoginVO register(EmailRegisterRequest request);

  /**
   * 登出，把当前 token 加入黑名单。
   *
   * @param token 当前请求携带的 JWT 原文
   */
  void logout(String token);

  /**
   * 查询当前登录用户，数据以数据库为准而非 token 载荷。
   *
   * @return 最新的用户信息
   * @throws com.servicedesk.common.exception.BusinessException 未登录或用户已被删除时抛 401
   */
  UserVO currentUser();

  /**
   * 修改当前登录用户的密码。
   *
   * <p>
   * 事务边界：单表更新，只有一次 {@code UPDATE}；旧密码校验全部在写库前完成。
   * 幂等性：不幂等，成功后旧密码立即失效，再用旧密码提交会返回 400。
   * </p>
   *
   * <p>
   * 改密不主动失效当前 token：用户刚完成身份校验，强制重登只会制造额外摩擦；
   * 其他设备的 token 按有效期自然过期。若业务改为强制重登，属于契约变更，需先评审。
   * </p>
   *
   * @param request 改密入参，原密码与新密码均必填
   * @throws com.servicedesk.common.exception.BusinessException 未登录或账号已删除抛 401；
   *                                                           原密码不正确、新密码与原密码相同抛 400
   */
  void changePassword(ChangePasswordRequest request);
}
