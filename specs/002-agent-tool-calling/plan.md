# Implementation Plan: Agent 工具调用模块接入

**Branch**: `002-agent-tool-calling` | **Date**: 2026-12-17 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `/specs/002-agent-tool-calling/spec.md`

**范围决策**：抽屉恢复为「对话」「工作」两个页签；向量存储全量替换为 Qdrant（知识分块与长期记忆都进 Qdrant），下线 PostgreSQL / pgvector 数据源；关键词召回用 Qdrant 的 BM25（稀疏向量 + IDF）；Qdrant 接入使用官方 Java 客户端。

## Summary

抽屉恢复为两个模式，按**输出形态**分工：

- **对话模式**：沿用现有 RAG 检索链路（底层从 pgvector 换为 Qdrant，向量 + BM25 双路召回），新增 **SSE 流式输出**与**长期记忆**（会话落 MySQL + 问答摘要向量化存 Qdrant，新问题按语义召回）。
- **工作模式**：有界 ReAct 循环，6 个工具中 3 个只读直执、3 个写操作挂起等确认；输出为结构化非流式结果。

两个模式的状态物理隔离：对话的会话与记忆不进入工作模式上下文，工作模式的运行轨迹不写入对话历史。

对既有代码的改动集中在六处：`AiGateway` 增加流式与带工具两个重载、`AiChatResult` 修正首字段命名、新增流式模型 Bean 与异步支持配置、`agent_run` 增两列、新增对话会话与消息表、**知识库向量检索从 PostgreSQL/pgvector 全量迁到 Qdrant 并下线 PG 数据源**。

## Technical Context

**Language/Version**: Java + Spring Boot，版本以 `backend/pom.xml` 为准

**Primary Dependencies**: Spring MVC（含 `SseEmitter`）、MyBatis-Plus（MySQL 主库）、langchain4j + langchain4j-open-ai（含 `OpenAiStreamingChatModel`）、Redis（会话、锁、配额、确认令牌）、**Qdrant 官方 Java 客户端**（新增依赖）、中文分词库（BM25 稀疏向量用，建议 jieba-analysis 或等价库）

**Storage**:
- MySQL `servicedesk_ai`：`agent_run` / `agent_step` / `llm_call` / 新增 `ai_chat_session` / `ai_chat_message`
- Redis db 0：短期会话（现有 `ai:rag:conv:*`）、并发锁、日配额、确认令牌
- **Qdrant**：collection `kb_chunk`（现有知识分块迁移，dense + BM25 sparse）、collection `ai_memory`（长期记忆，dense）
- PostgreSQL：**下线**，不再作为运行时依赖

**Testing**: JUnit 5 + AssertJ + MockMvc；流式用 `MockMvc` 异步结果或直接对 Service 的流回调断言；集成测试跑真实 MySQL / Redis / Qdrant

**Target Platform**: Linux 服务端；前端 Vue 单页应用，`fetch` + `ReadableStream` 解析 SSE

**Project Type**: Web 服务

**Constraints**:
- 对话模式：SSE 超时 70s，首字不超过 3s；长期记忆召回 top 3
- 工作模式：≤ 5 步、单步 ≤ 20s、整次墙钟 ≤ 60s、累计 ≤ 12k token、前端 70s
- 写操作零自动执行，必须经一次性凭证确认
- 多租户隔离：流式线程与工具线程都必须显式携带租户上下文；Qdrant 检索必须显式带 `tenant_id` 过滤条件（两路召回都要带）
- 向量维度 1024，与 Qdrant dense vector 配置绑定，改动必须重建 collection
- 知识混合检索：dense 余弦相似度 + BM25 稀疏向量，中文分词在客户端完成，写入与查询必须使用同一分词口径

**Scale/Scope**: `agent_run` 万级、`agent_step` 十万级、`ai_chat_message` 十万级；Qdrant `kb_chunk` 十万级 point、`ai_memory` 十万级 point

## Constitution Check

| 红线 | 本方案如何满足 |
| --- | --- |
| 越权与不存在统一 404 | 工具内部把越权、跨租户、不存在统一转成「未找到」；会话与运行查询统一 404 |
| 可选字段清空用 `LambdaUpdateWrapper.set(...)` | `agent_run` 的 `answer` / `citations` / `error_message` 更新走显式 set |
| 逻辑外键不建物理 FK | `agent_step.run_id`、`ai_chat_message.session_id` 均只做逻辑关联；Qdrant payload 中的 `article_id` 为跨库逻辑引用 |
| 表结构只改新脚本 | MySQL 新增 `V17__agent_run_answer_citations.sql`（`agent_run` 加 `answer` / `citations` 两列）与 `V18__ai_chat_and_memory.sql`（对话会话与消息两张表）；Qdrant 的 collection 与 payload 索引由启动初始化器幂等创建，不落 SQL；不改 V11 / V15 |
| 枚举存字符串 + 注释 | `ai_chat_message.role`（`USER/ASSISTANT`）、`agent_run.status`、`agent_step.type/status` 全部字符串并逐值注释 |
| 多租户 | 会话、消息两张 MySQL 表带 `tenant_id`；Qdrant 检索与写入一律显式带 `tenant_id` 过滤/字段，不依赖任何自动注入；流式线程与工具线程显式设置 `TenantContext` 并在 `finally` 清理 |
| 不擅自提交 / 不删测试 | 本次只产出文档；代码按功能分批交付并等确认 |
| 日志脱敏 | 步骤只存摘要；流式日志不打印 prompt、完整回答与 token 原文 |

结论：无违反项。

## 分层结构与落点

按现有代码实际位置落位，不为本次回迁目录。

### 对话模式

| 层 | 职责 | 落点 |
| --- | --- | --- |
| 接入 | 流式问答（SSE） | `controller/AiRagStreamController`，建议 `POST /ai/rag/chat/stream` |
| 接入 | 历史会话与清空记忆 | `controller/AiRagSessionController`，建议 `GET /ai/rag/sessions`、`GET /ai/rag/sessions/{conversationId}/messages`、`DELETE /ai/rag/memory` |
| 服务 | 流式编排：检索 → 记忆召回 → 组 prompt → 流式调模型 → 收尾落库 | `service/ai/AiRagStreamService` + `impl/AiRagStreamServiceImpl` |
| 服务 | 会话与消息落库 | `service/support/RagChatHistoryStore` |
| 服务 | 长期记忆写入（异步）与召回 | `service/support/RagMemoryWriter`、`service/support/RagMemoryRecaller` |
| 检索 | 知识混合检索（保留类，内部改调 Qdrant） | `service/support/KbRetriever` |
| 向量存储 | 知识分块写入 / 按文章删除 / 向量与 BM25 两路检索 | `service/support/QdrantKbStore`（替代 `KbChunkMapper`） |
| 向量存储 | 长期记忆写入 / 召回 / 清空 / 淘汰 | `service/support/QdrantMemoryStore` |
| 分词 | 中文分词与稀疏向量编码（写入与查询共用） | `service/support/Bm25SparseEncoder` |
| 配置 | Qdrant 客户端 Bean 与属性绑定 | `common/config/QdrantConfig` + `common/config/QdrantProperties` |
| 初始化 | 启动时幂等创建 collection、稀疏向量配置与 payload 索引 | `common/config/QdrantCollectionInitializer` |
| 模型 | 流式模型 Bean | `common/config/AiModelConfig` 增加 `streamingChatModel` |
| 模型 | 流式调用与计量 | `service/ai/AiGateway#chatStream` + `impl/AiGatewayImpl` |
| 配置 | 异步请求超时 | `common/config/WebMvcConfig` 增加 `configureAsyncSupport`，超时 70s |
| 并发 | 流式专用线程池 | `common/config/AiStreamExecutorConfig` |

### 工作模式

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

依赖方向：`Controller → Service → Store / Runner → 既有业务 Service`。Qdrant 访问收口在 `QdrantKbStore` 与 `QdrantMemoryStore` 两个适配器里，业务层与工具不直接持有 `QdrantClient`；工具不直连 Mapper。

### Qdrant 替换 pgvector 的下线清单

| 下线对象 | 处理方式 |
| --- | --- |
| `pg.datasource` 配置（application*.yml） | 删除，新增 `qdrant.*` 配置 |
| `DataSourceConfig` 中的 PG 数据源、`pgSqlSessionFactory`、类上的 PG `@MapperScan` | 删除；MySQL 保留主数据源（手写工厂可保留，最小改动） |
| `com.servicedesk.pg.mapper.KbChunkMapper` | 删除，由 `QdrantKbStore` 替代 |
| `com.servicedesk.common.utils.PgVectorLiteral` | 删除（Qdrant 直接传 float 列表） |
| `entity.kb.KbChunk` | 删除（不再映射 PG 表）；`KbChunkHit` 保留为检索结果 DTO |
| `backend/sql/pg/` 目录（V1 / V2 / V3） | 下线，不再执行；改为 Qdrant collection 初始化 |
| `pom.xml` 的 PostgreSQL 驱动依赖 | 删除（若无其他用途） |
| `KbChunkMapperTest` | 删除，替换为 `QdrantKbStoreTest`（跑真实 Qdrant） |
| `KbCrossTenantRetrievalTest`、`TenantIsolationTest`、`KbIndexServiceImplTest` | 适配 Qdrant 存储 |

存量数据不迁移：开发环境直接重建（与既有多租户口径一致），重建方式为重新触发知识库索引或调用重建入口。

## 对话模式链路

### 流式时序

1. **Controller 线程**：鉴权已完成，抓取 `LoginUser` 与 `TenantContext` 快照 → 创建 `SseEmitter(70s)` → 提交到流式线程池 → 立即返回
2. **流式线程**：设置租户与用户上下文（`finally` 清理）
3. 校验参数 → 校验 `conversationId`（沿用现有 Redis 会话，不存在 / 过期 / 非本人 404）
4. **记忆召回**：问题向量化 → 在 Qdrant `ai_memory` 按 `tenant_id` + `user_id` 过滤做向量检索 → top 3、阈值过滤
5. **知识检索**：沿用 `KbRetriever`，检索语句沿用「上一轮问题 + 当前问题」；底层调 `QdrantKbStore` 做 dense + BM25 两路召回并本地 RRF 融合
6. **先推引用事件**：`event: citations`，引用是结构化数据，作为独立事件先于正文，不混入 token 流
7. **流式调模型**：`event: delta` 逐段推送正文
8. **收尾**：`event: done` 带 `conversationId` 与 `noAnswer`
9. **异步落库**：写 Redis 轮次、写 `ai_chat_message`、有引用时写 `ai_memory` 向量

### SSE 事件协议

| 事件 | 时机 | 数据 |
| --- | --- | --- |
| `citations` | 检索完成后、正文之前 | 引用数组（与现有引用结构一致） |
| `delta` | 生成过程中 | 文本片段（SSE 的 `data:` 行内不得含换行，多行需拆多行 `data:`） |
| `done` | 正常结束 | `conversationId`、`noAnswer` |
| `error` | 任何失败 | 错误码与可读提示 |

**关键约束**：流一旦开始写出第一帧，HTTP 状态码就不能再改。检索失败、模型 503 都必须走 `event: error`，不能依赖全局异常处理器。参数校验与鉴权必须发生在写出第一帧之前，那部分仍然可以返回正常 4xx。

### 上下文必须显式传递

`UserContext` 与 `TenantContext` 是 ThreadLocal，流式跑在独立线程上，不继承请求线程。必须在 Controller 线程抓快照、流式线程内设置并在 `finally` 清理。不传的后果是：会话 key 拼错租户、记忆召回跨租户、`llm_call.tenant_id` 写错。

### 行式计量的已知限制

流式响应能否拿到 token 用量取决于供应商是否在最后一个分片返回 usage。拿不到时按 0 记录并标注，不允许因为计量失败而中断回答；判断成本时以非流式场景为基准做校准。

## 工作模式链路

1. 准入：目标非空且 ≤ 2000 字 → 建 `agent_run`（`RUNNING`）
2. 闸门：并发锁 → 日配额 → 任一不通过直接拒绝
3. 组装：系统提示词 + 6 个工具 Schema + 目标 + 当前步骤摘要
4. 循环：墙钟与步数检查 → 调模型 → 无工具调用即收敛 → 有工具调用则 Schema 校验、角色校验、只读执行或挂起 → 每步写 `agent_step`
5. 收敛：写 `answer`、`citations`、`step_count`、`total_tokens`、`latency_ms` 与终态
6. `finally`：释放锁、清理租户上下文

## 数据落点

### 复用既有 MySQL 表

- `agent_run` / `agent_step`：V11 建表、V15 补 `tenant_id`，本期只写不重建
- `agent_run.conversation_id`：仅透传，不参与编排
- `llm_call`：不加字段，约定 `AiCallContext.traceId = "agent:{runId}:{stepNo}"` 聚合一次运行的全部模型调用

### 新增 MySQL 列（V17）

`agent_run` 现有表没有最终回答与结构化引用列，而 7.4 / 7.6 与 FR-033 要求回放最终回答与引用：

| 表 | 列 | 类型 | 原因 |
| --- | --- | --- | --- |
| `agent_run` | `answer` | TEXT | 存最终回答，供 7.6 轨迹回放 |
| `agent_run` | `citations` | JSON | 知识引用必须结构化返回（FR-019），`agent_step.result_summary` 是 TEXT，存结构化引用会退化为字符串 |

脚本：`backend/sql/V17__agent_run_answer_citations.sql`，只做 `ALTER TABLE ... ADD COLUMN`，幂等写法与现有脚本一致。

### 新增 MySQL 表（V18）

| 表 | 关键列 | 用途 |
| --- | --- | --- |
| `ai_chat_session` | `tenant_id`、`user_id`、`conversation_id`、`title`、`message_count`、`last_active_at` | 历史会话列表；`UNIQUE(tenant_id, conversation_id)` 与 Redis 会话 ID 对齐 |
| `ai_chat_message` | `tenant_id`、`session_id`、`role`、`content`、`citations` JSON、`no_answer` | 会话内消息；`KEY(tenant_id, session_id, created_at)` |

### Qdrant collection 设计

**`kb_chunk`（知识分块，替代原 PG 表）**

| 项 | 设计 |
| --- | --- |
| dense 向量 | 命名 `dense`，维度 1024，距离 Cosine |
| sparse 向量 | 命名 `bm25`，稀疏向量，`modifier: idf`（由 Qdrant 侧应用 IDF，实现 BM25 关键词召回） |
| payload | `tenant_id`（integer）、`article_id`（integer）、`chunk_no`（integer）、`heading`（keyword）、`content`（text）、`token_count`（integer）、`is_active`（integer）、`created_at`（integer 时间戳） |
| payload 索引 | `tenant_id`、`article_id`、`is_active`（integer 索引，保证过滤走索引） |
| point ID | 由 `tenantId:articleId:chunkNo` 派生的确定性 UUID（UUID v5）；重复索引同一文章幂等，不产生重复 point |
| 写入 | 批量 upsert（按文章先删后写，沿用现有「先分块向量化、再删旧块、最后条件更新状态」顺序） |
| 删除 | 按 filter `tenant_id + article_id` 删除 |
| 统计 | 按 filter `tenant_id + article_id` count（供测试与排障） |

**`ai_memory`（长期记忆，新增）**

| 项 | 设计 |
| --- | --- |
| dense 向量 | 命名 `dense`，维度 1024，距离 Cosine |
| payload | `tenant_id`、`user_id`、`session_id`、`source_message_id`、`content`、`created_at` |
| payload 索引 | `tenant_id`、`user_id`、`created_at`（integer 索引） |
| point ID | 新生成 UUID（每条记忆一个 point） |

### 混合检索口径（Qdrant 版）

1. **向量路**：问题向量 → `dense` 查询，filter `tenant_id = 当前租户 AND is_active = 1`，`score_threshold` 取现有配置，limit = `recallSize`
2. **关键词路**：问题经 `Bm25SparseEncoder` 分词生成稀疏向量 → `bm25` 查询，filter 同上，limit = `recallSize`
3. **融合**：两路结果在本地用现有 `RrfRanker` 融合（保持现有排序与「引用展示原始余弦相似度」的口径）；**不使用 Qdrant 服务端 fusion**，因为融合分数会覆盖前端展示的相似度百分比
4. **引用补全**：与现状一致，按 `article_id` 批量查 MySQL `kb_article`，丢弃非 `READY` 与已删除文章
5. **租户过滤**：两路都必须显式带 `tenant_id` filter；缺失会把其他租户的 point 算进召回名额
6. **可合并调用**：两路查询可用 Qdrant 批量查询合并为一次往返（实现时确认客户端能力）

### BM25 稀疏向量口径

- Qdrant 的 BM25 通过稀疏向量 + `modifier: idf` 实现，服务端不做中文分词；分词在客户端完成
- 写入与查询必须共用同一个 `Bm25SparseEncoder`（同一分词器、同一词项映射、同一 TF 计算），否则两端口径不一致会导致召回为空
- 词项映射使用稳定哈希或词表；同一词必须映射到同一 sparse index
- 分词器或映射规则变更需要重建 collection（开发环境直接重建）
- 空问题 / 分词后为空时跳过关键词路，只走向量路

### 记忆的写入与淘汰

- 写入时机：流结束后异步写，失败只记日志，不影响本次回答
- 写入条件：`noAnswer = false`（无命中不沉淀，避免把「没查到」变成记忆）
- 内容形态：一轮问答的「问题 + 回答要点」，不是完整原文，控制单条长度
- 召回：filter `tenant_id + user_id`，dense 相似度 top 3、阈值过滤（默认 0.6）
- 淘汰规则：单用户超过上限（默认 500 条）按 `created_at` 删最旧
- 清空：按 filter `tenant_id + user_id` 删除全部记忆 point；**保留会话与消息记录**（接口 7.10 已确认口径：仅清记忆，不影响 7.8 / 7.9）

### Qdrant 初始化与配置

- 配置前缀 `qdrant.*`：`host` / `port`（或 `url`）、`api-key`（可空）、`collection.kb-chunk`、`collection.ai-memory`、`timeout`
- 启动时 `QdrantCollectionInitializer` 幂等检查并创建两个 collection、稀疏向量配置与 payload 索引；已存在则跳过
- 维度校验：dense 维度必须与 `ai.embedding.dimensions`（1024）一致，不一致启动失败，避免带着错配置跑起来后检索全错
- 本地开发与集成测试需要 Qdrant 服务（docker 起单节点即可），与 MySQL、Redis 一样作为真实依赖，不引入内存替身

## 契约变更（需与接口文档同步）

| 变更 | 位置 | 说明 |
| --- | --- | --- |
| 向量库从 PostgreSQL/pgvector 换为 Qdrant | 数据库设计、目录结构、AGENTS.md 本地依赖 | 下线 `pg.*` 配置与 `pg.mapper` 包；新增 `qdrant.*` 配置 |
| 新增 Qdrant 官方 Java 客户端依赖 | `backend/pom.xml` | 属新增第三方依赖，需在实现前确认版本 |
| 新增流式问答接口 | 建议 7.7 `POST /ai/rag/chat/stream` | SSE，需在接口文档中定义四类事件与错误语义 |
| 新增历史会话列表 | 建议 7.8 `GET /ai/rag/sessions` | 分页，仅返回本人会话 |
| 新增会话消息查询 | 建议 7.9 `GET /ai/rag/sessions/{conversationId}/messages` | 仅返回本人会话，越权 404 |
| 新增清空记忆 | 建议 7.10 `DELETE /ai/rag/memory` | 仅影响召回，不影响知识库 |
| `CitationVO.chunkId` 类型变更 | `vo/CitationVO`、接口文档 A.14 | 由 `number` 改为 `string`（Qdrant point UUID）；前端仅用作 key，无算术依赖；需同步 7.2 / 7.3 响应样例 |
| `AiGateway` 增加流式重载 | `service/ai/AiGateway` | 流式与同步共用超时、降级与计量口径 |
| `AiGateway` 增加带工具重载 | `service/ai/AiGateway` | 返回工具调用请求与结束原因 |
| `AiChatResult` 首字段改名 | `common/api/AiChatResult` | `context` → `text`，波及 3 处调用点（`AiClassifyServiceImpl`、`AiSuggestServiceImpl`、`AiRagServiceImpl`），必须同一次提交改完 |
| 7.4 响应与 A.16 增 `citations` | 接口文档 | 与对话模式引用结构一致 |
| 单步超时配置 30s → 20s | `ai.timeout.agent-step` | 与 spec 对齐 |
| 新增流式与记忆配置 | `ai.stream.*`、`ai.memory.*` | 超时、召回条数、阈值、单用户上限 |
| 新增配额配置 | `ai.agent.daily-token-limit` | 默认 200k/日（已确认） |

> 引用 `score` 口径保持不变：仍是原始余弦相似度（前端按百分比展示），不是 RRF 融合分。

## 数值口径

| 参数 | 值 | 落点 | 超限表现 |
| --- | --- | --- | --- |
| SSE 超时 | 70s | `WebMvcConfig#configureAsyncSupport` | 服务端关闭连接，前端提示可重试 |
| 首字提示 | 3s | 前端 | 超过即显示「正在检索知识库」 |
| 记忆召回条数 | 3 | `ai.memory.top-k` | — |
| 记忆相似度阈值 | 0.6 | `ai.memory.score-threshold` | 低于阈值不注入 |
| 单用户记忆上限 | 500 条 | `ai.memory.max-entries` | 按时间淘汰最旧 |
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
| 对话模式用 WebSocket | 已有 WS 仅用于通知；聊天走 WS 要自定义整套协议，SSE 足够且更简单 |
| `EventSource` | 浏览器限制不能带 `Authorization` 头，必须用 `fetch` + `ReadableStream` |
| Qdrant 服务端 RRF 融合 | 融合分数会覆盖前端展示的原始余弦相似度，改为本地 `RrfRanker` 融合 |
| Qdrant 云端推理 / 内置嵌入 | 向量仍由现有 `AiGateway.embed` 统一产出与计量，不引入第二套 embedding 入口 |
| 模型自动升降级 | 同一句话可能走不同模型，线上异常无法归因 |
| `AiServices` + `@Tool` | 执行封装在框架内，插不进闸门、挂起与被拦截记录，且绕开统一计量 |
| 独立 `AgentGateway` | 会让计量与 503 口径分叉 |
| 长期记忆做全量对话回灌 | 会把闲聊与重复描述一起塞进上下文，token 成本高且噪声大；改为摘要条目召回 |
| 多 Agent / Plan-and-Execute | 6 个工具、5 步上限撑不起来 |
| 写操作自动执行 | 唯一会污染业务数据的能力，必须人工确认 |

## 验证安排

**单元测试**
- `AgentRunner`：步数上限、墙钟、连续两败终止、无工具调用即收敛
- `AgentToolRegistry`：未知工具、缺必填参数、枚举非法、身份参数被丢弃
- `AgentConfirmTokenStore`：过期、他人、已使用、并发消费只成功一次
- `Bm25SparseEncoder`：分词结果稳定、同一词映射同一 index、空输入返回空稀疏向量
- `RagMemoryRecaller`：低于阈值不召回、空记忆不注入、按租户与用户隔离
- 流式编排：正常流、检索失败、模型失败、客户端断开四种路径

**集成测试（真实 MySQL / Redis / Qdrant）**
- Qdrant 初始化：collection 与 payload 索引幂等创建；维度不符启动失败
- 混合检索：向量路命中、BM25 路命中、两路都命中时 RRF 融合排序正确；`score` 为原始余弦相似度
- 租户隔离：租户 B 无法召回租户 A 的知识分块与长期记忆（两路都要验证）
- 重复索引：同一文章重复索引不产生重复 point；按文章删除后 count 为 0
- 对话模式：SSE 事件顺序为 `citations → delta* → done`；中断后已收内容保留
- 长期记忆：第一次会话提问 → 第二次全新会话用「上次那个」指代 → 召回命中；清空后召回为 0
- 无命中不入库：`noAnswer = true` 的轮次不写 `ai_memory`
- 工作模式：只读闭环、写操作待确认与重复确认、越权 BLOCKED、并发、配额、跨租户
- 降级：Qdrant 不可用时对话模式按无引用分支继续回答、工作模式知识工具返回不可用 observation；记忆存储不可用时对话仍能返回

**前端验证**
- 对话页签：流式渲染、引用展开、历史会话翻页、清空记忆
- 工作页签：待确认卡片、失败重试、轨迹查看
- 两页签来回切换两次，内容与滚动位置保留且不重复请求

## 风险与应对

| 风险 | 应对 |
| --- | --- |
| 流式线程丢失用户与租户上下文 | Controller 线程抓快照、流式线程设置并 `finally` 清理；补跨租户回归测试 |
| 流式开始后无法返回 HTTP 错误码 | 校验与鉴权前置于第一帧；之后一律 `event: error` |
| SSE 超时与后端墙钟不一致 | 三处数值统一：SSE 70s、工作模式墙钟 60s、前端 70s |
| Qdrant 检索漏带 `tenant_id` 导致跨租户召回 | filter 统一在 `QdrantKbStore` / `QdrantMemoryStore` 内强制拼接，调用方无法绕过；补跨租户集成测试 |
| 分词口径不一致导致 BM25 召回为空 | 写入与查询共用 `Bm25SparseEncoder`；单测覆盖编码一致性；分词器变更需重建 collection |
| Qdrant 服务不可用 | 对话模式按无引用分支继续回答；记忆不可用降级为会话内上下文；工作模式知识工具返回不可用 observation；不因外部依赖故障阻断主流程 |
| Qdrant collection 缺失或维度不符 | 启动时 `QdrantCollectionInitializer` 幂等创建并校验维度，不符启动失败 |
| 长期记忆污染召回 | 只存有引用支撑的轮次；单条摘要化；阈值过滤；容量上限淘汰 |
| 记忆写入放大延迟 | 流结束后异步写，失败不阻塞本次回答 |
| 流式计量缺失导致成本低估 | 以非流式场景校准；拿不到 usage 时记 0 并标注 |
| 模型该检索却直接作答 | 提示词写死工具选择纪律；验收脚本检查轨迹 |

## Complexity Tracking

| 额外复杂度 | 为什么需要 | 更简单的做法为什么不行 |
| --- | --- | --- |
| 新增 SSE 链路与专用线程池 | 对话模式要求逐段可见，同步接口做不到 | 前端轮询伪流式会产生大量无效请求，且首字延迟更高 |
| 新增三张表（会话、消息、记忆在 Qdrant） | 长期记忆必须跨会话持久化并可向量召回 | 只放 Redis 会因 TTL 过期丢失；只存 MySQL 无法做语义召回 |
| 知识库与长期记忆统一进 Qdrant | 向量存储只维护一套；BM25 关键词召回与向量召回同一引擎 | 保留 pgvector + 新增 Qdrant 会维护两套向量库、两套部署与两套测试依赖 |
| 新增中文分词与 BM25 稀疏向量编码 | Qdrant 不内置中文分词，BM25 需客户端产出稀疏向量 | 只用向量召回会丢失短查询与专有名词的精确召回能力 |
| `AiGateway` 加重载并改 `AiChatResult` 字段名 | 流式与工具调用都必须经过统一计量 | 各自直连模型会让成本、超时、降级出现三套口径 |
| Redis 并发锁与日配额 | 无约束时连点与刷接口会直接放大成本 | 仅靠前端禁用按钮，绕过接口即失效 |
