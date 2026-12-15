# 实现方案：站内未读通知（私信未读红点）

**Branch**: `001-in-app-unread-notifications` | **Date**: 2026-12-14 | **Spec**: [spec.md](./spec.md)

**Input**: Feature specification from `specs/001-in-app-unread-notifications/spec.md`

## Summary

为私信补齐「未读红点」：后端新增 3.13 未读汇总、3.14 标记已读、3.15 票据、3.16 WebSocket 实时事件；未读状态由 `conversation_read` 已读游标派生，不落未读计数；消息落库与标记已读在事务提交后推送 `MESSAGE` / `READ`，推送失败只记日志；前端在侧栏「消息」与会话项展示红点，打开会话后按实际看到的最后一条消息推进游标，并支持断线重连与 20 秒轮询降级。

已完成的前置：`V14__conversation_read.sql` 已建表、`ConversationRead` 实体已存在、`spring-boot-starter-websocket` 与 Redis 依赖已在 `pom.xml`。尚缺 `ConversationReadMapper`、未读服务、WebSocket 通道与前端红点逻辑。

## 关键设计决策

- **未读只派生不计数**：`conversation_read` 只存已读游标，未读 = 存在他人发送且 `id > 游标` 的消息，避免计数漂移。
- **游标推进幂等**：单条 `INSERT ... ON DUPLICATE KEY UPDATE last_read_message_id = GREATEST(last_read_message_id, #{lastMessageId})`，只前进不后退，无需锁。
- **标记已读校验顺序**：参与方 404 → 消息归属 400 → UPSERT；只读会话不拦截，保证红点可清除。
- **未读汇总一条 SQL**：参与方 + `last_message_at IS NOT NULL` + `EXISTS`，按最后消息时间倒序返回会话 ID；不返回条数。
- **列表红点复用汇总**：前端用 3.13 的 `conversationIds` 映射会话项，不修改附录 A.23，也不在列表 VO 加派生字段。
- **票据鉴权**：`ws:ticket:{ticket}` 存 `userId`，TTL 60 秒，握手 `GETDEL` 单次消费；JWT 不进连接 URL。
- **白名单只放握手路径**：`/ws/notifications` 放行，`/ws/tickets` 仍走 `AuthInterceptor`；放行 `/ws/**` 会让票据接口拿不到登录用户。
- **提交后推送**：`TransactionSynchronization.afterCommit` 后推 `MESSAGE` / `READ`，无事务时立即推送；失败只记 `warn`。
- **连接管理**：单实例内存 `Map<userId, Set<session>>`，单用户最多 5 条、单帧 4KB、90 秒无帧关闭；预留 `closeUserSessions` 供 RC-009 顶号使用。
- **前端单例连接**：25 秒心跳、1→2→4→…30 秒退避、重连拉汇总、连续失败降级 20 秒轮询；401 停止连接并清红点。

## Technical Context

**Language/Version**: Java 17（后端）；JavaScript / Vue 3（前端）

**Primary Dependencies**: Spring Boot 3.5.16、Spring WebSocket、Spring Data Redis、MyBatis-Plus 3.5.18、JJWT 0.13.0、Lombok；Vue 3 + Pinia + Element Plus + axios；浏览器原生 WebSocket（不新增 npm 包）

**Storage**: MySQL 8（`conversation_read`、`conversation_message`、`conversation`）；Redis 7（一次性握手票据 `ws:ticket:{ticket}`，以及 RC-009 单点登录的会话指纹）；不涉及 PostgreSQL

**Testing**: JUnit 5 + AssertJ + Mockito + MockMvc；Mapper / Redis 测试跑真实 MySQL 8 与 Redis 7；前端 `npm run build` 与浏览器手测

**Target Platform**: Linux 服务端（单实例部署）+ 现代浏览器

**Project Type**: Web 应用（`backend/` + `frontend/`）

**Performance Goals**: 在线用户收到 `MESSAGE` 到红点可见 P95 < 1 秒；未读汇总接口 1 秒内返回；连接上限 5 条/用户，单帧 ≤ 4KB

**Constraints**: 不新增第三方依赖；票据一次性且 60 秒过期，不把 JWT 拼进 URL；WebSocket 不传输消息正文；连接表在单实例内存中维护；分页上限 100；不改变 3.8 ~ 3.12 与附录 A.23 的既有契约

**Scale/Scope**: 会话约 10 万/年、消息约 30 万/年；演示与本期部署为单机；会话列表 20 / 最大 100

## Constitution Check

*GATE: 编码前与设计完成后各核对一次。*

| 原则 | 结论 | 依据 |
| --- | --- | --- |
| I. 契约文档先行 | PASS | 接口文档 3.13 ~ 3.16 / 附录 A.26、开发文档 7.23.5 / 7.23.6、数据库设计 4.17 已定稿；RC-009 单点登录已同步，本方案不改契约 |
| II. 分层与依赖方向 | PASS | Controller 只绑定参数；未读业务在 `service`；票据/握手在 `security`；连接注册与推送在 `common/websocket` + `service/support/conversation`；不越层调用 Mapper |
| III. 统一错误与安全边界 | PASS | 非参与方统一 404，消息不属于会话 400，参数缺失 400；票据单次消费；日志不记录消息正文与完整票据 |
| IV. 时间、事务与幂等 | PASS | 游标用单条 UPSERT + `GREATEST` 保证只前进与幂等，不依赖读改写；推送在 `afterCommit` 执行；时间由数据库默认值维护 |
| V. 注释、命名与拆分纪律 | PASS | 新增类、方法、常量全部写中文注释；方法名使用 `get` / `mark` / `publish` / `send` / `close` 等既定动词 |
| 交付与技术约束 | PASS | 无新依赖、无新表（V14 已建表）、无枚举变更；单实例限制已写入风险与假设 |

**Post-design re-check**: PASS。设计未引入越权读、跨库事务或新契约；所有失败路径均落在 400 / 401 / 404 / 503 既有口径内。

## Project Structure

### Documentation (this feature)

```text
specs/001-in-app-unread-notifications/
├── spec.md      # 特性规格
├── plan.md      # 本文件
└── tasks.md     # 任务清单（/speckit-tasks 输出）
```

### Source Code（仓库根）

```text
backend/
├── src/main/java/com/servicedesk/
│   ├── common/websocket/
│   │   ├── WebSocketConfig.java              # 注册 /ws/notifications 与容器空闲超时
│   │   └── NotificationWebSocketHandler.java # 连接注册、PING/PONG、按用户推送
│   ├── security/
│   │   ├── WsTicketStore.java                # Redis 一次性票据（签发 / GETDEL 消费）
│   │   └── WsHandshakeInterceptor.java       # 握手票据校验，失败返回 401
│   ├── controller/
│   │   ├── ConversationController.java       # 修改：新增 3.13 / 3.14
│   │   └── WsTicketController.java           # 新增：3.15 票据
│   ├── service/
│   │   ├── ConversationUnreadService.java    # 新增：未读汇总与标记已读
│   │   ├── WsTicketService.java              # 新增：票据签发
│   │   ├── impl/
│   │   │   ├── ConversationUnreadServiceImpl.java
│   │   │   └── WsTicketServiceImpl.java
│   │   └── support/conversation/
│   │       └── ConversationNotificationPublisher.java # afterCommit 推送 MESSAGE / READ
│   ├── dto/request/conversation/
│   │   └── ConversationReadRequest.java      # 3.14 入参
│   ├── vo/
│   │   ├── UnreadSummaryVO.java              # 附录 A.26
│   │   └── WsTicketVO.java                   # 3.15 出参
│   ├── entity/ConversationRead.java          # 已存在，无需修改
│   └── mapper/ConversationReadMapper.java    # 新增：UPSERT + 未读会话 ID 查询
├── src/main/resources/
│   ├── application.yml                       # 修改：app.ws.allowed-origins / ticket-ttl
│   └── docs/                                 # 契约文档，本方案不改
└── src/test/java/com/servicedesk/
    ├── controller/ConversationControllerTest.java      # 修改：补 3.13 / 3.14
    ├── controller/WsTicketControllerTest.java          # 新增
    ├── mapper/ConversationReadMapperTest.java          # 新增（真实 MySQL）
    ├── service/impl/ConversationUnreadServiceImplTest.java
    ├── service/impl/WsTicketServiceImplTest.java
    ├── security/WsTicketStoreTest.java                 # 新增（真实 Redis）
    ├── security/WsHandshakeInterceptorTest.java
    └── common/websocket/NotificationWebSocketHandlerTest.java

frontend/
├── src/
│   ├── api/conversations.js                  # 修改：补 unreadSummary / markRead
│   ├── api/ws.js                             # 新增：换取票据
│   ├── realtime/notificationSocket.js        # 新增：单例连接、重连、心跳、轮询降级
│   ├── stores/notifications.js               # 新增：未读会话集合
│   ├── layouts/AppLayout.vue                 # 修改：侧栏「消息」红点
│   ├── views/MessagesView.vue                # 修改：会话项红点、打开即标记已读
│   ├── components/ConversationThread.vue     # 修改：按最后可见消息推进游标
│   ├── components/TicketMessageDrawer.vue    # 修改：工单入口同样标记已读
│   └── App.vue                               # 修改：401 时停止长连接并清红点
```

**Structure Decision**: 采用现有单体分层结构。WebSocket 配置、握手票据与连接注册属于基础设施（`common/websocket`、`security`）；未读业务放 `service`，推送编排放 `service/support/conversation`，不新增顶层包。前端沿用现有 Pinia + axios 结构，实时连接抽成单例模块，避免每个页面各建一条连接。

## 模块协作与验证安排

### 模块协作

| 链路 | 协作方式 |
| --- | --- |
| 未读汇总 | `ConversationController` → `ConversationUnreadService` → `ConversationReadMapper`（一条 `EXISTS` SQL）→ `UnreadSummaryVO` |
| 标记已读 | `ConversationController` → 参与方 404 / 消息归属 400 → Mapper UPSERT → 提交后 `READ` 推送 |
| 消息推送 | `ConversationServiceImpl` → `ConversationNotificationPublisher` → `NotificationWebSocketHandler` → 接收方连接 |
| 握手 | `WsTicketController` → `WsTicketService` → `WsTicketStore`；握手时 `WsHandshakeInterceptor` 消费票据后交给 Handler |

**数据放置**：游标落 MySQL `conversation_read`；握手票据落 Redis `ws:ticket:{ticket}`；连接表只在进程内存维护（单实例前提）。

### 验证安排

| 层 | 验证方式 | 通过标准 |
| --- | --- | --- |
| 数据层 | `ConversationReadMapperTest`（真实 MySQL） | 首次写入、前进、回退不覆盖、重复幂等、未读筛选正确 |
| 服务层 | `ConversationUnreadServiceImplTest`（Mockito） | 404 / 400 / 幂等 / 只读可标记 / 汇总装配正确 |
| 接口层 | `ConversationControllerTest`、`WsTicketControllerTest`（MockMvc） | 3.13 / 3.14 / 3.15 的 200 / 400 / 401 / 404 与契约一致 |
| 实时层 | `WsTicketStoreTest`（真实 Redis）、握手 / Handler / Publisher 测试 | 票据单次消费与 TTL、`PING → PONG`、连接上限、提交后推送与回滚不推送 |
| 前端 | `npm run build` + 各故事验收任务 | 红点点亮、打开清除、双标签同步、断线补齐、只读清除均符合描述 |
| 全量门禁 | `cd backend && mvn test` | 全绿后才能进入下一故事 |

## Complexity Tracking

无违规项，无需说明。
