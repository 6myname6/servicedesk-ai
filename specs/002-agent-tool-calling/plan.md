# Implementation Plan: Agent 工具调用模块接入

**Branch**: `002-agent-tool-calling` | **Date**: 2026-12-17 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/002-agent-tool-calling/spec.md`

**范围决策**：对话模式整条 RAG 链路（问题预处理、Qdrant 混合检索、Prompt 拼装、SSE 流式问答、长期记忆与会话历史）已拆至 `specs/005-rag-pipeline`；本 plan 只覆盖**工作模式 Agent 工具调用**与**抽屉承载**。共用预处理 `QueryPreprocessor` 归属 005，工作模式复用同一组件并遵循其短路口径。

## Summary

- **工作模式**：有界 ReAct 循环，6 个工具中 3 个只读直执、3 个写操作挂起等确认；输出为结构化非流式结果；提交先经 005 的共用预处理（领域门控 + 书面化改写），领域外/无意义目标短路创建一条 0 步运行记录。
- **抽屉承载**：两个页签容器与工作页签交互归本 spec；对话页签的流式渲染、引用、历史会话与清空记忆归 005。
- 两个模式的状态物理隔离：对话的会话与记忆不进入工作模式上下文，工作模式的运行轨迹不写入对话历史。

对既有代码的改动集中在三处：`AiGateway` 增加带工具重载、`AiChatResult` 修正首字段命名、`agent_run` 增两列；另新增 Agent 编排、工具、确认令牌与运行落库。

## Technical Context

**Language/Version**: Java + Spring Boot，版本以 `backend/pom.xml` 为准

**Primary Dependencies**: Spring MVC、MyBatis-Plus（MySQL 主库）、langchain4j + langchain4j-open-ai、Redis（并发锁、日配额、确认令牌）、**Qdrant 官方 Java 客户端**（知识检索依赖，由 005 接入）

**Storage**:
- MySQL `servicedesk_ai`：`agent_run` / `agent_step` / `llm_call`
- Redis db 0：并发锁、日配额、确认令牌
- Qdrant：`kb_chunk`（知识检索工具复用 005 的 `KbRetriever` / `QdrantKbStore`）

**Testing**: JUnit 5 + AssertJ + MockMvc；集成测试跑真实 MySQL / Redis / Qdrant

**Target Platform**: Linux 服务端；前端 Vue 单页应用

**Project Type**: Web 服务

**Constraints**:
- 工作模式：≤ 5 步、单步 ≤ 20s、整次墙钟 ≤ 60s、累计 ≤ 12k token、前端 70s
- 写操作零自动执行，必须经一次性凭证确认
- 多租户隔离：工具线程必须显式携带租户上下文；`tenantId` / `userId` 由服务端注入，模型传入无效
- 问题预处理：复用 005 的 `QueryPreprocessor`（超时 4s、fail-open）；领域外/无意义目标短路为 0 步运行记录

**Scale/Scope**: `agent_run` 万级、`agent_step` 十万级

## Constitution Check

| 红线 | 本方案如何满足 |
| --- | --- |
| 越权与不存在统一 404 | 工具内部把越权、跨租户、不存在统一转成「未找到」；运行查询统一 404 |
| 可选字段清空用 `LambdaUpdateWrapper.set(...)` | `agent_run` 的 `answer` / `citations` / `error_message` 更新走显式 set |
| 逻辑外键不建物理 FK | `agent_step.run_id` 只做逻辑关联 |
| 表结构只改新脚本 | MySQL 新增 `V17__agent_run_answer_citations.sql`（`agent_run` 加 `answer` / `citations` 两列）；不改 V11 / V15 |
| 枚举存字符串 + 注释 | `agent_run.status`、`agent_step.type/status` 全部字符串并逐值注释 |
| 多租户 | 运行、步骤按 `tenant_id` 隔离；工具线程显式设置 `TenantContext` 并在 `finally` 清理 |
| 不擅自提交 / 不删测试 | 本次只产出文档；代码按功能分批交付并等确认 |
| 日志脱敏 | 步骤只存摘要；不打印 prompt、完整回答与 token 原文 |

结论：无违反项。

## 分层结构与落点

按现有代码实际位置落位，不为本次回迁目录。

| 层 | 职责 | 落点 |
| --- | --- | --- |
| 接入 | 7.4 / 7.5 | `controller/AgentController` |
| 接入 | 7.6 轨迹查询 | `controller/AgentRunController` |
| 编排 | 循环、闸门、终止判定、收敛 | `service/ai/agent/AgentRunner` |
| 编排 | 单用户并发闸门 | `service/ai/agent/AgentConcurrencyGuard` |
| 编排 | 日 token 配额 | `service/ai/agent/AgentQuotaGuard` |
| 编排 | 确认令牌签发与消费 | `service/ai/agent/AgentConfirmTokenStore` |
| 编排 | 运行与步骤落库（旁路、独立事务） | `service/ai/impl/AgentRunRecorder` |
| 工具 | 工具契约与注册表 | `service/ai/agent/tool/AgentTool`、`AgentToolRegistry` |
| 工具 | 6 个实现 | `service/ai/agent/tool/` 下六个 `*Tool` |
| 业务 | 对外服务 | `service/ai/AgentService` + `impl/AgentServiceImpl` |
| 实体 | 运行与步骤 | `entity/AgentRun`、`entity/AgentStep` |
| 提示词 | 角色与工具选择纪律 | `resources/prompts/agent.md` |
| 预处理 | 复用 005 的领域门控 + 书面化改写 | `service/support/QueryPreprocessor`（005 实现） |
| 检索 | 知识检索工具复用 005 的混合检索链 | `service/support/KbRetriever`（005 改造） |

依赖方向：`Controller → Service → Runner / Recorder → 既有业务 Service`；工具不直连 Mapper；`search_knowledge` 工具通过 005 的 `KbRetriever` 检索，不直接持有 Qdrant 客户端。

## 工作模式链路

1. 准入：目标非空且 ≤ 2000 字（不通过直接参数错误，不落库）
2. 闸门：并发锁 → 日配额 → 任一不通过直接拒绝，不产生运行记录
3. **预处理**：调用 005 的 `QueryPreprocessor`，只传目标原文；`relevant=false` 时创建一条 0 步 `agent_run`（`status=SUCCESS`、`step_count=0`、`total_tokens=0`、`answer=固定拒答`、`citations=[]`）并返回同结构响应，不调模型与工具；预处理失败按原文放行
4. 建 `agent_run`（`RUNNING`，`goal` 存原始目标），组装：系统提示词 + 6 个工具 Schema + 改写后的目标 + 当前步骤摘要
5. 循环：墙钟与步数检查 → 调模型 → 无工具调用即收敛 → 有工具调用则 Schema 校验、角色校验、只读执行或挂起 → 每步写 `agent_step`
6. 收敛：写 `answer`、`citations`、`step_count`、`total_tokens`、`latency_ms` 与终态
7. `finally`：释放锁、清理租户上下文

## 数据落点

### 复用既有 MySQL 表

- `agent_run` / `agent_step`：V11 建表、V15 补 `tenant_id`，本期只写不重建
- `agent_run.conversation_id`：仅透传，不参与编排
- `llm_call`：不加字段，约定 `AiCallContext.traceId = "agent:{runId}:{stepNo}"` 聚合一次运行的全部模型调用；预处理调用按 005 口径另写 `scene=PREPROCESS` 记录
- `agent_run`：领域外短路的 0 步记录复用现有列（`status=SUCCESS`、`step_count=0`、`total_tokens=0`、`answer=固定拒答`、`citations=[]`），不新增表或列
- 对话会话与消息表（V18）及 Qdrant collection 归 005，本 spec 不涉及

### 新增 MySQL 列（V17）

`agent_run` 现有表没有最终回答与结构化引用列，而 7.4 / 7.6 与 FR-025 要求回放最终回答与引用：

| 表 | 列 | 类型 | 原因 |
| --- | --- | --- | --- |
| `agent_run` | `answer` | TEXT | 存最终回答，供 7.6 轨迹回放 |
| `agent_run` | `citations` | JSON | 知识引用必须结构化返回（FR-011），`agent_step.result_summary` 是 TEXT，存结构化引用会退化为字符串 |

脚本：`backend/sql/V17__agent_run_answer_citations.sql`，只做 `ALTER TABLE ... ADD COLUMN`，幂等写法与现有脚本一致。

## 契约变更（需与接口文档同步）

| 变更 | 位置 | 说明 |
| --- | --- | --- |
| `AiGateway` 增加带工具重载 | `service/ai/AiGateway` | 返回工具调用请求与结束原因 |
| `AiChatResult` 首字段改名 | `common/api/AiChatResult` | `context` → `text`，波及 3 处调用点（`AiClassifyServiceImpl`、`AiSuggestServiceImpl`、`AiRagServiceImpl`），必须同一次提交改完 |
| 7.4 响应与 A.16 增 `citations` | 接口文档 | 与对话模式引用结构一致 |
| 7.4 / 7.6 补预处理短路口径 | 接口文档、开发文档 7.5 / 7.19 | 领域外/无意义目标固定拒答；返回 0 步运行记录，轨迹可查 |
| 单步超时配置 30s → 20s | `ai.timeout.agent-step` | 与 spec 对齐 |
| 新增配额配置 | `ai.agent.daily-token-limit` | 默认 200k/日（已确认） |

> 预处理组件、`AiScene.PREPROCESS`、超时配置与 RAG 检索链路变更归 `specs/005-rag-pipeline/plan.md`。

## 数值口径

| 参数 | 值 | 落点 | 超限表现 |
| --- | --- | --- | --- |
| 单步超时（工作模式） | 20s | `ai.timeout.agent-step` | 该步失败；只读可重试一次，写不重试 |
| 整次墙钟（工作模式） | 60s | `AgentRunner` | 运行失败 |
| 前端等待（工作模式） | 70s | `frontend/src/api/ai.js` | 必须大于墙钟 |
| 步数上限 | 5 | `AgentRunner` | 终止并提示拆细 |
| token 预算 | 12k | `AgentRunner` | 终止，保留步骤 |
| 连续失败 | 2 | `AgentRunner` | 终止，给重试入口 |
| 单用户并发 | 1 | Redis `SETNX`，TTL = 墙钟 + 10s | 后一次拒绝 |
| 日配额 | 200k/日（已确认） | Redis 当日计数 | 拒绝并提示次日恢复 |
| 确认令牌 | 5 分钟、一次性 | Redis + DB 唯一索引兜底 | 过期或已用拒绝 |

## 不做清单

| 不做 | 理由 |
| --- | --- |
| 工作模式流式 | 输出是结构化结果（状态、待确认动作、步骤），程序解析用不上 token 流；流式还会让确认中断难以表达 |
| 模型自动升降级 | 同一句话可能走不同模型，线上异常无法归因 |
| `AiServices` + `@Tool` | 执行封装在框架内，插不进闸门、挂起与被拦截记录，且绕开统一计量 |
| 独立 `AgentGateway` | 会让计量与 503 口径分叉 |
| 多 Agent / Plan-and-Execute | 6 个工具、5 步上限撑不起来 |
| 写操作自动执行 | 唯一会污染业务数据的能力，必须人工确认 |

## 验证安排

**单元测试**
- `AgentRunner`：步数上限、墙钟、连续两败终止、无工具调用即收敛
- `AgentToolRegistry`：未知工具、缺必填参数、枚举非法、身份参数被丢弃
- `AgentConfirmTokenStore`：过期、他人、已使用、并发消费只成功一次
- 领域外短路：复用 005 的 `QueryPreprocessor` 返回值构造 0 步记录与响应

**集成测试（真实 MySQL / Redis / Qdrant）**
- 工作模式：只读闭环、写操作待确认与重复确认、越权 BLOCKED、并发、配额、跨租户
- 预处理短路：领域外/无意义目标创建 0 步运行记录并可在 7.6 回放；预处理失败时按原文继续
- 知识检索工具：命中时引用随运行结果返回；Qdrant 不可用时返回不可用 observation

**前端验证**
- 工作页签：待确认卡片、失败重试、轨迹查看
- 两页签来回切换两次，工作页签内容保留且不重复请求

## 风险与应对

| 风险 | 应对 |
| --- | --- |
| 工具线程丢失用户与租户上下文 | 入口线程抓快照、执行线程设置并 `finally` 清理；补跨租户回归测试 |
| 模型编造工具名或参数 | Schema 校验失败作为 observation 回传模型重试，不直接暴露给用户，不因非法 JSON 500 |
| 越权或跨租户调用 | 工具内部先租户隔离再数据范围校验，越权统一「未找到」并记 `BLOCKED` |
| 确认令牌被重放或并发消费 | 一次性、5 分钟、绑定用户与参数 hash，Redis + 数据库唯一索引兜底 |
| 写操作超时后重复写库 | 写步骤超时不得重试，避免重复副作用 |
| 连点与刷接口放大成本 | Redis 单用户并发锁与日配额闸门，拒绝时不产生运行记录 |
| 工具结果过大挤占上下文 | 回填前摘要化，结构化引用走独立字段，步数增长后折叠早期步骤 |
| 模型该检索却直接作答 | 提示词写死工具选择纪律；验收脚本检查轨迹 |

## Complexity Tracking

| 额外复杂度 | 为什么需要 | 更简单的做法为什么不行 |
| --- | --- | --- |
| `AiGateway` 增加带工具重载并改 `AiChatResult` 字段名 | 工具调用必须经过统一计量 | 各自直连模型会让成本、超时、降级出现两套口径 |
| Redis 并发锁与日配额 | 无约束时连点与刷接口会直接放大成本 | 仅靠前端禁用按钮，绕过接口即失效 |
| 确认令牌与写操作挂起 | 写操作是唯一会污染业务数据的能力 | 直接执行写工具无法满足人工确认与幂等要求 |
