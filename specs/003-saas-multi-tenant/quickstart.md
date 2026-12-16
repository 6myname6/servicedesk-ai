# Quickstart: 多租户隔离验收

**Feature**: `003-saas-multi-tenant` | **Date**: 2026-12-15

本文件只描述「怎么跑、看什么算通过」，不包含实现代码。字段与错误码细节见 `data-model.md` 与 `contracts/`。

> 口径：存量数据不迁移。开发库删除重建，种子脚本只预置平台租户与系统级管理员；业务租户与账号由平台接口开通或测试用例动态创建。

---

## 前置条件

1. 本地依赖已启动：MySQL 8 `localhost:3306`、Redis 7 db 0、PostgreSQL 16 `localhost:5432`。
2. **删除旧库并重建**（需用户确认后执行，不自动执行）：
   - MySQL：`DROP DATABASE servicedesk_ai; CREATE DATABASE servicedesk_ai DEFAULT CHARSET utf8mb4;`
   - PostgreSQL：`DROP DATABASE servicedesk_kb; CREATE DATABASE servicedesk_kb;`
3. 按序执行迁移与种子：
   - `backend/sql/V1__sys_user_team.sql` → … → `V15__tenant.sql` → `V16__seed_platform.sql`
   - `backend/sql/pg/V1__kb_chunk.sql` → `V2__kb_chunk_tenant.sql`

> 用命令行执行脚本时必须带 `--default-character-set=utf8mb4`，例如
> `mysql --default-character-set=utf8mb4 -u root -p -D servicedesk_ai < V16__seed_platform.sql`。
> 客户端默认 charset 为 latin1 时，种子里的中文会被写成双重编码，页面显示为 `ç³»ç»Ÿ...` 这类乱码。
4. 启动后端：`cd backend && mvn spring-boot:run`。

---

## V1 · 重建完整性

```sql
-- 表与列存在，且 tenant_id 非空约束生效（空表无法插入 null 行，可用 information_schema 校验）
SELECT TABLE_NAME FROM information_schema.COLUMNS
 WHERE TABLE_SCHEMA = 'servicedesk_ai' AND COLUMN_NAME = 'tenant_id'
 ORDER BY TABLE_NAME;                       -- 期望 16 张业务表

-- 平台租户唯一，业务租户为空（种子只建平台）
SELECT type, COUNT(*) FROM tenant GROUP BY type;   -- PLATFORM=1，TENANT=0

-- 系统管理员存在
SELECT username, role, tenant_id FROM sys_user WHERE role = 'PLATFORM_ADMIN'; -- 1 条
```

```sql
-- PostgreSQL
SELECT COUNT(*) FROM kb_chunk;               -- 期望 0
```

**通过标准**：16 张业务表都有 `tenant_id`；平台租户 1 条、业务租户 0 条；系统管理员 1 条；所有业务表数据行数为 0。

---

## V2 · 种子脚本幂等

重复执行 `V15__tenant.sql`、`V16__seed_platform.sql` 与 PG 两个脚本。

**通过标准**：不报错；`tenant` 仍只有平台 1 条；`sys_user` 仍只有 1 个平台管理员；索引未被重复创建。

---

## V3 · 系统管理员登录

```bash
curl -s -X POST http://localhost:8080/api/auth/login \
  -H "Content-Type: application/json" \
  -d '{"tenantCode":"platform","username":"<种子管理员>","password":"<种子密码>"}'
```

**通过标准**：登录成功，`user.role=PLATFORM_ADMIN`、`user.tenantCode=platform`；携带该 token 调 `/api/platform/tenants` 返回 200，调 `/api/tickets` 返回 403。

---

## V4 · 跨租户读取矩阵

先用平台接口开通两个租户（或由测试基类创建），再用 A 的账号遍历读接口，替换为 B 租户的资源 ID：

| 接口 | 期望 |
| --- | --- |
| `GET /api/tickets/{bTicketId}` | 404 |
| `GET /api/tickets/{bTicketId}/timeline` | 404 |
| `GET /api/tickets/{bTicketId}/sla` | 404 |
| `GET /api/kb/articles/{bArticleId}` | 404 |
| `GET /api/conversations/{bConversationId}` | 404 |
| `PUT /api/users/{bUserId}` | 404 |
| `PUT /api/devices/{bDeviceId}` | 404 |

**通过标准**：以上全部 404，响应体不含任何目标租户字段。

---

## V5 · 同名资源共存

1. 在租户 A 创建团队「华东一组」→ 期望 200。
2. 在租户 B 创建同名团队 → 期望 200。
3. 在租户 B 再建一次同名团队 → 期望 409。
4. 两个租户各建序列号 `SN-2024-001` 的设备 → 均 200；同租户再建 → 409。
5. 两个租户在同一天各建首张工单 → 工单号均为 `TK{yyyyMMdd}000001`。

**通过标准**：跨租户重复全部成功，同租户重复全部 409。

---

## V6 · 平台侧生命周期

```bash
# 用 V3 拿到的平台 token 开通租户
curl -s -X POST http://localhost:8080/api/platform/tenants \
  -H "Authorization: Bearer <platformToken>" -H "Content-Type: application/json" \
  -d '{"code":"acme","name":"Acme 售后","adminUsername":"acmeadmin","adminPassword":"Passw0rd!","adminDisplayName":"张经理"}'

# 停用
curl -s -X PATCH http://localhost:8080/api/platform/tenants/{acmeId}/status \
  -H "Authorization: Bearer <platformToken>" -H "Content-Type: application/json" \
  -d '{"status":"SUSPENDED"}'
```

**通过标准**：

- 开通后 `acmeadmin` 可用 `acme` 编码登录。
- 重复开通 `acme` 返回 409；开通 `platform` 返回 409。
- 停用后：`acme` 登录返回 403；此前签发的 token 下一次请求返回 401。
- 平台 token 调 `/api/tickets` 返回 403；`acme` 的 ADMIN 调 `/api/platform/tenants` 返回 403。
- 重新启用后 `acme` 可正常登录。

---

## V7 · 知识检索零跨租户

1. 租户 A 上传并索引一篇包含唯一关键词（如「空压机异响处置」）的文章，等待 `READY`。
2. 用租户 B 账号调用知识问答 / 知识推荐，问题包含该关键词。

**通过标准**：`citations` 为空或不含租户 A 的片段，`noAnswer=true` 或回答基于本租户内容；不得出现跨租户引用。

---

## V8 · 定时任务与测试造数

1. 在租户 A 与 B 各建一张 SLA 已超时的工单，等待扫描或触发延迟队列消费。
2. 连续跑两个使用 `TenantTestSupport` 的用例。

**通过标准**：两张工单都写入 `ESCALATE` 事件且租户一致；第二个用例看不到第一个用例的数据，用例结束后临时租户与账号全部清理。

```bash
cd backend
mvn -Dtest="TenantAdminControllerTest" test
mvn -Dtest="TenantIsolationTest" test
mvn test
```

**通过标准**：目标测试类通过；全量测试通过；新增用例覆盖「跨租户 404」与「同租户唯一键 409」两类断言。
