package com.servicedesk.security;

import com.servicedesk.common.context.LoginUser;
import com.servicedesk.common.exception.BusinessException;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtBuilder;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.jsonwebtoken.security.WeakKeyException;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.UUID;

/**
 * JWT 签发与解析工具。
 *
 * <p>
 * 属于鉴权基础设施层。载荷只写鉴权必需字段（用户 ID、登录名、显示名、角色、团队），
 * 不放密码等敏感数据；前端传的角色与用户 ID 一律不信任，全部以本类解析结果为准。
 * </p>
 *
 * <p>
 * 解析失败统一抛 401，不向上区分「过期」与「伪造」，避免给攻击者反馈。
 * </p>
 */
@Component
public class JwtUtil {

  /** 载荷字段名：登录名。 */
  private static final String CLAIM_USERNAME = "username";

  /** 载荷字段名：显示名。 */
  private static final String CLAIM_DISPLAY_NAME = "displayName";

  /** 载荷字段名：角色。 */
  private static final String CLAIM_ROLE = "role";

  /** 载荷字段名：团队 ID。 */
  private static final String CLAIM_TEAM_ID = "teamId";

  /** 载荷字段名：租户 ID，多租户隔离的业务依据。 */
  private static final String CLAIM_TENANT_ID = "tenantId";

  /** 载荷字段名：租户类型，PLATFORM / TENANT。 */
  private static final String CLAIM_TENANT_TYPE = "tenantType";

  /** 载荷字段名：企业编码，供响应回填，避免按租户 ID 回查。 */
  private static final String CLAIM_TENANT_CODE = "tenantCode";

  /** HS256 要求的最小密钥长度（字节），不足时 jjwt 会拒绝签名。 */
  private static final int MIN_SECRET_BYTES = 32;

  /** 签名密钥，由配置中的 secret 派生。 */
  private final SecretKey secretKey;

  /** JWT 配置，提供有效期。 */
  private final JwtProperties properties;

  /**
   * 构造工具并校验密钥强度。
   *
   * @param properties JWT 配置
   * @throws IllegalStateException 密钥长度不足 32 字节时抛出，属于启动期配置错误
   */
  public JwtUtil(JwtProperties properties) {
    this.properties = properties;
    try {
      this.secretKey = Keys.hmacShaKeyFor(properties.secret().getBytes(StandardCharsets.UTF_8));
    } catch (WeakKeyException | IllegalArgumentException e) {
      throw new IllegalStateException("jwt.secret 长度不足 " + MIN_SECRET_BYTES + " 字节，无法用于 HS256 签名", e);
    }
  }

  /**
   * 为登录用户签发带租户载荷的 token，生产登录唯一入口。
   *
   * <p>
   * 每次签发写入随机 jti：JWT 的时间戳精确到秒，同一秒内的两次登录若载荷完全相同，
   * 生成的 token 会一模一样，「后登录顶掉先登录」就无从区分。jti 保证每次登录的 token
   * 字符串唯一，有效登录指纹才有意义。
   * </p>
   *
   * @param user       登录用户快照，不能为 null
   * @param tenantId   所属租户 ID，不能为 null
   * @param tenantType 租户类型：PLATFORM / TENANT
   * @param tenantCode 企业编码
   * @return 签好名的 JWT 字符串
   */
  public String generate(LoginUser user, Long tenantId, String tenantType, String tenantCode) {
    return baseBuilder(user)
        .claim(CLAIM_TENANT_ID, tenantId)
        .claim(CLAIM_TENANT_TYPE, tenantType)
        .claim(CLAIM_TENANT_CODE, tenantCode)
        .compact();
  }

  /**
   * 签发不含租户载荷的 token，只用于测试构造「改造前的旧凭证」。
   *
   * <p>
   * 生产登录必须使用 {@link #generate(LoginUser, Long, String)}：
   * 缺少租户载荷的 token 会被拦截器按无效凭证拒绝。
   * </p>
   *
   * @param user 登录用户快照，不能为 null
   * @return 不含 {@code tenantId} / {@code tenantType} 的 JWT
   */
  public String generate(LoginUser user) {
    return baseBuilder(user).compact();
  }

  /**
   * 构造不含任何业务 claim 的 JWT 骨架，由调用方按需追加租户载荷。
   *
   * @param user 登录用户快照
   * @return JWT 构造器
   */
  private JwtBuilder baseBuilder(LoginUser user) {
    Instant now = Instant.now();
    return Jwts.builder()
        .subject(String.valueOf(user.id()))
        .id(UUID.randomUUID().toString())
        .claim(CLAIM_USERNAME, user.username())
        .claim(CLAIM_DISPLAY_NAME, user.displayName())
        .claim(CLAIM_ROLE, user.role())
        .claim(CLAIM_TEAM_ID, user.teamId())
        .issuedAt(Date.from(now))
        .expiration(Date.from(now.plusSeconds(properties.expireSeconds())))
        .signWith(secretKey);
  }

  /**
   * 解析 token 并还原登录用户。
   *
   * @param token 前端携带的 JWT，不含 Bearer 前缀
   * @return 登录用户快照
   * @throws BusinessException token 过期、被篡改或格式非法时抛出，状态码 401
   */
  public LoginUser parse(String token) {
    return toLoginUser(parseClaimsOrThrow(token));
  }

  /**
   * 解析 token 并同时还原租户身份，供鉴权拦截器使用。
   *
   * <p>
   * 与 {@link #parse(String)} 相比多校验两个租户载荷：缺任一字段都视为无效凭证，
   * 避免改造前签发的旧 token 在无租户上下文的情况下继续访问。
   * </p>
   *
   * @param token 前端携带的 JWT，不含 Bearer 前缀
   * @return 用户与租户载荷
   * @throws BusinessException token 过期、被篡改、格式非法或缺少租户载荷时抛出，状态码 401
   */
  public ParsedLogin parseAll(String token) {
    Claims claims = parseClaimsOrThrow(token);
    LoginUser user = toLoginUser(claims);
    Long tenantId = readLong(claims, CLAIM_TENANT_ID);
    String tenantType = claims.get(CLAIM_TENANT_TYPE, String.class);
    String tenantCode = claims.get(CLAIM_TENANT_CODE, String.class);
    if (tenantId == null || tenantType == null || tenantType.isBlank()
        || tenantCode == null || tenantCode.isBlank()) {
      throw new BusinessException(401, "登录凭证无效");
    }
    return new ParsedLogin(user, tenantId, tenantType, tenantCode);
  }

  /**
   * 验签并取出载荷，失败统一转 401。
   *
   * @param token JWT 字符串
   * @return 载荷
   * @throws BusinessException 过期、被篡改或格式非法时抛出
   */
  private Claims parseClaimsOrThrow(String token) {
    try {
      return parseClaims(token);
    } catch (ExpiredJwtException e) {
      throw new BusinessException(401, "登录已过期，请重新登录");
    } catch (JwtException | IllegalArgumentException e) {
      throw new BusinessException(401, "登录凭证无效");
    }
  }

  /**
   * 从载荷还原登录用户，字段缺失或类型不符统一转 401。
   *
   * @param claims 已验签的载荷
   * @return 登录用户快照
   * @throws BusinessException 载荷不完整时抛出
   */
  private LoginUser toLoginUser(Claims claims) {
    try {
      return new LoginUser(
          Long.valueOf(claims.getSubject()),
          claims.get(CLAIM_USERNAME, String.class),
          claims.get(CLAIM_DISPLAY_NAME, String.class),
          claims.get(CLAIM_ROLE, String.class),
          readLong(claims, CLAIM_TEAM_ID));
    } catch (RuntimeException e) {
      throw new BusinessException(401, "登录凭证无效");
    }
  }

  /**
   * 读取数值型载荷，不存在或类型不符时返回 null。
   *
   * @param claims 载荷
   * @param name   字段名
   * @return 数值，缺失时返回 null
   */
  private static Long readLong(Claims claims, String name) {
    Object value = claims.get(name);
    return value instanceof Number number ? number.longValue() : null;
  }

  /**
   * 计算 token 剩余有效秒数，用于登出时设置黑名单的过期时间。
   *
   * @param token 前端携带的 JWT
   * @return 剩余秒数，已过期或无法解析时返回 0
   */
  public long remainingSeconds(String token) {
    try {
      Instant expiration = parseClaims(token).getExpiration().toInstant();
      return Math.max(expiration.getEpochSecond() - Instant.now().getEpochSecond(), 0);
    } catch (JwtException | IllegalArgumentException e) {
      return 0;
    }
  }

  /**
   * token 有效期（秒），供登录接口回填 {@code expiresIn}。
   *
   * @return 配置的有效期秒数
   */
  public long getExpireSeconds() {
    return properties.expireSeconds();
  }

  /**
   * 校验签名并取出载荷。
   *
   * @param token JWT 字符串
   * @return 载荷
   */
  public Claims parseClaims(String token) {
    return Jwts.parser()
        .verifyWith(secretKey)
        .build()
        .parseSignedClaims(token)
        .getPayload();
  }

  /**
   * 一次验签解析出的完整登录态：用户快照 + 租户身份。
   *
   * @param user       登录用户快照
   * @param tenantId   所属租户 ID
   * @param tenantType 租户类型：PLATFORM / TENANT
   * @param tenantCode 企业编码
   */
  public record ParsedLogin(LoginUser user, Long tenantId, String tenantType, String tenantCode) {
  }
}
