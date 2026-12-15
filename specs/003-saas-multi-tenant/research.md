# Research: SaaS 多租户改造

**Feature**: `003-saas-multi-tenant` | **Date**: 2026-12-15

本文件记录 plan 阶段的全部关键决策。所有决策均已与用户确认，或在契约文档 RC-010 中定稿；这里只补「为什么这样选」与「放弃的备选」。

---

## D1. 隔离模型：共享库共享表 + `tenant_id` 行级隔离

**Decision**: 单库单 schema，所有业务表加 `tenant_id`，靠持久层自动追加条件隔离。

**Rationale**: 本项目单租户约 10 万工单/年，共享库的行级隔离在查询性能、连接池、迁移成本上综合最优；MyBatis-Plus 原生支持租户拦截器，落地成本最低。

**Alternatives considered**:
- 共享库 + 独立 schema：隔离更硬，但需要动态数据源路由与跨 schema 迁移，MyBatis-Plus 无开箱支持，工作量翻倍。
- 独立库 / 独立实例：需要租户开通即建库、备份、迁移的全套运维能力，对当前规模属于过度设计。

---

## D2. 平台自身建模为一条 `tenant` 记录

**Decision**: `tenant.type` 区分 `PLATFORM` 与 `TENANT`；平台记录 `code=platform`、有且仅有一条，不参与租户列表、不可停用；平台管理员 `sys_user.tenant_id` 指向它而不是 NULL。

**Rationale**: 让 `tenant_id` 在所有业务表保持 `NOT NULL`，自动注入逻辑没有 NULL 分支；平台账号即使绕过权限调业务接口，也只会查到平台租户下的空数据，天然 fail-safe。

**Alternatives considered**:
- `sys_user.tenant_id` 可空、平台账号为 NULL：语义更「教科书」，但唯一索引对 NULL 不生效、拦截器要加空值分支、安全兜底只能靠「平台 token 只能访问 /platform/**」这条规则，容错性更差。
- 独立 `platform_user` 表：彻底分离，但要多一套登录与鉴权链路，收益不抵成本。

---

## D3. 登录时由用户填写企业编码

**Decision**: 登录、邮箱验证码、邮箱注册三类公开接口必须携带 `tenantCode`；服务端按编码查租户、校验状态，再按 `(tenant_id, username)` 或 `(tenant_id, email)` 查账号。

**Rationale**: 允许同一用户名跨租户存在，是真正 SaaS 的必要条件；企业编码是公开标识，不构成额外泄露面。

**Alternatives considered**:
- 用户名全局唯一、服务端反查租户：改动最小，但把「用户名」变成跨租户的全局命名空间，无法支撑两个客户都用 `admin`。
- 子域名识别：需要网关与部署能力，本期不做部署。

---

## D4. 租户上下文：拦截器写入，`finally` 清理

**Decision**: JWT 携带 `tenantId`、`tenantType`；认证拦截器解析后写入 `TenantContext`（ThreadLocal），请求结束在 `finally` 清理。

**Rationale**: 与现有 `UserContext` 同生命周期，改动集中在一处；`finally` 清理避免线程复用导致串租户。

**Alternatives considered**:
- 每次查询显式传 `tenantId`：会污染所有 Service 签名，且必然有人漏传。
- 只放在 `UserContext` 里：语义混杂，租户与用户是两个维度，异步任务只需要租户不需要用户。

---

## D5. 持久层自动注入，业务代码禁止手写 `tenant_id`

**Decision**: 用 MyBatis-Plus `TenantLineInnerInterceptor` 自动追加 `tenant_id = ?`；`tenant` 表加入忽略清单；提供显式忽略注解，只允许登录/注册、平台接口、定时任务、WebSocket 票据读取四处使用。

**Rationale**: 手写条件一定会漏，且漏了不报错、只泄露数据；自动注入把「漏写」从可能变成不可能。

**Alternatives considered**:
- 每个 Mapper 手写条件：可读但不可靠，评审也无法覆盖全部查询。
- 数据库视图或行级安全：MySQL 8 无原生 RLS，视图方案无法覆盖写入。

---

## D6. 唯一索引重建为 `(tenant_id, 业务键)`

**Decision**: 删除旧唯一索引，重建 `uk_tenant_username`、`uk_tenant_email`、`uk_tenant_name`、`uk_tenant_serial`、`uk_tenant_ticket_no`、`uk_tenant_priority`、`uk_tenant_conversation_key`、`uk_tenant_conversation_user`、`uk_tenant_ticket` 共 9 个；PG 侧重建 `uk_tenant_article_chunk`。

**Rationale**: 唯一性是业务语义的一部分，跨租户同名必须允许；只在应用层先查后写无法兜住并发。

**Alternatives considered**:
- 保留旧唯一索引 + 应用层校验：跨租户同名直接被数据库拒绝，功能不成立。
- 给业务键拼租户前缀（如 `acme:admin`）：污染业务数据，且长度与展示都会受影响。

---

## D7. 不迁移存量：删除重建 + 幂等种子

**Decision**: 开发环境直接删除旧库后按 V1 ~ V16 全量执行；V15 / PG V2 只做结构变更，不含回填；新增 `V16__seed_platform.sql` 幂等预置平台租户与系统级管理员（`PLATFORM_ADMIN`）。业务租户不预置，测试用例内动态创建并清理。

**Rationale**: 存量只有演示与测试数据，为它保留回填逻辑会引入 16 张表的一致性处理、跨库 ID 对齐和 `tenant_id` 可空的临时契约，成本高于收益；重建能保证新结构与契约完全一致。

**Alternatives considered**:
- 回填默认租户：需要逐表核对数据一致性与跨库 ID，且默认租户本身没有业务含义。
- 加列允许 NULL 暂不回填：破坏「全表非空」不变量，自动注入与查询都要处理 NULL 分支，后续仍要补一次迁移。

---

## D8. 租户停用的错误语义

**Decision**: 登录时租户停用返回 403「企业已停用，请联系平台管理员」；已登录会话下一次请求返回 401；企业编码不存在与密码错误统一 401。

**Rationale**: 停用是明确的产品状态，值得告诉用户；编码不存在则不暴露，防枚举。两种场景错误码不同，但都不会泄露业务数据。

**Alternatives considered**:
- 全部 401：前端无法区分「密码错」与「企业停用」，用户会反复重试密码。
- 全新错误码（如 423）：前端与现有错误码体系需要额外分支，收益有限。

---

## D9. 向量检索：先过滤租户，再排序召回

**Decision**: `kb_chunk` 加 `tenant_id`；向量检索与关键词检索 SQL 都先 `WHERE tenant_id = ? AND is_active = 1` 再排序；HNSW / GIN 索引保持列级，不把 `tenant_id` 编进索引键。

**Rationale**: HNSW 与 GIN 无法按额外列分区，只能靠 SQL 前置条件过滤；「先全局 TopN 再内存筛租户」既泄露数据又会让召回数量不足。

**Alternatives considered**:
- 先全局召回再过滤：跨租户泄露风险不可接受。
- 按租户分区表：单租户分块量远未到百万级，当前属于过度设计。

---

## D10. 缓存、对象存储与实时推送按租户隔离

**Decision**: Redis 业务键加租户段（`ai:classify:{tenantId}:{hash}`、RAG 会话键）；鉴权键保持 `auth:` 前缀不加租户段；COS 对象键加 `tenants/{tenantId}/` 前缀，存量 URL 原样可读；WebSocket 连接注册绑定 `tenantId`，推送前比对。

**Rationale**: 这三处都不经过 SQL 拦截器，是最容易被遗漏的旁路；统一在键或路径上体现租户，是最低成本的隔离方式。

**Alternatives considered**:
- 每租户独立 Redis DB / COS 桶：需要动态切换连接与桶配置，运维复杂度高。
- 只靠业务参数区分：与 D5 同样的问题，依赖人不出错。

---

## D11. 定时任务与延迟队列显式携带租户

**Decision**: SLA 超时延迟消息体增加 `tenantId`，消费前恢复上下文；分钟级扫描与知识库索引补偿按启用租户遍历。

**Rationale**: 系统任务没有用户请求上下文，自动注入拿不到租户；不显式携带就会漏扫或全表误扫。

**Alternatives considered**:
- 定时任务全局忽略租户条件：实现简单，但后续一旦在任务里写业务数据就会落到错误租户。

---

## D12. 工单号按租户独立日序列

**Decision**: 工单号生成器的 Redis 键改为 `ticket:no:{tenantId}:{yyyyMMdd}`，唯一性由 `uk_tenant_ticket_no(tenant_id, ticket_no)` 兜底。

**Rationale**: 每个租户从 1 开始编号，符合租户对「自己的工单号连续」的预期；跨租户共用一个序列会出现无法解释的跳号。

**Alternatives considered**:
- 全局序列：号段连续但与租户无关，客户看到大量跳号。
- 工单号带企业编码前缀：会改变已有 `TKyyyyMMdd000001` 格式，属破坏性契约变更。
