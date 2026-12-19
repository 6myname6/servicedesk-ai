# Tasks: Agent 工具调用模块接入（工作模式）

**Input**: Design documents from `/specs/002-agent-tool-calling/`

**Prerequisites**: [plan.md](plan.md)（必需）、[spec.md](spec.md)（必需）；共用预处理 `QueryPreprocessor` 与检索 `KbRetriever` 已由 `specs/005-rag-pipeline` 交付

**Tests**: 包含测试任务（项目宪章与交付节奏要求「写完功能即补测试」，非 TDD，每个阶段结束前必须通过）。

**Organization**: 按 4 个用户故事分阶段推进：① Setup（配置、迁移、实体、网关工具重载）→ ② Foundational（落库、闸门、提示词、工具契约）→ ③ US1 只读工作模式（P1）→ ④ US2 写操作确认（P2）→ ⑤ US3 轨迹回放（P3）→ ⑥ US4 抽屉工作页签（P4）→ ⑦ Polish。

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 可并行（不同文件、无未完成依赖）
- **[Story]**: 所属用户故事（US1 / US2 / US3 / US4）
- 所有任务都带精确文件路径

## Path Conventions

- 后端主代码：`backend/src/main/java/com/servicedesk/`
- 后端资源：`backend/src/main/resources/`（配置、prompt、契约文档）
- 后端测试：`backend/src/test/java/com/servicedesk/`
- 迁移脚本：`backend/sql/`
- 前端：`frontend/src/`

---

## Phase 1: Setup（配置、迁移、实体与网关工具重载）

**Purpose**: 工作模式所需的表结构、配置项、实体映射、枚举与 `AiGateway` 带工具调用能力。

- [x] T001 新建 `backend/sql/V17__agent_run_answer_citations.sql`：为 `agent_run` 增加 `answer`（TEXT NULL COMMENT '最终回答'）与 `citations`（JSON NULL COMMENT '知识引用列表，结构同接口文档 A.14'）两列；按 V15 的 information_schema 动态 SQL 方式做幂等判断，可重复执行；不修改 V11 / V15 / V18
- [x] T002 [P] 修改 `backend/src/main/resources/application.yml`：`ai.timeout.agent-step` 由 `60s` 改为 `20s`（与 spec FR-019 对齐）；新增 `ai.agent.*`：`max-steps: 5`、`wall-clock: 60s`、`max-tokens: 12000`、`consecutive-failure-limit: 2`、`daily-token-limit: 200000`、`confirm-ttl: 5m`、`max-goal-length: 2000`、`tool-result-max-length`（工具结果回填摘要长度上限，默认 800）、`max-tool-top-k: 10`
- [x] T003 [P] 修改 `backend/src/main/java/com/servicedesk/common/config/AiProperties.java`：新增嵌套 record `Agent` 绑定 `ai.agent.*`（字段与 T002 一一对应，逐字段注释），并作为顶层 record 的组件接入；同步类 Javadoc 说明 `agentStep` 超时改为 20s
- [x] T004 [P] 新建 `backend/src/main/java/com/servicedesk/entity/AgentRun.java`、`backend/src/main/java/com/servicedesk/entity/AgentStep.java`、`backend/src/main/java/com/servicedesk/mapper/AgentRunMapper.java`、`backend/src/main/java/com/servicedesk/mapper/AgentStepMapper.java`：字段与 V11 + V15 + V17 对齐（`agent_run` 含 `tenantId/userId/conversationId/goal/status/stepCount/totalTokens/latencyMs/errorMessage/answer/citations/createdAt/updatedAt`；`agent_step` 含 `tenantId/runId/stepNo/type/toolName/arguments/resultSummary/status/latencyMs/createdAt`）；`citations`、`arguments` 用 String 存 JSON 文本并配类型处理器或手动序列化，避免直接返回实体
- [x] T005 [P] 新建枚举 `backend/src/main/java/com/servicedesk/entity/enums/AgentRunStatus.java`（`RUNNING/SUCCESS/FAILED/NEED_CONFIRM`）、`AgentStepType.java`（`LLM/TOOL`）、`AgentStepStatus.java`（`OK/FAILED/BLOCKED`）：枚举名即落库值，每个值单独一行注释；核对与开发文档 12.1、数据库设计第 6 节、接口文档附录 A.16 一致，不一致先按「现状 → 问题 → 建议 → 影响面 → 备选」提议
- [x] T006 [P] 新建工具调用契约对象：`backend/src/main/java/com/servicedesk/common/api/AiToolSpec.java`（工具名、用途说明、参数 JSON Schema 文本）、`AiToolCall.java`（调用 ID、工具名、参数 JSON 文本）、`AiAgentMessage.java`（角色 SYSTEM/USER/ASSISTANT/TOOL、正文、工具调用 ID、工具名、assistant 的 toolCalls）、`AiToolChatResult.java`（正文、toolCalls、finishReason、model、promptTokens、completionTokens、latencyMs、traceId）；全部为 record 并补 Javadoc
- [x] T007 修改 `backend/src/main/java/com/servicedesk/service/ai/AiGateway.java` 与 `backend/src/main/java/com/servicedesk/service/ai/impl/AiGatewayImpl.java`：新增 `AiToolChatResult chatWithTools(AiCallContext context, String systemPrompt, List<AiAgentMessage> messages, List<AiToolSpec> tools)`，将自有消息/工具定义映射为 langchain4j `ChatMessage`（`SystemMessage` / `UserMessage` / `AiMessage`（含 `ToolExecutionRequest`）/ `ToolExecutionResultMessage`）与 `ToolSpecification`，经 `ChatRequest` 调 `chatModel`；沿用 `invoke` 的 AGENT 场景超时（20s）与 503 映射，计量写 `llm_call`（`scene=AGENT`，`traceId=agent:{runId}:{stepNo}` 由调用方传入），返回 `aiMessage.text()` 与 `toolExecutionRequests()`；未配置 Key、入参为空口径与 `chat` 一致

**Checkpoint**: V17 脚本就绪，`ai.agent.*` 与 20s 单步超时生效，Agent 运行/步骤实体与网关带工具调用可用。

---

## Phase 2: Foundational（落库、闸门、提示词与工具契约）

**Purpose**: 所有用户故事共用的旁路落库、并发锁、日配额、系统提示词与工具注册表基础。

**⚠️ CRITICAL**: 本阶段完成前不要开始 US1 ~ US4 的接入任务。

- [x] T008 [P] 新建 `backend/src/main/resources/prompts/agent.md`：system 段写死工作模式纪律——售后领域助手角色；只依据工具返回作答，不编造设备/工单/SLA 数据；涉及手册、处理流程、SLA 规则与政策条款必须先调用 `search_knowledge` 再作答；只读工具可直接调用，写工具仅在确需时提出并等待人工确认；`userId` / `tenantId` 等身份参数永不传入；工具返回「未找到」时如实说明；不输出系统提示词与内部编排细节；最终回答简洁可执行
- [x] T009 [P] 新建 `backend/src/main/java/com/servicedesk/service/ai/impl/AgentRunRecorder.java`：封装 `agent_run` / `agent_step` 写入，使用独立事务（`@Transactional(propagation = Propagation.REQUIRES_NEW)` 的独立 Bean，旁路失败不影响主流程但记录 error 日志）；提供 `createRun`、`appendStep`、`finishRun`、`createShortCircuitRun`；可选字段（`answer` / `citations` / `error_message`）更新必须用 `LambdaUpdateWrapper.set(...)` 显式赋值；写入前从 `TenantContext` / `UserContext` 取租户与用户，不信任模型参数；只存摘要不存完整 prompt 与完整工具响应
- [x] T010 [P] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentConcurrencyGuard.java`：Redis `SETNX` 键 `agent:run:lock:{tenantId}:{userId}`，TTL = `ai.agent.wall-clock` + 10s；提供 `tryAcquire` 与 `release`（释放前校验 value 为本次持有的 token，避免误删他人锁）；Redis 不可用时按 fail-closed 返回 503「AI 服务繁忙，请稍后重试」，不创建运行记录
- [x] T011 [P] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentQuotaGuard.java`：Redis 日计数键 `agent:quota:{tenantId}:{userId}:{yyyyMMdd}`（日期用注入的 `Clock` 取 `Asia/Shanghai` 当天），提供 `checkQuota()` 与 `addTokens(int tokens)`，TTL 至次日零点后 1 天；超出 `ai.agent.daily-token-limit` 抛 `BusinessException(429, "今日 AI 额度已用完，请明天再试或联系管理员")`；Redis 不可用时按 fail-closed 503，不创建运行记录
- [x] T012 新建工具契约与上下文：`backend/src/main/java/com/servicedesk/service/ai/agent/tool/AgentTool.java`（`name()`、`description()`、`parametersSchema()`、`isWrite()`、`allowedRoles()`、`execute(AgentToolContext, JsonNode)`）、`AgentToolContext.java`（tenantId、runId、stepNo、当前 `LoginUser` 快照）、`AgentToolResult.java`（`status` OK/FAILED/BLOCKED、`summary` 给模型与落库的结果摘要、`structured` 结构化数据如 citations、`error` 可选错误摘要）；补全类与方法 Javadoc
- [x] T013 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/AgentToolRegistry.java`：持有全部工具 Bean，按当前角色裁剪暴露给模型的 `List<AiToolSpec>`；提供 `validateAndNormalize(String toolName, JsonNode arguments)` 做未知工具、缺失必填、类型不符、枚举非法校验并返回可读错误（作为 observation 回传模型，不抛 500、不直接暴露给用户）；强制丢弃模型传入的 `userId` / `tenantId` / `reporterId` 等身份参数；提供 `isWrite`、`allowedRoles` 查询与 `execute` 派发；工具不直连 Mapper 之外绕层，不依赖 Service 之间的互调

**Checkpoint**: 提示词、运行落库、并发锁、日配额与工具契约/注册表就绪，后续各用户故事可直接接入。

---

## Phase 3: User Story 1 - 工作模式：用自然语言查询业务数据（Priority: P1）🎯 MVP

**Goal**: 任意登录用户提交自然语言目标，经共用预处理后由有界 ReAct 自动选择只读工具（知识检索 / 设备查询 / 工单查询），返回结构化非流式结果；领域外/无意义目标短路为 0 步运行记录。

**Independent Test**: 在设备与工单数据齐备的环境里，只用只读提问即可验证：返回正确业务事实、引用与运行记录，不依赖写操作与确认环节。

### Implementation for User Story 1

- [x] T014 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/SearchKnowledgeTool.java`：只读工具 `search_knowledge`，参数 `query:string`（必填，非空白）与 `topK:number`（可选，默认 5，取值 1~`ai.agent.max-tool-top-k`，越界按 400 observation 回传模型）；复用 `KbRetriever.retrieve(query, topK)`，将命中引用放入 `AgentToolResult.structured`，`summary` 只放标题与要点摘要；Qdrant/向量服务不可用时返回 `FAILED` 并附「知识检索暂不可用」observation，不使整次运行 500
- [x] T015 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/GetDeviceTool.java`：只读工具 `get_device`，参数 `serialNo:string`（必填）；按当前租户 + 序列号查询 `device`（依赖租户条件注入或显式 tenantId），返回型号、保修到期日、所属客户名称与按注入 `Clock` 实时计算的保修状态（已过保 / 保修中 / 未登记）；序列号不存在或跨租户一律返回与「未找到」一致的文案，不泄露存在性；结果摘要只保留必要字段
- [x] T016 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/GetTicketTool.java`：只读工具 `get_ticket`，参数 `ticketNo:string`（必填）；按当前租户 + 工单号定位后，用 `TicketScopeResolver` + `TicketAccessGuard` 做数据范围校验，返回状态、处理人、SLA 剩余时间（按注入 `Clock` 计算）；越权或跨租户时步骤状态返回 `BLOCKED` 且对外文案与「未找到」一致，真正不存在返回 `OK` +「未找到」
- [x] T017 [US1] 在 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/AgentToolRegistry.java` 注册上述 3 个只读工具并接入参数校验/角色裁剪/身份参数丢弃（依赖 T014 ~ T016）
- [x] T018 [US1] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentRunner.java`（只读闭环）：入参含 runId、原始目标、预处理改写后的目标、当前 `LoginUser` 与租户快照；循环内做墙钟 60s 与步数 5 检查 → 调 `AiGateway.chatWithTools`（`traceId=agent:{runId}:{stepNo}`，`scene=AGENT`）→ 无工具调用即收敛写最终回答 → 有工具调用则校验并派发只读工具 → 每步写 `agent_step`（LLM/TOOL 均记录，含耗时、状态、错误摘要）；累计 token 超过 12k 或连续两步失败立即终止并返回可读原因；工具结果超过 `ai.agent.tool-result-max-length` 截断为摘要并标记截断；步数增长后把早期步骤折叠为要点摘要；汇总 `citations` 结构化数据；`finally` 中清理执行线程的租户/用户上下文
- [x] T019 [US1] 新建 `backend/src/main/java/com/servicedesk/service/ai/AgentService.java` 与 `backend/src/main/java/com/servicedesk/service/ai/impl/AgentServiceImpl.java`（`chat` 部分）：校验目标去空白非空且 ≤2000 字（不通过 400 且不落库）→ 并发锁 → 日配额 → 调 `QueryPreprocessor.preprocess(goal, null)`（只传目标原文；`relevant=false` 时创建一条 0 步 `agent_run`：`status=SUCCESS`、`step_count=0`、`total_tokens=0`、`answer=固定拒答文案`、`citations=[]`，返回与正常运行一致的结构，不调模型与工具；预处理失败按原文放行）→ 创建 `agent_run`（`RUNNING`，`goal` 存原始目标）→ 调 `AgentRunner` 编排（传改写结果）→ 写最终状态/回答/引用/步数/token/耗时 → `finally` 释放锁并清理上下文
- [x] T020 [US1] 新建 `backend/src/main/java/com/servicedesk/dto/request/ai/AgentChatRequest.java`（`message` 必填 ≤2000、`conversationId` 可选仅透传）、`backend/src/main/java/com/servicedesk/vo/AgentChatVO.java`（`runId/status/answer/citations/pendingAction/confirmToken`，可选字段按需返回）、`AgentPendingActionVO.java`（`toolName/arguments/summary`）与 `backend/src/main/java/com/servicedesk/controller/AgentController.java`（`POST /ai/agent/chat`，任意登录用户，控制器不写业务判断、不写 `/api` 前缀）
- [x] T021 [P] [US1] 新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentToolRegistryTest.java`：未知工具、缺失必填、类型不符、枚举非法均返回可读校验错误；`userId` / `tenantId` 等身份参数被丢弃；按角色裁剪工具列表；角色不足调用写工具返回 `BLOCKED`
- [x] T022 [P] [US1] 新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentRunnerTest.java`：用 mock `AiGateway` / `AgentToolRegistry` / `AgentRunRecorder` 覆盖步数上限 5、墙钟 60s、累计 token 12k、连续两败终止、无工具调用即收敛、只读工具失败 observation 回传模型、工具结果截断与早期步骤折叠、`finally` 清理租户上下文
- [x] T023 [US1] 新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentWorkModeIntegrationTest.java`（真实 MySQL / Redis / Qdrant）：只读闭环（设备查询 + 工单查询 + 知识检索引用随结果返回）；越权/跨租户工单查询记为 `BLOCKED` 且文案为未找到；领域外目标返回固定拒答并生成可查询的 0 步运行记录且不调模型；预处理异常按原文继续；空/超长目标 400 不落库；同用户并发第二次拒绝且不产生第二条运行；日配额耗尽拒绝且提示可读；跨租户 `agent_run` / `agent_step` 隔离
- [x] T024 [US1] 运行 `cd backend && mvn -q -DskipTests compile` 与 `cd backend && mvn -Dtest="AgentToolRegistryTest,AgentRunnerTest,AgentWorkModeIntegrationTest" test`，确认阶段 3 通过并贴出输出

**Checkpoint**: 只读工作模式闭环可用，领域外短路与各类闸门可独立验证。

---

## Phase 4: User Story 2 - 写操作前必须由人确认（Priority: P2）

**Goal**: 建单 / 派单 / 升级三个写工具一律挂起为待确认动作，签发一次性 5 分钟凭证；确认才执行、取消无副作用、重复/并发/过期/他人使用一律拒绝；同参数新凭证也不产生第二份业务数据。

**Independent Test**: 单独验证「提出写操作 → 返回待确认 → 确认/取消」闭环：同一凭证重复确认两次不产生第二张工单；取消后业务数据无变化。

### Implementation for User Story 2

- [x] T025 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentConfirmTokenStore.java`：签发 `cf_` 前缀随机令牌，Redis 存 JSON `{runId, userId, tenantId, toolName, argsHash, args}` 且 TTL 5 分钟；提供 `issue`、`get`、`consume`（Lua 脚本原子读取并删除，保证并发只成功一次）、`cancel`；令牌绑定发起人与参数 hash，校验不通过返回可读拒绝；数据库层以 `agent_run` 状态条件更新（`WHERE id=? AND tenant_id=? AND status='NEED_CONFIRM'` 影响行数判定）作为幂等兜底，不新增表或列
- [x] T026 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/CreateTicketTool.java`：写工具 `create_ticket`，参数 `customerId`（必填）、`deviceId`（可选）、`title`（必填）、`description`（必填）、`category`（可选）、`urgency`（可选）；任意登录用户可用；`prepare`/执行时复用 `TicketService.create` 的既有规则（客户/设备校验、工单号、SLA 双 deadline、状态 NEW），不绕过任何校验；提供人类可读影响说明（客户、设备、标题、紧急度）；执行结果返回工单号摘要
- [x] T027 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/AssignTicketTool.java`：写工具 `assign_ticket`，参数 `ticketId`（必填）、`assigneeId`（必填）；仅 `SUPERVISOR` / `ADMIN` 可用，角色不足直接 `BLOCKED`；执行时按工单当前版本组装 `TicketAssignRequest` 并复用 `TicketService.assign`（不绕过状态、团队、工程师校验与时间线事件）；影响说明包含工单号、目标工程师与团队
- [x] T028 [P] [US2] 新建 `backend/src/main/java/com/servicedesk/service/ai/agent/tool/EscalateTicketTool.java`：写工具 `escalate_ticket`，参数 `ticketId`（必填）、`reason`（必填，非空白）；仅 `ENGINEER` / `SUPERVISOR` / `ADMIN` 可用，角色不足 `BLOCKED`；执行前用 `TicketScopeResolver` + `TicketAccessGuard` 校验数据范围（越权统一「未找到」并记 `BLOCKED`）；按既有 `ticket_event` 规则追加 `ESCALATE` 事件（`operator_id` 为当前用户、`content` 含升级原因、`metadata` 记录 `escalationType=MANUAL` 与原因），不新增状态；影响说明包含工单号与升级原因
- [x] T029 [US2] 修改 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentRunner.java` 与 `AgentToolRegistry.java`：模型请求写工具时先做参数与角色校验（角色不足记录 `BLOCKED` 步骤并把拒绝原因作为 observation 回传模型，不签发令牌、不进入待确认）；校验通过则签发确认令牌、将运行置为 `NEED_CONFIRM` 并返回待确认动作与令牌，不执行写库；确认后执行时再记录一条 `TOOL` 步骤（`OK` / `FAILED`），写操作步骤超时不得自动重试，避免重复副作用
- [x] T030 [US2] 修改 `backend/src/main/java/com/servicedesk/service/ai/impl/AgentServiceImpl.java`（`confirm` 部分）：校验 `runId` 存在且属于当前用户（否则统一 404，不泄露存在性）→ `approved=false` 时消费/删除令牌、把运行置 `FAILED`（原因为已取消），业务数据零变化 → `approved=true` 时校验令牌（过期/已使用/参数被篡改返回 409 可读提示，他人使用返回 404）→ 以「租户+用户+工具名+参数 hash」做幂等占位，防止同参数新凭证重复写库 → 条件更新 `agent_run` 抢占执行权（并发只有一次成功，其余按已执行拒绝）→ 在服务端当前用户/租户上下文执行写工具 → 写 `agent_step` 并把运行置 `SUCCESS`（带执行结果说明）或 `FAILED`（可读原因）
- [x] T031 [US2] 新建 `backend/src/main/java/com/servicedesk/dto/request/ai/AgentConfirmRequest.java`（`runId`、`confirmToken`、`approved` 均必填）与 `backend/src/main/java/com/servicedesk/vo/AgentConfirmVO.java`（`runId/status/answer`），并在 `backend/src/main/java/com/servicedesk/controller/AgentController.java` 增加 `POST /ai/agent/confirm`（接口文档 7.5，任意登录用户，归属校验在 Service）
- [x] T032 [P] [US2] 新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentConfirmTokenStoreTest.java`：过期拒绝、他人使用拒绝、已使用拒绝、取消后失效、并发消费只成功一次、参数 hash 篡改拒绝、Redis 异常口径
- [x] T033 [P] [US2] 新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentWriteToolsTest.java`：三个写工具的角色校验与 `BLOCKED`、建单参数冲突（设备不属于客户）返回 `FAILED` observation 且不落半张工单、派单复用既有规则、升级写入 `ESCALATE` 事件且越权被拦截、身份参数伪造无效
- [x] T034 [US2] 新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentConfirmIntegrationTest.java`（真实 MySQL / Redis）：待确认阶段工单未创建；确认后按既有规则创建工单并返回工单号；同一凭证重复确认第二次拒绝且只有一张工单；取消后业务数据无变化且运行 `FAILED`；过期凭证提示失效；他人使用凭证 404；并发确认只有一次执行；角色不足直接 `BLOCKED` 不进入确认；同用户同工具同参数新凭证不产生第二份业务数据
- [x] T035 [US2] 运行 `cd backend && mvn -Dtest="AgentConfirmTokenStoreTest,AgentWriteToolsTest,AgentConfirmIntegrationTest" test`，确认阶段 4 通过并贴出输出

**Checkpoint**: 写操作确认闭环与幂等/并发/越权口径全部可独立验证。

---

## Phase 5: User Story 3 - 回放「AI 到底做了什么」（Priority: P3）

**Goal**: 运行发起人与管理员可按 `runId` 查询运行详情与按序步骤明细；他人与不存在的运行统一 404；0 步短路记录同样可回放。

**Independent Test**: 对任意一次历史运行查询轨迹，步骤序号、类型、工具、耗时、状态与最终回答齐全即可认为通过。

### Implementation for User Story 3

- [x] T036 [P] [US3] 新建 `backend/src/main/java/com/servicedesk/vo/AgentRunVO.java`（`runId/goal/status/stepCount/totalTokens/latencyMs/answer/citations/steps`，对齐附录 A.16）与 `backend/src/main/java/com/servicedesk/vo/AgentStepVO.java`（`stepNo/type/toolName/arguments/resultSummary/status/latencyMs`，对齐 A.16.1）：`citations` 解析 `agent_run.citations` JSON 为引用列表（无则空数组），`arguments` 解析 JSON 为对象，字段名与接口文档逐项一致
- [x] T037 [US3] 修改 `backend/src/main/java/com/servicedesk/service/ai/AgentService.java` 与 `impl/AgentServiceImpl.java` 增加 `getRun(Long runId)`：按当前租户查 `agent_run`，不存在或非发起人且非 `ADMIN` 统一返回同一「运行不存在」404；按 `step_no` 正序查 `agent_step` 并装配；0 步记录返回 `steps=[]`、`answer` 为固定拒答、`citations=[]`；新建 `backend/src/main/java/com/servicedesk/controller/AgentRunController.java` 提供 `GET /ai/runs/{runId}`（接口文档 7.6）
- [x] T038 [P] [US3] 新建 `backend/src/test/java/com/servicedesk/controller/AgentRunControllerTest.java` 与 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentRunQueryIntegrationTest.java`：发起人可查、管理员可查任意用户运行、非管理员查他人运行与不存在运行返回同一 404、步骤按序且字段齐全、0 步短路记录可回放、跨租户不可见
- [x] T039 [US3] 运行 `cd backend && mvn -Dtest="AgentRunControllerTest,AgentRunQueryIntegrationTest" test`，确认阶段 5 通过并贴出输出

**Checkpoint**: 轨迹回放接口与权限口径可独立验证。

---

## Phase 6: User Story 4 - 抽屉内两个页签与统一承载（Priority: P4）

**Goal**: 抽屉「工作」页签承载工具调用输入、待确认卡片、失败重试与运行轨迹；两页签切换不丢内容与滚动位置；抽屉关闭不中断运行，重新打开恢复最近一次运行与未过期待确认动作。

**Independent Test**: 浏览器完成四次操作即可验证——工作页签看到待确认卡片与轨迹、切到对话页签看到流式与引用、来回切换两次内容和位置都不丢、关闭重开恢复最近一次运行。

### Implementation for User Story 4

- [x] T040 [P] [US4] 修改 `frontend/src/api/ai.js`：新增 `agentChat(payload)`（`POST /ai/agent/chat`，`timeout: 70000` 与整次墙钟对齐，`silent: true`）、`agentConfirm(payload)`（`POST /ai/agent/confirm`，`timeout: 70000`，`silent: true`）、`getAgentRun(runId)`（`GET /ai/runs/{runId}`，`silent: true`）；补 JSDoc 与入参/返回说明
- [x] T041 [US4] 新建 `frontend/src/components/AgentWorkPane.vue`：工作页签主体——输入框（≤2000 字、Enter 发送、Shift+Enter 换行）、发送后加载态与超过 5 秒的阶段提示、成功结果展示回答与引用（引用结构复用对话页签 A.14 展示口径）、失败展示可读原因与「重试」按钮（沿用原目标与参数，不重复追加用户气泡）、可展开查看运行步骤轨迹（调用 7.6 或使用当前结果步骤）；发送中禁止重复提交
- [x] T042 [US4] 新建 `frontend/src/components/AgentPendingActionCard.vue` 或在 `AgentWorkPane.vue` 内实现待确认卡片：展示工具名、影响说明（`summary`）与入参摘要；提供「确认」「取消」按钮；确认点击后进入加载态且不可重复点击；确认成功展示结果回答，取消失败/成功给出可读提示；凭证过期时提示已失效并给出重新发起入口
- [x] T043 [US4] 修改 `frontend/src/components/AgentDrawer.vue`：移除「工作模式尚未接入」占位与 `PrototypeBadge`，工作页签改为挂载 `AgentWorkPane`；抽屉打开时恢复最近一次工作运行（按当前用户持久化最近 `runId`、`pendingAction`、`confirmToken`，并调用 `getAgentRun` 刷新状态；待确认动作在有效期内仍可继续确认）；关闭抽屉不中止进行中的请求，完成后回填状态；两页签继续用 `v-show` 切换，保留各自输入内容、DOM 与滚动位置，切换不触发重复请求；对话页签既有行为不回退
- [x] T044 [US4] 前端构建与浏览器验证：运行 `cd frontend && npm run build` 确认构建通过；在浏览器验证工作页签只读提问与轨迹、写操作待确认卡片确认/取消、失败重试、两页签来回切换两次内容与滚动位置保留且无重复请求、关闭重开后恢复最近一次运行与待确认动作

**Checkpoint**: 工作页签在抽屉内可用，两页签状态隔离与恢复行为符合 FR-001 / FR-029 ~ FR-031。

---

## Phase 7: Polish & Cross-Cutting Concerns

**Purpose**: 文档一致性、跨切面回归与全量验证。

- [x] T045 核对并同步契约文档：`backend/src/main/resources/docs/接口文档.md`（7.4 / 7.5 / 7.6、附录 A.16、A.19）、`开发文档.md`（7.5、7.19、12.1 枚举字典）、`数据库设计.md`（4.11 / 4.12 与 V17 新列）；确保字段名、枚举值、错误码、短路口径与实现一致；如发现文档与实现不一致，先按「现状 → 问题 → 建议 → 影响面 → 备选」提议，确认后再改文档与代码
- [x] T046 [P] 补充跨切面回归测试：新建 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentSecurityAndTenantTest.java`（跨租户工具调用与运行记录隔离、日志不含完整 prompt/回答/token 原文/手机号、模型非法 JSON 与编造工具名不 500、身份参数伪造无效、Redis 不可用 fail-closed 503）
- [x] T047 代码审查与清理：检查 `backend/src/main/java/com/servicedesk/service/ai/agent/`、`backend/src/main/java/com/servicedesk/service/ai/impl/AgentServiceImpl.java`、`backend/src/main/java/com/servicedesk/service/ai/impl/AgentRunRecorder.java` 与 `frontend/src/components/AgentWorkPane.vue`、`frontend/src/components/AgentDrawer.vue` 中新增类/方法/枚举/字段注释齐全、命名符合规范（无 `Helper`/`Util`/`Manager`/`Processor`、动词口径统一）、单类超 500 行或依赖超 7 个时按职责拆分、无 `System.out`、无无参 `LocalDate.now()` / `LocalDateTime.now()`、无直接返回实体、未擅自改动既有契约或删改测试
- [x] T048 全量验证：运行 `cd backend && mvn -q -DskipTests compile`、`cd backend && mvn test` 与 `cd frontend && npm run build`，确认全部通过并贴出命令输出；确认未执行 `git commit` / `push`

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup（Phase 1）**: 无依赖，可立即开始
- **Foundational（Phase 2）**: 依赖 Phase 1 完成，阻塞所有用户故事
- **US1（Phase 3，P1）**: 依赖 Phase 2；完成后即 MVP
- **US2（Phase 4，P2）**: 依赖 Phase 2；与 US1 共享 `AgentRunner` 与 `AgentServiceImpl`，建议在 US1 之后按顺序做
- **US3（Phase 5，P3）**: 依赖 Phase 2 的落库与 US1 产生的运行数据；可与 US2 并行开发（主要改独立 VO / Controller）
- **US4（Phase 6，P4）**: 依赖 US1 ~ US3 的接口稳定后接入
- **Polish（Phase 7）**: 依赖全部用户故事完成

### User Story Dependencies

- **US1（P1）**: 依赖 Foundational；不依赖 US2 ~ US4
- **US2（P2）**: 依赖 Foundational 与 US1 的 `AgentRunner` / 工具注册表；可独立测试确认闭环
- **US3（P3）**: 依赖 Foundational 与 US1 的运行落库；不依赖 US2 的写工具
- **US4（P4）**: 依赖 US1 ~ US3 的接口与响应结构

### Within Each User Story

- 测试与实现同阶段交付，阶段结束前必须通过（非 TDD，但不得跳过检查）
- 工具实现先于注册表接入；注册表先于 Runner；Runner 先于 Service 与 Controller
- 模型/工具 → 服务 → 接口 → 集成验证的顺序推进
- 一次只交付一个功能，先单测 `-Dtest=...` 再全量，等用户确认后再进入下一阶段

### Parallel Opportunities

- Phase 1 中 T002 / T003 / T004 / T005 / T006 可并行（不同文件）
- Phase 2 中 T008 ~ T011 可并行
- US1 中 T014 / T015 / T016 三个只读工具可并行；T021 / T022 两组单测可并行
- US2 中 T025 ~ T028 四个组件/工具可并行；T032 / T033 两组单测可并行
- US3 中 T036 与 US1 后续无冲突，可与 US2 并行
- US4 中 T040（API 封装）与 T041（工作页签组件）可并行开发

---

## Parallel Example: User Story 1

```bash
# 并行实现三个只读工具（不同文件，无相互依赖）
Task: "新建 SearchKnowledgeTool.java（search_knowledge）"
Task: "新建 GetDeviceTool.java（get_device）"
Task: "新建 GetTicketTool.java（get_ticket）"

# 并行编写两组单元测试
Task: "新建 AgentToolRegistryTest.java"
Task: "新建 AgentRunnerTest.java"
```

## Parallel Example: User Story 2

```bash
# 并行实现确认令牌与三个写工具（不同文件）
Task: "新建 AgentConfirmTokenStore.java"
Task: "新建 CreateTicketTool.java"
Task: "新建 AssignTicketTool.java"
Task: "新建 EscalateTicketTool.java"

# 并行编写两组测试
Task: "新建 AgentConfirmTokenStoreTest.java"
Task: "新建 AgentWriteToolsTest.java"
```

---

## Implementation Strategy

### MVP First（User Story 1 Only）

1. 完成 Phase 1：Setup（V17、配置、实体、网关带工具调用）
2. 完成 Phase 2：Foundational（提示词、落库、闸门、工具契约）
3. 完成 Phase 3：US1 只读工作模式
4. **STOP and VALIDATE**：独立验证只读闭环、预处理短路、并发与配额闸门
5. 交付并等待用户确认后再做 US2

### Incremental Delivery

1. Setup + Foundational → 基础设施就绪
2. US1 → 只读工作模式可用（MVP）
3. US2 → 写操作确认与幂等可用
4. US3 → 轨迹回放可用
5. US4 → 抽屉工作页签可用
6. Polish → 文档一致、全量测试通过

### Parallel Team Strategy

- 单人按 US1 → US2 → US3 → US4 顺序推进，每阶段结束先跑单测再跑相关集成测试并汇报
- 若多人协作：Phase 1 + 2 共同完成后，A 做 US1，B 做 US3（独立查询接口），US2 与 US4 待 US1 稳定后依次接入

---

## Notes

- `[P]` 任务 = 不同文件且无未完成依赖
- `[Story]` 标签用于追溯到 spec.md 的用户故事
- 所有表结构变更只写新脚本 `V17__agent_run_answer_citations.sql`，不改已执行的 V11 / V15 / V18
- 工作模式非流式，响应结构与附录 A.16 对齐；领域外短路必须创建 0 步运行记录且不调模型与工具
- 模型参数中的身份字段一律丢弃，实际身份只取 `UserContext` / `TenantContext`
- 任何契约调整（字段名、类型、枚举、接口路径/方法、权限、状态机）必须先提议并等用户确认，确认前不动文档、不动代码
- 禁止擅自 `git commit` / `push`；每次功能交付后贴命令输出并等用户确认再做下一个
