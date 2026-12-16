# Tasks: SaaS 多租户改造（共享库 + 行级隔离）

**Input**: Design documents from `specs/003-saas-multi-tenant/`

**Prerequisites**: [plan.md](plan.md)（技术方案）、[spec.md](spec.md)（用户故事）、[research.md](research.md)、[data-model.md](data-model.md)、[contracts/](contracts/)

**Tests**: 按项目宪章与 `AGENTS.md` 约定，测试在对应功能实现后补齐（非 TDD），每个阶段结束前必须通过。

**Organization**: 按用户故事分阶段，每阶段可独立验收；四个阶段的边界对应原计划的 Step 1 ~ Step 4。

**口径变更（2026-12-15）**: 存量数据不迁移，开发库删除重建；新增 `V16__seed_platform.sql` 预置平台租户与系统级管理员；测试数据由用例动态创建并清理。

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 可并行（不同文件、无未完成依赖）
- **[Story]**: 所属用户故事（US1 / US2 / US3）
- 每条任务都带确切文件路径

## Path Conventions

- 后端主代码：`backend/src/main/java/com/servicedesk/`
- 迁移脚本：`backend/sql/`（MySQL）与 `backend/sql/pg/`（PostgreSQL）
- 测试：`backend/src/test/java/com/servicedesk/`

---

## Phase 1: Setup（准备）

**Purpose**: 确认前置条件、清空旧库、准备目录，不产生业务代码。

- [x] T001 逐份核对 `backend/src/main/resources/docs/` 六份契约文档与 `contracts/` 一致，确认 RC-010 口径无冲突，输出一页改动清单
- [x] T002 [P] 删除本地旧库 `servicedesk_ai`（MySQL）与 `servicedesk_kb`（PostgreSQL），**不备份**；确认历史迁移最高版本为 MySQL V14、PG V1
- [x] T003 [P] 创建 `backend/src/main/java/com/servicedesk/common/tenant/package-info.java`，声明租户横切能力的分层职责

---

## Phase 2: Foundational（阻塞前提，所有用户故事依赖）

**Purpose**: 数据层结构、平台种子、租户上下文与认证链路。未完成时任何用户故事都无法独立验收。

**⚠️ CRITICAL**: 本阶段完成前不要开始 US1 / US2 / US3。

### 数据层结构

- [x] T004 新建 `backend/sql/V15__tenant.sql`：创建 `tenant` 表与索引 `uk_code(code)`、`idx_type_status(type, status)`，字段与约束严格对齐 `data-model.md` 的 `Tenant` 实体
- [x] T005 在 `backend/sql/V15__tenant.sql` 中为 16 张 MySQL 业务表添加 `tenant_id BIGINT NOT NULL`，空库直接加列，**不写回填、不设默认值**
- [x] T006 在 `backend/sql/V15__tenant.sql` 中删除 9 个旧唯一索引并重建为 `(tenant_id, 业务键)`，索引名与 `data-model.md` 第 3 节完全一致
- [x] T007 在 `backend/sql/V15__tenant.sql` 中重建普通索引，`tenant_id` 放最左列；索引名与 `data-model.md` 第 3 节一致；脚本对表/列/索引做存在性判断，支持重复执行
- [x] T008 新建 `backend/sql/pg/V2__kb_chunk_tenant.sql`：为 `kb_chunk` 添加 `tenant_id BIGINT NOT NULL`，重建 `uk_tenant_article_chunk` 与 `idx_tenant_article_active`，HNSW 与 GIN 索引不动
- [x] T009 新建 `backend/sql/V16__seed_platform.sql`：以 `WHERE NOT EXISTS` 幂等插入平台租户（`code=platform`、`type=PLATFORM`、`status=ACTIVE`）与系统管理员（`role=PLATFORM_ADMIN`、`status=1`），平台租户 ID 用子查询获取，密码为 BCrypt 密文并在注释标注明文
- [x] T010 新建 `backend/src/main/java/com/servicedesk/entity/Tenant.java`，字段与约束对齐 `data-model.md` 的 `Tenant` 实体，类与字段全部补注释
- [x] T011 [P] 新建 `backend/src/main/java/com/servicedesk/mapper/TenantMapper.java`，继承 `BaseMapper<Tenant>`，只提供按 `code` 查询
- [ ] T012 [P] 为 `backend/src/main/java/com/servicedesk/entity/` 下 16 个业务实体补 `tenantId` 字段（`SysUser`、`Team`、`Customer`、`Device`、`Ticket`、`TicketEvent`、`TicketAttachment`、`TicketFeedback`、`SlaPolicy`、`KbArticle`、`Conversation`、`ConversationMessage`、`ConversationRead`、`AgentRun`、`AgentStep`、`LlmCall`），`backend/src/main/java/com/servicedesk/entity/kb/KbChunk.java` 同步

### 租户上下文与持久层注入

- [x] T013 新建 `backend/src/main/java/com/servicedesk/common/tenant/TenantContext.java`：请求级 ThreadLocal，提供 `set` / `getTenantId` / `getTenantType` / `clear`；缺失时抛 `BusinessException`，禁止返回 null 放行
- [x] T014 新建 `backend/src/main/java/com/servicedesk/common/tenant/TenantLineHandler.java`：实现 MyBatis-Plus `TenantLineHandler`，列名固定 `tenant_id`，忽略表仅 `tenant`
- [x] T015 修改 `backend/src/main/java/com/servicedesk/common/config/MybatisPlusConfig.java`：注册 `TenantLineInnerInterceptor` 并**排在分页拦截器之前**，保持现有 `MybatisPlusInterceptor` 链结构
- [x] T016 新建 `backend/src/main/java/com/servicedesk/common/tenant/TenantResolver.java`：按 `code` 查租户并校验 `status`，命中缓存，租户状态变更时失效缓存

### 认证与会话

- [x] T017 修改 `backend/src/main/java/com/servicedesk/security/JwtUtil.java`：签发与解析增加 `tenantId`、`tenantType` 两个 claim，旧 token 缺 claim 时按未登录处理
- [x] T018 修改 `backend/src/main/java/com/servicedesk/security/AuthInterceptor.java`：解析 token 后写入 `TenantContext`，在 `finally` 中清理；校验租户状态，停用返回 401
- [x] T019 修改 `backend/src/main/java/com/servicedesk/controller/AuthController.java` 与 `backend/src/main/java/com/servicedesk/service/impl/AuthServiceImpl.java`：登录入口增加必填 `tenantCode`，按 `(tenant_id, username)` 查账号；企业编码不存在与密码错误统一 401，租户停用 403；校验账号角色与租户类型一致
  - 说明：当前代码库只有登录接口，邮箱验证码、邮箱登录、注册三个入口尚未实现，本次只改造登录；其余三个入口在后续实现时按 `contracts/auth-api.md` 加 `tenantCode`
- [x] T020 修改 `backend/src/main/java/com/servicedesk/vo/UserVO.java` 及登录/`me` 响应装配，增加 `tenantId`、`tenantCode`，与 `contracts/auth-api.md` A5 一致
- [x] T021 修改 `backend/src/main/java/com/servicedesk/service/impl/UserAdminServiceImpl.java`：新建账号的 `tenant_id` 取当前登录用户租户，忽略入参中的租户字段

### 本阶段测试

- [x] T022 [P] 新建 `backend/src/test/java/com/servicedesk/common/tenant/TenantContextTest.java`：覆盖写入、读取、清理、缺失时抛异常
- [x] T023 [P] 新建 `backend/src/test/java/com/servicedesk/support/TenantLineHandlerTest.java`：覆盖列名、忽略表、上下文的租户取值
- [x] T024 新建 `backend/src/test/java/com/servicedesk/controller/AuthTenantLoginTest.java`：覆盖种子管理员按 `platform` 登录成功、企业编码不存在 401、租户停用 403、相同用户名跨租户可分别登录

> 现有约 40 个 Controller 测试在 Phase 2 收尾必须统一适配：签发 token 改用 `jwtUtil.generate(user, tenantId, tenantType)`，测试数据必须带 `tenant_id`，否则拦截器会按「无租户凭证」拒绝。这一步不新增测试类，只改既有测试的造数与 token 生成。

**Checkpoint**: 空库全量执行成功，种子管理员可登录，账号/团队/客户/设备已有租户过滤。

---

## Phase 3: User Story 1 - 租户之间的业务数据完全不串（Priority: P1）🎯 MVP

**Goal**: 工单、知识库、会话、AI 计量等全部业务数据按租户隔离，跨租户读写一律 404，同名资源可共存。

**Independent Test**: 用测试基类动态建两个租户，各造团队、设备、工单与知识文章；用 A 的账号遍历读接口拿不到 B 的任何数据；B 能建与 A 同名的团队与同 SN 设备。

### 业务模块接入

- [x] T025 [US1] 检查并修正 `backend/src/main/java/com/servicedesk/service/impl/TicketServiceImpl.java`、`TicketTransitionServiceImpl.java`、`TicketCommentServiceImpl.java`、`FileAttachmentServiceImpl.java` 中的关联写入，保证 `ticket_event`、`ticket_attachment`、`ticket_feedback` 的 `tenant_id` 从工单复制且一致，不一致按 400 拒绝
- [x] T026 [P] [US1] 修改 `backend/src/main/java/com/servicedesk/service/support/TicketNoGenerator.java`：Redis 键改为 `ticket:no:{tenantId}:{yyyyMMdd}`，从 `TenantContext` 取租户
- [x] T027 [P] [US1] 检查 `backend/src/main/java/com/servicedesk/service/impl/KbArticleServiceImpl.java` 与 `KbIndexServiceImpl.java`：文章与分块写入统一带租户，`kb_chunk` 的 `tenant_id` 从 `kb_article` 复制
- [x] T028 [P] [US1] 修改 `backend/src/main/java/com/servicedesk/pg/mapper/KbChunkMapper.java`：向量召回与关键词召回 SQL 强制 `tenant_id = ?`，顺序为「先租户过滤、再排序」
- [x] T029 [P] [US1] 检查 `backend/src/main/java/com/servicedesk/service/impl/ConversationServiceImpl.java`、`ConversationQueryServiceImpl.java`、`ConversationDirectServiceImpl.java`、`ConversationUnreadServiceImpl.java`：会话、消息、已读游标的租户归属一致，会话键按 `(tenant_id, conversation_key)` 判重
- [x] T030 [P] [US1] 检查 `backend/src/main/java/com/servicedesk/service/ai/impl/LlmCallRecorder.java` 与 AI 相关落库：`llm_call` 写入带当前租户，`agent_run` / `agent_step` 预留租户字段
- [x] T031 [US1] 检查 `backend/src/main/java/com/servicedesk/service/support/TicketAccessGuard.java`、`TicketScopeResolver.java`、`TicketScopeQueryApplier.java`：数据范围在租户过滤之后叠加，禁止出现「租户条件缺失但角色条件成立」的放行

### 本阶段测试

- [x] T032 [US1] 新建 `backend/src/test/java/com/servicedesk/mapper/TenantIsolationTest.java`：用测试基类建两个租户，覆盖工单、事件、附件、知识文章、分块、会话、消息、未读游标的跨租户读取为 0
- [x] T033 [P] [US1] 新建 `backend/src/test/java/com/servicedesk/mapper/TenantUniqueKeyTest.java`：覆盖跨租户同名团队 / 同 SN 设备 / 相同工单号成功，同租户重复 409
- [x] T034 [P] [US1] 新建 `backend/src/test/java/com/servicedesk/service/KbCrossTenantRetrievalTest.java`：真实 PG 下验证向量与关键词检索均不返回其他租户分块
- [x] T035 [US1] 新建 `backend/src/test/java/com/servicedesk/controller/TenantIsolationControllerTest.java`：用 MockMvc 覆盖跨租户详情、时间线、SLA、知识详情、会话消息统一 404

**Checkpoint**: US1 独立可验收，`quickstart.md` 的 V4、V5、V7 全部通过。

---

## Phase 4: User Story 2 - 平台管理员管理租户生命周期（Priority: P2）

**Goal**: 系统管理员可开通、查看、启停租户；平台与租户两侧接口互调一律 403；停用即时失效。

**Independent Test**: 用种子管理员登录开通租户并获得企业编码，用该编码登录新租户管理员；停用后登录失败、旧 token 失效；重新启用后恢复。

### 接口与实现

- [x] T036 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/dto/request/admin/TenantCreateRequest.java`，字段与校验对齐 `contracts/tenant-api.md` C2 与 `data-model.md` 的 `Tenant.code` / `Tenant.name` / `Tenant.contactName` / `Tenant.contactEmail` / `Tenant.remark`
- [x] T037 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/dto/request/admin/TenantQueryRequest.java` 与 `TenantStatusUpdateRequest.java`，对齐 C1、C4
- [x] T038 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/vo/TenantVO.java`，字段对齐 `contracts/tenant-api.md` 的 `TenantVO`（含 `userCount`）
- [x] T039 [US2] 新建 `backend/src/main/java/com/servicedesk/service/TenantService.java` 与 `backend/src/main/java/com/servicedesk/service/impl/TenantServiceImpl.java`：列表、开通、详情、启停四个方法；开通与首个 `ADMIN` 账号同事务；`code` 重复 409、平台记录操作 403、状态变更幂等
- [x] T040 [US2] 新建 `backend/src/main/java/com/servicedesk/controller/TenantAdminController.java`：`GET/POST /platform/tenants`、`GET /platform/tenants/{tenantId}`、`PATCH /platform/tenants/{tenantId}/status`，方法级 `@RequiredRole(PLATFORM_ADMIN)`，类内不写 `/api`
- [x] T041 [US2] 修改 `backend/src/main/java/com/servicedesk/security/RoleInterceptor.java` 或 `RequiredRole` 的校验逻辑：平台角色调用非 `/platform/**` 接口返回 403，租户角色调用 `/platform/**` 返回 403
- [x] T042 [US2] 在 `backend/src/main/java/com/servicedesk/service/impl/TenantServiceImpl.java` 的跨租户统计中显式 `GROUP BY tenant_id` 并使用忽略注解，禁止返回业务明细

### 本阶段测试

- [x] T043 [US2] 新建 `backend/src/test/java/com/servicedesk/controller/TenantAdminControllerTest.java`：覆盖开通成功、重复 `code` 409、`platform` 编码 409、详情 404、平台记录停用 403、列表只返回 `TENANT`
- [x] T044 [P] [US2] 新建 `backend/src/test/java/com/servicedesk/security/TenantRoleBoundaryTest.java`：覆盖平台 token 调业务接口 403、租户 ADMIN 调平台接口 403
- [x] T045 [P] [US2] 在 `backend/src/test/java/com/servicedesk/controller/AuthTenantLoginTest.java` 增加用例：停用后登录 403、旧 token 下一次请求 401、重新启用后恢复

**Checkpoint**: US2 独立可验收，`quickstart.md` 的 V6 通过。

---

## Phase 5: User Story 3 - 开发环境重建与系统初始化（Priority: P3）

**Goal**: 删除旧库后全量重建成功；种子脚本幂等预置平台租户与系统管理员；测试用例能动态造数并清理。

**Independent Test**: 删库 → 执行 V1 ~ V16 → 种子管理员登录 → 用测试基类建两个租户验证隔离 → 用例结束无残留。

- [x] T046 [US3] 按 `backend/sql/V1__sys_user_team.sql` 到 `V16__seed_platform.sql` 的顺序在空库执行全部 MySQL 脚本，再执行 `backend/sql/pg/V1__kb_chunk.sql` 与 `V2__kb_chunk_tenant.sql`，记录每步结果与耗时
- [x] T047 [US3] 重复执行 `V15__tenant.sql`、`V16__seed_platform.sql` 与 PG 的两个脚本，断言租户表仍只有平台一条、系统管理员不重复、索引不重复创建、不报错
- [x] T048 [US3] 用种子管理员按 `platform` 企业编码登录，断言 `role=PLATFORM_ADMIN`、可访问 `/platform/tenants`、访问 `/tickets` 返回 403
- [x] T049 [US3] 新建 `backend/src/test/java/com/servicedesk/support/TenantTestSupport.java`：提供创建临时租户、四角色账号与对应业务数据的方法，以及 `@AfterEach` 清理方法，清理顺序按「子表 → 主表 → 租户」
- [x] T050 [US3] 用 `TenantTestSupport` 跑两个连续用例，断言第二个用例看不到第一个用例创建的任何租户与账号，结束后相关表计数归零

**Checkpoint**: US3 独立可验收，`quickstart.md` 的 V1、V2、V3 通过。

---

## Phase 6: Polish & Cross-Cutting Concerns

**Purpose**: 旁路隔离、全量回归与文档一致性。

- [x] T051 [P] 修改 `backend/src/main/java/com/servicedesk/service/ai/impl/ClassifyCache.java`：缓存键改为 `ai:classify:{tenantId}:{hash}`
- [x] T052 [P] 修改 `backend/src/main/java/com/servicedesk/service/support/RagConversationStore.java`：会话键改为 `ai:rag:conv:{tenantId}:{userId}:{conversationId}`
- [x] T053 [P] 修改 `backend/src/main/java/com/servicedesk/storage/CosFileStorageService.java`：新上传对象键改为 `tenants/{tenantId}/{bizType}/{yyyyMM}/{uuid}.{ext}`，无前缀的历史 URL 保持可读
- [x] T054 [P] 修改 `backend/src/main/java/com/servicedesk/security/WsTicketStore.java`、`WsHandshakeInterceptor.java`、`backend/src/main/java/com/servicedesk/common/websocket/NotificationWebSocketHandler.java`：票据值携带 `tenantId`，连接注册绑定租户，推送前比对
- [x] T055 [P] 修改 `backend/src/main/java/com/servicedesk/service/support/SlaDeadlinePublisher.java`、`backend/src/main/java/com/servicedesk/service/impl/SlaEscalationServiceImpl.java`、`SlaDelayQueueConsumerImpl.java`：延迟消息携带 `tenantId`，消费前恢复上下文
- [x] T056 [P] 修改 `backend/src/main/java/com/servicedesk/service/support/KbIndexRecoverJob.java`：按启用租户遍历补偿扫描，禁止无租户条件全表扫描
- [x] T057 为 T051 ~ T056 补测试：`ClassifyCacheTest` 增租户隔离用例、`RagConversationStoreTest` 增跨租户隔离、`SlaDelayQueueTest` 增上下文恢复、`CosFileStorageServiceTest` 增键前缀断言
- [x] T058 执行 `cd backend && mvn -Dtest="TenantContextTest,TenantLineHandlerTest,TenantIsolationTest,TenantUniqueKeyTest,TenantAdminControllerTest,AuthTenantLoginTest" test` 并贴出结果
- [x] T059 执行 `cd backend && mvn test` 全量回归，贴出用例数与结果
- [x] T060 按 `quickstart.md` V1 ~ V8 逐条人工验收，记录每条的实际结果
- [x] T061 复核 `backend/src/main/resources/docs/` 六份文档与实现一致；若实现过程中出现契约偏差，按「现状 → 问题 → 建议 → 影响面 → 备选」提议后再改

---

## Dependencies & Execution Order

### Phase Dependencies

- **Phase 1 → Phase 2**：清空旧库与目录准备完成后才能建表。
- **Phase 2 → Phase 3 / 4 / 5**：Phase 2 是所有用户故事的硬前提（租户表、种子、上下文、登录链路）。
- **Phase 3 → Phase 4**：US2 的平台接口依赖 T015 的自动注入与 T018 的上下文，但不依赖 US1 的业务模块改造，可在 US1 完成前并行；若串行推进，按 P1 → P2 顺序。
- **Phase 5**：脚本在 T004 ~ T009 已写就，Phase 5 只做执行、重复执行与造数基类验证，可随时插入。
- **Phase 6**：依赖 Phase 3 与 Phase 4 完成。

### 关键任务依赖

| 任务 | 依赖 |
| --- | --- |
| T015 拦截器注册 | T013、T014 |
| T018 拦截器写上下文 | T013、T017 |
| T019 登录改造 | T010、T011、T016 |
| T025 ~ T031 业务接入 | T012、T015 |
| T039 租户服务 | T010、T011、T016、T019 |
| T042 跨租户统计 | T039 |
| T049 测试造数基类 | T009、T013、T039 |
| T051 ~ T056 旁路隔离 | T013、T015 |

### Parallel Opportunities

- T002 / T003 可并行。
- T011 / T012 可并行（不同文件）。
- T022 / T023 可并行。
- T026 ~ T030 可并行（不同模块文件）。
- T033 / T034 可并行。
- T036 / T037 / T038 可并行。
- T044 / T045 可并行。
- T051 ~ T056 可并行（不同介质）。

---

## Parallel Example: User Story 1

```bash
# 业务模块接入可并行推进（不同文件）
Task: "T026 工单号生成器按租户改 Redis 键"
Task: "T027 知识库文章与分块租户一致"
Task: "T028 KbChunkMapper 检索强制租户过滤"
Task: "T029 会话系列租户一致"
Task: "T030 llm_call 计量带租户"
```

---

## Implementation Strategy

### MVP First（US1）

1. Phase 1 + Phase 2：清库重建、种子管理员、上下文与登录链路就绪。
2. Phase 3：业务模块接入 + 隔离矩阵测试。
3. **STOP & VALIDATE**：跑 Phase 3 的测试类，并执行 `quickstart.md` V4 / V5 / V7。
4. MVP 成立后再做 US2（平台侧）与 US3（重建与造数核对）。

### Incremental Delivery

1. Phase 2 完成 → 种子管理员可登录，基础档案隔离可用。
2. Phase 3 完成 → 核心业务隔离可用（MVP）。
3. Phase 4 完成 → SaaS 生命周期闭环。
4. Phase 5 完成 → 空库重建与测试造数可持续。
5. Phase 6 完成 → 全链路无旁路泄漏，可交付。

---

## Notes

- 每个阶段结束先跑该阶段测试类，再跑全量 `mvn test`；结果贴在汇报里。
- 表结构只允许改 `V15__tenant.sql`、`V16__seed_platform.sql` 与 `sql/pg/V2__kb_chunk_tenant.sql`，已执行的其他迁移文件不得修改。
- 不提供存量回填；开发库删除重建，删除前必须由用户确认，不自动执行。
- 新增表或字段必须同批更新 `data-model.md` 与契约文档；任务里出现的字段约束以 `data-model.md` 为准。
- 禁止在业务 Service 中手写 `tenant_id` 条件；确需豁免必须写明原因并登记在 `编码规范.md` 4.5 允许的四处之内。
- 不擅自 `git commit` / `push`；用户明确要求后再提交。
