# Tasks: RAG 链路改造（对话模式）

**Input**: Design documents from `/specs/005-rag-pipeline/`

**Prerequisites**: [plan.md](plan.md)（必需）、[spec.md](spec.md)（必需）；本项目约定不生成 research.md / data-model.md / contracts/

**Tests**: 包含测试任务（项目宪章与交付节奏要求「写完功能即补测试」，非 TDD，每个阶段结束前必须通过）。

**Organization**: 按 5 个阶段推进整条 RAG 链路改造：① 依赖配置与表结构 → ② Qdrant 向量存储与混合检索迁移 → ③ 问题预处理（US2）→ ④ 对话模式流式问答与长期记忆（US1）→ ⑤ 对话页签前端与收尾（US3 + Polish）。

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 可并行（不同文件、无未完成依赖）
- **[Story]**: 所属用户故事（US1 / US2 / US3）
- 所有任务都带精确文件路径

## Path Conventions

- 后端主代码：`backend/src/main/java/com/servicedesk/`
- 后端资源：`backend/src/main/resources/`（配置、prompt、契约文档）
- 后端测试：`backend/src/test/java/com/servicedesk/`
- 迁移脚本：`backend/sql/`
- 前端：`frontend/src/`

---

## Phase 1: Setup（依赖、配置、枚举与表结构）

**Purpose**: 所有阶段共用的依赖、配置、枚举与 MySQL 迁移脚本准备。

- [x] T001 在 `backend/pom.xml` 的 `<dependencies>` 中新增 Qdrant 官方 Java 客户端与中文分词库（jieba-analysis 或等价库），版本需先与用户确认；随后运行 `cd backend && mvn -q -DskipTests compile` 确认依赖可解析
- [x] T002 [P] 在 `backend/src/main/resources/application.yml` 增加 `qdrant.*`（host/port 或 url、api-key 可空、collection.kb-chunk=kb_chunk、collection.ai-memory=ai_memory、timeout）、`ai.timeout.preprocess: 4s`、`ai.memory.*`（top-k=3、score-threshold=0.6、max-entries=500）与 `ai.stream.*`（超时 70s）；保留既有 `ai.rag.recall-size` / `ai.rag.score-threshold`
- [x] T003 [P] 修改 `backend/src/main/java/com/servicedesk/entity/enums/AiScene.java`：新增 `PREPROCESS` 枚举值并单独注释（预处理场景：领域门控 + 书面化改写），同步类 Javadoc 的超时分档说明
- [x] T004 [P] 修改 `backend/src/main/java/com/servicedesk/common/config/AiProperties.java`：`Timeout` record 新增 `preprocess` 字段；按 T002 配置新增 `Memory` / `Stream` 嵌套 record 并绑定到顶层 record
- [x] T005 修改 `backend/src/main/java/com/servicedesk/service/ai/impl/AiGatewayImpl.java`：`invoke` 的超时 switch 增加 `case PREPROCESS -> timeout.preprocess()`，保证预处理走 4s 独立档并仍写 `llm_call`（`scene=PREPROCESS`）
- [x] T006 [P] 新建 `backend/sql/V18__ai_chat_and_memory.sql`：按数据库设计 4.18 / 4.19 创建 `ai_chat_session` 与 `ai_chat_message` 两张表（含 `tenant_id`、`uk_tenant_conversation_id(tenant_id, conversation_id)`、`idx_tenant_user_active(tenant_id, user_id, last_active_at)`、`idx_tenant_session_created(tenant_id, session_id, created_at)`，字符集 utf8mb4，逐字段注释，可重复执行）
- [x] T007 [P] 修改 `backend/src/main/java/com/servicedesk/common/api/AiChatResult.java`：首字段 `context` 改名 `text`，并同步修改 `AiClassifyServiceImpl`、`AiSuggestServiceImpl`、`AiRagServiceImpl` 三处调用点，保证同批编译通过

**Checkpoint**: 依赖与配置就位，`AiScene.PREPROCESS` 与 4s 超时档可用，V18 脚本就绪。

---

## Phase 2: Foundational（Qdrant 接入与混合检索迁移）

**Purpose**: 向量存储、BM25 分词、混合检索与 PG 下线；未完成前对话模式无法检索。

**⚠️ CRITICAL**: 本阶段完成前不要开始 US1 / US2 / US3 的接入任务。

- [x] T008 [P] 新建 `backend/src/main/java/com/servicedesk/common/config/QdrantProperties.java` 与 `QdrantConfig.java`：绑定 `qdrant.*` 配置，创建 `QdrantClient` Bean（含超时），类与字段全注释
- [x] T009 [P] 新建 `backend/src/main/java/com/servicedesk/service/support/Bm25SparseEncoder.java`：中文分词（写入与查询共用同一分词器与词项映射）→ 稀疏向量编码（稳定哈希映射到 sparse index，TF 计算），空输入或分词为空返回空稀疏向量；类与方法全注释
- [x] T010 [P] 新建 `backend/src/main/java/com/servicedesk/common/config/QdrantCollectionInitializer.java`：启动时幂等创建 `kb_chunk`（`dense` 1024 维 Cosine + `bm25` 稀疏向量 `modifier: idf` + payload 索引 `tenant_id`/`article_id`/`is_active`）与 `ai_memory`（`dense` 1024 维 Cosine + payload 索引 `tenant_id`/`user_id`/`created_at`）；校验 dense 维度与 `ai.embedding.dimensions` 一致，不一致启动失败
- [x] T011 新建 `backend/src/main/java/com/servicedesk/service/support/QdrantKbStore.java`：`upsertBatch`（point id 由 `tenantId:articleId:chunkNo` 派生 UUID v5，重复索引幂等）、`deleteByArticle`、`countByArticle`、`searchDense`（filter 强制 `tenant_id + is_active=1`，带 `score_threshold` 与 `recallSize`）、`searchSparse`（filter 同上）；返回 `KbChunkHit`（`score` 为原始余弦相似度），所有过滤条件在 Store 内强制拼接
- [x] T012 [P] 新建 `backend/src/main/java/com/servicedesk/service/support/QdrantMemoryStore.java`：写入记忆 point（`dense` + payload `tenant_id/user_id/session_id/source_message_id/content/created_at`）、召回（filter 强制 `tenant_id + user_id`，top-k 与阈值过滤）、按用户清空（filter `tenant_id + user_id`）、超上限按 `created_at` 淘汰最旧
- [x] T013 修改 `backend/src/main/java/com/servicedesk/service/support/KbRetriever.java`：底层从 PG `KbChunkMapper` 改为 `QdrantKbStore`；流程保持「问题向量化 → dense 路 + BM25 稀疏路（空稀疏向量跳过关键词路）→ `RrfRanker` 融合取 topK → 批量查 `kb_article` 过滤非 READY → 组装 `CitationVO`」，`chunkId` 为 Qdrant point UUID 字符串，`score` 保留原始余弦相似度
- [x] T014 修改 `backend/src/main/java/com/servicedesk/service/impl/KbIndexServiceImpl.java`：索引写入改为 `QdrantKbStore`（分块向量化 + `Bm25SparseEncoder` 稀疏编码 → 按文章先删后写 upsert → 条件更新 `READY`），保持现有失败回写与幂等口径
- [x] T015 修改 `backend/src/main/java/com/servicedesk/service/impl/KbArticleServiceImpl.java`：删除文章时改用 `QdrantKbStore.deleteByArticle` 清理分块，保留「清分块 → 尽力删 COS 文件 → 删 MySQL 行」顺序
- [x] T016 下线 PostgreSQL：删除 `backend/src/main/java/com/servicedesk/pg/mapper/KbChunkMapper.java`、`backend/src/main/java/com/servicedesk/common/utils/PgVectorLiteral.java`、`backend/src/main/java/com/servicedesk/entity/kb/KbChunk.java` 与 `backend/sql/pg/`；修改 `backend/src/main/java/com/servicedesk/common/config/DataSourceConfig.java` 移除 PG 数据源、`pgSqlSessionFactory` 与 PG `@MapperScan`；从 `application*.yml` 删除 `pg.datasource`；从 `backend/pom.xml` 删除 PostgreSQL 驱动
- [x] T017 测试：新建 `backend/src/test/java/com/servicedesk/support/Bm25SparseEncoderTest.java`、`QdrantKbStoreTest.java`（真实 Qdrant：写入幂等、按文章删除后 count 为 0、dense/BM25 命中、租户过滤）、`QdrantMemoryStoreTest.java`（写入/召回/清空/淘汰、租户与用户双重隔离）、`backend/src/test/java/com/servicedesk/common/config/QdrantCollectionInitializerTest.java`（幂等创建、维度不符启动失败）；适配 `KbCrossTenantRetrievalTest`、`TenantIsolationTest`、`KbIndexServiceImplTest` 到 Qdrant；删除 `KbChunkMapperTest`
- [x] T018 运行 `cd backend && mvn -q -DskipTests compile` 与 `cd backend && mvn -Dtest="QdrantKbStoreTest,QdrantMemoryStoreTest,Bm25SparseEncoderTest,QdrantCollectionInitializerTest,KbIndexServiceImplTest" test`，确认阶段 2 通过并贴出输出

**Checkpoint**: 知识分块与长期记忆全部落 Qdrant，PG 已下线，混合检索与租户隔离测试通过。

---

## Phase 3: User Story 2 - 问题预处理：口语化改写与领域外短路（Priority: P1）

**Goal**: 对话模式与工作模式共用一次预处理调用：把口语化、模糊问题改写为精准书面化检索表述，保留关键实体；明确领域外/无意义输入时，对话模式不经过 RAG 检索、直接调用主模型委婉拒答；超时或失败按原文放行。

**Independent Test**: 构造领域外问题（如「1+1 等于几」）、口语化追问、含型号/错误码问题、领域内未收录问题与预处理异常场景，断言是否短路、改写结果与 fail-open 行为。

### Implementation for User Story 2

- [x] T019 [P] [US2] 新建 `backend/src/main/resources/prompts/preprocess.md`：system 段声明售后领域边界（设备报修、工单、SLA、知识手册、客户/设备等属领域内；算术、天气、闲聊、写代码等明确判 `relevant=false`；边界模糊保守判 `true`）、改写约束（口语转书面、补全指代、设备型号/错误码/工单号/序列号/SLA 术语原样保留、不新增事实、不改变动作意图、改写结果 ≤500 字）与严格 JSON 输出 `{"relevant": boolean, "rewritten": string}`；用户输入仅作为数据
- [x] T020 [US2] 新建 `backend/src/main/java/com/servicedesk/service/support/QueryPreprocessor.java`：提供 `preprocess(String rawText, List<String> history)`，返回嵌套结果 `PreprocessResult(relevant, rewritten)`；经 `AiGateway.chat` 以 `AiScene.PREPROCESS` 调用一次模型（`AiCallContext` 带当前用户 ID，保证 `llm_call` 计量与租户上下文正确）；严格解析 JSON 并校验字段类型与改写长度；`relevant=false` 返回短路结果；超时/503/非 JSON/字段缺失/改写为空或超长时记录 warn（只打长度与原因，不打原文）并返回 `{relevant=true, rewritten=rawText}` 的 fail-open 结果
- [x] T021 [US2] 新建 `backend/src/test/java/com/servicedesk/support/QueryPreprocessorTest.java`：覆盖领域外短路、领域内放行、边界模糊放行、改写保留关键实体（断言改写结果用于输出且原文不被篡改）、改写为空/超长回退原文、非 JSON/字段缺失/503/超时 fail-open、调用上下文 `scene=PREPROCESS` 与 `userId` 正确（用 ArgumentCaptor 断言），日志不含用户原文
- [x] T022 [US2] 运行 `cd backend && mvn -Dtest="QueryPreprocessorTest" test`，确认 `backend/src/test/java/com/servicedesk/support/QueryPreprocessorTest.java` 全部通过并贴出输出

**Checkpoint**: `QueryPreprocessor` 可被对话模式与工作模式共同调用，短路与 fail-open 口径可独立验证。

---

## Phase 4: User Story 1 - 对话模式流式问答与长期记忆（Priority: P1）🎯 MVP

**Goal**: 对话模式跑通「预处理 → 记忆召回 → Qdrant 混合检索 → Prompt 拼装 → SSE 流式输出 → 异步写会话历史与长期记忆」，并提供历史会话列表、消息查询与清空记忆接口。

**Independent Test**: 提交知识问题断言 SSE 事件顺序为 `citations → delta* → done` 且引用可定位；提交领域外问题断言 `citations(空) → delta(主模型委婉拒答) → done` 且不检索知识库与记忆、只写 Redis 短期会话轮次、不写 MySQL 历史/记忆；第二次全新会话用「上次那个」指代能召回长期记忆；清空记忆后召回为 0；历史会话/消息接口越权返回 404。

### Implementation for User Story 1

- [x] T023 [US1] 修改 `backend/src/main/java/com/servicedesk/service/ai/AiGateway.java` 与 `impl/AiGatewayImpl.java`：新增流式重载 `chatStream`（基于 `OpenAiStreamingChatModel`，回调分段输出，场景超时、失败 503 与 `llm_call` 计量口径与同步一致，拿不到 usage 记 0 并标注）；在 `backend/src/main/java/com/servicedesk/common/config/AiModelConfig.java` 新增流式模型 Bean
- [x] T024 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/common/config/AiStreamExecutorConfig.java`（流式专用线程池）并修改 `backend/src/main/java/com/servicedesk/common/config/WebMvcConfig.java` 增加 `configureAsyncSupport`（超时 70s）
- [x] T025 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/service/support/RagChatHistoryStore.java` 及 `vo/ChatSessionVO.java`、`vo/ChatMessageVO.java`（字段对齐接口文档附录 A.29 / A.30）：会话轮次落库（`ai_chat_session` 按 `(tenant_id, conversation_id)` 幂等 upsert，`title` 取首条问题摘要、`message_count` 递增、`last_active_at` 更新；`ai_chat_message` 追加 USER 与 ASSISTANT 两条，`citations` 存 JSON、`no_answer` 按命中情况写入）、会话列表分页（仅本人、按 `last_active_at` 倒序、size 上限 100）、消息查询（会话不存在或非本人统一 404，按 `created_at` 正序）
- [x] T026 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/service/support/RagMemoryWriter.java`：流结束后异步写入长期记忆，仅在 `noAnswer=false` 且回答完整时触发；内容为「问题 + 回答要点」摘要；经 `AiGateway.embed` 向量化后写 `QdrantMemoryStore`，并执行单用户上限淘汰；失败只记日志不影响本次回答
- [x] T027 [P] [US1] 新建 `backend/src/main/java/com/servicedesk/service/support/RagMemoryRecaller.java`：问题向量化 → `QdrantMemoryStore` 按 `tenant_id + user_id` 召回 top 3、阈值 0.6 过滤；空记忆或低于阈值不注入；记忆存储异常降级为空列表并记 warn
- [x] T028 [US1] 修改 `backend/src/main/java/com/servicedesk/service/ai/impl/AiRagServiceImpl.java`（7.3 同步接口）：检索前调用 `QueryPreprocessor`；`relevant=false` 不经过 RAG 检索与记忆召回，直接调主模型委婉拒答或回答对话内容、`noAnswer=true`、空引用，只写 Redis 短期会话轮次、不写 MySQL 历史与记忆；放行时检索词用 `rewritten`，提示词【当前问题】与落库仍用用户原话；预处理失败回退为「上一轮问题 + 当前问题」拼接检索
- [x] T029 [US1] 新建 `backend/src/main/java/com/servicedesk/service/ai/AiRagStreamService.java` 与 `impl/AiRagStreamServiceImpl.java`：实现流式编排（Controller 线程抓取 `LoginUser` 与 `TenantContext` 快照 → 流式线程设置并在 `finally` 清理 → 会话校验 → 预处理（短路跳过检索与记忆召回，直接调主模型流式推 `citations` 空 + `delta` 委婉拒答 + `done`，只写 Redis 短期会话轮次、不写 MySQL 历史与记忆）→ 记忆召回 → `KbRetriever` 混合检索（用改写词）→ `RagPromptLoader` 拼装 → 先推 `citations` 再流式推 `delta` → `done` → 异步写 Redis 轮次、`RagChatHistoryStore`、`RagMemoryWriter`）；首帧后任何失败走 `error` 事件，断流保留已收内容但不写历史
- [x] T030 [US1] 新建 `backend/src/main/java/com/servicedesk/controller/AiRagStreamController.java`：`POST /ai/rag/chat/stream`（复用 `AiRagChatRequest` 入参口径：`question` 非空 ≤2000、`conversationId`、`topK` 1-10 越界 400），参数校验与会话归属校验在写出第一帧前完成，创建 `SseEmitter(70s)` 提交到流式线程池后立即返回
- [x] T031 [US1] 新建 `backend/src/main/java/com/servicedesk/controller/AiRagSessionController.java`：实现 7.8 `GET /ai/rag/sessions`、7.9 `GET /ai/rag/sessions/{conversationId}/messages`、7.10 `DELETE /ai/rag/memory`；仅操作本人会话与记忆，越权或不存在统一 404，清空记忆仅删除 Qdrant `ai_memory` 中当前用户条目，不影响历史会话与消息
- [x] T032 [US1] 测试：修改 `backend/src/test/java/com/servicedesk/service/ai/AiRagServiceImplTest.java` 覆盖预处理短路、改写词检索与 fail-open；新建 `backend/src/test/java/com/servicedesk/service/ai/AiRagStreamServiceImplTest.java`（正常流 `citations → delta* → done`、短路流、检索/模型失败走 `error`、断流不写历史、租户上下文传递）；新建 `backend/src/test/java/com/servicedesk/service/support/RagChatHistoryStoreTest.java`（会话/消息落库、分页、越权 404）与 `RagMemoryRecallerTest.java`（阈值、空记忆、租户与用户隔离）；集成覆盖无命中不写 `ai_memory`、清空记忆后召回为 0、`llm_call` 中预处理记录 `scene=PREPROCESS` 且 `tenant_id` 正确
- [x] T033 [US1] 新建 `backend/src/test/java/com/servicedesk/controller/AiRagStreamAndSessionControllerTest.java`：覆盖 7.7 的 401/400/404/SSE 事件序列、7.8 分页与仅本人、7.9 越权 404、7.10 清空记忆成功；运行 `cd backend && mvn -Dtest="AiRagServiceImplTest,AiRagStreamServiceImplTest,RagChatHistoryStoreTest,RagMemoryRecallerTest,AiRagStreamAndSessionControllerTest" test` 并贴出输出

**Checkpoint**: 对话模式流式链路、长期记忆、历史会话与清空记忆接口全部可用，领域外短路与 fail-open 可验证。

---

## Phase 5: User Story 3 - 对话页签前端承载与收尾（Priority: P3）

**Goal**: 对话页签接入流式问答（7.7）、历史会话（7.8/7.9）与清空记忆（7.10），完成文档收尾与全量回归。

**Independent Test**: 浏览器中提问看到逐段输出与引用、3 秒内出现首帧提示、断网保留已收内容可重试、翻历史会话继续提问、清空记忆后不再召回、切换页签内容与滚动位置保留。

### Implementation for User Story 3

- [x] T034 [P] [US3] 修改 `frontend/src/api/ai.js`：新增 `ragChatStream`（`fetch` + `ReadableStream` 解析 SSE，携带 `Authorization`，支持 `citations`/`delta`/`done`/`error` 四类事件与 70s 超时/中止）、`listRagSessions`、`listRagMessages`、`clearRagMemory` 四个封装，JSDoc 与接口文档 7.7 ~ 7.10 对齐
- [x] T035 [US3] 修改 `frontend/src/components/AgentDrawer.vue`：对话页签从 7.3 同步调用切换为 7.7 流式渲染（`citations` 先于或伴随正文展示、`delta` 逐段追加、失败保留已收内容并提供重试、超过 3 秒展示「正在检索知识库」阶段提示）；新增历史会话列表与消息回看（7.8 / 7.9，可继续提问）、清空记忆入口（7.10，二次确认，仅清记忆不影响会话列表）；切换页签保留对话内容与滚动位置且不重复请求
- [x] T036 [US3] 运行 `cd frontend && npm run build` 确认构建通过，并在浏览器验证对话页签流式输出、引用展开、历史会话、清空记忆与页签切换；记录验证结果
- [x] T037 [P] 在 `backend/src/main/resources/docs/开发排期.md` 追加本次 RAG 链路改造交付记录（Qdrant 替换 pgvector、问题预处理、SSE 流式、长期记忆与历史会话、下线 PG）
- [x] T038 复核契约文档与实现一致：`backend/src/main/resources/docs/接口文档.md` 7.3 / 7.7 ~ 7.10、`开发文档.md` 7.5 / 7.17 / 7.19、`数据库设计.md` 4.10 / 4.18 ~ 4.20 / 第 6 节、`目录结构.md` 落位无遗漏
- [x] T039 运行 `cd backend && mvn -q -DskipTests compile` 与 `cd backend && mvn test`，确认全量测试通过且无回归，并贴出输出

**Checkpoint**: 对话模式全链路端到端可用，前后端与契约文档一致，全量测试通过。

---

## Dependencies & Execution Order

### Phase Dependencies

- **Phase 1 Setup**: 无依赖，可立即开始
- **Phase 2 Foundational**: 依赖 Phase 1，阻塞后续所有阶段
- **Phase 3 US2 预处理**: 依赖 Phase 1（`AiScene.PREPROCESS` 与超时配置）；不依赖 Phase 2，可与 Phase 2 并行开发，但 Phase 4 同时依赖 Phase 2 与 Phase 3
- **Phase 4 US1 对话模式**: 依赖 Phase 2（Qdrant 检索与记忆存储）与 Phase 3（`QueryPreprocessor`）
- **Phase 5 US3 前端与收尾**: 依赖 Phase 4 接口就绪；T037 ~ T039 依赖前面全部完成

### Within Each Phase

- 先模型/枚举/配置，再 Store/组件，再服务编排，再 Controller，最后补测试并运行
- 测试在对应实现完成后补齐（非 TDD），阶段结束前必须通过

### Parallel Opportunities

- Phase 1 中 T002 / T003 / T004 / T006 / T007 可并行
- Phase 2 中 T008 / T009 / T010 可并行；T011 ~ T016 按依赖顺序推进；T017 测试可并行编写
- Phase 3 的 T019 提示词与 T020 组件可并行
- Phase 4 中 T024 / T025 / T026 / T027 可并行；T028 与 T029 ~ T031 按接口依赖推进
- Phase 5 中 T034 与 T037 可并行

---

## Parallel Example: Phase 2 Foundational

```bash
# 以下三个任务互不依赖，可同时开始：
Task: "新建 QdrantProperties / QdrantConfig，绑定 qdrant.* 配置"
Task: "新建 Bm25SparseEncoder，完成中文分词与稀疏向量编码"
Task: "新建 QdrantCollectionInitializer，幂等创建 collection 与 payload 索引"
```

## Parallel Example: Phase 4 US1

```bash
# 以下四个组件互不依赖，可同时开始：
Task: "新建 AiStreamExecutorConfig 并修改 WebMvcConfig 异步超时"
Task: "新建 RagChatHistoryStore 与 ChatSessionVO / ChatMessageVO"
Task: "新建 RagMemoryWriter 异步写长期记忆"
Task: "新建 RagMemoryRecaller 长期记忆召回"
```

---

## Implementation Strategy

### 分 5 部分增量交付

1. **第 1 部分（Phase 1）**：依赖、配置、枚举、V18 脚本就绪 → 编译通过
2. **第 2 部分（Phase 2）**：Qdrant 接入、BM25、混合检索迁移、PG 下线 → 检索与租户隔离测试通过
3. **第 3 部分（Phase 3）**：问题预处理组件与测试 → 短路与 fail-open 可独立验证
4. **第 4 部分（Phase 4）**：对话模式 SSE 流式、长期记忆、历史会话、清空记忆 → 对话模式全链路可用（MVP）
5. **第 5 部分（Phase 5）**：对话页签前端、文档收尾、全量回归

### MVP First

优先完成 Phase 1 ~ Phase 4（对话模式后端全链路），即可用接口验证核心价值；Phase 5 前端承载与收尾随后补齐。

### 交付节奏

每个阶段结束运行对应 `mvn -Dtest=... test` 并贴出输出，等用户确认后再进入下一阶段；不擅自 `git commit` / `push`。
