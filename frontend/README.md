# 智维工单 · 前端

Vue 3 + Vite + Pinia + Vue Router + Element Plus，对齐 `design/` 效果图与 `开发文档.md` 第 6 章页面清单。

当前状态分两类：

- **已接真实接口**：登录（企业编码 + 账号密码 / 邮箱验证码）、注册（邮箱验证码，注册成功即登录）、工作台、工单列表、建单（含 AI 分类定级 7.1、附件上传与清理）、工单详情（含时间线、处理记录、编辑、派单、状态流转、取消、评价、SLA、AI 知识建议 7.2）、知识库（文章 CRUD、上传文档、重建索引）、客户与设备、用户管理、团队管理、SLA 策略、消息中心（未读红点 + WebSocket 实时推送，断线降级轮询）、平台租户管理（列表 / 开通 / 详情 / 启停）、Agent 抽屉对话页签（流式知识问答 7.7、引用展开、历史会话 7.8 / 7.9、清空记忆 7.10、首帧超时阶段提示与断流重试）。
- **页面原型**：运营报表，数据仍来自 `src/mock/prototype.js`；Agent 的工具编排（7.4-7.6）后端未实现，抽屉「工作」页签当前为待接入占位，仅提供「对话」页签。

## 1. 本地开发

前提：后端已在 `http://127.0.0.1:8080` 启动（context-path 为 `/api`）。

```bash
cd frontend
npm install
npm run dev          # http://127.0.0.1:5173
```

开发服务器把 `/api` 代理到 `http://127.0.0.1:8080`（见 `vite.config.js`），因此前端代码里只写相对路径 `/api`，不出现后端地址。


### 演示账号

开发库删库重建后由 `backend/sql/V16__seed_platform.sql` 预置平台租户与系统管理员，企业账号由平台管理员在「租户管理」中开通：

| 企业编码 | 账号 | 角色 |
| --- | --- | --- |
| `platform` | `admin` | 平台管理员 |
| 开通租户时填写的 `code` | 开通时填写的管理员登录名 | 租户管理员 |

平台管理员密码见 `V16__seed_platform.sql` 注释；租户管理员密码为开通时设置的值。平台管理员只管理租户生命周期，登录后进入「租户管理」，不能访问租户业务页面。

## 2. 页面进度对照

| 路由 | 页面 | 状态 | 数据来源 / 依赖接口 |
| --- | --- | --- | --- |
| `/login` | P-01 登录 | 已实现 | 企业编码 + `POST /api/auth/login`；邮箱模式 `POST /api/auth/email/code`、`/api/auth/login/email` |
| `/register` | P-12 注册 | 已实现 | `POST /api/auth/email/code`、`POST /api/auth/register`，注册成功即登录 |
| `/dashboard` | P-02 工作台 | 已实现 | `GET /api/dashboard`（按角色裁剪） |
| `/tickets` | P-03 工单列表 | 已实现 | `GET /api/tickets` |
| `/tickets/new` | P-05 建单 | 已实现 | `POST /api/tickets`、`POST/DELETE /api/files`、`POST /api/ai/tickets/classify` |
| `/tickets/:id` | P-04 工单详情 | 已实现 | `GET /api/tickets/{id}`、`/events`、`/feedback`、`/assign`、`/status`、`/cancel`、`/comments`、`/messages`；`PUT /api/tickets/{id}`；`POST /api/ai/tickets/{id}/suggest`；派单选人用 `GET /api/engineers` |
| `/messages` | P-15 消息中心 | 已实现 | `GET /api/conversations`、`/contacts`、`/{id}/messages`、`/unread`；`POST /api/conversations/{id}/messages`、`/direct`；`POST /api/tickets/{id}/messages`；未读红点走 `GET /api/conversations/unread` + WebSocket `/api/ws/notifications` |
| `/kb` | P-06 知识库列表 | 已实现 | `GET/POST /api/kb/articles`、`/upload`、`/{id}/index` |
| `/kb/new`、`/kb/:id` | P-07 知识文章编辑 | 已实现 | `GET/PUT/DELETE /api/kb/articles/{id}`，抽屉形式，路由决定开关状态 |
| `/reports` | P-08 运营报表 | 原型 | R-01 / AI-04 未实现 |
| `/admin/assets` | P-11 客户与设备 | 已实现 | `/api/admin/customers`、`/api/admin/devices` |
| `/admin/users` | P-09 用户管理 | 已实现 | `/api/admin/users` |
| `/admin/teams` | P-10 团队管理 | 已实现 | `/api/admin/teams` |
| `/admin/sla` | SLA 策略 | 已实现 | `/api/admin/sla-policies` |
| `/platform/tenants` | 平台租户管理 | 已实现 | `GET/POST /api/platform/tenants`、`/{id}`、`/{id}/status`；仅 `PLATFORM_ADMIN` 可见 |
| `/403` | 无权限 | 已实现 | — |
| 全局 | C-01 Agent 抽屉 | 对话页签已实现，工作页签待接入 | `POST /api/ai/rag/chat/stream`（7.7 SSE 流式、引用、阶段提示、断流重试）、`GET /api/ai/rag/sessions`（7.8 历史会话）、`GET /api/ai/rag/sessions/{conversationId}/messages`（7.9 消息回看）、`DELETE /api/ai/rag/memory`（7.10 清空记忆）；工具编排 7.4-7.6 未实现 |

登录页的企业编码、演示账号面板、顶栏角色菜单、路由守卫（`meta.roles` + 平台/租户分支）与 401 自动回登录均已接通。

### 原型页面的交互边界

- 报表的指标、趋势与 NL2SQL 返回固定演示结果，不调用模型（R-01 / AI-04 未实现）。

### 已知边界（不是前端可以绕过的）

- **客户/设备下拉仅主管与管理员可用**：后端客户档案查询限定 `SUPERVISOR`/`ADMIN`，报修人与工程师建单时改为填写客户 ID（演示数据 1-30）。
- **附件上传依赖 COS**：`storage.cos.secret-id/secret-key`（环境变量 `TENCENTCLOUD_SECRET_ID` / `TENCENTCLOUD_SECRET_KEY`）未配置时后端返回 503，页面会提示失败，但不阻塞建单。
- **平台管理员不订阅私信**：平台账号只管理租户生命周期，前端不启动未读轮询与 WebSocket，避免对业务接口产生无意义的 403。
- **Agent 工作模式未实现**：抽屉「工作」页签为待接入占位，查工单 / 建单等工具（7.4-7.6）待后端补齐；「对话」页签走 7.7 流式接口。
- **导航不设「知识问答」菜单**：问答入口统一在右下角 Agent 抽屉，避免与知识库维护页混淆。

## 3. 构建

```bash
cd frontend
npm run build        # 输出 dist/
```

产物结构：`index.html` + `assets/`（`vendor-vue`、`vendor-element` 单独拆包，便于 nginx 长期缓存）。

## 4. 部署到 nginx

仓库根目录的 `deploy/` 是一套**自包含的本机 nginx**：不需要你先装 nginx，也不用去找系统里的 nginx 目录。

```
deploy/
├── nginx.conf            # 唯一配置事实源（80 端口、/api 反代、SPA 回落、静态缓存）
├── start-nginx.ps1       # 启动 / 重载 nginx
├── stop-nginx.ps1        # 停止 nginx
├── deploy-frontend.ps1   # 构建 + 同步产物 + 重载
└── nginx/                # 运行时（不入库）：nginx.exe、conf、logs、html\servicedesk-ai
```

### 4.1 首次准备（只做一次）

`nginx/` 里的二进制不入库，从机器上任意一个 nginx 发行版复制过去即可（本项目已从本机已有的 nginx 复制完成）：

```powershell
copy <任意 nginx 目录>\nginx.exe d:\servicedesk-ai\deploy\nginx\
xcopy <任意 nginx 目录>\conf d:\servicedesk-ai\deploy\nginx\conf\ /E /I /Y
```

然后启动后端（必须监听 `127.0.0.1:8080`，context-path `/api`），例如 IDEA 里运行 `ServiceDeskApplication` 或：

```bash
cd backend && mvn spring-boot:run
```

### 4.2 发布与启动

```powershell
# 构建前端 + 拷贝到 deploy\nginx\html\servicedesk-ai + 重载（未启动时只提示）
powershell -ExecutionPolicy Bypass -File deploy\deploy-frontend.ps1

# 启动（已在运行则 reload），随后访问 http://localhost/
powershell -ExecutionPolicy Bypass -File deploy\start-nginx.ps1

# 停止
powershell -ExecutionPolicy Bypass -File deploy\stop-nginx.ps1
```

日志在 `deploy/nginx/logs/`（`error.log`、`access.log`）。

### 4.3 换到 Linux / 别的 nginx

配置只有 `deploy/nginx.conf` 一个文件：拷到 `/etc/nginx/conf.d/servicedesk-ai.conf` 时把 `root html/servicedesk-ai;` 改成实际目录（如 `/usr/share/nginx/html/servicedesk-ai`），并去掉 `deploy/nginx/` 的 `-p` 前缀依赖即可。

要点（已写在配置文件注释里）：

- `location /api/` 的 `proxy_pass` **不带 URI**（`http://127.0.0.1:8080`），否则 `/api` 前缀会被吃掉；
- 前端是 history 路由，`try_files $uri $uri/ /index.html` 必须有，否则刷新 `/tickets` 会 404；
- `client_max_body_size 25m` 要大于后端 `spring.servlet.multipart.max-request-size`；
- 登录限流按客户端 IP：若要让后端识别真实 IP，需同时设置后端 `TRUST_PROXY=true`（仅可信代理后开启）。

### 4.4 验证

```powershell
curl.exe -I http://localhost/          # 200，返回 index.html
curl.exe -I http://localhost/tickets   # 200，history 回落
curl.exe -s http://localhost/api/auth/login -H "Content-Type: application/json" -d "{\"username\":\"admin\",\"password\":\"Sd123456\"}"
```

## 5. 目录结构

```
frontend/
├── nginx/servicedesk-ai.conf   # 站点配置（含 /api 反向代理与缓存策略）
├── src/
│   ├── api/                    # axios 实例与各模块接口封装（含租户管理 tenants.js）
│   ├── components/             # 状态/紧急度/SLA 标签、趋势图、Agent 抽屉、原型徽标
│   ├── mock/                   # 报表原型数据（R-01 未实现，其余页面均已接真实接口）
│   ├── layouts/                # 侧边栏 + 顶栏布局（平台管理员菜单单独裁剪）
│   ├── router/                 # 路由表与角色守卫（平台 / 租户分支）
│   ├── stores/                 # 登录态与未读状态
│   ├── styles/                 # 设计令牌与 Element Plus 主题覆盖
│   ├── utils/                  # 字典、时间与 SLA 格式化
│   └── views/                  # 页面（platform/ 为平台侧租户管理）
└── vite.config.js
```
