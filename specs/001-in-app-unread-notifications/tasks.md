---
description: "Task list for 站内未读通知（私信未读红点）"
---

# Tasks: 站内未读通知（私信未读红点）

**Input**: Design documents from `specs/001-in-app-unread-notifications/`

**Prerequisites**: [plan.md](./plan.md)、[spec.md](./spec.md)；契约以 `backend/src/main/resources/docs/` 的接口文档 3.13 ~ 3.16、开发文档 7.23.5 / 7.23.6、数据库设计 4.17 为准

**Tests**: 按项目宪章「写完功能补该功能测试」执行；后端测试跑真实 MySQL 8 / Redis 7，前端以 `npm run build` 与各故事验收任务中的可观察结果为准。

**Organization**: 按用户故事分组，基础层完成后各故事可独立实现与验证。

## Format: `[ID] [P?] [Story] Description`

- **[P]**: 可并行（不同文件、无未完成依赖）
- **[Story]**: 所属用户故事（US1 ~ US5）
- 每个任务均给出精确文件路径
- **完成依据**：实现任务以「编译通过 + 对应测试通过 + 契约字段 / 路径与 plan 一致」为准；验收任务以描述中列出的可观察结果为准，禁止只写「完善功能」

## Path Conventions

- 后端：`backend/src/main/java/com/servicedesk/`、`backend/src/test/java/com/servicedesk/`
- 前端：`frontend/src/`
- 契约与脚本：`backend/src/main/resources/docs/`、`backend/sql/`

---

## Phase 1: Setup

**Purpose**: 确认前置条件与配置项，不涉及业务逻辑。

- [x] T001 确认 `backend/sql/V14__conversation_read.sql` 已在本地执行（`SHOW CREATE TABLE conversation_read` 含 `uk_conversation_user`），并确认 `backend/pom.xml` 已含 `spring-boot-starter-websocket` 与 `spring-boot-starter-data-redis`
- [x] T002 [P] 在 `backend/src/main/resources/application.yml` 增加 `app.ws.allowed-origins`（默认 `*`，生产可收紧）与 `app.ws.ticket-ttl-seconds`（默认 60）
- [x] T003 [P] 在 `frontend/src/api/conversations.js` 补 `unreadSummary()`、`markRead(id, lastMessageId)`，并新增 `frontend/src/api/ws.js` 封装 `POST /ws/tickets`

---

## Phase 2: Foundational (Blocking Prerequisites)

**Purpose**: 未读游标读写、3.13 / 3.14 接口、票据与 WebSocket 通道、事务后推送。完成后所有用户故事才可开始。

**⚠️ CRITICAL**: 本阶段未完成前，任何用户故事都无法独立验收。

- [x] T004 新增 `backend/src/main/java/com/servicedesk/mapper/ConversationReadMapper.java`：`upsertLastReadMessageId(conversationId, userId, lastMessageId)` 使用 `INSERT ... ON DUPLICATE KEY UPDATE last_read_message_id = GREATEST(last_read_message_id, #{lastMessageId})`；`selectUnreadConversationIds(userId)` 按参与方 + `last_message_at IS NOT NULL` + `EXISTS` 他人消息实现。`conversation_id`、`user_id` 非空且组成唯一键；`last_read_message_id` 非空默认 0，写入取 `GREATEST` 保证只前进
- [x] T005 [P] 新增 `backend/src/main/java/com/servicedesk/vo/UnreadSummaryVO.java`（`hasUnread` 为布尔、`conversationIds` 为按最后消息时间倒序的 number[]）与 `backend/src/main/java/com/servicedesk/dto/request/conversation/ConversationReadRequest.java`（`lastMessageId` 必填）
- [x] T006 新增 `backend/src/main/java/com/servicedesk/service/ConversationUnreadService.java` 与 `service/impl/ConversationUnreadServiceImpl.java`：`getUnreadSummary()` 返回 3.13；`markRead(conversationId, request)` 顺序为参与方 404 → 消息归属 400 → UPSERT，只读会话不拦截；游标写入用 `GREATEST` 保证只前进、不后退
- [x] T007 修改 `backend/src/main/java/com/servicedesk/controller/ConversationController.java`：新增 `GET /conversations/unread` 与 `POST /conversations/{id}/read`，只做参数绑定与响应包装
- [x] T008 [P] 新增 `backend/src/main/java/com/servicedesk/vo/WsTicketVO.java` 与 `backend/src/main/java/com/servicedesk/security/WsTicketStore.java`：票据格式 `wst_` + 随机串，Redis 键 `ws:ticket:{ticket}` 存 `userId`，TTL 取自 `app.ws.ticket-ttl-seconds`，消费用 `getAndDelete` 保证单次
- [x] T009 新增 `backend/src/main/java/com/servicedesk/service/WsTicketService.java`、`service/impl/WsTicketServiceImpl.java` 与 `controller/WsTicketController.java`：实现 `POST /ws/tickets`，返回 `ticket` 与 `expiresIn`
- [x] T010 新增 `backend/src/main/java/com/servicedesk/common/websocket/NotificationWebSocketHandler.java` 与 `common/websocket/WebSocketConfig.java`：按用户维护 `Set<WebSocketSession>`，单用户最多 5 条（超出关闭最旧），只接受 `PING` 并回 `PONG`，单帧 4KB，容器空闲 90 秒关闭，提供 `sendToUser(userId, payload)` 与 `closeUserSessions(userId)`
- [x] T011 新增 `backend/src/main/java/com/servicedesk/security/WsHandshakeInterceptor.java` 并修改 `common/config/WebMvcConfig.java`：握手消费票据换取 `userId`，失败设置 401 并拒绝；MVC 白名单只放行 `/ws/notifications`，不得放行 `/ws/**`
- [x] T012 新增 `backend/src/main/java/com/servicedesk/service/support/conversation/ConversationNotificationPublisher.java` 并修改 `service/impl/ConversationServiceImpl.java`：消息发送事务 `afterCommit` 后向接收方推 `MESSAGE`（不推给发送方），无活动事务时立即推送，推送异常只记 `warn`
- [x] T013 修改 `backend/src/main/java/com/servicedesk/service/impl/ConversationUnreadServiceImpl.java`：标记已读事务 `afterCommit` 后向本人全部连接推 `READ`，失败只记 `warn`
- [x] T014 [P] 新增 `backend/src/test/java/com/servicedesk/mapper/ConversationReadMapperTest.java`（真实 MySQL）：首次插入、游标前进、回退不覆盖、重复调用幂等、未读筛选排除自己消息与无消息会话
- [x] T015 [P] 新增 `backend/src/test/java/com/servicedesk/service/impl/ConversationUnreadServiceImplTest.java` 并扩展 `backend/src/test/java/com/servicedesk/controller/ConversationControllerTest.java`：404 / 400 / 幂等 / 只读可标记 / 汇总装配
- [x] T016 [P] 新增 `backend/src/test/java/com/servicedesk/security/WsTicketStoreTest.java`（真实 Redis）、`security/WsHandshakeInterceptorTest.java`、`common/websocket/NotificationWebSocketHandlerTest.java`、`service/support/conversation/ConversationNotificationPublisherTest.java`：票据单次消费与 TTL、握手 401、`PING → PONG`、连接上限、提交后推送与回滚不推送

**Checkpoint**: 3.13 / 3.14 / 3.15 / 3.16 后端闭环与测试就绪，可开始前端故事。

---

## Phase 3: User Story 1 - 新私信到达时看到未读红点 (Priority: P1) 🎯 MVP

**Goal**: 在线收到新私信时，侧栏「消息」与会话项立即出现红点，不依赖手动刷新。

**Independent Test**: `rep1` 向 `eng1` 发消息，`eng1` 不刷新页面，侧栏与会话项出现红点，且 WebSocket 帧不含消息正文（quickstart 场景 A、C）。

- [x] T017 [US1] 新增 `frontend/src/stores/notifications.js`：维护 `unreadConversationIds`、`hasUnread`，提供 `refreshSummary()`（调用 3.13）与 `applyMessageEvent(event)`；红点只表达存在性，不存数字
- [x] T018 [US1] 新增 `frontend/src/realtime/notificationSocket.js`：登录后换取 3.15 票据并连接 `/ws/notifications`，处理 `PONG` 与 `MESSAGE`，提供 `start()` / `stop()` 单例入口
- [x] T019 [US1] 修改 `frontend/src/layouts/AppLayout.vue`：挂载时启动连接并拉取未读汇总，侧栏「消息」菜单显示红点；`onBeforeUnmount` 停止连接
- [x] T020 [US1] 修改 `frontend/src/views/MessagesView.vue`：进入页面刷新 3.13，按 `conversationIds` 在会话项右上角显示红点；收到 `MESSAGE` 时若会话不在列表则刷新列表
- [ ] T021 [US1] 验收（待浏览器手测）：`rep1` 向 `eng1` 发私信后，`eng1` 不刷新页面即出现侧栏与会话项红点；`eng1` 自己发送的消息不点亮红点；WebSocket 帧不含消息正文

**Checkpoint**: 新消息提醒可用；红点清除依赖 US2。

---

## Phase 4: User Story 2 - 进入会话后红点消失 (Priority: P1)

**Goal**: 打开会话看到最新消息后，自动推进已读游标，会话红点与侧栏红点按剩余未读正确变化。

**Independent Test**: 构造 2 个未读会话，依次进入查看，会话红点逐个消失，全部读完后侧栏红点消失（quickstart 场景 B）。

- [x] T022 [US2] 修改 `frontend/src/components/ConversationThread.vue`：首次加载、轮询与发送后，在页面可见时用实际看到的最后一条消息 ID 调用 3.14；成功后向父组件 `emit('read', { conversationId, lastMessageId })`
- [x] T023 [US2] 修改 `frontend/src/views/MessagesView.vue`：监听 `read` 事件，将该会话从 `unreadConversationIds` 移除，全部读完时侧栏红点同步消失；进入无消息会话不调用 3.14
- [x] T024 [US2] 修改 `frontend/src/components/TicketMessageDrawer.vue`：工单入口打开且可见时同样推进游标，优先使用消息返回的 `conversationId`
- [ ] T025 [US2] 验收（待浏览器手测）：构造 2 个未读会话，依次进入查看，会话项红点逐个消失，全部读完后侧栏红点消失；重复进入与游标回退请求均不报错、红点不复活

**Checkpoint**: US1 + US2 构成红点完整闭环，可作为 MVP 交付。

---

## Phase 5: User Story 3 - 同浏览器多标签页已读状态一致 (Priority: P2)

**Goal**: 一个标签页读完，另一个标签页的红点在同步延时内消失；被顶号端按 401 清理登录态。

**Independent Test**: 同一浏览器两个标签页打开消息中心，标签页 A 读完，标签页 B 红点在 5 秒内消失（quickstart 场景 D）。

- [x] T026 [US3] 修改 `frontend/src/stores/notifications.js` 与 `frontend/src/realtime/notificationSocket.js`：处理 `READ` 事件移除对应会话红点，重复事件幂等
- [ ] T027 [US3] 验收（待浏览器手测）：同一浏览器两个标签页打开消息中心，标签页 A 读完某会话后，标签页 B 红点在 5 秒内消失；同一账号在另一浏览器登录后，旧窗口下一次请求 401、长连接停止且红点清空

**Checkpoint**: 多标签页已读一致；跨设备不再并发存在。

---

## Phase 6: User Story 4 - 断线期间的消息重连后补齐 (Priority: P2)

**Goal**: 实时连接中断期间产生的未读，在恢复后 30 秒内补齐；实时通道持续不可用时由 20 秒轮询兜底。

**Independent Test**: 断开连接后由另一账号发消息，恢复连接，红点在 30 秒内出现；阻断 WebSocket 时 20 秒轮询仍能点亮（quickstart 场景 E）。

- [x] T028 [US4] 修改 `frontend/src/realtime/notificationSocket.js`：断线按 1s → 2s → 4s → … 上限 30s 指数退避重连，重连成功先调用 3.13 汇总补齐
- [x] T029 [US4] 修改 `frontend/src/realtime/notificationSocket.js`：连续 3 次连接失败后启动 20 秒轮询，连接恢复即停止；`sd:unauthorized` 或登出时停止全部定时器
- [ ] T030 [US4] 验收（待浏览器手测）：断网或断开 WebSocket 后由另一账号发消息，恢复连接后 30 秒内红点出现；阻断 WebSocket 时 20 秒轮询仍能点亮；断线期间不重复计数、重连后不出现红点闪烁

**Checkpoint**: 离线不漏提醒，推送不可用时可降级。

---

## Phase 7: User Story 5 - 只读会话仍可清除未读 (Priority: P3)

**Goal**: 工单终态或关系失效导致的只读会话，仍能查看历史并清除红点，但发送被拒绝。

**Independent Test**: 只读会话存在未读，打开后红点消失，发送提示「会话已关闭」（quickstart 场景 F）。

- [x] T031 [US5] 在 `backend/src/test/java/com/servicedesk/service/impl/ConversationUnreadServiceImplTest.java` 补用例：只读会话标记已读返回成功、不触发 409；游标正常前进
- [x] T032 [US5] 修改 `frontend/src/components/ConversationThread.vue`（只读分支）：`readonly` 时跳过发送但照常调用 3.14；验收：只读会话存在未读，打开后红点消失，发送提示「会话已关闭」

**Checkpoint**: 只读会话红点不会永久残留。

---

## Phase 8: Polish & Cross-Cutting Concerns

**Purpose**: 全量回归、构建与安全收尾。

- [x] T033 [P] 执行 `cd backend && mvn test`，全量通过；失败用例按功能修正，禁止跳过
- [x] T034 [P] 执行 `cd frontend && npm run build`，构建通过
- [ ] T035 完成全量走查（浏览器手测待做；开发排期第 8 节记录已完成）：新消息红点、打开清除、双标签同步、断线补齐、只读清红点、票据单次消费与 60 秒过期、越权 404、消息不属于会话 400；检查日志不含消息正文与完整票据、`conversation_read` 游标单调不减；在 `backend/src/main/resources/docs/开发排期.md` 第 8 节补一条落地记录

---

## Dependencies & Execution Order

### Phase Dependencies

- **Setup (Phase 1)**: 无依赖，可立即开始
- **Foundational (Phase 2)**: 依赖 Setup；**阻塞全部用户故事**
- **User Stories (Phase 3 ~ 7)**: 均依赖 Foundational
  - US1 → US2 可顺序交付，构成 MVP
  - US3 依赖 US1 + US2
  - US4 依赖 US1
  - US5 依赖 US2
- **Polish (Phase 8)**: 依赖所需故事完成

### Within Each User Story

- 后端 Mapper / 服务 / 接口先于前端调用
- 前端 store 先于页面接入
- 验收场景通过后再进入下一优先级

### Parallel Opportunities

- T002 / T003 可并行
- T004 / T005 / T008 可并行（不同文件）
- T014 / T015 / T016 三组测试可并行
- US3、US4、US5 在 US1 + US2 完成后可由不同人并行推进

---

## Parallel Example: Foundational

```bash
# 数据层与出参可并行：
Task: "新增 ConversationReadMapper（UPSERT + 未读查询）"
Task: "新增 UnreadSummaryVO 与 ConversationReadRequest"

# 测试三组可并行：
Task: "ConversationReadMapperTest（真实 MySQL）"
Task: "ConversationUnreadServiceImplTest + ConversationControllerTest"
Task: "WsTicketStoreTest + 握手 / Handler / Publisher 测试"
```

---

## Implementation Strategy

### MVP First

1. 完成 Setup + Foundational
2. 完成 US1（点亮红点）
3. 完成 US2（打开清除）
4. **STOP and VALIDATE**：按 quickstart 场景 A ~ C 验收
5. 再推进 US3 / US4 / US5

### Incremental Delivery

1. Foundational → 后端 3.13 ~ 3.16 可独立用 Postman / Redis 验证
2. US1 → 演示「新消息立即红点」
3. US2 → 演示「打开即已读」
4. US3 → 演示「双标签同步」
5. US4 → 演示「断线重连补齐」
6. US5 → 演示「只读会话清红点」

---

## Notes

- 所有任务均含精确文件路径；同一文件的任务不得并行
- 测试任务失败必须先修正实现，禁止删测试或跳过
- WebSocket 帧不得包含消息正文；日志不得包含完整票据
- 单实例内存连接表是本期约束，多实例改造不在本任务范围
