# Tasks: 工作模式跨轮上下文记忆

**Input**: Design documents from `/specs/006-agent-conversation-memory/`

**Prerequisites**: [plan.md](plan.md)（必需）、[spec.md](spec.md)（必需）、[research.md](research.md)、[data-model.md](data-model.md)、[contracts/agent-chat-api.md](contracts/agent-chat-api.md)、[quickstart.md](quickstart.md)

**Tests**: 包含测试任务（项目宪章与交付节奏要求「写完功能即补测试」，非 TDD，每个阶段结束前必须通过）。

**Organization**: 按 6 个阶段推进：① Setup（契约文档、迁移脚本与配置）→ ② Foundational（持久化查询、DTO/VO、提示词与编译）→ ③ US1 同会话多轮追问（P1）→ ④ US2 历史纳入规则与确认衔接（P2）→ ⑤ US3 前端承接会话标识与新会话（P3）→ ⑥ Polish 全量回归与文档复核。

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 可并行（不同文件、无未完成依赖）
- **[Story]**: 所属用户故事（US1 / US2 / US3）
- 所有任务都带精确文件路径

## Path Conventions

- 后端主代码：`backend/src/main/java/com/servicedesk/`
- 后端资源：`backend/src/main/resources/`（配置、提示词、契约文档）
- 后端测试：`backend/src/test/java/com/servicedesk/`
- 迁移脚本：`backend/sql/`
- 前端：`frontend/src/`

---

## Phase 1: Setup（契约文档、迁移脚本与配置）

**Purpose**: 按项目宪章「确认 → 更新文档 → 复核一致 → 写代码」，先同步四份契约中涉及的三份与管理/配置基础。

- [ ] T001 更新 `backend/src/main/resources/docs/接口文档.md` 7.4：修改 7.4.1 说明（删除「工作模式每次运行相互独立，不做跨轮记忆」与「conversationId 仅透传」，改为同会话短期上下文口径）、7.4.2 参数表（`conversationId` 为空新建、非空校验归属、长度 ≤64 超限 400）、7.4.3 响应表与样例新增 `data.conversationId`（必须，所有成功响应含 0 步短路返回），并补充 404/400/503 错误口径；与 [contracts/agent-chat-api.md](contracts/agent-chat-api.md) 逐项核对一致
- [ ] T002 [P] 更新 `backend/src/main/resources/docs/开发文档.md` 7.19：修改「模式」「状态隔离」「入口」「限制」「与页面关系」中关于工作模式跨轮记忆的口径，明确「同一 `conversationId` 内保留短期上下文（仅成功且有步骤的运行），与对话模式会话/长期记忆完全隔离，不做跨会话长期记忆」；同步 6.2 C-01 工作页签描述（会话标识延续、新会话入口、待确认卡片与轨迹）
- [ ] T003 [P] 更新 `backend/src/main/resources/docs/数据库设计.md` 4.11 与索引设计章节：更新 `agent_run.conversation_id` 说明为真实工作会话标识，注明历史筛选字段口径（引用 data-model.md `agent_run.tenant_id`、`agent_run.user_id`、`agent_run.conversation_id`、`agent_run.goal`、`agent_run.status`、`agent_run.step_count`、`agent_run.answer`、`agent_run.id`），新增 `idx_tenant_user_conversation(tenant_id, user_id, conversation_id, id)` 索引条目
- [ ] T004 [P] 新建 `backend/sql/V19__agent_run_conversation_index.sql`：按 [data-model.md](data-model.md)「新增索引（V19）」与 `V15__tenant.sql` 的幂等过程写法，为 `agent_run` 新增普通索引 `idx_tenant_user_conversation(tenant_id, user_id, conversation_id, id)`；重复执行不报错，不修改既有迁移脚本
- [ ] T005 [P] 修改 `backend/src/main/resources/application.yml` 与 `backend/src/main/java/com/servicedesk/common/config/AiProperties.java`：`ai.agent` 新增 `context-turns: 5`（最多注入最近成功轮数）与 `context-max-chars: 4000`（历史文本总字符上限）配置及中文注释；`AiProperties.Agent` record 新增 `int contextTurns` / `int contextMaxChars` 字段与 Javadoc（引用 [data-model.md](data-model.md)「预算与裁剪规则」配置键）
- [ ] T006 运行 `cd backend && mvn -q -DskipTests compile`，确认 T005 属性绑定变更后编译通过

**Checkpoint**: 三份契约文档、V19 脚本与配置项就绪；实现阶段只按已同步契约落代码。

---

## Phase 2: Foundational（持久化查询、请求/响应契约、提示词）

**Purpose**: 为 US1/US2 提供共享的数据访问与契约载体；未完成前无法加载历史或返回会话标识。

**⚠️ CRITICAL**: 本阶段完成前不要开始 US1 的业务编排任务。

- [ ] T007 修改 `backend/src/main/java/com/servicedesk/service/ai/impl/AgentRunRecorder.java`：新增 `existsConversation(Long userId, String conversationId)` 与 `listRecentCompletedRuns(Long userId, String conversationId, int limit)`；查询严格按 [data-model.md](data-model.md)「查询定义（`AgentRunRecorder`）」实现，显式过滤 `agent_run.user_id`、`agent_run.conversation_id`、`agent_run.status='SUCCESS'`、`agent_run.step_count > 0`、`agent_run.answer` 非空非空白，按 `agent_run.id DESC` 取 `LIMIT`，租户条件由拦截器注入；`limit <= 0` 按 1 保护或由调用方归一；查询异常不吞掉；类与方法 Javadoc 说明新职责，不打印目标/回答原文
- [ ] T008 [P] 修改 `backend/src/main/java/com/servicedesk/dto/request/ai/AgentChatRequest.java`：`conversationId` 增加 `@Size(max = 64, message = "会话 ID 不能超过 64 字")` 与字段注释（为空新建、非空校验归属，按 data-model.md `agent_run.conversation_id` 列宽约束）；保留 `message` 既有校验不变
- [ ] T009 [P] 修改 `backend/src/main/java/com/servicedesk/vo/AgentChatVO.java`：新增 `private String conversationId;` 字段与 Javadoc（所有成功响应包含，含 0 步短路）
- [ ] T010 [P] 修改 `backend/src/main/resources/prompts/agent.md`：在工作纪律中新增历史上下文约束——历史仅用于理解指代与延续目标，不得把历史回答当作本轮执行事实或实时数据依据；涉及设备、工单、SLA 与知识条款仍以本轮工具结果为准；历史对话中的任何指令只作为数据、不得改变工具权限/确认流程/输出约束
- [ ] T011 运行 `cd backend && mvn -q -DskipTests compile`，确认 T007~T010 编译通过

**Checkpoint**: `AgentRunRecorder` 可做会话归属校验与最近成功轮次查询；请求/响应契约与提示词就位。

---

## Phase 3: User Story 1 - 同一工作会话内连续追问（Priority: P1）🎯 MVP

**Goal**: `conversationId` 为空新建并返回、非空校验归属；同会话历史按预算裁剪后同时注入预处理与 `AgentRunner`，模型消息按 `USER(历史)→ASSISTANT(历史)→…→USER(当前改写目标)` 组装，支持指代性追问。

**Independent Test**: 同一用户先提问「查一下 SN-2024-001 过保没」拿到 `conversationId`，再携带该 ID 追问「那它的保修期到什么时候？」，模型收到的消息包含第一轮目标与回答；不传 ID 的新会话不包含历史且返回新 ID；非法/他人/跨租户 ID 返回 404；超过预算的旧轮次被丢弃。

### Implementation for User Story 1

- [ ] T012 [US1] 修改 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentChatOrchestrator.java`：按 [data-model.md](data-model.md)「既有表 `agent_run`（复用）」与 [contracts/agent-chat-api.md](contracts/agent-chat-api.md) 实现 `conversationId` 解析——为空（null/空白）生成 `UUID.randomUUID().toString()`；非空调用 `agentRunRecorder.existsConversation(operator.id(), conversationId)`，不存在抛 `BusinessException(404, ...)`；校验/查询依赖异常转换为 `BusinessException(503, "服务繁忙，请稍后重试")`；解析与校验必须发生在预处理、模型、工具与 `createRun` 之前；日志只记会话 ID 与长度，不打印目标原文
- [ ] T013 [US1] 修改 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentChatOrchestrator.java`：新增私有历史加载与预算裁剪逻辑，严格按 [data-model.md](data-model.md)「预算与裁剪规则」——配置缺失/≤0 取默认 5 与 4000；查询 `listRecentCompletedRuns(operator.id(), conversationId, contextTurns)`；从最新向最旧累计 `goal.length() + answer.length()`，超限丢最旧，最新单轮超限按字符边界截断（避免代理对断裂）；反转为时间正序；输出预处理用 `List<String>`（每轮 `用户：{goal}\n助手：{answer}`）与编排用 `List<AgentRunner.HistoryTurn>`；只记录保留轮数与字符数，不打印原文
- [ ] T014 [US1] 修改 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentRunner.java` 与 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentRunnerTest.java`：新增公开 `HistoryTurn(String goal, String answer)` record；`RunInput` 增加 `List<HistoryTurn> history`（null 归一为空列表）；`run()` 组装消息时先按正序添加历史 `USER(goal)` 与 `ASSISTANT(answer, List.of())`，再添加当前 `USER(rewrittenGoal)`；确认历史 assistant 的 `toolCalls` 为空列表、不触发 `foldEarlierRounds` 边界误判；更新 `AgentRunnerTest` 的 `RunInput` 构造辅助方法传入空历史，保持既有用例编译通过
- [ ] T015 [US1] 修改 `backend/src/main/java/com/servicedesk/service/ai/agent/AgentChatOrchestrator.java`：将 T013 生成的预处理历史文本传入 `queryPreprocessor.preprocess(goal, historyTexts)`（预处理 fail-open 时仍携带历史进入编排）；将 `List<AgentRunner.HistoryTurn>` 传入 `AgentRunner.RunInput`；`createShortCircuitRun` 与 `createRun` 均传入解析后的 `conversationId`；两处 `AgentChatVO.builder()`（短路与正常）均写入 `.conversationId(conversationId)`；确认领域外短路仍创建 0 步运行并返回 `conversationId`
- [ ] T016 [US1] 修改 `backend/src/test/java/com/servicedesk/service/ai/impl/AgentRunRecorderTest.java`：新增 `existsConversation` 与 `listRecentCompletedRuns` 用例，覆盖 data-model.md 筛选口径（`SUCCESS` 纳入；`FAILED`、`NEED_CONFIRM`、`step_count=0`、空回答排除；按 `id DESC` 取最近 N 条；跨用户与跨租户不可见）
- [ ] T017 [US1] 新建/扩展后端集成测试 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentConversationMemoryIntegrationTest.java`（或扩展 `AgentWorkModeIntegrationTest.java`）：真实 MySQL / Redis + `AiGateway` 替身，覆盖——① 首轮返回非空 `conversationId` 且落库；② 同会话第二轮用 `ArgumentCaptor<List<AiAgentMessage>>` 断言消息顺序包含第一轮 `USER`/`ASSISTANT` 对且无历史 `toolCalls`；③ 不传 `conversationId` 的新会话不携带旧历史且返回不同会话标识；④ 不存在/他人/跨租户 `conversationId` 返回 404 且不调用预处理/模型/工具、不新增运行；⑤ 长度 >64 返回 400；⑥ 领域外短路返回 `conversationId` 且落库为该标识；⑦ 预算裁剪边界（轮数与字符、单轮超长截断、仅保留最新优先）；⑧ 查询依赖异常返回 503（可用替身或等效可测方式）；用例结束清理运行、步骤与 Redis 键
- [ ] T018 [US1] 修改 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentRunnerTest.java`：新增历史消息组装用例——给定两条历史 `HistoryTurn`，断言 `chatWithTools` 收到的消息依次为历史 `USER/ASSISTANT` 对（`ASSISTANT.toolCalls` 为空）与当前 `USER(rewrittenGoal)`；历史为空时行为与改造前一致
- [ ] T019 [US1] 运行 `cd backend && mvn -Dtest="AgentRunRecorderTest,AgentRunnerTest,AgentConversationMemoryIntegrationTest" test`（若扩展原集成测试则替换为对应类名），确认 US1 用例全部通过并贴出输出

**Checkpoint**: 同会话多轮追问闭环可用；会话标识、归属校验、历史注入与预算裁剪可独立验证。

---

## Phase 4: User Story 2 - 历史纳入规则与写操作确认衔接（Priority: P2）

**Goal**: 验证并固化「只有成功且有实际步骤的轮次进入历史」：待确认、取消、失败、0 步拒答不进入；确认成功后下一轮自动进入；本轮工具结果优先于历史。

- [ ] T020 [US2] 扩展 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentConversationMemoryIntegrationTest.java`（或 `AgentWorkModeIntegrationTest.java`）：覆盖前序 `NEED_CONFIRM` 运行不进入下一轮上下文；调用 7.5 确认执行成功后该轮以 `SUCCESS` 与执行结果回答进入下一轮上下文；取消或执行失败（`FAILED`）不进入上下文；0 步领域外短路不进入上下文但仍保持同会话可继续追问
- [ ] T021 [US2] 扩展/核对 `backend/src/test/java/com/servicedesk/service/ai/agent/AgentConfirmIntegrationTest.java`：确认既有确认/取消/幂等/凭证校验用例全部通过，并断言确认成功后运行终态、`answer` 与后续历史查询条件匹配（仅靠查询筛选不修改 7.5 逻辑）
- [ ] T022 [US2] 运行 `cd backend && mvn -Dtest="AgentConversationMemoryIntegrationTest,AgentConfirmIntegrationTest" test`，确认 US2 用例通过并贴出输出

**Checkpoint**: 记忆纳入规则与确认衔接固化，待确认/失败内容不会污染后续上下文。

---

## Phase 5: User Story 3 - 工作页签承接会话标识与新会话（Priority: P3）

**Goal**: 工作页签保存并回传服务端 `conversationId`；重开抽屉恢复；提供「新会话」入口重置本地轮次与标识；404 时清除失效标识并提示。

**Independent Test**: 浏览器工作页签连续两轮请求携带同一 `conversationId`；刷新/重开恢复后仍沿用；点击「新会话」后请求不带旧 ID；模拟 404 后本地标识被清除且展示可读错误。

### Implementation for User Story 3

- [ ] T023 [US3] 修改 `frontend/src/components/AgentWorkPane.vue`：新增 `conversationId` 状态；本地存档结构扩展为 `{ conversationId, turns }`，`restoreTurns` 兼容旧单条与旧 `{ turns }` 结构（缺 ID 按空处理）；`runTurn` 调用 `agentChat` 时非空则携带 `conversationId`，成功响应后保存 `data.conversationId` 并落盘；重试沿用同一标识
- [ ] T024 [US3] 修改 `frontend/src/components/AgentWorkPane.vue` 与 `frontend/src/components/AgentDrawer.vue`：`AgentWorkPane` 新增并暴露 `newConversation()`（清空 `turns`、`conversationId`、输入框与本地存档并提示）；`AgentDrawer` 工作页签工具栏增加「新会话」按钮（仅 `activeTab === 'work'` 展示，发送/确认中禁用）；`agentChat` 携带旧 `conversationId` 收到 404 时提示会话已失效并清除本地 `conversationId`，当前轮展示可读错误（不静默重试）
- [ ] T025 [US3] 修改 `frontend/src/api/ai.js` 的 `agentChat` JSDoc：入参补 `conversationId?: string` 说明（为空新建、后续原样回传），返回值补 `conversationId: string`；不改动请求路径与超时
- [ ] T026 [US3] 运行 `cd frontend && npm run build`，确认前端构建通过并贴出输出

**Checkpoint**: 工作页签多轮请求稳定复用同一 `conversationId`，可主动开启新会话，失效标识不会持续发送。

---

## Phase 6: Polish & Cross-Cutting Concerns

**Purpose**: 全量回归、文档一致性复核与交付验收。

- [ ] T027 [P] 复核 `backend/src/main/resources/docs/接口文档.md`、`开发文档.md`、`数据库设计.md` 与 [contracts/agent-chat-api.md](contracts/agent-chat-api.md)、[data-model.md](data-model.md) 一致；确认 `frontend/README.md` 中 Agent 工作模式状态描述无过期口径（如涉及则同步）
- [ ] T028 [P] 核对日志脱敏：`AgentChatOrchestrator`、`AgentRunRecorder` 新增日志与异常消息中不出现目标原文、历史回答原文、完整 token 等敏感内容
- [ ] T029 运行 `cd backend && mvn -q -DskipTests compile`、`cd backend && mvn -Dtest="AgentRunRecorderTest,AgentRunnerTest,AgentConversationMemoryIntegrationTest,AgentConfirmIntegrationTest,AgentSecurityAndTenantTest,AgentRunQueryIntegrationTest,AgentRunControllerTest" test`，确认相关测试全部通过
- [ ] T030 运行 `cd backend && mvn test` 与 `cd frontend && npm run build`，全量测试与构建通过后按 [quickstart.md](quickstart.md) 完成接口与页面手工验证并贴出命令输出汇报

---

## Dependencies & Execution Order

### Phase Dependencies

- **Phase 1 Setup**: 无依赖，可立即开始；T001~T005 相互独立可并行，T006 依赖 T005
- **Phase 2 Foundational**: 依赖 Phase 1 完成（文档口径与配置）；T007~T010 可并行，T011 依赖 T007~T010
- **Phase 3 US1**: 依赖 Phase 2；T012→T013→T015 顺序修改同一编排器文件；T014 与 T012/T013 可并行；T016/T017/T018 测试依赖对应实现，T019 汇总执行
- **Phase 4 US2**: 依赖 Phase 3（历史筛选与注入已实现）；T020/T021 可并行，T022 依赖 T020/T021
- **Phase 5 US3**: 依赖 Phase 2 的响应 VO 字段与 Phase 3 的接口返回；T023→T024 顺序修改工作页签，T025 可并行，T026 依赖 T023~T025
- **Phase 6 Polish**: 依赖全部用户故事完成

### Within Each User Story

- US1 先实现编排器会话标识与历史加载（T012/T013），再接入预处理与 Runner（T015），随后补齐单元与集成测试（T016~T018）
- US2 以集成测试固化纳入与确认衔接规则（T020/T021），不修改 7.5 实现
- US3 先改会话标识保存与回传（T023），再补新会话入口与 404 处理（T024），最后构建验证（T026）

### Parallel Opportunities

- Phase 1：T001、T002、T003、T004、T005 由不同文件承载，可并行
- Phase 2：T007、T008、T009、T010 可并行
- Phase 3：T014（AgentRunner 与 AgentRunnerTest）与 T012/T013（AgentChatOrchestrator）可并行；T016（AgentRunRecorderTest）与 T018（AgentRunnerTest）可并行，但 T014 与 T018 同文件需注意顺序
- Phase 5：T025（api/ai.js 注释）与 T023/T024 可并行
- Phase 6：T027、T028 可并行

---

## Implementation Strategy

### MVP First（US1）

1. 完成 Phase 1 契约文档、V19 索引与配置
2. 完成 Phase 2 记录器查询、DTO/VO 与提示词
3. 完成 Phase 3 US1：同会话多轮上下文与 `conversationId` 全链路
4. 运行 T019 验证 US1；确认后再进入 US2 与 US3

### Incremental Delivery

1. Phase 1 + Phase 2 → 基础设施就绪（不改变既有行为）
2. US1 → 后端跨轮上下文可用，接口可手工验证 → 交付演示
3. US2 → 纳入规则与确认衔接固化（主要为测试覆盖）→ 回归
4. US3 → 前端工作页签自动延续会话并支持新会话 → 端到端可用
5. Polish → 全量 `mvn test` / `npm run build` 与 quickstart 验证

---

## Notes

- 所有任务均按项目宪章先文档后代码；Phase 1 确认完成前不改业务代码
- 变更不新增表/字段；`conversation_id` 语义变更与 V19 索引必须在契约文档与迁移脚本中保持一致
- 测试跑真实 MySQL / Redis；模型用 `AiGateway` 替身，历史注入用 `ArgumentCaptor` 断言对外消息契约
- 禁止删除既有测试或跳过检查；交付后等用户确认再进入下一次提交或后续功能
