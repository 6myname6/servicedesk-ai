package com.servicedesk.security;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.context.UserContext;
import com.servicedesk.common.exception.BusinessException;
import com.servicedesk.common.tenant.TenantContext;
import com.servicedesk.common.tenant.TenantResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 登录鉴权拦截器，负责解析 token、校验登录态并写入用户上下文。
 *
 * <p>
 * 属于鉴权基础设施层。执行顺序：取请求头 → 校验 Bearer 格式 → 查 Redis 黑名单 →
 * 验签解析 → 查账号停用标记 → 比对有效登录指纹 → 写入 {@link UserContext}。任一步失败抛 401，由全局异常处理器统一输出。
 * </p>
 *
 * <p>
 * 停用检查必须放在验签之后：标记按 userId 存储，而 userId 只能来自验签通过的载荷，
 * 否则任何人报一个 ID 就能试探某个账号是否被停用。也必须放在 {@link UserContext#set} 之前，
 * 避免被拒绝的请求把身份写进线程上下文。
 * </p>
 *
 * <p>
 * {@link #afterCompletion} 必须清理 ThreadLocal，否则 Tomcat 线程复用时
 * 上一个请求的身份会串到下一个请求。
 * </p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AuthInterceptor implements HandlerInterceptor {

  /** 存放 token 的请求头名。 */
  private static final String HEADER_AUTHORIZATION = "Authorization";

  /** token 前缀，注意尾部有空格。 */
  private static final String BEARER_PREFIX = "Bearer ";

  /** JWT 工具，负责验签与解析。 */
  private final JwtUtil jwtUtil;

  /** 登出黑名单，命中说明 token 已失效。 */
  private final TokenBlackList tokenBlackList;

  /** 账号停用标记，命中说明该账号已被管理员停用，需立即失去访问能力。 */
  private final UserStatusCache userStatusCache;

  /** 有效登录指纹，用于识别已被其他设备顶掉的 token。 */
  private final ActiveLoginStore activeLoginStore;

  /** 租户解析器，校验租户状态并返回类型，供持久层注入隔离条件。 */
  private final TenantResolver tenantResolver;

  /**
   * 请求进入前校验身份并填充上下文。
   *
   * @param request  当前请求
   * @param response 当前响应
   * @param handler  处理器
   * @return true 放行
   * @throws BusinessException 未携带、已登出、已过期、被伪造或账号已停用时抛 401
   */
  @Override
  public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
    if (HttpMethod.OPTIONS.matches(request.getMethod())) {
      return true;
    }

    String token = resolveToken(request);
    if (token == null) {
      log.debug("请求未携带 token, uri={}", request.getRequestURI());
      throw new BusinessException(401, "未登录");
    }
    if (tokenBlackList.isInBlackList(token)) {
      log.warn("请求携带已登出的 token, uri={}", request.getRequestURI());
      throw new BusinessException(401, "登录已失效，请重新登录");
    }

    LoginUser loginUser;
    Long tenantId;
    String tenantCode;
    try {
      JwtUtil.ParsedLogin parsed = jwtUtil.parseAll(token);
      loginUser = parsed.user();
      tenantId = parsed.tenantId();
      tenantCode = parsed.tenantCode();
    } catch (BusinessException e) {
      log.warn("token 校验失败, uri={}, reason={}", request.getRequestURI(), e.getMessage());
      throw e;
    }
    try {
      if (userStatusCache.isDisabled(loginUser.id())) {
        log.warn("账号{}已被禁用", loginUser.id());
        throw new BusinessException(401, "账号已被禁用,请联系管理员");
      }
    } catch (BusinessException e) {
      throw e;
    } catch (Exception e) {
      log.error("检查账号{}状态失败", loginUser.id(), e);
      throw new BusinessException(503, "检查账号" + loginUser.id() + "状态失败");
    }
    try {
      if (!activeLoginStore.matches(loginUser.id(), token)) {
        log.warn("请求携带已被顶替的 token, userId={}, uri={}", loginUser.id(), request.getRequestURI());
        throw new BusinessException(401, "账号已在其他设备登录，请重新登录");
      }
    } catch (BusinessException e) {
      throw e;
    } catch (Exception e) {
      log.error("校验有效登录指纹失败, userId={}", loginUser.id(), e);
      throw new BusinessException(503, "服务暂时不可用，请稍后重试");
    }
    String tenantType;
    try {
      tenantType = tenantResolver.requireActiveTypeById(tenantId);
    } catch (BusinessException e) {
      throw e;
    } catch (Exception e) {
      log.error("校验租户{}状态失败", tenantId, e);
      throw new BusinessException(503, "服务暂时不可用，请稍后重试");
    }
    TenantContext.set(tenantId, tenantType, tenantCode);
    UserContext.set(loginUser);
    return true;
  }

  /**
   * 请求结束后清理线程上下文，防止身份串号。
   *
   * @param request  当前请求
   * @param response 当前响应
   * @param handler  处理器
   * @param ex       处理过程中的异常，正常结束时为 null
   */
  @Override
  public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
    UserContext.clear();
    TenantContext.clear();
  }

  /**
   * 从请求头解析 Bearer token。
   *
   * @param request 当前请求
   * @return token 原文，缺失或格式不正确时返回 null
   */
  private String resolveToken(HttpServletRequest request) {
    String header = request.getHeader(HEADER_AUTHORIZATION);
    if (header == null || !header.startsWith(BEARER_PREFIX)) {
      return null;
    }
    String token = header.substring(BEARER_PREFIX.length()).trim();
    return token.isEmpty() ? null : token;
  }
}
