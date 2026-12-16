# Contract: 平台侧租户管理接口

**Feature**: `003-saas-multi-tenant` | 对齐 `接口文档.md` 第 10 章与附录 A.27

所有路径由 `server.servlet.context-path=/api` 提供前缀，控制器内不再写 `/api`；权限统一为平台管理员（`PLATFORM_ADMIN`），租户内角色调用一律 403。

---

## C1. 租户列表

`GET /platform/tenants`

请求参数：

| 参数 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| keyword | string | 否 | 匹配企业编码或名称 |
| status | string | 否 | `ACTIVE` / `SUSPENDED` |
| page | number | 否 | 默认 1 |
| size | number | 否 | 默认 10，最大 100 |

响应 `data`：`{ total, records: TenantVO[] }`，只返回 `type=TENANT`。

失败：401 未登录；403 非平台管理员。

---

## C2. 开通租户

`POST /platform/tenants`

请求体：

| 字段 | 类型 | 必填 | 校验 |
| --- | --- | --- | --- |
| code | string | 否 | 3-32 位，小写字母 / 数字 / 短横线，全局唯一，不可为 `platform`；不传由服务端按企业名称生成 |
| name | string | 是 | ≤64 位 |
| contactName | string | 否 | ≤32 位 |
| contactEmail | string | 否 | ≤64 位，邮箱格式 |
| remark | string | 否 | ≤255 位 |
| adminUsername | string | 是 | 3-32 位 |
| adminPassword | string | 是 | 8-32 位，含字母与数字 |
| adminDisplayName | string | 是 | ≤32 位 |

响应 `data`：`TenantVO`。

行为约定：

- 租户记录与首个 `ADMIN` 账号在同一事务内创建，任一失败整体回滚。
- 密码 BCrypt 落库，响应与日志不得出现明文。
- `code` 重复返回 409；格式非法返回 400；未传时由服务端生成并随响应返回。

---

## C3. 租户详情

`GET /platform/tenants/{tenantId}`

响应 `data`：`TenantVO`，`userCount` 为跨租户分组统计值。

失败：404（不存在或为平台记录）。

---

## C4. 启用 / 停用租户

`PATCH /platform/tenants/{tenantId}/status`

请求体：

| 字段 | 类型 | 必填 | 说明 |
| --- | --- | --- | --- |
| status | string | 是 | `ACTIVE` / `SUSPENDED` |

响应 `data`：更新后的 `TenantVO`。

行为约定：

- 只改状态，不删除、不迁移任何业务数据。
- 状态未变化时幂等返回 200。
- 操作平台记录返回 403。
- 停用后：该租户登录返回 403；已签发 token 下一次请求返回 401。

---

## TenantVO

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| id | number | 租户 ID |
| code | string | 企业编码 |
| name | string | 企业名称 |
| type | string | `PLATFORM` / `TENANT` |
| status | string | `ACTIVE` / `SUSPENDED` |
| userCount | number | 账号数 |
| contactName | string | 联系人 |
| contactEmail | string | 联系邮箱 |
| remark | string | 备注 |
| createdAt | string | `yyyy-MM-dd'T'HH:mm:ss` |

## 错误码

| code | 场景 |
| --- | --- |
| 400 | 参数格式或长度不合法 |
| 401 | 未登录 / token 失效 |
| 403 | 非平台管理员 / 操作平台记录 |
| 404 | 租户不存在或为平台记录 |
| 409 | 企业编码重复 |
| 503 | 依赖不可用 |
