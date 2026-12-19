# Data Model: 工作模式跨轮上下文记忆

**Feature**: `006-agent-conversation-memory`

**Date**: 2026-12-19

## 概述

本特性**不新增表、不新增字段**。复用既有 `agent_run` 表，将 `conversation_id` 从「仅透传」升级为工作会话标识，并新增一个复合索引支撑会话归属校验与最近轮次查询。对话模式表（`ai_chat_session` / `ai_chat_message`）与 Qdrant `ai_memory` 不参与。

## 既有表 `agent_run`（复用）

| 字段 | 类型 | 本特性用途 | 约束 / 说明 |
| --- | --- | --- | --- |
| `id` | BIGINT | 轮次先后顺序与查询排序键 | 自增主键；同一会话内按 `id DESC` 取最近轮次 |
| `tenant_id` | BIGINT | 租户隔离 | 由持久层租户拦截器自动注入查询条件，并作为新索引首列 |
| `user_id` | BIGINT | 用户隔离与会话归属 | 查询显式等值当前登录用户 ID，不信任请求方提供的其他身份 |
| `conversation_id` | VARCHAR(64) | 工作会话标识 | 新请求一律写入服务端生成 UUID（36 字符）；传入非空值长度 ≤64，否则 400；历史 NULL 记录不参与会话记忆 |
| `goal` | VARCHAR(1024) | 历史注入的用户目标 | 保留既有落库截断口径（请求上限 2000，列宽 1024）；历史读取使用已落库值 |
| `status` | VARCHAR(16) | 历史筛选条件 | 仅纳入 `SUCCESS`；`RUNNING`、`NEED_CONFIRM`、`FAILED` 不纳入 |
| `step_count` | INT | 历史筛选条件 | 仅纳入 `> 0`，排除领域外 0 步拒答 |
| `answer` | TEXT | 历史注入的最终回答 | 仅纳入非 NULL 且非空白；写操作确认成功后由 7.5 写入执行结果，下一轮可纳入 |
| `citations` | JSON | 不进入历史 | 仅通过 7.4 / 7.6 返回，不注入上下文 |
| `error_message` | VARCHAR(1024) | 不进入历史 | 失败原因不作为记忆 |
| `created_at` / `updated_at` | DATETIME | 审计展示 | 不作为查询排序键，排序使用 `id` |

### 历史数据兼容

- 既有 `conversation_id` 为 NULL 或旧透传值的记录保持可查询、可审计（7.6 轨迹回放不受影响）。
- 不对历史数据回填会话 ID；新会话从第一次成功创建的运行开始形成上下文。
- 旧请求传入但没有实际会话语义的 `conversation_id`（如 `c-1001`）：只要当前用户存在该 `conversation_id` 的运行记录，即视为有效会话；否则按 404 处理。

## 新增索引（V19）

| 项 | 值 |
| --- | --- |
| 脚本 | `backend/sql/V19__agent_run_conversation_index.sql` |
| 表 | `agent_run` |
| 索引名 | `idx_tenant_user_conversation` |
| 列顺序 | `(tenant_id, user_id, conversation_id, id)` |
| 类型 | 普通索引（非唯一） |
| 幂等 | 沿用 `V15__tenant.sql` 的存在性判断 + 动态 DDL 过程写法，可重复执行 |

设计依据：

- 会话存在性校验：`WHERE tenant_id = ? AND user_id = ? AND conversation_id = ? LIMIT 1`，可命中索引前缀。
- 最近轮次查询：`WHERE tenant_id = ? AND user_id = ? AND conversation_id = ? AND status = 'SUCCESS' AND step_count > 0 AND answer IS NOT NULL AND answer <> '' ORDER BY id DESC LIMIT ?`，前 3 列等值后沿索引第 4 列逆序扫描，避免全表扫描与额外 filesort。
- 索引为普通索引，不利用唯一约束做业务约束；一个会话允许多条运行记录。

## 查询定义（`AgentRunRecorder`）

### 会话存在性

```text
existsConversation(userId, conversationId) -> boolean
条件：user_id = userId 且 conversation_id = conversationId（tenant_id 由拦截器注入）
判定：存在任意一条记录即为 true（含 RUNNING / NEED_CONFIRM / FAILED / 0 步短路）
```

### 最近成功轮次

```text
listRecentCompletedRuns(userId, conversationId, limit) -> List<AgentRun>
条件：user_id = userId
      AND conversation_id = conversationId
      AND status = 'SUCCESS'
      AND step_count > 0
      AND answer IS NOT NULL
      AND answer <> ''
排序：id DESC
限制：LIMIT = limit（调用方按配置归一后传入，正整数）
权限：tenant_id 由租户拦截器注入；跨租户不可见
异常：不吞异常，由编排器转换为 503
```

## 派生模型：上下文窗口

### `HistoryTurn`（`AgentRunner` 内公开 record）

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `goal` | String | 该轮写入 `agent_run.goal` 的原始目标，已非空白 |
| `answer` | String | 该轮写入 `agent_run.answer` 的最终回答，已非空白 |

### 预算与裁剪规则

输入配置：

| 配置键 | 默认值 | 缺省/非法处理 |
| --- | --- | --- |
| `ai.agent.context-turns` | 5 | `<= 0` 使用 5 |
| `ai.agent.context-max-chars` | 4000 | `<= 0` 使用 4000 |

裁剪算法：

1. 按 `id DESC` 查询最多 `context-turns` 条成功运行。
2. 从最新一条开始向更旧方向遍历，以 `goal.length() + answer.length()` 计入字符预算：
   - 累计不超过 `context-max-chars`：保留该轮；
   - 超过且已保留至少一轮：停止遍历（当前及更旧轮次丢弃）；
   - 超过且尚未保留任何轮次（最新单轮本身超限）：按预算截断该轮文本（优先保留目标，剩余预算保留回答前缀，按字符边界避免截断代理对），然后停止。
3. 将保留轮次反转为时间正序。
4. 输出两种形态：
   - 给预处理：`List<String>`，每轮 `用户：{goal}\n助手：{answer}`；
   - 给编排器：`List<HistoryTurn>`，按正序生成 `USER(goal)` / `ASSISTANT(answer)` 消息对。

## 状态流转与记忆可见性

| 运行状态 | 是否进入历史 | 说明 |
| --- | --- | --- |
| `RUNNING` | 否 | 尚未收敛；并发闸门保证同一用户同时仅一条进行中运行 |
| `NEED_CONFIRM` | 否 | 写操作未执行，`answer` 为空 |
| `SUCCESS`（`step_count > 0` 且回答非空） | 是 | 正常运行终态；写操作确认成功后也进入此状态 |
| `SUCCESS`（`step_count = 0`，领域外短路） | 否 | 固定拒答不携带业务事实；仍写入 `conversation_id` 用于保持会话连续 |
| `FAILED`（含取消、执行失败、超时） | 否 | 错误/取消文本不作为记忆 |

```text
NEED_CONFIRM --(确认成功)--> SUCCESS  → 下一轮起进入历史
NEED_CONFIRM --(取消)------> FAILED   → 不进入历史
RUNNING      --(成功)------> SUCCESS  → step_count>0 且 answer 非空则进入历史
RUNNING      --(失败)------> FAILED   → 不进入历史
领域外预处理短路 -----------> SUCCESS(step_count=0, answer=固定拒答) → 不进入历史
```

## 前端本地数据结构变更（`AgentWorkPane`）

本地存储键保持 `sd_agent_work_last_{userId}`，结构由：

```json
{ "turns": [ ... ] }
```

扩展为：

```json
{
  "conversationId": "8f14e45f-ceea-467f-a6b9-2a1f7f3f9b21",
  "turns": [ ... ]
}
```

兼容规则：

- 旧版单条运行对象（顶层含 `runId`）与旧版 `{ "turns": [...] }` 均可恢复；缺少 `conversationId` 时按空处理。
- 仅持久化已拿到 `runId` 的轮次，保持最多 30 轮；`conversationId` 随每次响应更新并立即落盘。
- 点击「新会话」清空 `turns` 与 `conversationId` 并移除本地存档。
- 携带 `conversationId` 的请求收到 404 时清空本地 `conversationId`，其余轮次保留展示。
