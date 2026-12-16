# Implementation Plan: 邮箱验证码登录与注册

**Branch**: `004-email-code-auth` | **Date**: 2026-12-16 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/004-email-code-auth/spec.md`

## Summary

在现有用户名密码认证之外补三条公开入口：发送邮箱验证码（`POST /auth/email/code`）、邮箱验证码登录（`POST /auth/login/email`）、邮箱注册（`POST /auth/register`）。验证码 6 位、5 分钟有效、单次使用、连续 5 次错误作废，存 Redis 不落库；同一租户内同一邮箱 60 秒冷却、每小时 5 次、每天 10 次。注册固定 `REPORTER`、无团队，邮箱与用户名租户内唯一。生产走真实 SMTP，开发/测试用配置开关 + 固定验证码 `123456` 且不真实发信。全程复用既有的租户解析、JWT 签发与一处登录（有效登录指纹）机制，不新增表、不新增账号字段。

## Technical Context

**Language/Version**: Java 17（`backend/pom.xml` 的 `java.version`）

**Primary Dependencies**: Spring Boot 3.5.16（web / validation / data-redis）、MyBatis-Plus 3.5.18、jjwt 0.13.0、spring-security-crypto、Lombok；**新增 `spring-boot-starter-mail`**（已获用户确认，用于生产 SMTP 发信）

**Storage**: MySQL 8（`sys_user`，不新增表与字段）、Redis 7（验证码、频控计数、有效登录指纹）；无 PostgreSQL 参与

**Testing**: JUnit 5 + AssertJ + MockMvc，`@SpringBootTest` 跑真实 MySQL 与 Redis；`Clock.fixed(...)` 用于跨天配额用例

**Target Platform**: 后端 Web 服务（`server.servlet.context-path=/api`），本期不做前端页面

**Project Type**: 单体后端 Web 应用（`backend/` 单模块）

**Performance Goals**: 发送验证码与校验各一条 Redis 命令链（≤3 次往返）；登录/注册响应时间与用户名密码登录同一量级（≤500ms，不含真实 SMTP 投递）

**Constraints**: 验证码明文不得进入日志与响应；Redis 不可用时按 fail-closed 返回 503；双数据源下只使用 MySQL 会话与 Redis，不触碰 PG

**Scale/Scope**: 3 个公开接口、3 个请求 DTO、1 个响应 VO、1 个枚举、2 个安全组件、1 个配置类；预计 6 个业务文件改动 + 4 个新增文件

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

| 原则 | 检查点 | 结论 |
| --- | --- | --- |
| I. 契约文档先行 | 接口文档 1.4 ~ 1.6 与开发文档 7.10.1 ~ 7.10.4 已定稿；本次补齐了「企业编码不存在/停用」在发送验证码与注册两条入口的 400 口径 | 通过（文档已先行） |
| II. 分层与依赖方向 | `AuthController`（参数校验 + 包装）→ `AuthServiceImpl`（编排）→ `EmailCodeStore` / `EmailCodeSender` / `TenantResolver`（组件）→ `SysUserMapper`；组件不注入 Service、不互调 | 通过 |
| III. 统一错误与安全边界 | 验证码错误/过期/已用/超限统一 400 同一提示；企业不存在 400、租户停用 400（发送/注册）与 401/403（登录）；邮箱已注册 409；频控 429；邮件或 Redis 不可用 503；密码 BCrypt；日志不含验证码与密码 | 通过 |
| IV. 时间、事务与幂等 | 每日配额用注入的 `Clock` 计算当日键与到零点 TTL；注册写库在一个事务内；验证码消费用 Lua 原子「比对 + 删除」，保证单次使用；抢冷却用 `SET NX EX` 原子占位 | 通过 |
| V. 注释、命名与拆分 | 新增类均带类/方法/字段注释；命名用 `EmailCodeStore` / `EmailCodeSender` / `EmailCodeProperties` / `EmailCodeScene`，不使用 Helper/Util/Manager；单类不超 500 行、依赖不超 7 个 | 通过 |

无违反项，`Complexity Tracking` 留空。

## Project Structure

### Documentation (this feature)

```text
specs/004-email-code-auth/
├── spec.md              # 已完成（/speckit-specify）
├── plan.md              # 本文件（/speckit-plan）
├── checklists/requirements.md
└── tasks.md             # /speckit-tasks 生成，不在本次范围内
```

> 按项目约定（非核心特性，且契约已在接口文档 1.4 ~ 1.6 定稿、无新表与无新契约产物），本次不生成 `research.md`、`data-model.md`、`contracts/`、`quickstart.md`。关键设计决策直接写在本文件「关键设计决策」一节。

### Source Code (repository root)

```text
backend/src/main/java/com/servicedesk/
├── controller/
│   └── AuthController.java                    # 改：新增 sendEmailCode / loginByEmail / register
├── dto/request/auth/
│   ├── SendEmailCodeRequest.java              # 新增
│   ├── EmailCodeLoginRequest.java             # 新增
│   └── EmailRegisterRequest.java              # 新增
├── vo/
│   └── EmailCodeVO.java                       # 新增：expiresIn / cooldownSeconds
├── entity/enums/
│   └── EmailCodeScene.java                    # 新增：REGISTER / LOGIN + from(String)
├── security/
│   ├── EmailCodeStore.java                    # 新增：Redis 存码、原子校验消费、频控计数
│   ├── EmailCodeSender.java                   # 新增：SMTP 发信 + 开发固定码开关
│   └── EmailCodeProperties.java               # 新增：app.email-code 配置绑定
├── common/config/
│   └── WebMvcConfig.java                      # 改：白名单新增三条公开路径
├── common/tenant/
│   └── TenantResolver.java                    # 改：新增「发送验证码 / 注册」口径的解析方法（400）
├── service/
│   ├── AuthService.java                       # 改：新增三个方法签名
│   └── impl/AuthServiceImpl.java              # 改：三条新链路 + 抽取 issueLogin 复用签发
└── resources/
    ├── application.yml                        # 改：spring.mail + app.email-code
    ├── application-dev.yml                    # 改：dev-fixed-enabled=true
    └── application-prod.yml                   # 改：显式 dev-fixed-enabled=false

backend/src/test/java/com/servicedesk/
└── controller/AuthEmailCodeTest.java          # 新增：发送 / 登录 / 注册全链路与边界
```

**Structure Decision**: 沿用现有单体分层（controller → service → 组件 → mapper）。验证码属于鉴权基础设施，放在 `security` 包，与 `ActiveLoginStore`、`TokenBlackList`、`LoginRateLimiter` 同层；三个 DTO 放 `dto/request/auth`，与 `LoginRequest` 同包；场景枚举放 `entity/enums`，与 `Role` 同包。

## 关键设计决策

### 1. Redis 键设计与原子性

| 用途 | 键格式 | 类型 / TTL | 说明 |
| --- | --- | --- | --- |
| 验证码 | `auth:emailCode:code:{scene}:{tenantId}:{email}` | String / 300s | 值为 6 位数字；场景隔离，LOGIN 码不能注册 |
| 错误次数 | `auth:emailCode:fail:{scene}:{tenantId}:{email}` | Counter / 300s | 只在错误时自增，达到 5 次删除验证码键 |
| 发送冷却 | `auth:emailCode:cooldown:{tenantId}:{email}` | `SET NX EX 60` | 不区分场景，命中即 429 |
| 小时配额 | `auth:emailCode:hour:{tenantId}:{email}:{yyyyMMddHH}` | Counter / 3600s | 复用 `RedisAtomicCounter.incrWithTtl` |
| 天配额 | `auth:emailCode:day:{tenantId}:{email}:{yyyyMMdd}` | Counter / 到次日零点秒数 | 日期与 TTL 由注入的 `Clock` 计算 |

- 校验与消费必须一次 Lua 完成：`GET` 比对 → 不符则 `INCR` 错误次数并在达到上限时 `DEL` 验证码 → 相符则 `DEL` 验证码与错误次数。拆成多步会出现「并发两次都读到同一验证码」的重复使用漏洞。
- 冷却用 `SET NX EX` 占位，两次并发发送只有一次能占到位。
- 键都带 `tenantId`：同一邮箱在两个租户各有一个账号时，互不覆盖、互不挤占配额。

### 2. 发送链路顺序

1. 解析租户（新方法 `requireActiveByCodeForEmailAuth`，不存在或停用统一 400「企业不存在或已停用」）；写 `TenantContext`，`finally` 清理。
2. 归一化邮箱（trim + 小写）、解析场景（非法 400）。
3. 场景分支：`REGISTER` 查同租户邮箱，已存在直接 409「邮箱已被注册」；`LOGIN` 查账号，未注册或已停用按 200 静默返回、不投递（防枚举，与 7.10.1 一致）。
4. 平台租户 + `REGISTER` → 400「平台租户不支持注册」。
5. 配额检查（小时 → 天）→ 冷却占位；任一不过 429。
6. 生成验证码（开发开关开启则固定 `123456`）→ 投递（开关开启则跳过实际发信）→ 写验证码键与配额计数。
7. 投递失败：释放冷却键、返回 503，配额不计数（计数在投递成功后才写）。投递成功但 Redis 写失败：返回 503，验证码不可用，由用户重试。

### 3. 登录链路顺序

解析租户（沿用 `requireActiveByCode` 的 401 / 403 口径）→ 写上下文 → 原子校验并消费 `LOGIN` 验证码（失败统一 400）→ 按邮箱查账号（租户拦截器自动带 `tenant_id`）→ 账号不存在同样 400 → 停用 403「账号已停用」→ 复用抽取出的 `issueLogin(user, tenant)` 签发 token 并写有效登录指纹（Redis 失败 503）→ `finally` 清理上下文。

`issueLogin` 由现有用户名密码登录与邮箱登录、注册三处共用，避免三份签发逻辑漂移；用户名密码登录额外保留「成功后清账号失败计数」。

### 4. 注册链路顺序

解析租户（400 口径）→ 平台租户拒绝 400 → 邮箱唯一（409）→ 用户名唯一（409）→ 原子校验并消费 `REGISTER` 验证码（400）→ `@Transactional` 插入账号：`tenant_id=当前租户`、`role=REPORTER`、`team_id/customer_id=null`、`status=1`、密码 BCrypt、邮箱小写 → `issueLogin` 直接返回 token。并发唯一键冲突由 `DuplicateKeyException` 兜底转 409。

> 先做唯一性校验再消费验证码：用户名填重复时不浪费一次验证码；注册场景的邮箱枚举风险已由「发送 REGISTER 验证码时 409」公开，不因顺序额外泄露。

### 5. 邮件投递与配置

```yaml
spring:
  mail:
    host: ${MAIL_HOST:localhost}
    port: ${MAIL_PORT:25}
    username: ${MAIL_USERNAME:}
    password: ${MAIL_PASSWORD:}
    properties:
      mail.smtp.auth: ${MAIL_SMTP_AUTH:false}
      mail.smtp.starttls.enable: ${MAIL_SMTP_STARTTLS:false}
app:
  email-code:
    expire-seconds: 300
    cooldown-seconds: 60
    hourly-limit: 5
    daily-limit: 10
    max-verify-attempts: 5
    dev-fixed-enabled: false
    dev-fixed-code: "123456"
```

- `EmailCodeSender` 用 `ObjectProvider<JavaMailSender>` 注入：未配置 `spring.mail.host` 时自动装配不产生 Bean，此时真实发送返回 503「服务暂时不可用，请稍后重试」，应用仍可启动，不影响其他接口。
- `application-dev.yml` 打开 `dev-fixed-enabled`；`application-prod.yml` 显式关闭。`EmailCodeSender` 启动时若发现「prod profile + 固定码开启」直接抛异常阻止启动，避免把固定码带上线。
- 固定码开启时**仍写入 Redis**，只跳过 SMTP 投递：冷却、场景隔离、次数限制、错误作废逻辑与生产完全一致，测试才有意义。
- 邮件正文为纯文本，含 6 位码、5 分钟有效期与场景说明；不打印验证码、不开启 JavaMail debug。

### 6. 接口与错误码映射

| 接口 | 场景 | 结果 |
| --- | --- | --- |
| `POST /auth/email/code` | 成功 | 200 `{expiresIn:300, cooldownSeconds:60}` |
| | 企业不存在 / 停用 | 400「企业不存在或已停用」 |
| | 平台租户 + REGISTER | 400「平台租户不支持注册」 |
| | REGISTER 且邮箱已注册 | 409「邮箱已被注册」 |
| | 60 秒内重复 / 小时或天超限 | 429 |
| | 邮件服务或 Redis 不可用 | 503 |
| `POST /auth/login/email` | 成功 | 200 `LoginVO` |
| | 企业不存在 | 401「企业编码或账号密码错误」 |
| | 企业停用 | 403「企业已停用，请联系平台管理员」 |
| | 验证码错误/过期/已用/超 5 次、邮箱未注册 | 400「验证码无效或已过期」 |
| | 账号停用 | 403「账号已停用」 |
| `POST /auth/register` | 成功 | 200 `LoginVO`（已登录） |
| | 企业不存在/停用、平台租户 | 400 |
| | 邮箱或用户名重复 | 409 |
| | 验证码无效/场景不符 | 400「验证码无效或已过期」 |

三条路径都必须加入 `WebMvcConfig.WHITE_LIST`（写不带 `/api` 前缀的形式），否则会被鉴权拦截器直接 401。

### 7. 字段校验（DTO）

| DTO | 校验 |
| --- | --- |
| `SendEmailCodeRequest` | `tenantCode` 必填 3-32 且 `^[a-z0-9-]+$`；`email` 必填 ≤64 且邮箱格式；`scene` 必填 |
| `EmailCodeLoginRequest` | 同上企业编码与邮箱；`code` 必填 `^\d{6}$` |
| `EmailRegisterRequest` | 上述 + `username` 3-32、`password` 8-32 且同时含字母与数字、`displayName` 必填 ≤32 |

格式错误统一由 `@Valid` + `GlobalExceptionHandler` 转 400，Service 不再重复做格式校验。

### 8. 测试计划（`AuthEmailCodeTest`）

覆盖：发送成功返回有效期与冷却；60 秒冷却 429；REGISTER 邮箱已注册 409；LOGIN 未注册/停用账号 200 且 Redis 无验证码键；企业不存在/停用 400；平台租户注册与发码 400；验证码登录成功且回填租户；错误码、重复使用、过期、5 次错误作废均返回同一 400；LOGIN 码不能注册；注册成功角色 `REPORTER`、无团队、返回 token；邮箱/用户名重复 409；跨租户同名邮箱注册成功；下游「发码时启用、登录前被停用」返回 403。用例用 `@Transactional` 回滚数据库，Redis 键按邮箱后缀精确清理；跨天配额用 `Clock.fixed` 覆盖天窗口。

## 文档影响

- 已改：`接口文档.md` 1.4 ~ 1.6 补充企业编码口径与 400 错误码表；`开发文档.md` 7.10.1 ~ 7.10.3 补充企业编码、平台租户、投递失败规则。
- 无数据库变更，`数据库设计.md` 不改；无新增枚举值（`REGISTER` / `LOGIN` 已在接口文档附录）。
- `开发排期.md` 的进度与缺口在本功能交付后按需追加一次。

## Complexity Tracking

无违反宪章项，无需豁免。
