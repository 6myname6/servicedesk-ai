# Tasks: 邮箱验证码登录与注册

**Input**: Design documents from `/specs/004-email-code-auth/`

**Prerequisites**: plan.md（必需）、spec.md（必需）；本项目约定不生成 research.md / data-model.md / contracts/

**Tests**: 包含测试任务（spec.md SC-007 要求新增用例覆盖主流程与边界，项目交付节奏也要求「写完功能即补测试」）。

**Organization**: 按用户故事分组，三个故事都能独立验证；US1 为 MVP。

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 可并行（不同文件、无依赖）
- **[Story]**: 所属用户故事（US1 / US2 / US3）
- 所有任务都带精确文件路径

## Path Conventions

后端单模块：`backend/src/main/java/com/servicedesk/`、`backend/src/test/java/com/servicedesk/`、`backend/src/main/resources/`、`backend/pom.xml`。

---

## Phase 1: Setup（共享基础设施）

**Purpose**: 依赖、配置、DTO 与枚举等所有故事共用的一次性准备。

- [x] T001 在 `backend/pom.xml` 的 `<dependencies>` 中新增 `spring-boot-starter-mail`（不写版本，由 Spring Boot 父 POM 管理），随后运行 `cd backend && mvn -q -DskipTests compile` 确认依赖可解析
- [x] T002 在 `backend/src/main/resources/application.yml` 增加 `spring.mail.*`（host/port/username/password/properties，全部走环境变量，默认 `localhost:25`）与 `app.email-code.*`（expire-seconds=300 / cooldown-seconds=60 / hourly-limit=5 / daily-limit=10 / max-verify-attempts=5 / dev-fixed-enabled=false / dev-fixed-code=123456）
- [x] T003 [P] 在 `backend/src/main/resources/application-dev.yml` 打开 `app.email-code.dev-fixed-enabled: true`，在 `application-prod.yml` 显式写 `dev-fixed-enabled: false`
- [x] T004 [P] 新建 `backend/src/main/java/com/servicedesk/security/EmailCodeProperties.java`：`@ConfigurationProperties(prefix = "app.email-code")`，字段与 T002 的配置项一一对应，类/字段全注释
- [x] T005 [P] 新建 `backend/src/main/java/com/servicedesk/entity/enums/EmailCodeScene.java`：`REGISTER` / `LOGIN` 两个值，每值单独注释，提供 `from(String)`，非法值抛 `BusinessException(400, "验证码场景非法")`
- [x] T006 [P] 新建 `backend/src/main/java/com/servicedesk/dto/request/auth/SendEmailCodeRequest.java`：`tenantCode`（3-32、`^[a-z0-9-]+$`）、`email`（≤64、邮箱格式）、`scene`（必填），校验注解与 `LoginRequest` 保持同一风格
- [x] T007 [P] 新建 `backend/src/main/java/com/servicedesk/dto/request/auth/EmailCodeLoginRequest.java`：`tenantCode`、`email`、`code`（`^\d{6}$`）
- [x] T008 [P] 新建 `backend/src/main/java/com/servicedesk/dto/request/auth/EmailRegisterRequest.java`：`tenantCode`、`email`、`code`、`username`（3-32）、`password`（8-32 且同时含字母与数字）、`displayName`（≤32）
- [x] T009 [P] 新建 `backend/src/main/java/com/servicedesk/vo/EmailCodeVO.java`：`expiresIn`、`cooldownSeconds`，用 `@Data` + 全参构造或 `@Builder`（VO 允许 Builder）

**Checkpoint**: 依赖与配置就位，DTO/枚举可被后续所有故事直接使用。

---

## Phase 2: Foundational（阻塞性前置）

**Purpose**: 三个故事共用的存储、投递、租户解析与白名单。

**⚠️ CRITICAL**: 本阶段完成前不要开始任何用户故事。

- [x] T010 新建 `backend/src/main/java/com/servicedesk/security/EmailCodeStore.java`：实现验证码键、错误次数键与冷却键（`{scene}:{tenantId}:{email}` / `{tenantId}:{email}`），提供 `save`（写码并清空错误次数）、`tryConsume`（一条 Lua：GET 比对 → 不符则 INCR 错误次数并在达上限时 DEL → 相符则 DEL 码与错误次数，返回 1/0/-1）、`claimCooldown`（`SET NX EX`）、`releaseCooldown`；小时/天配额方法在 T026 补齐；类与方法全注释，异常按 fail-closed 向上抛出
- [x] T011 新建 `backend/src/main/java/com/servicedesk/security/EmailCodeSender.java`：注入 `EmailCodeProperties`、`ObjectProvider<JavaMailSender>`、`Environment`；`dev-fixed-enabled` 时跳过 SMTP 只返回（码仍由调用方写 Redis）；真实发送时若 `JavaMailSender` 不存在或抛 `MailException`，统一转 503「服务暂时不可用，请稍后重试」；启动期校验「prod profile + 固定码开启」直接抛异常；日志不得输出验证码
- [x] T012 修改 `backend/src/main/java/com/servicedesk/common/tenant/TenantResolver.java`：新增 `requireActiveByCodeForEmailAuth(String code)`，编码不存在或状态非 `ACTIVE` 统一抛 `BusinessException(400, "企业不存在或已停用")`，与既有 `requireActiveByCode`（401/403）并存且注释写明两条口径的适用接口（发送验证码与注册用 400，登录用 401/403）
- [x] T013 修改 `backend/src/main/java/com/servicedesk/service/impl/AuthServiceImpl.java`：把「签发 token → 写有效登录指纹 → 组装 `LoginVO`」抽成私有 `issueLogin(SysUser, Tenant)`，用户名密码登录改为调用它（行为、错误码、日志不变），供后续邮箱登录与注册复用
- [x] T014 修改 `backend/src/main/java/com/servicedesk/service/AuthService.java`：新增 `sendEmailCode(SendEmailCodeRequest)`、`loginByEmail(EmailCodeLoginRequest)`、`register(EmailRegisterRequest)` 三个方法签名与 Javadoc；为避免接口有声明而实现缺失的中间态编译失败，三个签名与 T017 / T018 / T022 的实现同批落地（`sendEmailCode` 与 `loginByEmail` 已随 US1 落地，`register` 随 T022）
- [x] T015 修改 `backend/src/main/java/com/servicedesk/common/config/WebMvcConfig.java`：`WHITE_LIST` 增加 `/auth/email/code`、`/auth/login/email`、`/auth/register`（不带 `/api` 前缀），保持两个拦截器共用同一常量
- [x] T016 运行 `cd backend && mvn -q -DskipTests compile`，确认 Phase 1 + 2 可编译（T014 的接口签名随 US1 落地，本步不包含）

**Checkpoint**: 基础设施就绪，US1 / US2 / US3 可依次开始。

---

## Phase 3: User Story 1 - 已注册用户用邮箱验证码登录（Priority: P1）🎯 MVP

**Goal**: 报修人用「企业编码 + 邮箱 + 验证码」拿到 token，且验证码错误、过期、复用、超 5 次错误、邮箱未注册全部返回同一 400。

**Independent Test**: 用 `123456` 固定码走「发送 LOGIN 验证码 → 登录」，断言返回 token 与租户信息；再分别验证错误码、复用、过期、5 次错误作废、未注册邮箱四种情况提示完全一致；重复登录断言旧 token 失效。

### Implementation for User Story 1

- [x] T017 [US1] 在 `backend/src/main/java/com/servicedesk/service/impl/AuthServiceImpl.java` 实现 `sendEmailCode` 的 LOGIN 分支与共用前半段：解析租户（401/403）、写 `TenantContext` 并在 `finally` 清理、邮箱 trim + 小写、场景解析、`REGISTER` 分支先做「邮箱已注册 409」（供 US2 直接复用）、平台租户 + REGISTER 400、60 秒冷却占位（`claimCooldown`）、生成 6 位码（`SecureRandom`）、调 `EmailCodeSender` 投递、写验证码键；投递失败释放冷却并抛 503；成功返回 `EmailCodeVO(expiresIn, cooldownSeconds)`
- [x] T018 [US1] 在 `backend/src/main/java/com/servicedesk/service/impl/AuthServiceImpl.java` 实现 `loginByEmail`：解析租户（`requireActiveByCode` 的 401/403）、`TenantContext` 写入与 `finally` 清理、`tryConsume(LOGIN)` 失败统一 400「验证码无效或已过期」、按邮箱查账号（不存在同样 400）、账号停用 403「账号已停用」、调用 T013 的 `issueLogin` 返回 `LoginVO`
- [x] T019 [US1] 在 `backend/src/main/java/com/servicedesk/controller/AuthController.java` 新增 `POST /auth/email/code` 与 `POST /auth/login/email` 两个方法，`@Valid` 接收 DTO、`Result.success` 包装，Controller 内不写业务判断
- [x] T020 [US1] 新建 `backend/src/test/java/com/servicedesk/controller/AuthEmailCodeTest.java`（`@SpringBootTest` + `@AutoConfigureMockMvc` + `@Transactional` + `TenantTestSupport`）：覆盖发送成功、60 秒冷却 429、LOGIN 码登录成功并回填 `tenantId/tenantCode`、错误码 400、复用 400、5 次错误后正确码仍 400、邮箱未注册 400 且提示一致、账号停用 403、企业编码不存在 401、重复登录使旧 token 401；用例结束按邮箱精确清理 Redis 键
- [x] T021 [US1] 运行 `cd backend && mvn -Dtest="AuthEmailCodeTest" test`，确认 US1 用例全部通过，并贴出输出

**Checkpoint**: US1 可独立演示（MVP：能登录、能防枚举、能单次使用验证码）。

---

## Phase 4: User Story 2 - 新用户用邮箱验证码注册并直接进入系统（Priority: P2）

**Goal**: 新用户用 REGISTER 验证码注册为报修人并直接拿到 token；邮箱/用户名租户内唯一，平台租户拒绝注册。

**Independent Test**: 全新邮箱走「发送 REGISTER 验证码 → 注册」，断言角色 `REPORTER`、无团队、返回 token；重复邮箱/用户名断言 409；平台租户与企业编码不存在断言 400；跨租户同名邮箱断言都注册成功。

### Implementation for User Story 2

- [x] T022 [US2] 在 `backend/src/main/java/com/servicedesk/service/impl/AuthServiceImpl.java` 实现 `register`：`requireActiveByCodeForEmailAuth`（400 口径）→ 平台租户 400 → 写 `TenantContext` → 邮箱唯一 409「邮箱已被注册」→ 用户名唯一 409「用户名已存在」→ `tryConsume(REGISTER)`（用 LOGIN 码同样 400）→ `@Transactional` 插入 `SysUser`（`tenantId` 取上下、`role=REPORTER`、团队/客户为 null、`status=1`、密码 BCrypt、邮箱小写）→ `issueLogin` 返回 `LoginVO` → `finally` 清理上下文；`DuplicateKeyException` 兜底转 409
- [x] T023 [US2] 在 `backend/src/main/java/com/servicedesk/controller/AuthController.java` 新增 `POST /auth/register`，`@Valid` 接收 `EmailRegisterRequest`，直接返回 `LoginVO`
- [x] T024 [US2] 在 `backend/src/test/java/com/servicedesk/controller/AuthEmailCodeTest.java` 追加注册用例：注册成功且角色 `REPORTER`/无团队/可直接带 token 访问 `/auth/me`、邮箱重复 409、用户名重复 409、LOGIN 码注册 400、企业编码不存在或停用 400、平台租户 400、跨租户同名邮箱均成功、注册后 Redis 验证码键已删除
- [x] T025 [US2] 运行 `cd backend && mvn -Dtest="AuthEmailCodeTest" test`，确认 US1 与 US2 用例同时通过

**Checkpoint**: US1 + US2 均可独立验证，注册链路不依赖密码登录。

---

## Phase 5: User Story 3 - 验证码发送的频控与防刷（Priority: P3）

**Goal**: 同一邮箱每小时最多 5 次、每天最多 10 次，超限 429；验证码不出现在响应与日志。

**Independent Test**: 同一邮箱连续发送，第 6 次（小时）与第 11 次（天）返回 429；用 `Clock.fixed` 跨零点验证天配额重置；检查响应体与日志不含 6 位验证码。

### Implementation for User Story 3

- [x] T026 [US3] 在 `backend/src/main/java/com/servicedesk/security/EmailCodeStore.java` 补齐配额读取与回退能力：`countHourly` / `countDaily` 读当前计数，`increaseHourly` / `increaseDaily` 自增，`decreaseHourly` / `decreaseDaily` 用于投递失败回退；小时键 TTL 3600 秒，天键按注入 `Clock` 的当前日期生成、TTL 为到次日零点的秒数
- [x] T027 [US3] 在 `backend/src/main/java/com/servicedesk/service/impl/AuthServiceImpl.java` 的 `sendEmailCode` 中接入配额：投递前读小时/天计数（超限直接 429，不占用冷却、不投递），投递成功后再自增，投递失败回退计数并释放冷却
- [x] T028 [US3] 在 `backend/src/test/java/com/servicedesk/controller/AuthEmailCodeTest.java` 追加频控用例：小时第 6 次 429、天第 11 次 429、跨天后重新可用（`Clock.fixed` 或直接构造日期键）、发送响应只含 `expiresIn` 与 `cooldownSeconds` 两个字段（断言响应中不出现 6 位验证码）
- [x] T029 [US3] 运行 `cd backend && mvn -Dtest="AuthEmailCodeTest" test`，确认三个故事的用例全部通过

**Checkpoint**: 三个故事全部独立可用，频控与防刷生效。

---

## Phase 6: Polish & Cross-Cutting Concerns

**Purpose**: 全量回归与文档收尾。

- [x] T030 [P] 在 `backend/src/main/resources/docs/开发排期.md` 追加本次交付的进度说明（邮箱验证码登录/注册已完成，含固定码开关与 SMTP 配置说明）
- [x] T031 运行 `cd backend && mvn -q -DskipTests compile` 与 `cd backend && mvn test`，确认全量测试通过（基线 685 个用例无回归），并贴出输出
- [x] T032 复核 `backend/src/main/resources/docs/接口文档.md` 1.4 ~ 1.6 与 `开发文档.md` 7.10.1 ~ 7.10.3 的字段、错误码与实现一致，无遗漏项

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: 无依赖，可立即开始
- **Foundational (Phase 2)**: 依赖 Phase 1，完成前不得开始任何故事
- **US1 (Phase 3)**: 依赖 Phase 2
- **US2 (Phase 4)**: 依赖 Phase 2；可复用 US1 的 `sendEmailCode` 前半段与 `issueLogin`
- **US3 (Phase 5)**: 依赖 US1（发送链路）与 US2 的用例文件
- **Polish (Phase 6)**: 依赖三个故事完成

### Within Each Story

- DTO/枚举（Phase 1）先于 Service
- `EmailCodeStore` / `EmailCodeSender` / `TenantResolver` / `issueLogin`（Phase 2）先于三条业务链路
- Controller 只做包装，放在 Service 之后
- 测试与实现同批交付，先跑 `-Dtest` 再跑全量

### Parallel Opportunities

- T004 ~ T009 六个新增文件互不依赖，可并行
- T010 / T011 / T012 分属不同文件，可并行（T010 与 T011 之间有接口约定，先定方法签名即可）
- T030 与 T031/T032 可并行

---

## Parallel Example: Phase 1

```bash
# 六个新增文件可同时创建：
Task: "新建 EmailCodeProperties.java"
Task: "新建 EmailCodeScene.java"
Task: "新建 SendEmailCodeRequest.java"
Task: "新建 EmailCodeLoginRequest.java"
Task: "新建 EmailRegisterRequest.java"
Task: "新建 EmailCodeVO.java"
```

---

## Implementation Strategy

### MVP First (US1 Only)

1. Phase 1 + Phase 2（编译通过）
2. Phase 3（发送 LOGIN 码 + 验证码登录 + 用例）
3. 跑 `mvn -Dtest="AuthEmailCodeTest" test` 验证 → 交付演示

### Incremental Delivery

1. Phase 1 + 2 → 基础能力就绪
2. US1 → 验证码登录可用（MVP）
3. US2 → 注册可用，形成自助开户闭环
4. US3 → 频控与防刷补齐，达到生产可用
5. Phase 6 → 全量回归与文档收尾

### 交付纪律（项目强制）

- 一次只推进一个故事：每个 Checkpoint 后等用户确认再继续
- 先 `mvn -Dtest="AuthEmailCodeTest" test`，再 `mvn test`
- 测试代码、注释由助手补齐，主实现由用户掌控
- 禁止 `git commit` / `push`，除非用户明确要求

---

## Notes

- 验证码明文不得进入日志与响应，测试只断言响应结构，不打印真实码
- 所有 Redis 键带租户段，用例必须按邮箱/租户精确清理，避免污染开发环境
- 无数据库变更，无需新增迁移脚本
