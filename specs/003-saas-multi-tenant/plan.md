# Implementation Plan: SaaS 多租户改造（共享库 + 行级隔离）

**Branch**: `003-saas-multi-tenant` | **Date**: 2026-12-15 | **Spec**: [spec.md](spec.md)

**Input**: Feature specification from `specs/003-saas-multi-tenant/spec.md`

> 本文件只记录功能实现的技术方案（架构、机制、约束、影响面）。可执行步骤、顺序与完成依据见 [tasks.md](tasks.md)（由 `/speckit-tasks` 生成）。

## Summary

把现有单租户系统改造为「共享库 + `tenant_id` 行级隔离」的 SaaS 多租户：新增 `tenant` 表作为隔离根；17 张业务表补 `tenant_id`；全部唯一索引重建为 `(tenant_id, 业务键)`；登录链路引入企业编码；租户身份由 JWT 承载、拦截器写入请求级上下文、持久层自动注入过滤条件；平台侧提供租户生命周期接口；Redis、COS、WebSocket、定时任务与向量检索这些不过 SQL 的旁路，按各自介质做租户隔离。

技术选型不做新依赖：复用 MyBatis-Plus 3.5.18 自带的 `TenantLineInnerInterceptor`（已引入 `mybatis-plus-jsqlparser`），认证沿用现有 JWT + 拦截器体系。

## Technical Context

**Language/Version**: Java 17

**Primary Dependencies**: Spring Boot 3.5.16、MyBatis-Plus 3.5.18（`mybatis-plus-jsqlparser` 提供租户拦截器）、JJWT、LangChain4j 1.23.0、Spring WebSocket、腾讯云 COS SDK

**Storage**: MySQL 8（17 张表）、PostgreSQL 16 + pgvector（`kb_chunk`）、Redis 7

**Testing**: JUnit 5 + AssertJ + MockMvc + `@SpringBootTest`；集成测试跑真实 MySQL / Redis / PostgreSQL

**Target Platform**: 服务端 Spring Boot 可执行 jar（开发环境 Windows，部署目标 Linux）

**Project Type**: web-service（`backend/` 单体，`frontend/` 脚手架）

**Performance Goals**: 租户条件以 SQL 级追加实现，不引入额外数据库往返；单租户查询只扫描本租户数据；分页上限 100 不变

**Constraints**: 已执行的迁移文件不再修改，只新增 `V15__tenant.sql` 与 `sql/pg/V2__kb_chunk_tenant.sql`；集成测试必须使用真实依赖；文档与代码同批交付；不建物理外键

**Scale/Scope**: 18 张表（17 张 MySQL + 1 张 PG）、55 个接口（新增 4 个平台接口）、5 个角色；单租户约 10 万工单/年

## Constitution Check

*GATE: Must pass before Phase 0 research. Re-check after Phase 1 design.*

| 宪章原则 | 结论 | 依据 |
| --- | --- | --- |
| I. 契约文档先行 | PASS | RC-010 与开发文档 / 数据库设计 / 接口文档 / 编码规范 / 目录结构 / 开发排期已定稿，本方案严格按文档实施 |
| II. 分层与依赖方向 | PASS | 租户横切能力放 `common/tenant`；拦截器挂在 MyBatis 配置层，不侵入 Service；平台侧独立 `TenantAdminController`，复用现有分层 |
| III. 统一错误与安全边界 | PASS | 跨租户与不存在统一 404；企业编码不存在与密码错误同 401；平台与租户接口互调 403；停用已登录态 401 |
| IV. 时间、事务与幂等 | PASS | 开通租户与首个管理员同事务；迁移脚本可重复执行；延迟消息携带 `tenantId`；工单号按租户独立序列 |
| V. 注释、命名与拆分纪律 | PASS | `TenantContext` / `TenantLineHandler` / `TenantResolver` 按职责命名，不使用 Helper / Util；新类全部补注释 |
| 交付与技术约束 | PASS | 表结构只走迁移文件；逻辑外键不建物理 FK；枚举存字符串并同步三处文档 |
| 开发工作流与质量门禁 | PASS | 一次做一个步骤，先 `-Dtest=...` 再全量；不擅自提交 |

**Gate 结果：PASS**，无违规项，Complexity Tracking 留空。

## Project Structure

### Documentation (this feature)

```text
specs/003-saas-multi-tenant/
├── plan.md              # 本文件：技术方案
├── research.md          # Phase 0：关键决策与备选方案
├── data-model.md        # Phase 1：tenant 表、tenant_id 变更、索引与迁移
├── quickstart.md        # Phase 1：可执行的隔离验收场景
├── contracts/
│   ├── tenant-api.md    # 平台侧租户管理接口契约
│   └── auth-api.md      # 登录 / 验证码 / 注册的租户参数变更
└── tasks.md             # 可执行步骤与完成依据
```

### Source Code (repository root)

```text
backend/
├── sql/
│   ├── V15__tenant.sql                 # tenant 表、tenant_id 结构变更、索引重建
│   ├── V16__seed_platform.sql          # 幂等种子：平台租户 + 系统管理员
│   └── pg/
│       └── V2__kb_chunk_tenant.sql     # kb_chunk 加 tenant_id 与索引
├── src/main/java/com/servicedesk/
│   ├── common/
│   │   ├── tenant/
│   │   │   ├── TenantContext.java      # 请求级租户上下文（ThreadLocal）
│   │   │   ├── TenantLineHandler.java  # MyBatis-Plus 租户条件注入
│   │   │   └── TenantResolver.java     # 企业编码 → 租户，含状态校验与缓存
│   │   └── config/
│   │       ├── MybatisPlusConfig.java  # 挂载 TenantLineInnerInterceptor
│   │       └── WebMvcConfig.java       # 拦截器链顺序
│   ├── security/
│   │   ├── JwtUtil.java                # claims 增加 tenantId / tenantType
│   │   └── AuthInterceptor.java        # 解析后写入 TenantContext，finally 清理
│   ├── entity/Tenant.java
│   ├── mapper/TenantMapper.java
│   ├── controller/TenantAdminController.java
│   ├── service/TenantService.java
│   ├── service/impl/TenantServiceImpl.java
│   ├── dto/request/admin/
│   │   ├── TenantCreateRequest.java
│   │   ├── TenantQueryRequest.java
│   │   └── TenantStatusUpdateRequest.java
│   ├── vo/TenantVO.java
│   └── pg/mapper/KbChunkMapper.java    # 检索 SQL 增加 tenant_id 条件
└── src/test/java/com/servicedesk/
    ├── common/tenant/                  # 上下文、拦截器单测
    ├── controller/                     # 登录、租户管理、跨租户 404
    └── mapper/                         # 唯一索引与跨租户隔离集成测试
```

**Structure Decision**: 沿用现有「按层组织」结构，不新建顶层业务包。租户能力是横切关注点，统一放 `common/tenant`；平台侧入口单独一个控制器与 Service，避免塞进 `UserAdminController`；PG 的 `kb_chunk` 继续由独立 `SqlSessionFactory` 绑定，租户过滤在 SQL 中显式书写。

## Technical Design

### 1. 请求链路

```text
HTTP 请求
  → AuthInterceptor：解析 JWT，写入 UserContext + TenantContext
  → Controller → Service → Mapper
                              └─ TenantLineInnerInterceptor 自动追加 tenant_id = ?
  → finally：清理两个 ThreadLocal
```

设计要点：

- 租户身份**只来自 JWT claims**，请求体、查询参数、Header 中的 `tenantId` 一律不参与判定。
- 上下文缺失时 `TenantLineHandler` 直接抛业务异常（fail-closed），禁止退化为「不加条件查询全表」。
- 平台账号的 `tenantId` 指向平台租户记录而不是空值，因此即使误调业务接口，也只会命中平台租户下的空数据。

### 2. 持久层隔离机制

- 在现有 `MybatisPlusConfig` 中注册 `TenantLineInnerInterceptor`，**必须排在分页拦截器之前**，否则分页先于租户过滤会造成数量不准。
- `TenantLineHandler#getTenantId` 读取 `TenantContext`；`getTenantIdColumn` 固定为 `tenant_id`；`ignoreTable` 返回 `tenant`。
- 显式忽略只允许通过 `@InterceptorIgnore(tenantLine = "true")`，使用位置受 `编码规范.md` 4.5 约束。
- Mapper 自定义 SQL（`kb_chunk` 的向量与关键词检索）不经过 MySQL 的拦截器，必须在 SQL 中显式写 `tenant_id = ?`。

### 3. 豁免设计

| 位置 | 豁免方式 | 替代保障 |
| --- | --- | --- |
| 登录 / 验证码 / 注册 | 显式忽略注解 | 只允许按 `tenantCode` 查 `tenant` 与 `sys_user`，且租户 ID 来自查出的租户而非入参 |
| `tenant` 表 | 忽略表清单 | 仅平台侧接口访问；业务代码不得引用 `TenantMapper` |
| 平台侧接口 | 显式忽略注解 | 只做租户维度统计，显式 `GROUP BY tenant_id`，不返回业务明细 |
| 系统定时任务 | 显式忽略或按租户遍历 | 延迟消息携带 `tenantId` 并在消费前恢复上下文；扫描类按启用租户遍历 |
| WebSocket 握手 | 票据读取本身不查业务表 | 票据值携带 `tenantId`，连接注册时绑定 |

### 4. 认证与会话

- JWT 增加 `tenantId`、`tenantType` 两个 claim；续签与既有 claim 结构保持兼容（旧 token 无该 claim 时按租户上下文缺失处理，返回 401）。
- 登录流程：按 `tenantCode` 查租户 → 校验 `status` → 按 `(tenant_id, username|email)` 查账号 → 校验密码与账号状态 → 写有效登录指纹 → 签发 token。
- 错误语义：企业编码不存在、账号不存在、密码错误、账号停用统一 401；租户停用 403；已登录会话在拦截器中校验租户状态，停用则 401。
- `ActiveLoginStore` 与 `TokenBlackList` 的键**不加租户段**：token 全局唯一，加了反而让失效判断多一次租户查询。

### 5. 跨表一致性

- 关联表（`ticket_event`、`ticket_attachment`、`ticket_feedback`、`conversation_message`、`conversation_read`、`agent_step`）的 `tenant_id` 从主表复制，写入前校验与主表一致，不一致按 400 拒绝。
- `kb_chunk` 的 `tenant_id` 从 `kb_article` 复制；索引重建时先删旧块再写新块，保持两侧租户一致。
- 仍不建物理外键，一致性由 Service 层显式校验 + 集成测试保证。

### 6. 旁路隔离

| 介质 | 方案 | 兼容处理 |
| --- | --- | --- |
| Redis 分类缓存 | 键改为 `ai:classify:{tenantId}:{hash}` | 旧键自然过期，不做迁移 |
| Redis RAG 会话 | 键改为 `ai:rag:conv:{tenantId}:{userId}:{conversationId}` | 会话过期即失效，不做迁移 |
| Redis 工单号 | 键改为 `ticket:no:{tenantId}:{yyyyMMdd}` | 日序列，次日自然切换 |
| COS | 新上传对象键加 `tenants/{tenantId}/` 前缀 | 存量 URL 原样可读；图片校验同时校验前缀与当前租户 |
| WebSocket | 连接注册绑定 `tenantId`，推送前比对 | 旧连接在重新握手时补绑 |
| 定时任务 | 延迟消息携带 `tenantId`，消费前恢复上下文 | 扫描兜底按启用租户遍历 |

### 7. 平台侧与租户侧边界

- `TenantAdminController` 路径统一 `/platform/**`，方法级 `@RequiredRole(PLATFORM_ADMIN)`。
- 租户内角色调用 `/platform/**` 返回 403；平台账号调用任何租户业务接口返回 403（由角色校验拦截，租户自动注入只是第二道保险）。
- 开通租户 = 写 `tenant` + 写首个 `ADMIN` 账号，同一事务；密码 BCrypt，重复 `code` 返回 409。
- 停用只改 `status`，不删数据；启用/停用幂等。

### 8. 环境初始化（不迁移存量）

- 开发环境删除旧库后按 V1 ~ V16 全量执行：`V15__tenant.sql` 与 `sql/pg/V2__kb_chunk_tenant.sql` 只做结构变更（空表加列、索引重建），**不含回填**。
- 新增 `V16__seed_platform.sql` 幂等预置平台租户与系统级管理员：平台租户 ID 用子查询获取，不在应用代码或脚本中硬编码 ID；密码以 BCrypt 密文写入。
- 业务租户不预置：开发走平台接口开通，测试用例内动态创建并在结束后清理，用例之间互不共享数据。
- 本期不提供存量回填逻辑；生产环境迁移不在范围。

### 9. 影响面

| 层 | 影响 |
| --- | --- |
| 后端 | 新增 8 个类（3 个租户基础类、Tenant 实体与 Mapper、平台侧 Controller / Service / DTO / VO）；改造认证链路、持久层配置、工单号生成器、检索 SQL、缓存键、COS 键、WebSocket、定时任务 |
| 数据库 | 新增 1 张表、18 张表加列、10 个唯一索引重建、若干普通索引调整；新增 1 个种子脚本预置平台租户与系统管理员；不保留存量数据 |
| 接口 | 登录 / 验证码 / 注册新增 `tenantCode`；`UserVO` 新增 `tenantId` / `tenantCode`；新增 4 个平台接口 |
| 前端 | 登录、注册、验证码三处增加企业编码输入；`/me` 展示企业名称；新增平台租户管理页（本期后端契约先就绪） |
| 测试 | 新增上下文与拦截器单测、跨租户隔离矩阵集成测试、同名共存与停用失效用例；既有约 40 个 Controller 测试需统一改为「带租户的 token + 带 tenant_id 的造数」 |

### 10. 验证策略

- 单元：上下文读写与清理、`TenantLineHandler` 的列名与忽略表、`TenantResolver` 的状态判断与缓存失效。
- 集成：真实 MySQL / Redis / PG 下跑跨租户读写矩阵、唯一键冲突、向量检索零跨租户召回。
- 验收：按 `quickstart.md` 的 V1-V8 逐条执行。

## Complexity Tracking

无违规项。两处看似增加复杂度的设计属于必要取舍，已在 `research.md` 记录：

- 平台自身建模为一条 `tenant` 记录（`type=PLATFORM`），换取 `tenant_id` 全表非空、自动注入无 NULL 分支。
- 唯一索引全部重建而非追加应用层校验，换取数据库层并发兜底与查询性能。
