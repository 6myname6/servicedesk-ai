# Data Model: SaaS 多租户改造

**Feature**: `003-saas-multi-tenant` | **Date**: 2026-12-15 | **Source of truth**: `backend/src/main/resources/docs/数据库设计.md`（4.0 与第 5 节）

---

## 1. 新增实体：`tenant`（MySQL）

| 字段 | 类型 | 可空 | 默认 | 约束 / 说明 |
| --- | --- | --- | --- | --- |
| `id` | BIGINT | 否 | AUTO_INCREMENT | 主键 |
| `code` | VARCHAR(32) | 否 | — | 企业编码，全局唯一；小写字母、数字、短横线，长度 3-32，创建后不可改 |
| `name` | VARCHAR(64) | 否 | — | 企业名称 |
| `type` | VARCHAR(16) | 否 | `TENANT` | `PLATFORM` / `TENANT`；`PLATFORM` 有且仅有一条 |
| `status` | VARCHAR(16) | 否 | `ACTIVE` | `ACTIVE` / `SUSPENDED`；`PLATFORM` 记录不可停用 |
| `contact_name` | VARCHAR(32) | 是 | NULL | 联系人 |
| `contact_email` | VARCHAR(64) | 是 | NULL | 联系邮箱 |
| `remark` | VARCHAR(255) | 是 | NULL | 备注 |
| `created_at` | DATETIME | 否 | CURRENT_TIMESTAMP | 创建时间 |
| `updated_at` | DATETIME | 否 | CURRENT_TIMESTAMP ON UPDATE | 更新时间 |

索引：

| 索引 | 类型 | 用途 |
| --- | --- | --- |
| `uk_code(code)` | 唯一 | 登录按企业编码定位 |
| `idx_type_status(type, status)` | 普通 | 平台租户列表与状态筛选 |

状态迁移：`ACTIVE ⇄ SUSPENDED`，仅平台管理员可操作；`type=PLATFORM` 不参与迁移。

校验规则：

- `code` 不允许为 `platform` 以外的租户重复使用平台保留值；创建时格式非法返回 400，重复返回 409。
- `status` 变更幂等：目标状态与当前一致时直接返回 200。
- 平台记录：`get` 返回 404，`status` 变更返回 403，不出现在列表。

---

## 2. `tenant_id` 归属清单

所有表的主键仍是全局自增 `id`；`tenant_id BIGINT NOT NULL`，逻辑外键 `tenant.id`，不建物理外键。

| # | 表 | 所在库 | 归属方式 |
| --- | --- | --- | --- |
| 1 | `tenant` | MySQL | 不适用（隔离根） |
| 2 | `sys_user` | MySQL | 新增列 |
| 3 | `team` | MySQL | 新增列 |
| 4 | `customer` | MySQL | 新增列 |
| 5 | `device` | MySQL | 新增列 |
| 6 | `ticket` | MySQL | 新增列 |
| 7 | `ticket_event` | MySQL | 新增列 |
| 8 | `ticket_attachment` | MySQL | 新增列 |
| 9 | `ticket_feedback` | MySQL | 新增列 |
| 10 | `sla_policy` | MySQL | 新增列 |
| 11 | `kb_article` | MySQL | 新增列 |
| 12 | `conversation` | MySQL | 新增列 |
| 13 | `conversation_message` | MySQL | 新增列 |
| 14 | `conversation_read` | MySQL | 新增列 |
| 15 | `agent_run` | MySQL | 新增列 |
| 16 | `agent_step` | MySQL | 新增列 |
| 17 | `llm_call` | MySQL | 新增列 |
| 18 | `kb_chunk` | PostgreSQL | 新增列 |

约束：

- `sys_user.tenant_id` 指向平台记录时，`role` 必须是 `PLATFORM_ADMIN`；指向租户时，`role` 不允许是 `PLATFORM_ADMIN`。
- 写入前必须存在有效租户，不存在返回 400。
- 任何业务表都不允许 `tenant_id IS NULL`。

---

## 3. 唯一键与索引变更

| 表 | 旧索引 | 新索引 | 语义变化 |
| --- | --- | --- | --- |
| `sys_user` | `uk_username(username)` | `uk_tenant_username(tenant_id, username)` | 用户名租户内唯一 |
| `sys_user` | `uk_email(email)` | `uk_tenant_email(tenant_id, email)` | 邮箱租户内唯一 |
| `team` | `uk_name(name)` | `uk_tenant_name(tenant_id, name)` | 团队名租户内唯一 |
| `device` | `uk_serial_no(serial_no)` | `uk_tenant_serial(tenant_id, serial_no)` | 序列号租户内唯一 |
| `ticket` | `uk_ticket_no(ticket_no)` | `uk_tenant_ticket_no(tenant_id, ticket_no)` | 工单号租户内唯一 |
| `sla_policy` | `uk_priority(priority)` | `uk_tenant_priority(tenant_id, priority)` | 优先级租户内唯一 |
| `conversation` | `uk_conversation_key(conversation_key)` | `uk_tenant_conversation_key(tenant_id, conversation_key)` | 会话键租户内唯一 |
| `conversation_read` | `uk_conversation_user(conversation_id, user_id)` | `uk_tenant_conversation_user(tenant_id, conversation_id, user_id)` | 已读游标租户内唯一 |
| `ticket_feedback` | `uk_ticket(ticket_id)` | `uk_tenant_ticket(tenant_id, ticket_id)` | 一单一评租户内成立 |
| `kb_chunk`（PG） | `uk_article_chunk(article_id, chunk_no)` | `uk_tenant_article_chunk(tenant_id, article_id, chunk_no)` | 分块号租户内唯一 |

普通索引统一把 `tenant_id` 放到最左列，覆盖列表、超时扫描与会话排序；`kb_chunk` 的 HNSW 与 GIN 是列级索引，保持不变，租户过滤写在 SQL 条件里。

---

## 4. 初始化顺序（空库重建，不迁移存量）

开发环境直接删除旧库（MySQL `servicedesk_ai` 与 PG `servicedesk_kb`）后按序执行；不保留、不回填任何存量数据。

### Step 1a · `V15__tenant.sql`（MySQL，只做结构）

1. 建 `tenant` 表与索引。
2. 16 张业务表 `ADD COLUMN tenant_id BIGINT NOT NULL`（空表直接加列，无回填、无默认值）。
3. 删除 9 个旧唯一索引，重建为 `(tenant_id, 业务键)`。
4. 删除旧普通索引，按 `tenant_id` 前置重建。
5. 脚本对「表已存在 / 列已存在 / 索引已存在」做判断，支持重复执行。

### Step 1b · `sql/pg/V2__kb_chunk_tenant.sql`（PostgreSQL，只做结构）

1. `ALTER TABLE kb_chunk ADD COLUMN tenant_id BIGINT NOT NULL`（空表）。
2. 删除 `uk_article_chunk`，重建 `uk_tenant_article_chunk`；重建 `idx_tenant_article_active`。
3. HNSW 与 GIN 索引不动。

### Step 1c · `V16__seed_platform.sql`（MySQL，幂等种子）

1. 插入平台租户：`code=platform`、`name=平台`、`type=PLATFORM`、`status=ACTIVE`，以 `WHERE NOT EXISTS` 保证幂等。
2. 插入系统管理员：`tenant_id` 取平台租户 ID，`role=PLATFORM_ADMIN`、`status=1`；密码以 BCrypt 密文写入，注释标注明文与生成方式。
3. 重复执行不产生重复记录，不覆盖已被修改的密码与状态。

> 业务租户不预置。开发与测试需要租户时，走平台接口开通，或由测试用例动态创建并在结束后清理。

---

## 5. 非数据库存储键

| 介质 | 键格式 | 备注 |
| --- | --- | --- |
| Redis 分类缓存 | `ai:classify:{tenantId}:{hash}` | 原键无租户段 |
| Redis RAG 会话 | `ai:rag:conv:{tenantId}:{userId}:{conversationId}` | 会话仍绑定用户 |
| Redis 工单号序列 | `ticket:no:{tenantId}:{yyyyMMdd}` | 每租户独立日序列 |
| Redis 鉴权 | `auth:*` | 不加租户段，token 全局唯一 |
| COS 对象键 | `tenants/{tenantId}/{bizType}/{yyyyMM}/{uuid}.{ext}` | 存量 URL 无前缀，读取兼容 |
| WebSocket 票据值 | `{userId, tenantId}` | 握手时校验并绑定连接 |

---

## 6. 不变量（可直接转成断言）

1. 任一业务表 `tenant_id IS NULL` 的行数恒为 0。
2. 任一 `(tenant_id, 业务键)` 组合唯一；不同 `tenant_id` 可重复。
3. 平台记录有且仅有一条，且 `status=ACTIVE`、`type=PLATFORM`。
4. `sys_user.role=PLATFORM_ADMIN` 的用户，其 `tenant_id` 必为平台记录。
5. `kb_chunk.tenant_id` 必与所属 `kb_article.tenant_id` 一致。
6. `ticket_event`、`ticket_attachment`、`ticket_feedback` 的 `tenant_id` 必与所属工单一致。
