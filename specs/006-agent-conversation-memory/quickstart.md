# Quickstart: 工作模式跨轮上下文记忆验证指南

**Feature**: `006-agent-conversation-memory`

**Prerequisites**: 本地 MySQL 8 `localhost:3306/servicedesk_ai`、Redis 7 db 0 可用；已按序执行 `backend/sql/V1` ~ `V19`（含本特性 V19 索引脚本）；后端已配置可用模型 API Key；前端可构建。

## 1. 契约同步与迁移检查（实现前/后）

- `backend/src/main/resources/docs/接口文档.md` 7.4：请求 `conversationId` 语义、响应 `data.conversationId` 已更新。
- `backend/src/main/resources/docs/开发文档.md` 7.19：工作模式短期上下文口径已更新。
- `backend/src/main/resources/docs/数据库设计.md` 4.11 与索引章节：`conversation_id` 语义与 `idx_tenant_user_conversation` 已更新。
- 执行 `backend/sql/V19__agent_run_conversation_index.sql` 后，MySQL 中 `SHOW INDEX FROM agent_run;` 能看到 `idx_tenant_user_conversation(tenant_id, user_id, conversation_id, id)`；重复执行脚本无报错。

## 2. 后端测试命令

```bash
cd backend && mvn -q -DskipTests compile
cd backend && mvn -Dtest="AgentRunRecorderTest,AgentRunnerTest,AgentWorkModeIntegrationTest,AgentConfirmIntegrationTest,AgentSecurityAndTenantTest,AgentRunQueryIntegrationTest,AgentRunControllerTest" test
cd backend && mvn test
```

预期：新增会话标识、历史注入、纳入过滤、跨用户/跨租户 404、预算裁剪用例全部通过，既有工作模式、确认、轨迹回放用例无回归。

## 3. 接口手工验证（curl）

先以租户账号登录获取 token（登录接口与演示账号沿用仓库 README 约定），将响应中的 token 填入 `TOKEN` 环境变量。

### 3.1 首次提问创建会话

```bash
curl -s http://127.0.0.1:8080/api/ai/agent/chat \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"message":"查一下 SN-2024-001 过保没"}'
```

预期：

- `code = 200`，`data.conversationId` 为非空字符串（UUID）；
- `data.status = SUCCESS`，答案包含设备型号与保修结论。

### 3.2 同一会话指代性追问

把上一步的 `conversationId` 填入下面的 `CONV`：

```bash
curl -s http://127.0.0.1:8080/api/ai/agent/chat \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"message":"那它的保修期到什么时候？","conversationId":"'$CONV'"}'
```

预期：

- 响应 `data.conversationId` 与 `CONV` 相同；
- 回答承接上一轮的设备（AC-2000 / SN-2024-001），无需用户重述序列号；
- `agent_step` / 模型调用中应能看到本轮仍按需调用工具获取最新设备数据（历史不替代本轮工具结果）。

### 3.3 非法或他人会话返回 404

```bash
curl -s -o /dev/null -w "%{http_code}\n" http://127.0.0.1:8080/api/ai/agent/chat \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"message":"那它的保修期到什么时候？","conversationId":"not-exist-conversation"}'
```

预期：HTTP 状态码 `404`（业务体 code 404），且数据库无新运行记录。使用另一用户/另一租户的 token 携带 `CONV` 同样返回 `404`。

### 3.4 超长会话标识返回 400

传入长度 65 的 `conversationId`，预期返回 `400`，不产生运行记录。

### 3.5 新会话不携带旧历史

不传 `conversationId` 再问「它的保修期到什么时候？」：

- 响应返回一个新的、与 `CONV` 不同的 `conversationId`；
- 由于缺少可指代对象，模型不会凭空给出上一会话的设备结论（会说明无法确定设备或要求补充序列号）。

### 3.6 领域外短路会话归属

```bash
curl -s http://127.0.0.1:8080/api/ai/agent/chat \
  -H "Content-Type: application/json" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"message":"1+1 等于几"}'
```

预期：

- `data.status = SUCCESS`、`data.answer` 为固定拒答、`data.citations = []`；
- 响应包含新的 `data.conversationId`；
- `agent_run` 有一条 `step_count = 0` 的运行记录；
- 后续携带该 `conversationId` 提问时，该 0 步轮次不会出现在编排模型的历史消息中。

### 3.7 待确认与确认后的衔接

1. 携带 `CONV` 发起需要写操作的目标（如「用 SN-2024-001 的信息建一张 P1 工单」），得到 `NEED_CONFIRM` 与 `confirmToken`。
2. 此时直接携带 `CONV` 问「它的保修期是什么时候？」：上下文历史不包含尚未确认的建单轮次。
3. 调用 `POST /api/ai/agent/confirm` 确认执行成功后，再携带 `CONV` 问「刚才建的工单号是多少？」：本轮历史包含上一轮建单执行结果。

## 4. 前端验证

```bash
cd frontend && npm run build
cd frontend && npm run dev
```

1. 打开 Agent 抽屉切到「工作」页签，连续提问两轮；浏览器 Network 中第二条 `/api/ai/agent/chat` 请求体应携带第一条响应返回的 `conversationId`。
2. 刷新页面/关闭重开抽屉，本地恢复轮次后继续提问，请求仍携带同一 `conversationId`。
3. 点击工作页签工具栏「新会话」，本地轮次清空；下一次请求体不含旧 `conversationId`，服务端返回新的会话标识。
4. 用浏览器工具或测试把本地 `conversationId` 改成不存在的值后提问，页面展示可读错误，再次发送不再携带该失效标识。

## 5. 数据与隔离验证

- 查询 `SELECT id, user_id, conversation_id, status, step_count, LEFT(goal, 40), LEFT(answer, 40) FROM agent_run ORDER BY id DESC LIMIT 20;`，确认同一会话多轮共享同一 `conversation_id`，新会话产生新值。
- 查询 `ai_chat_session` / `ai_chat_message` 与 Qdrant `ai_memory`，确认工作模式对话未写入这些位置；对话模式也未读取 `agent_run`。
- 历史记录中 `conversation_id IS NULL` 的旧数据不参与任何会话查询；7.6 轨迹回放仍可正常读取。
