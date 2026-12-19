# Research: 工作模式跨轮上下文记忆

**Feature**: `006-agent-conversation-memory`

**Date**: 2026-12-19

**Status**: Complete（无未决澄清项）

## 研究结论总览

| 决策点 | 结论 | 主要备选 |
| --- | --- | --- |
| 轮次存储 | 复用 `agent_run`，按 `conversation_id` 聚合 | 新建会话/消息表、复用对话模式表、Redis 短期会话 |
| 历史内容 | 仅最近成功运行的「原始目标 + 最终回答」文本对 | 回放历史工具调用与步骤、模型摘要压缩 |
| 纳入条件 | `SUCCESS` + 回答非空 + `step_count > 0` | 包含全部终态、包含 `NEED_CONFIRM` |
| 预算控制 | 轮数（5）+ 总字符（4000）双上限，配置化 | 仅 token 计数、仅轮数、不裁剪 |
| 会话标识 | 服务端 UUID；非空校验归属，统一 404 | 前端生成 UUID、自动 upsert 新会话 |
| 预处理历史 | 与编排共用同一份裁剪后历史文本 | 只给编排器、预处理单独查询 |
| 查询失败 | 返回 503，不创建运行 | 静默按无历史继续 |
| 索引 | 新增 `(tenant_id, user_id, conversation_id, id)` | 复用既有 `idx_tenant_user_created` |

## 详细决策

### 1. 轮次存储：复用 `agent_run`

- **Decision**: 不新增表；`agent_run.conversation_id` 成为真实会话标识；按 `tenant_id + user_id + conversation_id` 聚合轮次。
- **Rationale**: `agent_run` 已经持久化每次运行的租户、用户、会话 ID、原始目标、终态、步数、最终回答与引用，是工作模式的权威审计记录。直接查询即可构成轮次账本，避免双写与数据不一致；写操作确认后 7.5 会更新同一行的状态与回答，天然衔接下一轮上下文。项目宪章要求拆分仅在复用需要时发生，当前无需独立会话实体。
- **Alternatives considered**:
  - 新建 `agent_session` / `agent_message` 表：结构清晰并可扩展会话列表，但需要与 `agent_run` 双写、引入一致性维护成本，当前需求只需要上下文读取，过度建模。
  - 复用 `ai_chat_session` / `ai_chat_message`：破坏开发文档 7.19 与接口文档的状态隔离口径，工作模式运行会混入对话历史会话列表。
  - Redis 短期会话：TTL 与重启会丢失上下文，且无法直接反映确认后终态，工作模式定位是可审计回放，MySQL 更符合定位。

### 2. 注入内容：只注入目标与最终回答文本对

- **Decision**: 历史转换为 `USER(目标)` / `ASSISTANT(最终回答)` 纯文本对，按时间正序置于当前 `USER` 之前；不回放 `toolCalls`、`tool` 消息与 `agent_step` 明细。
- **Rationale**: 历史工具调用 ID 与当前轮工具协议配对无意义，回放会要求模型重新生成对应 tool 消息上下文，增加协议复杂度；旧工具结果包含过时业务数据，容易让模型跳过本轮工具查询。最终回答已包含上一轮结论，足以支撑指代与延续目标。
- **Alternatives considered**:
  - 回放完整 ReAct 轨迹：token 成本高，且旧观察结果会干扰本轮工具调用决策。
  - 模型摘要压缩：额外模型调用增加延迟与费用，当前 5 轮 / 4000 字预算已足够，留作后续演进。

### 3. 纳入范围：仅 `SUCCESS` + 回答非空 + 步数大于 0

- **Decision**: 查询过滤 `status='SUCCESS'`、`answer` 非空、`step_count > 0`。
- **Rationale**:
  - `NEED_CONFIRM` 的回答为空，写操作尚未执行，不能当作事实记忆；
  - `FAILED` 的回答是失败/取消原因，不是用户目标的有效业务结论；
  - 0 步领域外短路是固定拒答，不携带业务事实，注入只会增加噪声；
  - 确认成功后运行转为 `SUCCESS` 且写入执行结果摘要，下一轮自动进入历史，符合「确认后才算事实」。
- **Alternatives considered**:
  - 纳入所有终态：会把错误文本与拒答当成上下文，诱导模型复述错误或把拒答当知识。
  - 纳入 `NEED_CONFIRM` 并加提示：运行记录未保存影响说明摘要（summary 在确认令牌中），需要额外存储或拼接，超出当前范围。

### 4. 预算控制：轮数 + 总字符双上限

- **Decision**: 默认 `context-turns=5`、`context-max-chars=4000`，配置在 `ai.agent` 下；从最新轮次向前累计，超限丢弃最旧；最新单轮本身超限时截断该轮文本。
- **Rationale**: 历史在每次 LLM 工具循环调用中都会重复发送，不能无限增长；按字符近似估算 token，不引入额外分词依赖，且与现有 `max-tokens=12000` 硬闸门形成双保险。先按轮数限制查询量，再按字符精确裁剪，避免数据库读取大文本后浪费内存。
- **Alternatives considered**:
  - 仅按轮数：单轮目标上限 2000、回答最长数百字，5 轮仍可能超过 4000 字预算。
  - 按 token 精确计数：需要额外 tokenizer 或调用，复杂且供应商口径不同；`max-tokens` 已兜底。

### 5. 会话标识生命周期：服务端生成 + 归属校验

- **Decision**: 请求 `conversationId` 为空（null/空白）由服务端生成 UUID；非空则校验当前租户、当前用户存在该会话的运行记录，失败统一 404；长度超过 64 返回 400；校验在预处理、模型、工具与创建运行之前完成。
- **Rationale**: 与对话模式 7.7 的口径对齐（为空新建、不存在/非本人 404），防止探测他人会话；服务端生成为前端减负并保证格式统一；不新增会话表时，用「存在任意一条该会话的运行记录」判定会话存在性，短路运行也写入该标识，因此首次领域外问题同样建立会话。
- **Alternatives considered**:
  - 自动 upsert 传入 ID：拼写错误或他人 ID 会静默产生新会话或串入他人命名空间，不可取。
  - 仅前端生成 UUID 不校验：无法防止用户传入他人会话 ID 或非法值。
  - 复用对话模式 `ai_chat_session` 判存在性：破坏隔离。

### 6. 预处理共享同一份历史

- **Decision**: 编排器把裁剪后的历史文本以 `List<String>` 传给 `QueryPreprocessor.preprocess(goal, historyTexts)`，编排器同时以结构化历史传给 `AgentRunner`。
- **Rationale**: 工作模式复用 005 的预处理组件，其接口已支持历史段且提示词已声明历史只作数据；带历史的书面化改写才能把「那它的保修期呢」改写为独立可理解的目标。若只给编排器，预处理可能因缺少指代对象而误判领域外或改写失败。预处理 fail-open 时仍携带历史进入编排，保证上下文不丢。
- **Alternatives considered**:
  - 预处理不带历史：指代性追问改写质量下降，甚至被门控误判为领域外。
  - 预处理内部自行查库：预处理组件定位是无 Mapper 依赖的共用组件，违反分层并增加耦合。

### 7. 查询异常策略：503 fail-fast

- **Decision**: 会话归属校验或历史查询抛出异常时转换为 `BusinessException(503, "服务繁忙，请稍后重试")`，不创建运行。
- **Rationale**: 非空 `conversationId` 的归属校验是安全边界，不能因 DB 异常绕过；即使按无历史继续，后续 `createRun` 也使用同一数据库大概率失败，且会产生缺乏归属校验的运行；按 503 返回与项目其他依赖不可用口径一致。
- **Alternatives considered**:
  - 静默按无历史继续：可能把未校验的会话 ID 写入运行记录，语义不干净，也不利于排查依赖故障。

### 8. 索引设计

- **Decision**: 新增 `idx_tenant_user_conversation(tenant_id, user_id, conversation_id, id)`。
- **Rationale**: 两个核心查询都以 `tenant_id + user_id + conversation_id` 等值过滤：存在性校验可走覆盖索引快速返回任意一条；最近 N 条查询前 3 列等值后按 `id DESC` 有序扫描 + `LIMIT`，避免 filesort。既有 `idx_tenant_user_created(tenant_id, user_id, created_at)` 不含 `conversation_id`，无法有效缩小范围。
- **Alternatives considered**:
  - 仅对 `conversation_id` 建单列索引：选择性尚可，但把 `user_id` 过滤留给回表，且无法兼顾租户边界与前缀匹配。
  - 新建冗余会话表维护最近轮次：增加双写一致性负担。

### 9. 不与对话模式共享任何存储

- **Decision**: 工作模式不读写 `ai_chat_session` / `ai_chat_message`、Redis `ai:rag:conv:*`、Qdrant `ai_memory`；对话模式也不读取 `agent_run`。
- **Rationale**: 开发文档 7.19 与接口文档 005 明确要求两模式状态物理隔离：对话的会话与长期记忆不进入工作模式上下文，工作模式的运行轨迹不写入对话历史与长期记忆。两套数据模型、生命周期与确认语义不同，物理隔离最简单可靠。
- **Alternatives considered**:
  - 共用会话表 + 类型字段：需要修改既有表与所有查询口径，且违背隔离约定。

### 10. 前端会话标识承接

- **Decision**: 工作页签本地存档扩展为 `{ conversationId, turns }`；后端返回的 `conversationId` 原样回传；新增「新会话」入口重置；携带旧 ID 收到 404 时清除本地 ID。
- **Rationale**: 后端上下文能力依赖前端稳定回传同一 ID；刷新/重开抽屉需要恢复 ID 才能延续上下文；404 清理可避免持续携带失效会话。
- **Alternatives considered**:
  - 仅在内存保存 ID：刷新或关闭抽屉后上下文断裂，与「不每问一个问题就新建对话」的体验目标冲突。
  - 404 自动重试新会话：用户会无感知丢失上下文，且可能重复执行写操作意图；应提示并由用户重新发送。
