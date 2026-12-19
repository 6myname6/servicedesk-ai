# Contract: 工作模式对话接口（7.4）会话标识与上下文

**Feature**: `006-agent-conversation-memory`

**Endpoint**: `POST /api/ai/agent/chat`

**Scope**: 本文档记录相对既有 `接口文档.md` 7.4 的增量变更；实现前须先同步正式契约文档。

## Request

```json
{
  "message": "那它的保修期到什么时候？",
  "conversationId": "8f14e45f-ceea-467f-a6b9-2a1f7f3f9b21"
}
```

| 参数名 | 类型 | 是否必须 | 变更后口径 |
| --- | --- | --- | --- |
| `message` | string | 是 | 不变：用户目标，≤2000 |
| `conversationId` | string | 否 | **变更**：工作会话标识。为空（未传、null、空串或空白）时由服务端新建；非空时必须长度 ≤64 且当前租户、当前用户下存在该会话的运行记录，否则按 404 / 400 处理 |

### 校验规则

| 场景 | 结果 |
| --- | --- |
| `conversationId` 未传 / null / 空白 | 视为新会话，服务端生成 UUID（长度 36，≤64） |
| `conversationId` 长度 > 64 | `400`，不创建运行、不调用预处理与模型 |
| `conversationId` 非空但当前租户、当前用户无运行记录 | `404`，不泄露会话是否存在；不创建运行、不调用预处理与模型 |
| 校验/历史查询依赖异常 | `503`，不创建运行 |

## Response

### 成功（普通运行）

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "conversationId": "8f14e45f-ceea-467f-a6b9-2a1f7f3f9b21",
    "runId": 7002,
    "status": "SUCCESS",
    "answer": "该设备型号 AC-2000，保修已于 2026-11-19 到期，目前已过保 30 天。",
    "citations": []
  }
}
```

### 成功（领域外 0 步短路）

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "conversationId": "8f14e45f-ceea-467f-a6b9-2a1f7f3f9b21",
    "runId": 7003,
    "status": "SUCCESS",
    "answer": "抱歉，我只能协助处理与售后服务、设备报修和工单相关的问题。",
    "citations": []
  }
}
```

### 待确认（NEED_CONFIRM）

在既有字段基础上增加 `conversationId`：

```json
{
  "code": 200,
  "message": "success",
  "data": {
    "conversationId": "8f14e45f-ceea-467f-a6b9-2a1f7f3f9b21",
    "runId": 7004,
    "status": "NEED_CONFIRM",
    "citations": [],
    "pendingAction": {
      "toolName": "create_ticket",
      "arguments": {
        "customerId": 501,
        "deviceId": 9001,
        "title": "空压机异响（Agent 创建）",
        "description": "SN-2024-001 已过保，客户反馈异响。",
        "urgency": "P1"
      },
      "summary": "将为客户『九江精工机械』创建 P1 工单，设备 SN-2024-001"
    },
    "confirmToken": "cf_9f2c1a7b"
  }
}
```

### Response 字段说明

| 字段 | 类型 | 是否必须 | 说明 |
| --- | --- | --- | --- |
| `data.conversationId` | string | 必须 | **新增**：本次运行所属工作会话标识；后续继续同一会话时原样回传 |
| `data.runId` | number | 必须 | 不变 |
| `data.status` | string | 必须 | 不变：`SUCCESS/NEED_CONFIRM/FAILED` |
| `data.answer` | string | 否 | 不变 |
| `data.citations` | object[] | 否 | 不变 |
| `data.pendingAction` | object | 否 | 不变 |
| `data.confirmToken` | string | 否 | 不变 |

## Error Codes（相对既有 7.4 的新增/明确项）

| HTTP/业务码 | 触发条件 | 提示要求 |
| --- | --- | --- |
| `400` | 目标为空/超长；`conversationId` 长度 >64 | 可读中文参数错误 |
| `401` | 未登录 / token 失效 | 沿用全局 |
| `404` | 传入的 `conversationId` 不存在、跨租户或不属于当前用户 | 与资源不存在一致，不区分原因 |
| `429` | 同一用户已有进行中运行，或日配额耗尽 | 沿既有 7.4 口径 |
| `503` | 并发锁 / 配额 / 历史查询依赖不可用 | 可读「服务繁忙，请稍后重试」类提示 |

## 上下文语义（不在响应中暴露）

- 服务端自动读取同一 `conversationId` 下最近至多 `ai.agent.context-turns`（默认 5）条、总字符不超过 `ai.agent.context-max-chars`（默认 4000）的成功运行（`status=SUCCESS`、`answer` 非空、`step_count>0`），按时间正序用于预处理与模型上下文。
- 新会话、空历史或历史被裁剪为空时，行为与改造前一致。
- 7.5 确认接口与 7.6 轨迹查询接口字段与路径不变。
  - 7.5 确认执行成功后运行状态变为 `SUCCESS` 并写入执行结果回答，下一轮自动纳入上下文；
  - 待确认、取消、失败、领域外 0 步短路不进入上下文。

## Frontend Contract

- `frontend/src/api/ai.js` 的 `agentChat(payload)` 入参类型扩展为 `{ message: string, conversationId?: string }`，返回值包含 `conversationId: string`。
- `AgentWorkPane.vue` 需保存响应中的 `conversationId` 并在后续请求回传；本地存档结构 `{ conversationId, turns }`；提供「新会话」入口清空轮次与标识；携带旧标识收到 404 时清除本地标识并展示可读错误。
