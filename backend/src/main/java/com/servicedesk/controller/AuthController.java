package com.servicedesk.controller;

import com.servicedesk.common.api.Result;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.dto.request.auth.ChangePasswordRequest;
import com.servicedesk.dto.request.auth.EmailCodeLoginRequest;
import com.servicedesk.dto.request.auth.EmailRegisterRequest;
import com.servicedesk.dto.request.auth.LoginRequest;
import com.servicedesk.dto.request.auth.SendEmailCodeRequest;
import com.servicedesk.security.ClientIpResolver;
import com.servicedesk.service.AuthService;
import com.servicedesk.vo.EmailCodeVO;
import com.servicedesk.vo.LoginVO;
import com.servicedesk.vo.UserVO;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 认证接口，对应接口文档第 1 章。
 *
 * <p>
 * 属于接口层，只做参数接收与响应包装，业务规则全部在 {@link AuthService}。
 * 除 {@code /auth/login} 外，本控制器的其余接口都需要通过鉴权拦截器。
 * </p>
 */
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/auth")
public class AuthController {

  /** 鉴权请求头中的 Bearer 前缀，尾部带空格。 */
  private static final String BEARER_PREFIX = "Bearer ";

  /** 认证服务。 */
  private final AuthService authService;

  /** 客户端 IP 解析器，为登录失败限流提供 IP 维度。 */
  private final ClientIpResolver clientIpResolver;

  /**
   * 用户名密码登录。
   *
   * <p>
   * 客户端 IP 由本层解析后显式传给服务层，避免服务层依赖 Servlet API；
   * 解析规则见 {@link ClientIpResolver}，默认不信任 {@code X-Forwarded-For}。
   * </p>
   *
   * @param request     登录请求
   * @param httpRequest 当前 HTTP 请求，用于取客户端 IP
   * @return token、有效期与用户信息
   */
  @PostMapping("/login")
  public Result<LoginVO> login(@RequestBody @Valid LoginRequest request, HttpServletRequest httpRequest) {
    String clientIp = clientIpResolver.resolve(httpRequest);
    log.debug("收到登录请求, username={}, ip={}", request.getUsername(), clientIp);
    return Result.success(authService.login(request, clientIp));
  }

  /**
   * 发送邮箱验证码，用于邮箱注册或邮箱验证码登录。
   *
   * <p>
   * 权限：公开，已在 {@code WebMvcConfig} 白名单中登记。
   * 响应只返回有效期与冷却时间，验证码原文不进响应也不进日志。
   * </p>
   *
   * @param request 发送请求，包含企业编码、邮箱与场景
   * @return 验证码有效期与冷却时间
   */
  @PostMapping("/email/code")
  public Result<EmailCodeVO> sendEmailCode(@RequestBody @Valid SendEmailCodeRequest request) {
    log.debug("收到发送邮箱验证码请求, tenantCode={}, scene={}", request.getTenantCode(), request.getScene());
    return Result.success(authService.sendEmailCode(request));
  }

  /**
   * 邮箱验证码登录。
   *
   * <p>
   * 权限：公开。登录成功后的响应结构与用户名密码登录完全一致，
   * 同样受一处登录规则约束（新登录顶掉旧 token）。
   * </p>
   *
   * @param request 登录请求，包含企业编码、邮箱与 6 位验证码
   * @return token、有效期与用户信息
   */
  @PostMapping("/login/email")
  public Result<LoginVO> loginByEmail(@RequestBody @Valid EmailCodeLoginRequest request) {
    log.debug("收到邮箱验证码登录请求, tenantCode={}", request.getTenantCode());
    return Result.success(authService.loginByEmail(request));
  }

  /**
   * 邮箱验证码注册。
   *
   * <p>
   * 权限：公开。注册成功即完成登录，响应结构与登录接口一致，前端无需再调登录；
   * 角色固定为报修人、团队为空，不接受角色与团队参数。
   * </p>
   *
   * @param request 注册请求，包含企业编码、邮箱、验证码、用户名、密码与显示名
   * @return token、有效期与用户信息
   */
  @PostMapping("/register")
  public Result<LoginVO> register(@RequestBody @Valid EmailRegisterRequest request) {
    log.debug("收到邮箱注册请求, tenantCode={}, username={}", request.getTenantCode(), request.getUsername());
    return Result.success(authService.register(request));
  }

  /**
   * 退出登录，把当前 token 加入黑名单。
   *
   * @param authorization 鉴权请求头，形如 {@code Bearer xxx}
   * @return 无数据的成功响应
   */
  @PostMapping("/logout")
  public Result<Void> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
    log.debug("收到登出请求");
    authService.logout(extractToken(authorization));
    return Result.success();
  }

  /**
   * 查询当前登录用户。
   *
   * @return 当前用户信息
   */
  @GetMapping("/me")
  public Result<UserVO> me() {
    return Result.success(authService.currentUser());
  }

  /**
   * 修改当前登录用户的密码。
   *
   * <p>
   * 不接收 userId：只能改自己，避免登录用户越权改他人密码；
   * 原密码校验在业务层完成，接口层只做格式校验。
   * </p>
   *
   * @param request 改密入参，原密码与新密码均必填
   * @return 无数据的成功响应
   */
  @PutMapping("/password")
  public Result<Void> changePassword(@RequestBody @Valid ChangePasswordRequest request) {
    log.debug("收到修改密码请求");
    authService.changePassword(request);
    return Result.success();
  }

  /**
   * 从鉴权请求头提取 token 原文。
   *
   * @param authorization 鉴权请求头
   * @return JWT 原文
   * @throws BusinessException 请求头缺失或格式不正确时抛 401
   */
  private String extractToken(String authorization) {
    if (authorization == null || !authorization.startsWith(BEARER_PREFIX)) {
      throw new BusinessException(401, "未登录");
    }
    String token = authorization.substring(BEARER_PREFIX.length()).trim();
    if (token.isEmpty()) {
      throw new BusinessException(401, "未登录");
    }
    return token;
  }
}
