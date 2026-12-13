# TakeOne Next-Gen API 接口契约规范（API Contract Specification）

> **文档版本**：`v1.4.0`（对应活跃产品需求基准 `v1.3.0`，含 `DEC-01 ~ DEC-17`）
> **最后更新**：`2026-12-13`
> **状态**：已封板（增量变更 `DEC-17` 已登记：彻底去路径化双层资产库、逻辑创作对象、语义化 Agent 工具与存量迁移）
> **品牌基准**：产品品牌名为 **TakeOne**；文档标题、示例文案中的品牌一律为 `TakeOne`，`@toonflow/*` 等属历史代码标识符不随品牌更名，新增 Cookie 与会话字段统一采用新品牌命名（`takeOneSession`）。
> **配套基准文档**：[`takeOnePrd.md`](takeOnePrd.md)（`v1.3.0` 活跃基准；v1.0 归档基线见 [`takeOnePrdV1.0.md`](archive/takeOnePrdV1.0.md)）、[`assetLibraryPrd.md`](assetLibraryPrd.md)（资产库专题 PRD）、[`assetLibrarySpec.md`](assetLibrarySpec.md)（`v1.2.1` 资产库与逻辑对象接口详规）

| 版本号 | 日期 | 变更摘要 |
| :--- | :--- | :--- |
| `v0.1.0` | `2026-10-28` | 初始工程基准草案（完成架构转型与 6W 产品定义） |
| `v0.2.0` | `2026-10-28` | 拆分独立 API 契约文档 `apiContract.md`，建立双文档工程基准 |
| `v0.3.0` | `2026-10-28` | 落实 `DEC-01 ~ DEC-06`（清理 `/api/singleAgent/*`、保留第三方供应商余额接口、剥离废弃设置字段、收敛 `export` 仅支持 `skill`、锁定双后端配置同步与 `TOONFLOW_INTERNAL_TOKEN` 鉴权、移除 `reveal` 接口，接口总数锁定为 65 个） |
| `v1.0.0-baseline` | `2026-10-28` | 完成最后一轮封板：落实 `DEC-07 ~ DEC-09`（`sys_personalization` 独立权威表、配置同步重试/启动对账/持续恢复/可观测性要求、`balanceEvents` 临时 `accountId` 404 有限次重刷重连机制），并基于现有源码完成全部 65 个接口 Schema 与流式协议核对 |
| `v1.1.0` | `2026-12-01` | 落实 `DEC-10`：工作区唯一形态为服务端托管（`data/workspaces`），新增 `GET/POST /api/workspaces/projects` 与 `PATCH/DELETE /api/workspaces/projects/{id}`，`/api/workspaces/*` 的 `directory` 必须位于 `data/workspaces` 下，接口总数 65 → 69 |
| `v1.2.0` | `2026-12-02` | 落实 `DEC-11`（对应 `takeOnePrd.md` `v1.1.0`）：引入用户认证与个人资料（`/api/auth/*` 7 个接口）、系统管理员后台（`/api/admin/*` 6 个接口）、项目多用户三级 RBAC 成员管理与转让（`/api/workspaces/projects/{id}/members*` 与 `transfer` 5 个接口）；既有 69 个接口全面纳入 `takeOneSession` HttpOnly Cookie 鉴权、用户级独立空间隔离与项目成员权限校验，新增内部可信用户头 `X-TakeOne-User-Id`，全量接口总数 `69 → 87` |
| `v1.2.1` | `2026-12-05` | 落实 `DEC-13`：首页「导入项目」入口下线（项目一律由服务端在 `data/workspaces` 下创建与托管，磁盘目录纳管不再作为面向用户的创作入口）；前端移除 `workspacePicker` 组件与 `GET /api/workspaces/list` 调用，服务端接口按 `DEC-06` 保留但当前无调用方，接口总数仍为 **87 个**（无接口删除、无契约字段变更） |
| `v1.2.2` | `2026-12-05` | 落实 `DEC-14`：彻底下线桌面/本地目录遗留接口 `GET /api/workspaces/list` 与 `POST /api/workspaces/selectDirectory`，全量接口总数 `87 → 85`（Spring Boot 61 + Bun 协同/代理 24）；同步清理前端桌面/移动端平台桥接、绝对路径复制与上游遥测上报 |
| `v1.2.3` | `2026-12-06` | 落实 `DEC-15`：FFmpeg 采用部署级运行方式，限制安装详情与进度，退役全站通知；供应商在线调试仅限系统管理员。接口总数 `85 → 84`（Spring Boot 60 + Bun 协同/代理 24） |
| `v1.3.0` | `2026-12-12` | 落实 `DEC-16`：**全量接口收敛至单一 `apps/server`（JDK 21 + Spring Boot 3 + AgentScope Java 2.x）**，下线独立 Bun `apps/agentRuntime`（归档至 `legacy/bun-agent-runtime`）并默认关闭磁盘快照双写；新增 4 个异步媒体任务状态机端点（`/api/ai/media/tasks/**`），原 `/api/providers/media/*` 升级为声明式 HTTP JSON 模板（含 SSRF 防护），原 `/api/agent/*` 新增短剧 Multi-Agent 并行与流水线编排。接口总数 `84 → 88`（全部由 `apps/server` 原生提供，公开 3 个、需登录 85 个） |
| `v1.4.0` | `2026-12-13` | 落实 `DEC-17`（对应 `takeOnePrd.md` `v1.3.0` 与 [`assetLibrarySpec.md`](assetLibrarySpec.md) `v1.2.1`）：**全面去路径化重构**，彻底下线旧 `/api/workspaces/check`、`/api/workspaces/files/*`（10 个）与旧路径版 `/api/assets/{list,read,save,mkdir,rename,remove}`（6 个）；新增逻辑画布（`/api/projects/{projectId}/canvases/**`，7 个）、逻辑文档（`/api/projects/{projectId}/documents/**`，6 个）、双层资产库/文件夹/标签/回收站/ZIP 打包下载（`/api/assets/**`，22 个）及管理员存量迁移接口 `POST /api/admin/assets/migration`（1 个）；`/api/ai/media/**`、`/api/ai/generate`、`/api/ffmpeg/execute` 与 `/api/agent/**` 全面由 `directory` 切换为 `projectId` + `assetId`（含 `POST /api/agent` 可选 `readOnly` 透传），全量接口总数 `88 → 108`（全部由 `apps/server` 原生提供，公开 3 个、需登录 105 个） |

> [!IMPORTANT]
> **文档命名与权威性声明（Document Authority & Governance）**
> 1. **文件命名说明**：遵循仓库 [`AGENTS.md`](../AGENTS.md) 第 7、8 条铁律（*“所有新建文件、文件夹名称必须统一使用小驼峰，禁止使用短横线命名、蛇形命名、帕斯卡命名或全大写格式”*），本文档物理文件名定为 `apiContract.md`（对应工程基准中的 `API_CONTRACT`）。
> 2. **双基准职责边界**：
>    - [`takeOnePrd.md`](takeOnePrd.md)（`docs/takeOnePrd.md`，v1.0 基线见 `docs/archive/takeOnePrdV1.0.md`）负责定义**产品范围（6W 约束）、业务规则、领域模型与架构决策**；
>    - [`apiContract.md`](apiContract.md)（本文档）负责定义**接口路径、HTTP 方法、服务归属、请求/响应 Schema、流式协议、错误码与跨服务调用约定**。
> 3. **冲突解决机制**：两份文档共同构成项目正式工程基准。任何前后端开发不得单方面偏离契约；当实现或需求与任一基准发生冲突时，必须先在本文档第 4 节登记变更单，并同步修订 `docs/takeOnePrd.md` 与 `docs/apiContract.md` 后方可合入代码。

---

## 1. 通用协议与核心机制规范

### 1.1 统一响应格式（`ApiResponse<T>`）

除明确标记为**二进制文件流（Binary Stream）**、**SSE 流（`text/event-stream`）**或**NDJSON 流（`application/x-ndjson`）**的接口外，所有 REST 接口均由 `apps/server` 原生返回如下 JSON 信封结构（对应源码 [`ApiResponse.java`](../apps/server/src/main/java/com/toonflow/server/common/ApiResponse.java)）：

```ts
export interface ApiResponse<T = unknown> {
  /** 业务状态码：200 表示成功；非 200 与 HTTP 状态码保持语义一致（如 400/401/403/404/409/413/415/424/429/500/502） */
  code: number;
  /** 响应载荷：成功时为具体业务数据或 null；validateFields 参数校验失败（400）时为 ZodIssue[] 校验详情数组，业务显式报错时为附加错误对象或 null */
  data: T | null;
  /** 面向用户或调试的可读提示信息，默认成功为 "成功"，参数校验失败默认为 "参数错误" */
  message: string;
}
```

### 1.2 全局 HTTP 状态码与业务错误码映射

| HTTP 状态码 | 响应 `code` | `data` 结构 | 触发场景与业务语义 |
| :--- | :--- | :--- | :--- |
| `200 OK` | `200` | `T \| null` | 请求正常完成（注：`POST /api/ai/media/generate` 若在响应头发出后发生异常，HTTP 状态码仍为 `200`，但 JSON 信封内 `code` 为 `400/403/404/409/500`，详见 1.3.3 节） |
| `400 Bad Request` | `400` | `ZodIssue[] \| null` | 参数校验未通过（`validateFields` 校验失败时 `message` 为 `"参数错误"`，`data` 为 `ZodIssue[]`）或业务前置条件不满足（如试图删除唯一活跃管理员、确认用户名不匹配等） |
| `401 Unauthorized` | `401` | `{ code?: "UNAUTHENTICATED" \| "USER_DISABLED" \| "INVALID_CREDENTIALS" } \| null` | 1. 未携带 `takeOneSession` Cookie、会话已过期或已被服务端吊销（`UNAUTHENTICATED`）；<br>2. 账号已被管理员禁用（`USER_DISABLED`，同时清除 Cookie）；<br>3. 登录密码错误或修改密码时原密码错误（`INVALID_CREDENTIALS`） |
| `403 Forbidden` | `403` | `{ code?: "EACCES" \| "EPERM" \| "REGISTRATION_CLOSED" \| "FORBIDDEN_ROLE" } \| null` | 1. 公开注册已关闭时调用 `/api/auth/register`（`REGISTRATION_CLOSED`）；<br>2. 非系统管理员调用 `/api/admin/*` 或 `/api/ffmpeg/download`、`/api/ffmpeg/cancel`（`FORBIDDEN_ROLE`）；<br>3. 非项目成员访问目标项目 `directory` 或项目内角色权限不足（如 `editor` 修改项目名/管成员、`manager` 删除项目/修改其他 `manager`）；<br>4. 路径越界（逃逸工作区或受保护目录 `.toonflow` / 他人 `.agent/sessions/<otherUserId>`）、禁止删除工作区根目录 |
| `404 Not Found` | `404` | `{ code?: "ENOENT" \| "ENOTDIR" } \| null` | 目标工作区、文件、目录、技能、供应商、用户、项目成员、会话条目或当前用户名下的临时 `accountId` 不存在 |
| `409 Conflict` | `409` | `{ code?: "EEXIST" \| "ENOTEMPTY" \| "ESTALE" } \| null` | 1. `EEXIST`：注册/创建用户时用户名已被占用（大小写不敏感）、重复添加已存在的项目成员、`exclusive=true` 新建文件或重命名/移动/复制时目标已存在；<br>2. `ENOTEMPTY`：非递归删除非空目录；<br>3. `ESTALE`：**SHA-256 `revision` 乐观锁版本冲突**（目标文件或配置已被其他端修改或删除）；<br>4. 同一工作区下当前用户存在运行中的主 Agent 会话，或存在同名 `requestId` 的 FFmpeg 任务 |
| `413 Payload Too Large` | `413` | `null` | 上传或读取的文件超过接口上限（如快照读取超过 `maxBytes`、技能文件超过 `20MB`、文件写入超过 `100MB`、图片导入超过 `20MB`） |
| `415 Unsupported Media Type` | `415` | `null` | 快照模式读取了含空字节的二进制文件/非受支持文本编码，或导入的图片魔数（Magic Bytes）校验不合法 |
| `424 Failed Dependency` | `424` | `{ code: "FFMPEG_REQUIRED" }` | `POST /api/ffmpeg/execute` 调用时服务器 FFmpeg 或 FFprobe 二进制未安装或不可用 |
| `429 Too Many Requests` | `429` | `{ retryAfterSeconds?: number } \| null` | `POST /api/auth/login` 或 `POST /api/auth/register` 触发防暴力破解滑动窗口频率限制 |
| `500 Internal Server Error` | `500` | `{ code?: string, partial?: boolean, target?: string } \| null` | 服务端内部异常、磁盘写入失败、上游模型调用异常或目录递归复制中断且回滚未完全清理（`ECOPYINCOMPLETE`） |
| `502 Bad Gateway` | `502` | `null` | `POST /api/providers/models` 请求上游供应商 `/v1/models` 失败或上游返回非预期结构 |

---

### 1.3 流式传输协议规范（SSE / NDJSON / Chunked JSON）

本项目存在 3 种长连接/流式响应协议，已全部根据现有服务端与客户端源码核实。Spring Boot 3 反向代理转发至 Bun `agentRuntime` 时**严禁缓冲响应体（必须开启 `flushImmediately`）**：

#### 1.3.1 NDJSON 流（`application/x-ndjson; charset=utf-8`）
- **适用接口**：`POST /api/agent`（[`routes/agent/index.ts`](../apps/agentRuntime/src/routes/agent/index.ts)）、`POST /api/providers/debug/run`（[`routes/providers/debug/run.ts`](../apps/agentRuntime/src/routes/providers/debug/run.ts)）。
- **响应头**：
  - `Content-Type: application/x-ndjson; charset=utf-8`
  - `Cache-Control: no-cache, no-transform`
  - `Connection: keep-alive`
  - `X-Accel-Buffering: no`
- **数据分帧格式**：每帧为一个序列化后的紧凑 JSON 对象加换行符 `\n`（`res.write(JSON.stringify(event) + "\n")`）。
- **保活心跳**：服务端每隔 **`20,000ms`（20 秒）** 写入一个单独的换行符 `"\n"`。客户端解析器按 `\n` 切分时必须忽略空行（`line.trim() === ""`）。
- **结束标志与错误处理**：
  - **建连前错误**：参数校验、工作区校验或并发会话锁冲突（`409`）在 `res.flushHeaders()` 前直接返回标准 HTTP `400/403/404/409` JSON `ApiResponse`。
  - **流内错误与结束标志**：响应头一旦以 `200 OK` 发出，后续异常不再修改 HTTP 状态码，而是向流中写入 `{"type":"error","message":"..."}\n`（`debug/run` 若已启动执行还会携带 `duration: number`），最后固定写入终结帧 `{"type":"done"}\n` 并调用 `res.end()` 关闭连接。

#### 1.3.2 Server-Sent Events 流（`text/event-stream; charset=utf-8`）与 `POST /api/ffmpeg/execute` 双模式区分机制
- **适用接口**：`POST /api/ai/generate`、`GET /api/ai/media/balanceEvents`、`POST /api/ffmpeg/execute`（执行/查询态）。
- **通用 SSE 响应头**：
  - `Content-Type: text/event-stream; charset=utf-8`
  - `Cache-Control: no-cache, no-transform`
  - `Connection: keep-alive`
  - `X-Accel-Buffering: no`
- **通用帧格式**：
  - 建连首帧：`GET /api/ai/media/balanceEvents` 建连后立即针对每个订阅的 `accountId` 发送首条 `data: ${JSON.stringify(snapshot)}\n\n`；`POST /api/ai/generate` 与 `POST /api/ffmpeg/execute` 在 `res.flushHeaders()` 后随事件产生直接发送 `data:` 帧。
  - 保活注释帧：`": keepalive\n\n"`（`POST /api/ffmpeg/execute` 间隔为 **`1,000ms`**，其余 SSE 接口间隔为 **`20,000ms`**）。
  - 数据帧：`data: ${JSON.stringify(payload)}\n\n`。
- **`POST /api/ffmpeg/execute` 的 JSON / SSE 双模式区分规则（源码依据：[`FfmpegExecuteController.java`](../apps/server/src/main/java/com/toonflow/server/controller/ffmpeg/FfmpegExecuteController.java)、[`packages/ffmpeg/src/remote.ts`](../packages/ffmpeg/src/remote.ts)）**：
  - **模式判别条件**：严格由请求体中的 `req.body.operation.method` 决定：
    1. **JSON 模式（当 `operation.method === "cancel"` 或 `"prepare"` 时）**：
       - **`operation.method === "cancel"`**：根据 `cwd + "\0" + requestId` 在进程内 `runningTasks` 中查找运行中的任务并调用 `abort()`，立即返回 `200 OK`（`Content-Type: application/json; charset=utf-8`），响应体为 `{"code":200,"data":null,"message":"成功"}`。
       - **`operation.method === "prepare"`**：校验工作区成员权限与请求结构后，按部署运行方式检查服务器 FFmpeg / FFprobe。就绪时返回 `200 OK` JSON `{"code":200,"data":null,"message":"成功"}`；未就绪时向请求方返回 HTTP `424 Failed Dependency`（`{"code":424,"data":{"code":"FFMPEG_REQUIRED"},"message":"..."}`）。
    2. **SSE 模式（当 `operation.method` 为其余 20 个受支持方法之一时）**：
       - **方法集合**：
         - `runMethods`（11 个）：`"run" | "save" | "saveToFile" | "takeScreenshots" | "thumbnail" | "thumbnails" | "screenshot" | "screenshots" | "mergeToFile" | "concatenate" | "concat"`；
         - `queryMethods`（9 个）：`"ffprobe" | "availableFilters" | "getAvailableFilters" | "availableCodecs" | "getAvailableCodecs" | "availableEncoders" | "getAvailableEncoders" | "availableFormats" | "getAvailableFormats"`。
       - **建连前同步错误**：参数或调用链校验失败返回 `400`；工作区越界或不存在返回 `403`/`404`；同一 `cwd + "\0" + requestId` 已在运行中返回 `409 Conflict`（`"FFmpeg 任务已在运行"`）；FFmpeg 未就绪返回 `424 Failed Dependency`。以上均返回 `application/json`。
       - **SSE 数据帧与结束标志**：前置检查通过后立即 `res.flushHeaders()` 开启 `text/event-stream` 流，每 `1,000ms` 发送 `": keepalive\n\n"`。运行期间推送中间事件帧 `data: {"event":"start"|"codecData"|"progress"|"stderr"|"filenames","args":[...]}\n\n`；任务完成或失败时固定发送以下**唯一一条终结事件帧**并立即调用 `res.end()` 结束流：
         - `runMethods` 成功：`data: {"event":"end","args":[stdout, stderr]}\n\n`
         - `queryMethods` 成功：`data: {"event":"result","args":[data]}\n\n`
         - 执行失败：`data: {"event":"error","args":[{"name":"...","message":"...","code":"..."}, stdout, stderr]}\n\n`
       - **异常断连检测**：请求方若在收到 `"end"` / `"result"` / `"error"` 终结帧之前检测到流关闭且非客户端主动 `abort`，判定为 `"FFmpeg 执行连接意外中断"`。

#### 1.3.3 前导空白保活 Chunked JSON（`POST /api/ai/media/generate`）
- **源码依据**：[`routes/ai/media/generate.ts`](../apps/agentRuntime/src/routes/ai/media/generate.ts)、[`media/generation.ts`](../apps/agentRuntime/src/media/generation.ts)。
- **实际响应头**：
  - `Content-Type: application/json; charset=utf-8`
  - `Cache-Control: no-cache, no-transform`
  - `X-Accel-Buffering: no`
  - `Transfer-Encoding: chunked`（由 HTTP/1.1 `res.flushHeaders()` 自动启用）
- **数据分帧格式与结束标志**：
  1. **建连前同步校验阶段（未 Flush 响应头）**：服务端先校验 `directory` 与 `mediaType`，再按 `mediaType` 使用严格模式 Schema（`imageGenerationSchema` / `videoGenerationSchema` / `audioGenerationSchema`，均为 `z.strictObject`）校验请求体，并调用 `resolveWorkspace(req, directory)` 校验工作区路径。若任一校验失败，直接返回 HTTP `400` / `403` / `404` 与标准 JSON `ApiResponse`，不进入流式模式。
  2. **保活分帧阶段（已 Flush `200 OK` 响应头）**：前置校验通过后，服务端立即调用 `res.flushHeaders()` 发送 `HTTP 200 OK` 响应头，并启动 `20,000ms`（20 秒）定时器；在等待上游多模态模型生成与文件下载落盘期间，每隔 20 秒向响应体写入一个单独的换行符 `"\n"`（`0x0A`）。
  3. **结束标志**：当生成完成或捕获异常后，服务端清除保活定时器，向流中一次性写入 `JSON.stringify(payload)`（单段紧凑 JSON 文本，不含尾随事件帧），随即调用 `res.end()` 关闭 HTTP 响应流。整条响应流的字节流形态为：`"\n" * N + JSON.stringify(ApiResponse)`。
- **两阶段错误处理与文件回滚规则**：
  - 若在 `res.flushHeaders()` **之后**发生任何异常（如供应商未启用、模型不存在、上游 API 报错、下载超时或落盘失败），`generateMedia` 会先通过 `unlink` 自动删除本次调用已写入工作区的部分产物文件完成回滚，随后路由层捕获异常并调用 `errorFromCause(err)` 生成错误信封 `{"code": 400|403|404|409|500, "data": null, "message": "..."}`，将其序列化写入当前 `200 OK` 响应流并 `res.end()`。
  - **客户端解析要求**：标准 `await response.json()` 或 `JSON.parse()` 会自动忽略所有前导 `"\n"` 空白字符；客户端解析出 JSON 对象后，**必须检查 `body.code === 200`** 来判断生成是否成功，不能仅凭 HTTP 状态码 `200 OK` 视为成功。

---

### 1.4 文件 SHA-256 `revision` 乐观锁与编码保持协议

为防止前端画布自动保存、用户手动编辑与后台 Agent 工具并发写入发生静默覆盖（Lost Update），所有支持并发保护的文本/配置/源码接口均遵循以下 SHA-256 乐观锁协议：

1. **版本号计算规则**：
   - `revision` 为目标磁盘文件**原始字节（Raw Bytes，含 BOM）**或数据库文本字段 UTF-8 字节的 **64 位小写十六进制 SHA-256 摘要**（正则：`/^[a-f0-9]{64}$/`）。
2. **读取阶段**：
   - 工作区文本文件通过 `GET /api/workspaces/files/read?snapshot=true` 读取，返回 `{ text, encoding, revision }`，其中 `encoding` 自动识别为 `"utf-8" | "utf-8-bom" | "utf-16le" | "utf-16be"`，且返回的 `text` 已剥离 BOM 并解码为标准 UTF-8 字符串。
   - 长期记忆/手册（`GET /api/settings/personalization/get`）与媒体供应商源码（`GET /api/providers/media/list`）同样在读取时返回当前 `revision`。
3. **写入阶段（Compare-And-Swap + 原子替换）**：
   - 调用方在更新时必须携带上次读取获得的 `expectedRevision`（或 `revision` 字段）。
   - 服务端在**进程内同路径互斥队列（Per-Path Mutex Queue）**中重新计算磁盘/数据库当前内容的 SHA-256：
     - 若文件已被删除，或当前 SHA-256 !== `expectedRevision`，立即拒绝写入并返回 **HTTP `409 Conflict`**，响应体为 `{"code": 409, "data": {"code": "ESTALE"}, "message": "...已被其他位置修改，请刷新后再试"}`。
     - 若校验一致，工作区文件按传入的 `encoding` 还原原始字节（包括补回 BOM 或重编码为 UTF-16LE/BE），通过临时文件 + `rename` 原子落盘（`writeAtomic`），并返回新的 `{ revision: "<new_sha256>" }`。

---

### 1.5 异步任务取消与连接中断传播机制（Abort Propagation）

1. **HTTP 连接断开级联取消**：
   - 所有流式与长耗时接口（`POST /api/agent`、`POST /api/ai/generate`、`POST /api/ai/media/generate`、`POST /api/providers/debug/run`、`POST /api/ffmpeg/execute`）均监听客户端 HTTP 连接的 `close` / `aborted` 事件。
   - 当客户端主动调用 `AbortController.abort()` 断开连接时：
     - **Spring Boot 3 网关层**必须立即同步关闭发往 Bun `agentRuntime` 的上游 HTTP 请求连接；
     - **Bun `agentRuntime` / FFmpeg 执行器**捕获连接关闭信号后，立即触发内部 `AbortController.abort()`，终止正在进行的 LLM 流式推理、媒体轮询或 kill 子进程（FFmpeg），并释放工作区会话锁。
2. **显式控制指令取消**：
   - **FFmpeg 下载取消**：调用 `POST /api/ffmpeg/cancel` 终止当前正在进行的二进制包下载。
   - **FFmpeg 任务取消**：调用 `POST /api/ffmpeg/execute` 且 `operation.method === "cancel"`，传入需要取消的 `requestId`，服务端终止对应 FFmpeg 进程并清理临时资源。
   - **Agent 提问取消**：调用 `POST /api/agent/answer` 且 `cancelled: true`，中断当前挂起的 `askUser` 等待。

---

### 1.6 算力消耗硬性授权门控协议（`askUser` Question-Answer Loop）

根据 PRD 第 3.2 节与第 6.2 节要求，Agent（含主 Agent 与子 Agent）在触发任何高成本媒体生成或批量重绘动作前，**必须通过 `askUser` 工具挂起当前执行协程，向前端发起结构化授权提问**：

```mermaid
sequenceDiagram
    autonumber
    participant Web as Vue 3 前端 (apps/web)
    participant Boot as Spring Boot 3 (apps/server)
    participant Bun as Bun AgentRuntime (apps/agentRuntime)

    Web->>Boot: POST /api/agent (开启 NDJSON 流)
    Boot->>Bun: 转发 POST /api/agent (流式直通)
    Bun-->>Web: NDJSON: {"type":"question","callId":"uuid-1","questions":[...]}
    Note over Bun: 挂起当前工具 Promise，等待 callId="uuid-1" 响应
    Web->>Boot: POST /api/agent/answer { directory, callId: "uuid-1", answer: "...", values: {...} }
    Boot->>Bun: 转发 POST /api/agent/answer
    Bun-->>Boot: 200 OK { code: 200, data: { answer: "...", values: {...} }, message: "成功" }
    Boot-->>Web: 200 OK
    Note over Bun: 恢复工具协程，根据用户授权结果执行或中止媒体生成
    Bun-->>Web: NDJSON: {"type":"tool","tool":{...}}
```

- **算力授权提问约定**：当 `askUser` 用于算力消耗门控时，`questions` 数组中必须说明预计调用的模型名称、生成张数/条数及预计消耗，由用户点击确认或拒绝后再通过 `POST /api/agent/answer` 唤醒。

---

### 1.7 画布实时双向受控桥协议（`canvasCall` Loop）

当主 Agent 调用 `canvas` 工具（`read` / `edit` / `executeNode`）或画布暴露的 `node:*` 节点工具时，若目标画布已在前端打开，通过如下异步回路完成实时操作与 `revision` 同步：

1. 服务端 `AgentExecutionService` 在 `POST /api/agent` 的 NDJSON 流中下发扁平事件 `{"type":"canvasCall","callId":"...","name":"...","args":{...}}`，并通过 `CanvasCallBridge` 在内存中挂起 `callId` 对应的 `CompletableFuture`（超时时间：**`300,000ms` / 5 分钟**）。
2. 前端接收 `canvasCall` 事件，在内存中执行画布读取、节点增删改连线或运行指定节点，并将最新画布 JSON 通过 `PUT /api/workspaces/files/write` 落盘取得最新 `revision`。
3. 前端调用 `POST /api/agent/canvasResult` 提交 `{ directory, callId, result }`（若失败则提交 `error`），唤醒 `CanvasCallBridge` 继续后续推理。

---

### 1.8 用户会话认证、Cookie 协议与项目三级 RBAC 守卫规范（`DEC-11`）

1. **全局登录门槛与公开端点白名单**：
   - 全量 **84 个 API** 中，仅以下 **3 个接口**允许未登录公开调用：
     - `GET /api/auth/bootstrap`
     - `POST /api/auth/register`
     - `POST /api/auth/login`
   - 其余 **81 个接口**（涵盖 REST JSON、二进制文件/Range 媒体流、SSE 流、NDJSON 流与 Chunked JSON 流）一律强制校验 `takeOneSession` Cookie：
     - 未携带 Cookie、数据库 `sys_user_session` 中无对应 `SHA-256(token)` 记录或 `expires_at <= now()`：返回 HTTP `401 Unauthorized`（`{"code":401,"data":{"code":"UNAUTHENTICATED"},"message":"未登录或登录已过期"}`）。`POST /api/auth/logout` 即使缺少 Cookie 也发送清除 Cookie 的响应头；
     - 关联用户不存在或 `sys_user.status === "disabled"`：立即清除响应 Cookie 并返回 HTTP `401 Unauthorized`（`{"code":401,"data":{"code":"USER_DISABLED"},"message":"账号已被禁用，请联系管理员"}`）。
2. **`takeOneSession` Cookie 传输与存储约定**：
   - **Token 生成与持久化**：服务端生成 32 字节（256-bit）密码学安全随机值并编码为无填充 Base64URL 字符串作为客户端 Cookie 值；数据库 `sys_user_session.token_hash` 仅存储该字符串的 64 位小写十六进制 SHA-256 摘要，禁止明文落库。
   - **`Set-Cookie` 响应头格式**：
     - `takeOneSession=<token>; Path=/; Max-Age=<86400 | 2592000>; HttpOnly; SameSite=Lax`（当请求协议为 HTTPS 或 `X-Forwarded-Proto: https` 时自动附加 `; Secure`；登出或失效清除时设置 `Max-Age=0`）。
     - 默认有效期 `86,400` 秒（24 小时）；`rememberMe = true` 时有效期 `2,592,000` 秒（30 天）。
   - **全协议透明携带**：浏览器对 Axios 请求、画布 `<img/video/audio src="/api/...">` 媒体流、原生 `EventSource` SSE 与 `fetch` NDJSON 请求均自动携带同源 `takeOneSession` Cookie，**严禁在 URL Query 中拼接会话 Token**。
3. **双层权限模型与无超管穿透原则**：
   - **系统角色（`sys_user.role`）**：`"admin" | "user"`。`"admin"` 额外授权访问 `/api/admin/*`、FFmpeg 安装详情及管理接口、供应商在线调试接口；**`"admin"` 不具备越权访问他人个人配置/模型 Key 或未授权私有项目的后门权限**。
   - **个人空间强隔离**：`/api/settings/*`、`/api/assets/*`、`/api/skills/*`、`/api/plugins/export`、`/api/providers/*`、`/api/ai/*` 一律从服务端鉴权上下文提取 `currentUser.id` 定位至该用户专属数据库记录与 `data/users/<userId>/` 目录，客户端无需且不得传入 `userId` 覆盖目标用户。
   - **项目三级 RBAC（`workspace_project_member.role`）**：`"owner" | "manager" | "editor"`。所有携带工作区 `directory` 参数的接口（`/api/workspaces/*`、`/api/agent/*`、`/api/ffmpeg/execute`、`/api/ai/generate` 含 `references` 时、`/api/ai/media/generate`）均由 Spring Boot 3 网关统一执行：
     1. `PathSandbox` 校验 `directory` 真实路径位于 `data/workspaces` 下的一级项目目录内；
     2. 查询 `workspace_project` 与 `workspace_project_member` 校验当前 `currentUser.id` 具备该项目成员身份且满足操作最低角色要求（不满足一律返回 `403 Forbidden`）；
     3. 普通工作区文件接口（`/api/workspaces/files/*`）除拒绝访问 `.toonflow` 外，还禁止跨用户访问 `.agent/sessions/<otherUserId>` 目录（返回 `403 Forbidden`）。

---

## 2. Spring Boot 3 与 Bun Agent Runtime 接口边界及调用约定

### 2.1 架构拓扑与职责划分

```mermaid
flowchart LR
    Web["Vue 3 前端<br/>(apps/web)"]
    Boot["Java 21 + Spring Boot 3<br/>(apps/server : 统一鉴权与对外唯一网关)"]
    PG[("PostgreSQL 16<br/>(10 张核心表: 用户/会话/项目RBAC/按用户隔离配置与供应商)")]
    Disk[("本地文件系统<br/>(data/users/<userId> 快照 / data/workspaces/<proj>)")]
    Bun["Bun + TypeScript<br/>(apps/agentRuntime : Loopback Sidecar)"]

    Web -- "所有 /api/* 请求 (HttpOnly Cookie)" --> Boot
    Boot -- "CRUD / 事务 (唯一写入口)" --> PG
    Boot -- "原子文件读写 / 按用户快照同步 / FFmpeg" --> Disk
    Boot -- "内部 HTTP 1.1 流式/RPC 转发 + X-TakeOne-User-Id<br/>(127.0.0.1:${AGENT_RUNTIME_PORT})" --> Bun
    Bun -- "按 userId 读取快照 / .agent/sessions/<userId> / 媒体落盘" --> Disk
```

1. **对外唯一入口**：前端 `apps/web` 仅与 **Spring Boot 3 (`apps/server`)** 通信，所有对外路径保持 `/api/*` 不变。
2. **Spring Boot 3 (`apps/server`) 独立承载的模块（共 60 个接口）**：
   - 第 1 组：个人系统设置与个性化（5 个接口，按 `userId` 隔离落库 `sys_setting` / `ai_language_provider` / `ai_media_provider` / `sys_personalization`，事务提交后原子同步至 `data/users/<userId>/`）
   - 第 2 组：工作区、项目与多用户成员管理（18 个接口，含文件乐观锁读写、项目 CRUD 及三级 RBAC 成员增删改/转让/退出）
   - 第 3 组：个人资产库与个人技能管理（17 个接口，按 `userId` 隔离操作 `data/users/<userId>/assets`、`data/users/<userId>/skills` 及 `skill_meta`，合并只读内置技能 `packages/skills/*`；`GET /api/plugins/export` 仅支持 `type=skill`）
   - 第 4 组：语言模型探测与 FFmpeg 引擎（7 个接口，`/api/ai/models` 读取当前用户已启用模型，FFmpeg 下载、取消和进度仅限系统 `admin` 操作）
   - 第 7 组：账号认证与个人资料（7 个接口，`/api/auth/*`，负责初始化探测、注册、登录、登出、当前用户会话、昵称与密码修改）
   - 第 8 组：系统管理员后台（6 个接口，`/api/admin/*`，仅限系统 `admin` 操作，负责注册开关、用户查询/创建/启停用/重置密码与强制级联删号）
3. **Spring Boot 3 代理转发或协同 Bun `agentRuntime` 的模块（共 24 个接口）**：
   - 第 5 组：主 Agent 会话与推理（10 个接口，由 Spring Boot 3 完成登录与项目成员鉴权后，携带 `X-Toonflow-Internal-Token` 与 `X-TakeOne-User-Id` 转发至 Bun `agentRuntime`，会话物理隔离于 `<workspace>/.agent/sessions/<userId>/`）
   - 第 6 组：多模态生成与媒体供应商沙箱（14 个接口，按 `X-TakeOne-User-Id` 隔离加载该用户的 `.ts` 供应商源码与模型 API Key，供应商权威元数据按 `(user_id, provider_id)` 持久化至 PostgreSQL `ai_media_provider`）

### 2.2 跨进程内部通信与双后端配置同步规范（Spring Boot 3 ↔ Bun `agentRuntime`）

1. **绑定地址与端口**：
   - Bun `agentRuntime` 仅监听本机回环地址 `127.0.0.1:${TOONFLOW_AGENT_RUNTIME_PORT}`（默认端口 `3001`，禁止绑定 `0.0.0.0` 暴露到公网）。
2. **服务间内部鉴权、用户上下文与追踪请求头**：
   - **防伪造剥离**：Spring Boot 3 接收外部请求时，必须无条件剥离客户端传入的任何 `X-Toonflow-Internal-Token` 与 `X-TakeOne-*` 请求头，严防客户端伪造内部身份。
   - `X-Toonflow-Internal-Token`：Java (`apps/server`) 与 Bun (`apps/agentRuntime`) 之间的内部 HTTP 调用必须通过环境变量 `TOONFLOW_INTERNAL_TOKEN` 进行服务间鉴权；Bun 侧拒绝任何未携带或 Token 不匹配的请求，且**严禁将该 Token 暴露给前端**。
   - `X-TakeOne-User-Id`：由 Spring Boot 3 鉴权通过后注入的当前登录用户主键 ID（正整数字符串，正则 `/^[1-9]\d*$/`）；Bun 侧校验缺失或格式非法时直接返回 `401 Unauthorized`，并通过 `AsyncLocalStorage` 绑定至当前请求全链路。
   - `X-Request-Id`：UUID v4，用于跨 Java 与 Bun 串联请求日志。
3. **超时与流式转发配置**：
   - 普通 JSON 请求转发（如 `/api/agent/create`、`/api/providers/media/validate`）：连接超时 `5,000ms`，读取超时 `30,000ms`。
   - 长耗时与流式转发（`/api/agent`、`/api/ai/generate`、`/api/ai/media/generate`、`/api/ai/media/balanceEvents`、`/api/providers/debug/run`）：连接超时 `5,000ms`，响应头等待超时 `30,000ms`，流式读取空闲超时 **`120,000ms`（120 秒，由上游每 20 秒保活心跳刷新计时，不再设置 31 分钟硬性总时长上限；`/api/providers/debug/run` 的 30 分钟沙箱执行上限仍由 `agentRuntime` 自身强制执行）**，禁用响应体缓冲。
4. **双后端权威数据源与 `data/users/<userId>/` 按用户原子快照同步机制（对应 `DEC-05`、`DEC-07`、`DEC-08`、`DEC-11`）**：
   - **唯一权威源与唯一写入口**：PostgreSQL 16（含 `sys_user`、`sys_user_session`、`sys_system_config`、`workspace_project`、`workspace_project_member` 以及按 `user_id` 隔离的 `sys_setting`、`sys_personalization`、`ai_language_provider`、`ai_media_provider`、`skill_meta` 共 10 张核心表）是唯一权威数据源；Spring Boot 3 是唯一写入口。
   - **事务后按用户原子文件同步**：当某用户的配置/供应商/个性化文档数据库事务提交后，Spring Boot 3 将该用户的派生快照——`data/users/<userId>/settings.json`、`data/users/<userId>/providers/<fileName>`、`data/users/<userId>/memories/memory.md`、`data/users/<userId>/AGENTS.md` 通过**同目录临时文件 + 原子替换（Atomic Rename）**同步落盘。
   - **同步失败重试、启动对账、持续恢复与状态可观测**：
     1. **失败自动重试**：单用户快照写入失败必须自动重试，严禁静默忽略；
     2. **启动时全量对账（Startup Reconciliation）**：Spring Boot 3 启动阶段遍历有效用户，比对 PostgreSQL 权威记录与 `data/users/<userId>/` 磁盘摘要，缺失或不一致时立即重写修复；
     3. **持续恢复（Continuous Recovery）**：未恢复的用户快照纳入按 `userId` 去重的后台恢复队列持续补偿；
     4. **同步状态可观测（Observability）**：记录结构化日志与运行状态指标。
   - **Bun 多用户内存缓存版本检测与刷新**：Bun `agentRuntime` 按 `userId` 隔离维护配置与已编译媒体供应商缓存（配 LRU 容量上限），每次读取基于对应用户文件的 `mtime` 或 SHA-256 `revision` 自动检测刷新，严禁跨用户共享缓存或长期使用过期配置。

---

## 3. 全量接口契约明细（共 84 个接口）

---

### 3.1 第一组：个人系统设置与个性化（5 个接口，归属：Spring Boot 3）

> **鉴权与用户隔离规则（`DEC-11`）**：本组全部 5 个接口均须通过 `takeOneSession` 登录鉴权（未登录返回 `401`）；除 `GET /api/settings/systemPrompt` 返回系统内置常量模板外，其余读写操作一律从可信会话上下文提取 `currentUser.id`，严格隔离在当前用户名下（PostgreSQL `(user_id, *)` 复合主键 + 派生快照目录 `data/users/<userId>/`），不同用户的设置、模型 API Key 与记忆完全独立、互不可见。

#### 3.1.1 `GET /api/settings/get`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：读取当前登录用户的系统设置完整快照（含个人配置的语言模型供应商、媒体供应商启用及 API Key 配置、Agent 系统提示词等）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "providers": [],
      "mediaProviders": {},
      "helloCompleted": true,
      "agentSystemPrompt": "..."
    },
    "message": "成功"
  }
  ```
  - `data` 类型为 `Record<string, JSONValue>`；首次未保存时返回 `{}`。引导状态以 `GET /api/auth/me` 为准。

#### 3.1.2 `PUT /api/settings/save`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：完整覆盖保存当前账号设置至 PostgreSQL 并原子同步 `data/users/<userId>/settings.json` 快照，在媒体供应商状态变更时同步刷新可用节点菜单配置。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `settings` | `Record<string, JSONValue>` | 是 | 顶层设置对象 |
  | `settings.helloCompleted` | `boolean` | 否 | 首次置为 `true` 时须有启用且含可用模型的文本供应商。已完成或保存前已有可用模型的账号会保留完成状态，包括移除模型、遗漏字段或传入 `false` 时。 |
  | `settings.agentSystemPrompt` | `string` | 否 | 最大长度 `50000` 字符（超出返回 400 `"系统提示词不能超过 50000 字"`） |
  > **遗留字段忽略规则（已锁定 `DEC-03`）**：服务端不再校验或保存已排除功能的 `desktopUpdateSource`、`desktopUpdateCustomUrl`、`mcp` 及个人 `ffmpeg` / `ffmpegMode` 字段（见 DEC-15）；旧客户端若仍传入这些字段，服务端直接忽略剥离，不得持久化到 PostgreSQL 或 `data/users/<userId>/settings.json`，也不得生效。
- **响应结构（`200 OK`）**：
  ```ts
  interface SaveSettingsData {
    /** 仅当请求体 settings 中包含 providers 字段时返回规范化后的可用语言模型列表 */
    models?: Array<{
      providerId: string;
      providerLabel: string;
      protocol: "openai-completions" | "openai-responses" | "anthropic-messages";
      modelId: string;
      label: string;
      contextWindow: number;
      maxOutputTokens: number;
    }>;
    nodeMenu: JSONValue | null;
  }
  ```
  - `message`: `"设置已保存"`。
- **错误处理**：`400` 参数错误（如 `providers` / `mediaProviders` 结构非法或系统提示词超长）。

#### 3.1.3 `GET /api/settings/systemPrompt`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：获取系统内置的默认主 Agent 系统提示词模板及长度上限。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "defaultSystemPrompt": "string",
      "maxLength": 50000
    },
    "message": "成功"
  }
  ```

#### 3.1.4 `GET /api/settings/personalization/get`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：从唯一权威表 `sys_personalization` 读取当前用户的个性化文档（长期记忆 `memory` 或全局行为准则 `agents`）内容及其 SHA-256 `revision`（派生文件快照分别为 `data/users/<userId>/memories/memory.md` 与 `data/users/<userId>/AGENTS.md`）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `document` | `"memory" \| "agents"` | 是 | `"memory"` 对应 `data/users/<userId>/memories/memory.md`；`"agents"` 对应 `data/users/<userId>/AGENTS.md` |
- **响应结构（`200 OK`，对应源码 [`SettingsController.java`](../apps/server/src/main/java/com/toonflow/server/controller/settings/SettingsController.java)）**：
  ```json
  {
    "code": 200,
    "data": {
      "content": "string",
      "revision": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    },
    "message": "成功"
  }
  ```
- **错误处理**：`400` 参数错误或底层文档内容超过 `20000` 字符上限。

#### 3.1.5 `PUT /api/settings/personalization/save`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：基于 SHA-256 乐观锁保存当前用户的个性化文档（`memory` 或 `agents`）至唯一权威表 `sys_personalization`，并在事务提交后原子更新派生快照文件（`data/users/<userId>/memories/memory.md` 或 `data/users/<userId>/AGENTS.md`）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `document` | `"memory" \| "agents"` | 是 | 目标文档类型 |
  | `content` | `string` | 是 | 最大长度 `20000` 字符（超出返回 400 `"内容不能超过 20000 字"`；服务端自动剥离 UTF-8 BOM 并统一换行符为 `\n`） |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256（`/^[a-f0-9]{64}$/`） |
- **响应结构（`200 OK`，对应源码 [`SettingsController.java`](../apps/server/src/main/java/com/toonflow/server/controller/settings/SettingsController.java)）**：
  ```json
  {
    "code": 200,
    "data": {
      "content": "string (normalized content)",
      "revision": "string (new 64-char sha256)"
    },
    "message": "保存成功"
  }
  ```
- **错误处理**：`400` 参数错误；`409` `{ code: "ESTALE" }`（`"内容已被其他位置修改，请刷新后再试"`）。

---

### 3.2 第二组：工作区、项目与多用户成员管理（18 个接口，归属：Spring Boot 3）

> **鉴权与项目三级 RBAC 守卫规则（`DEC-10` + `DEC-11` + `DEC-14`）**：
> 1. 本组全部 18 个接口均须登录鉴权（未登录返回 `401`）。原 `3.2.2 GET /api/workspaces/list` 与 `3.2.3 POST /api/workspaces/selectDirectory` 已按 `DEC-14` 下线移除。
> 2. `3.2.1` 及 `3.2.4 ~ 3.2.11` 接收的 `directory` 参数必须落在 `data/workspaces` 下某个已登记项目中，且当前用户必须是该项目的成员（`owner` / `manager` / `editor`），否则一律返回 `403 Forbidden`（系统 `admin` 若非该项目成员同样返回 `403`）。
> 3. 普通文件读写列表接口（`3.2.4 ~ 3.2.10`）自动隐藏并禁止访问 `.toonflow` 以及 `.agent/sessions/<otherUserId>`（防止跨成员读取或篡改他人私有 Agent 会话）。

#### 3.2.1 `GET /api/workspaces/check`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：校验指定工作区目录是否存在、当前登录用户是否具备该项目成员权限，更新当前成员在 `workspace_project_member.last_opened_at` 的最近打开时间（不修改项目自定义 `name`），并返回规范化后的真实绝对路径与当前用户在该项目中的角色。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | `trim` 后长度 `1..4096` |
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "directory": "C:\\Users\\...\\workspace",
      "projectId": 1,
      "role": "owner"
    },
    "message": "成功"
  }
  ```
- **错误处理**：`400` 参数错误；`401` 未登录；`403` 目录不在 `data/workspaces` 内（`DEC-10`）、当前用户非该项目成员或路径指向受保护目录；`404` 工作目录或项目不存在。

#### 3.2.2 `GET /api/workspaces/list`（已按 `DEC-14` 下线移除）
#### 3.2.3 `POST /api/workspaces/selectDirectory`（已按 `DEC-14` 下线移除）

#### 3.2.4 `GET /api/workspaces/files/list`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：列出工作区内指定相对路径下的一层文件与子目录（自动过滤隐藏系统目录 `.toonflow` 以及 `.agent/sessions/` 下其他用户的会话子目录；排序规则：目录在前、文件在后，同类型按名称排序）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 否 | 工作区内相对路径，最大长度 `4096`，默认 `""` |
- **响应结构（`200 OK`）**：
  ```ts
  interface WorkspaceFilesListData {
    directory: string;
    /** 当列出工作区根目录且目录内没有任何可见项（且非仅含 .toonflow）时标识是否为空 */
    empty: boolean;
    entries: Array<{
      name: string;
      path: string;
      type: "file" | "directory";
    }>;
  }
  ```
- **错误处理**：`400` 参数错误；`403` 路径越界或尝试访问 `.toonflow`；`404` 目录不存在。

#### 3.2.5 `GET /api/workspaces/files/read`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：读取工作区内的文件。支持两种模式：**快照文本模式（`snapshot=true`）**返回解码文本、编码类型与 SHA-256 `revision`；**二进制流模式（默认）**直接传输原始文件流并支持 HTTP `Range` 分片读取。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 工作区内相对文件路径，最大长度 `4096` |
  | `snapshot` | `"true"` | 否 | 传 `"true"` 时启用文本快照与 `revision` 计算模式 |
  | `maxBytes` | `number` | 否 | 仅 `snapshot="true"` 时生效，正整数 `1..20971520`（最大 20MB），默认 `20971520` |
- **响应结构**：
  - **模式 A（`snapshot="true"`，`200 OK` JSON）**：
    ```ts
    interface FileSnapshotData {
      text: string;
      encoding: "utf-8" | "utf-8-bom" | "utf-16le" | "utf-16be";
      revision: string; // 64位十六进制 SHA-256
    }
    ```
  - **模式 B（未传 `snapshot`，`200 OK` 或 `206 Partial Content` 二进制流）**：
    - 根据文件后缀设置 `Content-Type`，支持 `Range: bytes=0-N` 请求头（供前端 `readText(path, maxBytes)` 探测 JSON 头部标记或音视频拖拽播放）。
- **错误处理**：`400` 参数错误或路径是目录；`403` 路径越界；`404` 文件不存在；`413` 文件体积超过 `maxBytes`；`415` 文件包含二进制字节或非受支持的文本编码。

#### 3.2.6 `PUT /api/workspaces/files/write`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：向工作区写入文件（支持二进制流、原子覆盖、仅新建 `exclusive` 模式、原始编码还原以及 `expectedRevision` SHA-256 乐观锁校验）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 工作区内相对文件路径，最大长度 `4096` |
  | `exclusive` | `"true" \| "false"` | 否 | `"true"` 时仅允许新建（文件已存在返回 `409 EEXIST`） |
  | `expectedRevision` | `string` | 否 | 64 位小写十六进制 SHA-256，与 `exclusive="true"` 互斥 |
  | `encoding` | `"utf-8" \| "utf-8-bom" \| "utf-16le" \| "utf-16be"` | 否 | 文本编码；传入时要求请求体为合法 UTF-8 字节并由服务端转换为目标编码落盘 |
- **请求体**：`application/octet-stream`（原始二进制字节流，上限 `100MB`）。
- **响应结构（`200 OK`）**：
  - 当传入了 `expectedRevision` 时：`data` 为 `{ "revision": "<new_64_char_sha256>" }`；
  - 当未传 `expectedRevision` 时：`data` 为 `null`。
- **错误处理**：`400` 参数冲突（如同时传 `exclusive="true"` 与 `expectedRevision`）或非合法 UTF-8；`403` 越界；`404` 父目录不存在；`409` `EEXIST` 或 `ESTALE`；`413` 超过 100MB。

#### 3.2.7 `POST /api/workspaces/files/mkdir`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在工作区内创建单层目录（父目录必须已存在，不自动递归创建）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 新目录相对路径，最大长度 `4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 路径为空；`403` 越界；`404` 父目录不存在；`409` `EEXIST` 同名文件或目录已存在。

#### 3.2.8 `POST /api/workspaces/files/rename`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在工作区内重命名或移动文件/目录（非覆盖模式，目标已存在时报错；禁止将目录移动到自身或其子目录下）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 源相对路径，最大长度 `4096` |
  | `target` | `string` | 是 | 目标相对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 参数错误或非法移动；`403` 越界；`404` 源不存在或目标父目录不存在；`409` `EEXIST` 目标已存在。

#### 3.2.9 `POST /api/workspaces/files/copy`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在工作区内复制文件或递归复制目录（排除符号链接；禁止将目录复制到自身或其子目录内；目标已存在时拒绝覆盖）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 源相对路径，长度 `1..4096` |
  | `target` | `string` | 是 | 目标相对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 包含符号链接或复制目录至自身子目录；`403` 越界；`404` 源不存在；`409` `EEXIST`；`500` 若复制中断且回滚清理未完全成功，返回 `data: { code: "ECOPYINCOMPLETE", partial: true, target: string }`。

#### 3.2.10 `DELETE /api/workspaces/files/remove`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：删除工作区内的文件或目录（禁止删除工作区根目录本身；非空目录必须显式传 `recursive: true`）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 待删除相对路径，最大长度 `4096`（不能为空或指向根目录） |
  | `recursive` | `boolean` | 否 | 默认 `false`；传 `true` 时递归删除目录内容 |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 参数错误；`403` 试图删除工作区根目录或越界；`404` 目标不存在；`409` `ENOTEMPTY` 目录非空且未传 `recursive: true`。

#### 3.2.11 `POST /api/workspaces/files/importImage`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：将外部 `http(s)://` 图片链接或 `data:image/*` URI 下载/解码后，校验文件头魔数（支持 PNG/JPEG/WEBP/GIF/BMP/ICO/AVIF），重命名（`image-<timestamp>-<random>.<ext>`）并原子保存到工作区 `assets/chatImages/` 目录下。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `url` | `string` | 是 | `http://`、`https://` 或 `data:image/...` 字符串，长度 `1..16384` |
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "path": "assets/chatImages/image-1730000000000-a1b2c3d4.png",
      "mimeType": "image/png"
    },
    "message": "成功"
  }
  ```
- **错误处理**：`400` URL 格式不支持或下载失败；`413` 图片超过 `20MB`；`415` 文件头魔数不是受支持的图片格式。

#### 3.2.12 `GET /api/workspaces/projects`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：列出当前登录用户具备成员身份（`owner` / `manager` / `editor`）的服务端项目列表（关联 `workspace_project` 与 `workspace_project_member`）。
  > **多用户隔离说明（`DEC-11`）**：v1.0 存量未绑定目录仅在系统首个管理员注册时执行一次性自动认领；日常查询不再将磁盘未登记野生目录无条件补登记给任意普通用户，严格按 `workspace_project_member` 授权过滤。若某项目对应的磁盘目录已被外部移除，列表跳过或按异常标记，不越权暴露他人项目。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `scope` | `"all" \| "owned" \| "shared"` | 否 | 默认 `"all"`；`"owned"` 仅返回 `ownerUserId` 为当前用户 ID 的项目，`"shared"` 仅返回当前用户作为 `manager` 或 `editor` 参与且由他人拥有的项目 |
- **响应结构（`200 OK`）**：
  ```ts
  type ProjectMemberRole = "owner" | "manager" | "editor";

  interface WorkspaceProjectData {
    /** 项目记录主键 */
    id: number;
    /** 项目显示名 */
    name: string;
    /** 相对 data/workspaces 的项目路径，作为工作区标识 key */
    path: string;
    /** 规范化后的绝对路径，作为 /api/workspaces/* 的 directory 参数 */
    directory: string;
    /** 当前登录用户在该项目中的角色 */
    role: ProjectMemberRole;
    /** 项目所有者用户 ID */
    ownerUserId: number;
    /** 项目所有者登录用户名 */
    ownerUsername: string;
    /** 项目所有者显示昵称 */
    ownerNickname: string;
    /** 项目当前总成员数（含 owner） */
    memberCount: number;
    /** 当前登录成员最近打开该项目的时间（取自 workspace_project_member.last_opened_at） */
    lastOpenedAt: string | null;
    createdAt: string | null;
  }
  ```
  - `data` 为 `WorkspaceProjectData[]`，按当前用户的 `lastOpenedAt` 倒序（`null` 排后，再按 `createdAt` 倒序）。
- **错误处理**：`400` `scope` 非法；`401` 未登录；`500` 服务端查询失败。

#### 3.2.13 `POST /api/workspaces/projects`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在 `data/workspaces` 下创建新项目目录，并在同一数据库事务中写入 `workspace_project (owner_user_id = currentUser.id)` 与 `workspace_project_member (role = 'owner')`；客户端不提供路径。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | `trim` 后 `1..56` 个字符；禁止 `/ \ : * ? " < > \|` 与控制字符；不得以 `.` 开头或以 `.`、空格结尾 |
- **响应结构（`200 OK`）**：`data` 为单个 `WorkspaceProjectData`（其中 `role: "owner"`, `memberCount: 1`）。
- **行为约定**：物理目录名基于 `name` 生成，磁盘同名目录已存在时自动追加 `-2`、`-3`… 直到唯一（避免不同用户创建同名项目时物理目录冲突）。
- **错误处理**：`400` 名称为空、超长或含非法字符；`401` 未登录；`403` 目标路径越界；`500` 目录创建或入库失败。

#### 3.2.14 `PATCH /api/workspaces/projects/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：修改项目显示名（不重命名磁盘目录，因此不影响已有 `directory` 引用）。**权限要求：当前用户必须为该项目的 `owner` 或 `manager`**。
- **Path 参数**：`id`（`number`，`workspace_project.id`）。
- **请求体（`application/json`）**：`{ "name": string }`，校验规则同 3.2.13。
- **响应结构（`200 OK`）**：`data` 为更新后的单个 `WorkspaceProjectData`。
- **错误处理**：`400` 名称非法；`401` 未登录；`403` 非项目成员或角色为 `editor`（`data: { "code": "FORBIDDEN_ROLE" }`）；`404` 项目不存在（`data: { "code": "ENOENT" }`）。

#### 3.2.15 `DELETE /api/workspaces/projects/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：永久删除项目——按锁序递归删除 `data/workspaces` 下对应的项目目录（含画布、素材与所有成员在该项目下的 `.agent/sessions` 记录，不跟随符号链接）并级联删除 `workspace_project` 与 `workspace_project_member` 记录；若磁盘目录已不存在，仍幂等清理数据库记录。**权限要求：严格仅限该项目唯一 `owner` 执行**。
- **Path 参数**：`id`（`number`）。
- **响应结构（`200 OK`）**：`data` 为 `null`。
- **错误处理**：`401` 未登录；`403` 调用者非该项目 `owner`（含 `manager`、`editor` 或非成员系统 `admin`）或目录越界/符号链接；`404` 项目不存在（`data: { "code": "ENOENT" }`）。

#### 3.2.16 `GET /api/workspaces/projects/{id}/members`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：查询指定项目的全部协作成员列表。**权限要求：项目成员（`owner` / `manager` / `editor`）**。
- **Path 参数**：`id`（`number`，项目 ID）。
- **响应结构（`200 OK`）**：
  ```ts
  interface ProjectMemberItem {
    userId: number;
    username: string;
    nickname: string;
    role: "owner" | "manager" | "editor";
    joinedAt: string; // ISO 8601
  }
  type ListProjectMembersData = ProjectMemberItem[];
  ```
  - 排序规则：`owner` 置顶，其次 `manager`，最后 `editor`，同角色按 `joinedAt` 升序。
- **错误处理**：`401` 未登录；`403` 当前用户非该项目成员；`404` 项目不存在。

#### 3.2.17 `POST /api/workspaces/projects/{id}/members`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：按精确用户名（大小写不敏感匹配）将已注册且处于 `active` 状态的用户添加为项目协作成员，立即生效。**权限要求：`owner`（可添加为 `"manager"` 或 `"editor"`）或 `manager`（仅可添加为 `"editor"`）**。
- **Path 参数**：`id`（`number`，项目 ID）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `username` | `string` | 是 | 目标用户的登录用户名，`trim` 后长度 `3..32` |
  | `role` | `"manager" \| "editor"` | 否 | 默认 `"editor"`；不可传 `"owner"`（转让所有者须走 `3.2.20`） |
- **响应结构（`200 OK`）**：`data` 为新增后的 `ProjectMemberItem`，`message: "已添加项目成员"`。
- **错误处理**：`400` 参数非法或尝试添加处于 `disabled` 状态的账号；`401` 未登录；`403` 调用者无成员管理权限或 `manager` 试图添加 `role="manager"`；`404` 项目或目标用户名不存在；`409` `{ code: "EEXIST" }` 该用户已是本项目成员。

#### 3.2.18 `PATCH /api/workspaces/projects/{id}/members/{userId}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：调整项目内现有协作成员的角色（`"manager"` ↔ `"editor"`）。**权限要求：严格仅限该项目 `owner`**（不可修改 `owner` 自身角色）。
- **Path 参数**：`id`（`number`，项目 ID），`userId`（`number`，目标成员用户 ID）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `role` | `"manager" \| "editor"` | 是 | 目标角色 |
- **响应结构（`200 OK`）**：`data` 为更新后的 `ProjectMemberItem`，`message: "成员角色已更新"`。
- **错误处理**：`400` 尝试修改 `owner` 自身角色或参数非法；`401` 未登录；`403` 调用者非该项目 `owner`；`404` 项目或该成员记录不存在。

#### 3.2.19 `DELETE /api/workspaces/projects/{id}/members/{userId}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：移除指定项目成员，或非 `owner` 成员主动退出项目（传入自身 `userId`）。
  - **权限规则**：
    1. 当 `userId === currentUser.id`（**主动退出项目**）：`manager` 与 `editor` 允许退出；`owner` 禁止直接退出（返回 `400`，须先转让 `owner` 或直接删除项目）；
    2. 当 `userId !== currentUser.id`（**移除他人**）：`owner` 可移除任意 `manager` 或 `editor`；`manager` 仅可移除 `editor`（试图移除 `owner` 或其他 `manager` 返回 `403`）；`editor` 禁止移除他人（返回 `403`）。
  - 成员被移除或退出后，其曾在该项目 `.agent/sessions/<userId>/` 下产生的个人会话目录一并清理，项目共享画布、文档与 `assets/` 完整保留。
- **Path 参数**：`id`（`number`，项目 ID），`userId`（`number`，目标成员用户 ID）。
- **响应结构（`200 OK`）**：`data: null`，`message: "已移除项目成员"`（本人退出时为 `"已退出项目"`）。
- **错误处理**：`400` `owner` 尝试直接退出项目；`401` 未登录；`403` 权限不足；`404` 项目或目标成员不存在。

#### 3.2.20 `POST /api/workspaces/projects/{id}/transfer`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：将项目唯一 `owner` 所有权原子转让给项目内的另一位现有成员；在同一数据库事务中更新 `workspace_project.owner_user_id = targetUserId`，将目标成员角色升为 `"owner"`，并将原 `owner` 角色降为 `"manager"`。**权限要求：严格仅限当前项目 `owner`**。
- **Path 参数**：`id`（`number`，项目 ID）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `targetUserId` | `number` | 是 | 接收所有权的目标用户 ID（必须已是该项目成员、不等于当前 `owner` 且账号状态为 `active`） |
- **响应结构（`200 OK`）**：`data` 为转让后的单个 `WorkspaceProjectData`（`ownerUserId` 为 `targetUserId`，调用者 `role` 为 `"manager"`）。下次查列表时，项目进入新所有者的 `owned` 和原所有者的 `shared`，`message: "项目所有权已转让"`。
- **错误处理**：`400` `targetUserId` 为自身、非本项目现有成员或目标账号已禁用；`401` 未登录；`403` 调用者非当前项目 `owner`；`404` 项目不存在。

---

### 3.3 第三组：个人资产库与技能管理（17 个接口，归属：Spring Boot 3）

> **鉴权与用户隔离规则（`DEC-11`）**：
> 1. 本组全部 17 个接口均须登录鉴权（未登录返回 `401`），所有读写操作严格绑定当前会话 `currentUser.id`。
> 2. `/api/assets/*`（6 个接口）物理根目录由原单实例 `data/assets` 升级为用户私有资产目录 **`data/users/<userId>/assets`**，不同用户的跨项目个人素材完全物理隔离（项目内需要多人共享的资产统一存放在项目工作区 `assets/` 下）。
> 3. `/api/skills/*` 与 `/api/plugins/export`（11 个接口）合并读取只读内置核心技能（`packages/skills/*`，如 `canvas`、`workflow`）与当前用户私有技能目录 **`data/users/<userId>/skills`**（同名时用户私有技能优先）；内置核心技能允许每位用户在各自的 `skill_meta (user_id, skill_name)` 中独立开关 `setEnabled`，但禁止对只读内置技能执行 `uninstall` 或修改内部源码文件（除非用户通过 `install` 覆盖安装到个人目录）。

#### 3.3.1 `GET /api/assets/list`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：递归列出当前用户的个人全局资产库（`data/users/<userId>/assets`）的完整目录与文件树。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface AssetEntry {
    name: string;
    path: string;
    type: "file" | "directory";
    children?: AssetEntry[];
  }
  interface AssetsListData {
    entries: AssetEntry[];
  }
  ```

#### 3.3.2 `GET /api/assets/read`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：读取或下载全局资产库中的指定文件（二进制流）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `path` | `string` | 是 | 全局资产相对路径，长度 `1..4096` |
  | `download` | `"true"` | 否 | 传 `"true"` 时添加 `Content-Disposition: attachment` 触发浏览器下载 |
- **响应结构（`200 OK`）**：二进制文件流（支持 HTTP `Range`）。
- **错误处理**：`400` 路径指向目录；`403` 越界；`404` 文件不存在。

#### 3.3.3 `PUT /api/assets/save`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：向全局资产库上传新建文件（自动递归创建父目录，采用 `exclusive: true` 模式，同名文件已存在时拒绝覆盖）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `path` | `string` | 是 | 全局资产相对路径，长度 `1..4096` |
- **请求体**：`application/octet-stream`（上限 `100MB`）。
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 文件内容为空或路径非法；`403` 越界；`409` `EEXIST` 同名资产已存在；`413` 超过 100MB。

#### 3.3.4 `POST /api/assets/mkdir`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在全局资产库中创建目录。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `path` | `string` | 是 | 目录相对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`403` 越界；`404` 父目录不存在；`409` `EEXIST`。

#### 3.3.5 `POST /api/assets/rename`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在全局资产库内重命名或移动文件/目录（不覆盖已存在目标）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `path` | `string` | 是 | 源相对路径，长度 `1..4096` |
  | `target` | `string` | 是 | 目标相对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 移动目录至自身子目录；`403` 越界；`404` 源不存在；`409` `EEXIST`。

#### 3.3.6 `DELETE /api/assets/remove`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：删除全局资产库中的文件或递归删除目录（禁止删除资产根目录）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `path` | `string` | 是 | 待删除相对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`403` 越界或尝试删除根目录；`404` 目标不存在。

#### 3.3.7 `GET /api/skills/get`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：获取已安装的全局 Markdown 技能（Skills）列表及其启用状态。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface SkillSummary {
    name: string;
    version: string;
    displayName: string;
    description: string;
    author: string;
    github: string;
    enabled: boolean;
  }
  type GetSkillsData = SkillSummary[];
  ```

#### 3.3.8 `POST /api/skills/install`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：通过上传本地 `.zip` / `.md` Base64 包或远程 URL 安装 Markdown 技能包（内置 ZIP 路径穿越防护、符号链接拒绝、单文件及总解压大小 <= 20MB 校验、`SKILL.md` Frontmatter 校验及失败自动回滚）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 条件必填 | 本地安装时必填，最大长度 `128`（后缀 `.zip` 或 `.md`） |
  | `base64` | `string` | 条件必填 | 本地安装时必填，解码后字节上限 `20MB`（`20971520` 字节） |
  | `url` | `string` | 条件必填 | 远程安装时必填，合法 URL，最大长度 `4096`（与 `fileName + base64` 二选一） |
  | `force` | `boolean` | 否 | 已存在同名技能时是否强制覆盖安装，默认 `false` |
- **响应结构（`200 OK`）**：`data` 为安装后的 `SkillSummary`，`message: "技能已安装"`。
- **错误处理**：`400` 包格式非法、缺少 `SKILL.md`、Frontmatter 中 `name`/`description` 缺失或同名已存在且未传 `force: true`。

#### 3.3.9 `DELETE /api/skills/uninstall`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：卸载并删除指定的全局技能。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`404` 技能不存在。

#### 3.3.10 `PUT /api/skills/setEnabled`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：启用或禁用指定的全局技能。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
  | `enabled` | `boolean` | 是 | 目标启用状态 |
- **响应结构（`200 OK`）**：`data: { name: string, enabled: boolean }`。
- **错误处理**：`404` 技能不存在。

#### 3.3.11 `GET /api/skills/list`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：列出指定技能包内的入口文件与全部附属文件列表（遵循 `.toonflowOrder.json` 自定义排序）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "mainPath": "SKILL.md",
      "files": ["SKILL.md", "references/guide.md"]
    },
    "message": "成功"
  }
  ```
- **错误处理**：`404` 技能不存在。

#### 3.3.12 `GET /api/skills/read`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：读取技能包内指定文件的 UTF-8 文本内容（不传 `path` 时默认读取入口 `SKILL.md`）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
  | `path` | `string` | 否 | 技能目录内相对路径，长度 `1..1024` |
- **响应结构（`200 OK`）**：`data: { content: string }`。
- **错误处理**：`400` 路径非法或非 UTF-8 文本；`404` 技能或文件不存在；`413` 文件超过 `20MB`。

#### 3.3.13 `PUT /api/skills/save`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：保存技能包内指定文件的文本内容。若保存的是入口 `SKILL.md`，强制校验 YAML Frontmatter（`name` 必须与当前技能目录名一致，`description` 非空且不超过 1024 字）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
  | `path` | `string` | 否 | 技能内文件相对路径，长度 `1..1024`；省略时保存主文件 `SKILL.md` |
  | `content` | `string` | 是 | UTF-8 文本内容，上限 `20MB` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` Frontmatter 校验失败或禁止修改 `.toonflowOrder.json`；`404` 技能不存在。

#### 3.3.14 `POST /api/skills/create`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在指定技能包内新建空白附属文件（`exclusive: true`）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
  | `path` | `string` | 是 | 新文件相对路径，长度 `1..1024`（禁止为 `.toonflowOrder.json`） |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`404` 技能不存在；`409` `EEXIST` 文件已存在。

#### 3.3.15 `PUT /api/skills/move`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在指定技能包内移动或重命名附属文件（禁止移动主文件 `SKILL.md`）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
  | `path` | `string` | 是 | 源相对路径，长度 `1..1024` |
  | `target` | `string` | 是 | 目标相对路径，长度 `1..1024` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 尝试移动 `SKILL.md`；`404` 技能或源文件不存在；`409` 目标已存在。

#### 3.3.16 `PUT /api/skills/order`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：保存技能包内附属文件的排序列表（写入 `.toonflowOrder.json`）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | 技能标识名，长度 `1..1024` |
  | `order` | `string[]` | 是 | 相对路径数组，最多 `2000` 项，每项长度 `1..1024` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`404` 技能不存在。

#### 3.3.17 `GET /api/plugins/export`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：将已安装的指定技能打包导出为 `.zip` 压缩包下载（自动剔除内部元数据文件 `.toonflowOrder.json`；路径保持 `/api/plugins/export` 不变，但仅支持导出技能）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `type` | `"skill"` | 是 | 导出类型枚举，**唯一合法值为 `"skill"`**（不再支持 `"node"`、`"tool"`、`"agent"`、`"ext"`，传入其他值直接返回 `400 Bad Request`） |
  | `name` | `string` | 是 | 技能名称，正则 `/^[a-zA-Z0-9][a-zA-Z0-9-]*$/`，长度 `1..96` |
- **响应结构（`200 OK` 二进制流）**：
  - `Content-Type: application/zip`
  - `Content-Disposition: attachment; filename="<name>.zip"`
- **错误处理**：`400` `type` 非 `"skill"` 或 `name` 格式非法；`404` 技能不存在；`413` 打包体积超过 `20MB` 或条目超过 `2000` 个。

---

### 3.4 第四组：语言模型与 FFmpeg 引擎（7 个接口，归属：Spring Boot 3）

> **鉴权与角色边界规则（`DEC-11`）**：
> 1. 本组全部 7 个接口均须登录鉴权（未登录返回 `401`）。
> 2. `GET /api/ai/models` 读取**当前登录用户个人配置**中已启用的语言模型列表。
> 3. FFmpeg 为服务器级共享环境。所有登录用户可查询就绪状态，项目成员可执行合成。安装详情、下载进度、下载与取消需要系统管理员权限。

#### 3.4.1 `POST /api/providers/models`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在设置面板配置语言模型供应商时，使用用户输入的 `apiUrl`、`protocol` 与 `apiKey` 请求上游供应商 `{apiUrl}/v1/models` 接口，拉取可用模型列表。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `apiUrl` | `string` | 是 | 合法 `http:` / `https:` URL，长度 `1..2048`，不得包含用户名密码、Query 或 Hash |
  | `protocol` | `"openai-completions" \| "openai-responses" \| "anthropic-messages"` | 是 | 通信协议类型 |
  | `apiKey` | `string` | 是 | API 密钥，`trim` 后长度 `1..8192` |
- **响应结构（`200 OK`）**：
  ```ts
  interface UpstreamModelItem {
    id: string;
    label: string;
    contextWindow?: number;
    maxOutputTokens?: number;
  }
  type FetchModelsData = UpstreamModelItem[];
  ```
- **错误处理**：`400` URL 格式错误；`502` 请求上游模型列表超时、状态码非 2xx 或响应结构不含 `data` 数组。

#### 3.4.2 `GET /api/ai/models`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：读取全局设置中所有**已启用且配置了有效 `apiKey` / `apiUrl`** 的语言模型列表（供前端 Agent 模型选择器与文本生成节点使用）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface ConfiguredLanguageModel {
    providerId: string;
    providerLabel: string;
    protocol: "openai-completions" | "openai-responses" | "anthropic-messages";
    modelId: string;
    label: string;
    contextWindow: number; // 默认 128000
    maxOutputTokens: number; // 默认 16384
  }
  type AiModelsData = ConfiguredLanguageModel[];
  ```

#### 3.4.3 `GET /api/ffmpeg/status`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：查询服务器 FFmpeg / FFprobe 二进制就绪状态。普通成员仅得到 `{ ready: boolean }`，管理员得到下方完整诊断。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface DownloadState {
    phase: "idle" | "downloading" | "verifying" | "installing" | "completed" | "error" | "cancelled";
    file?: string;
    received: number;
    total?: number;
    error?: string;
  }
  interface ToolBinaryStatus {
    path?: string;
    origin?: "download" | "system";
    version?: string;
    error?: string;
  }
  interface FfmpegStatusData {
    ready: boolean;
    platform: string;
    arch: string;
    target: string;
    supported: boolean;
    directory: string;
    version: string;
    sources: Array<{
      id: "github" | "npmmirror";
      label: string;
      description: string;
      available: boolean;
      homepage: string;
    }>;
    config: {
      mode: "auto" | "system" | "download";
      source: "github" | "npmmirror";
    };
    tools: {
      ffmpeg: ToolBinaryStatus;
      ffprobe: ToolBinaryStatus;
    };
    download: DownloadState;
  }
  ```

#### 3.4.4 `GET /api/ffmpeg/progress`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员。普通成员请求返回 `403 FORBIDDEN_ROLE`。
- **用途**：查询 FFmpeg 二进制包当前的下载进度快照。
- **请求参数**：无。
- **响应结构（`200 OK`）**：`data` 为 `DownloadState`（结构同 3.4.3 节：`{ phase, file?, received, total?, error? }`）。

#### 3.4.5 `POST /api/ffmpeg/download`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`role === "admin"`）。
- **用途**：启动从指定镜像源下载服务器级 FFmpeg 与 FFprobe 二进制包。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | 下载源 ID（`"github" \| "npmmirror"`），长度 `1..40` |
- **响应结构（`200 OK`）**：`data` 为 `DownloadState`，`message: "已开始下载 FFmpeg"`。
- **错误处理**：`400` 不支持的平台或无效下载源；`401` 未登录；`403` `{ code: "FORBIDDEN_ROLE" }` 非系统管理员。

#### 3.4.6 `POST /api/ffmpeg/cancel`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`role === "admin"`）。
- **用途**：取消当前正在进行的 FFmpeg 二进制包下载任务。
- **请求体**：无。
- **响应结构（`200 OK`）**：`data` 为取消后的 `DownloadState`，`message: "已取消下载"`。
- **错误处理**：`401` 未登录；`403` `{ code: "FORBIDDEN_ROLE" }` 非系统管理员。

#### 3.4.7 `GET /api/ffmpeg/events`（已按 DEC-15 下线）

#### 3.4.8 `POST /api/ffmpeg/execute`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在指定工作区上下文中执行流式 FFmpeg 合成指令链、预检（`prepare`）或取消正在运行的合成任务（`cancel`）。
- **请求体（`application/json`，对应源码 [`FfmpegExecuteController.java`](../apps/server/src/main/java/com/toonflow/server/controller/ffmpeg/FfmpegExecuteController.java)）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `requestId` | `string (uuid)` | 是 | 任务唯一 UUID |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `options` | `object` | 是 | `{ source?: string, cwd?: string, niceness?: -20..20, priority?: -20..20, stdoutLines?: number, timeout?: number }` |
  | `calls` | `FfmpegCall[]` | 是 | 链式方法调用数组（最多 `2048` 项），每项 `{ method: string (1..64), args: JSONValue[] (max 128), undefinedArgs?: number[] }` |
  | `operation` | `FfmpegCall` | 是 | 终结操作，其 `method` 决定 JSON 模式或 SSE 模式（详见 1.3.2 节） |
- **响应结构（按 `operation.method` 双模式分流）**：
  - **模式 A（JSON 模式，当 `operation.method === "cancel"` 或 `"prepare"` 时）**：
    - `Content-Type: application/json; charset=utf-8`
    - 成功返回 `200 OK`：`{"code": 200, "data": null, "message": "成功"}`。
    - 若 `prepare` 时本地 FFmpeg/FFprobe 未就绪，向请求方返回 **HTTP `424 Failed Dependency`**：`{"code": 424, "data": {"code": "FFMPEG_REQUIRED"}, "message": "..."}`。
  - **模式 B（SSE 模式，当 `operation.method` 为 11 个 `runMethods` 或 9 个 `queryMethods` 之一时）**：
    - `Content-Type: text/event-stream; charset=utf-8`
    - 每 `1,000ms`（1 秒）发送保活帧 `": keepalive\n\n"`。
    - 事件数据帧格式为 `data: {"event": "<eventType>", "args": [...]}\n\n`：
      - 中间事件帧：
        - `"start"`：`args: [commandLine: string]`
        - `"codecData"`：`args: [codecData: object]`
        - `"progress"`：`args: [progress: { percent?: number, timemark?: string, frames?: number, currentFps?: number, currentKbps?: number, targetSize?: number }]`
        - `"stderr"`：`args: [line: string]`
        - `"filenames"`：`args: [filenames: string[]]`
      - 终结事件帧（流结束前必发送以下三者之一，随后立即 `res.end()`）：
        - `"end"`：`args: [stdout: string | null, stderr: string | null]`（`runMethods` 执行完成）
        - `"result"`：`args: [data: JSONValue]`（`queryMethods` 如 `ffprobe` 查询完成）
        - `"error"`：`args: [err: { name: string, message: string, code?: string }, stdout?: string | null, stderr?: string | null]`
- **错误处理**：`400` 参数或路径非法；`403`/`404` 工作区越界或不存在；`409` 同一工作区下相同 `requestId` 的任务已在运行中；`424` `{ code: "FFMPEG_REQUIRED" }` FFmpeg 二进制未就绪。

---

### 3.5 第五组：主 Agent 会话与推理（10 个接口，Spring Boot 3 代理至 Bun `agentRuntime`）

> **鉴权、会话隔离与个人算力规则（`DEC-11`）**：
> 1. 本组全部 10 个接口均须登录鉴权（未登录返回 `401`），且请求参数/请求体中的 `directory` 经 Spring Boot 3 网关校验必须归属当前用户具备成员身份（`owner` / `manager` / `editor`）的项目（否则返回 `403 Forbidden`）。
> 2. Spring Boot 3 网关剥离外部伪造头后注入 `X-Toonflow-Internal-Token` 与 `X-TakeOne-User-Id` 转发至 Bun `agentRuntime`。
> 3. **项目内按用户隔离会话**：Bun `agentRuntime` 将每个成员的主 Agent 会话物理隔离存储于 `<workspace>/.agent/sessions/<userId>/*.jsonl`，活跃会话互斥锁、挂起的 `askUser (callId)` 与 `canvasCall (callId)` 均按 `(userId, directory)` 维度隔离——同一项目下不同协作成员可各自独立并行运行 Agent 对话，互不阻塞、互不可见；Agent 调用的语言模型、媒体模型、长期记忆（`memory.md`）、`AGENTS.md`、个人素材与自定义技能一律读取当前发送者 `data/users/<userId>/` 下的个人配置与算力，而 Agent 在工作区内生成的 `.md` 剧本、画布节点与 `assets/` 产物在项目内全员共享。

#### 3.5.1 `POST /api/agent`
- **服务归属**：Spring Boot 3 网关流式代理 → Bun `agentRuntime`
- **用途**：发起主 Agent 流式对话推理（支持多模态图片附件、`@` 引用画布/节点/资产、重发历史消息、动态注入当前打开画布的 `node:*` 工具集，以及流式输出思考过程、工具调用、子 Agent 状态与 `askUser` 提问）。
- **请求体（`application/json`，对应源码 [`routes/agent/index.ts`](../apps/agentRuntime/src/routes/agent/index.ts)）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `prompt` | `string` | 是 | 用户输入文本（当存在非空 `attachments`、非空 `mentions` 或 `resendFrom` 时允许为空字符串 `""`，否则 `trim` 后非空） |
  | `directory` | `string` | 是 | 工作区绝对路径，非空 |
  | `attachments` | `Array<{ name: string, path: string, mimeType: string }>` | 否 | 最多 `20` 个工作区图片附件（每项 `path` 为工作区相对路径，图片体积 <= 20MB） |
  | `mentions` | `AgentMention[]` | 否 | 最多 `20` 个 `@` 引用对象（联合类型：`canvas` \| `node` \| `output` \| `asset`） |
  | `providerId` | `string` | 是 | 语言模型供应商 ID |
  | `modelId` | `string` | 是 | 语言模型 ID |
  | `thinkingLevel` | `"off" \| "low" \| "medium" \| "high"` | 否 | 深度思考等级 |
  | `sessionFile` | `string` | 否 | 会话 JSONL 文件名（位于工作区 `.agent/sessions/<userId>/` 下），正则 `/^[\w-]+\.jsonl$/`；省略时自动创建新会话 |
  | `resendFrom` | `string` | 否 | 历史消息条目 ID，长度 `1..128`；传入时将该条目及其后续记录标记删除并重新推理 |
  | `canvas` | `{ id: string, tools: CanvasNodeTool[] }` | 否 | 当前打开画布绑定的节点工具集（最多 `1000` 个工具，`name` 正则 `/^node:[a-z][a-zA-Z0-9]*$/`） |
- **响应协议（NDJSON `application/x-ndjson; charset=utf-8`，对应源码 [`agent/runtime/types.ts`](../apps/agentRuntime/src/agent/runtime/types.ts)）**：
  - 每行输出一个 `AgentEvent` JSON 对象（20s `\n` 保活心跳）：
    ```ts
    type AgentEvent =
      | { type: "session"; file: string; id: string; name: string }
      | { type: "userMessage"; id: string }
      | { type: "accepted"; sessionFile: string }
      | { type: "thinking"; delta: string }
      | { type: "text"; delta: string }
      | { type: "tool"; tool: { id: string; name: string; label: string; arguments: Record<string, unknown>; status: "streaming" | "running" | "completed" | "error"; content: string; startedAt?: number; finishedAt?: number } }
      | { type: "canvasCall"; callId: string; name: string; args: Record<string, unknown> }
      | { type: "question"; callId: string; questions: AgentQuestionItem[] }
      | { type: "subAgent"; subAgent: AgentSubAgent }
      | { type: "subAgentEvent"; subAgentId: string; event: AgentSubAgentStreamEvent }
      | { type: "subAgentReport"; subAgentId: string; report: { title: string; content: string; timestamp?: number } }
      | { type: "report"; title: string; content: string; timestamp?: number }
      | { type: "compaction"; status: "start" | "end"; summary?: string; tokensBefore?: number }
      | { type: "stats"; stats: AgentStats; contextUsage?: AgentContext }
      | { type: "error"; message: string }
      | { type: "done" };
    ```
- **错误处理**：建连前校验失败返回 JSON `400` / `404` / `409`（如 `"当前项目已有运行中的对话，请等待完成后再发送"`）；建连后异常通过 `{ "type": "error", "message": "..." }` 帧下发，并以 `{ "type": "done" }` 帧结束。

#### 3.5.2 `POST /api/agent/create`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：在指定工作区的 `.agent/sessions/<userId>/` 下创建新的空白会话 JSONL 文件，并返回该会话详情（对应源码 [`routes/agent/create.ts`](../apps/agentRuntime/src/routes/agent/create.ts)）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data` 为新建会话的 `AgentSessionDetail`（结构同 3.5.4 节）。

#### 3.5.3 `GET /api/agent/list`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：列出指定工作区 `.agent/sessions/<userId>/` 下的所有当前用户主 Agent 会话摘要（按修改时间降序排列，对应源码 [`routes/agent/list.ts`](../apps/agentRuntime/src/routes/agent/list.ts)）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：
  ```ts
  interface AgentSessionListItem {
    file: string;         // 如 "2026-10-28T06-00-00-000Z_uuid.jsonl"
    name: string;         // 会话标题
    modified: string;     // ISO 8601 修改时间字符串
    messageCount: number; // 有效消息数
  }
  type ListAgentSessionsData = AgentSessionListItem[];
  ```

#### 3.5.4 `GET /api/agent/get`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：读取指定会话的完整历史消息、Token 统计、上下文窗口占用率、模型配置、子 Agent 状态及当前是否正在运行（`running`，对应源码 [`routes/agent/get.ts`](../apps/agentRuntime/src/routes/agent/get.ts)）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `sessionFile` | `string` | 是 | 会话文件名，正则 `/^[\w-]+\.jsonl$/` |
- **响应结构（`200 OK`）**：
  ```ts
  interface AgentSessionDetail {
    file: string;
    name: string;
    messages: AgentSessionMessage[];
    stats: AgentStats;
    contextUsage?: AgentContext;
    providerId?: string;
    modelId?: string;
    thinkingLevel?: "off" | "low" | "medium" | "high";
    parentFile?: string;
    subAgents: AgentSubAgent[];
    running: boolean;
  }
  ```
- **错误处理**：`404` 会话不存在。

#### 3.5.5 `PATCH /api/agent/rename`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：重命名指定的主 Agent 会话标题（对应源码 [`routes/agent/rename.ts`](../apps/agentRuntime/src/routes/agent/rename.ts)）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `sessionFile` | `string` | 是 | 会话文件名，正则 `/^[\w-]+\.jsonl$/` |
  | `name` | `string` | 是 | 新会话名称，`trim` 后长度 `1..80` |
- **响应结构（`200 OK`）**：`data: { name: string }`。
- **错误处理**：`404` 会话不存在；`409` 会话正在运行中。

#### 3.5.6 `DELETE /api/agent/message`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：在会话 JSONL 中追加墓碑记录（`messageDelete`），逻辑删除指定的历史消息条目或某条用户消息对应的助手回复。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `sessionFile` | `string` | 是 | 会话文件名，正则 `/^[\w-]+\.jsonl$/` |
  | `entryIds` | `string[]` | 条件必填 | 待删除条目 ID 数组，长度 `1..1000`（与 `replyTo` 二选一） |
  | `replyTo` | `string` | 条件必填 | 删除该用户消息 ID 之后的紧邻助手回复轮次，长度 `1..128` |
- **响应结构（`200 OK`）**：`data` 为更新后的 `AgentSessionDetail`。
- **错误处理**：`400` 未找到可删除的消息；`404` 会话不存在；`409` 当前会话正在运行中，禁止删除消息。

#### 3.5.7 `POST /api/agent/answer`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：提交用户对 `askUser` 工具提问的回答（包括算力消耗授权确认、多选题/表单回答、跳过或取消），唤醒挂起的 Agent 工具协程（对应源码 [`routes/agent/answer.ts`](../apps/agentRuntime/src/routes/agent/answer.ts)）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `callId` | `string (uuid)` | 是 | 对应 `question` 事件的 `callId` |
  | `cancelled` | `boolean` | 否 | 用户是否取消提问 |
  | `skipped` | `boolean` | 否 | 用户是否跳过提问 |
  | `answer` | `string` | 否 | 单题简答文本，`trim` 后长度 `1..8000` |
  | `values` | `Record<string, string \| number \| boolean \| null \| string[]>` | 否 | 多题/结构化键值回答（最多 20 个键） |
  > **校验规则**：`cancelled === true`、`skipped === true`、非空 `answer` 或非空 `values` 四者至少满足其一。
- **响应结构（`200 OK`）**：
  - 当 `cancelled: true` 时：`data: null`；
  - 当 `skipped: true` 时：`data: { answer: "用户跳过了本次提问", skipped: true }`；
  - 当正常回答时：`data: { answer: string, values?: Record<string, unknown> }`。
- **错误处理**：`404` 未找到待回答的问题（已超时或会话已结束）。

#### 3.5.8 `POST /api/agent/canvasResult`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：前端画布执行完 `canvasCall`（读取/编辑/运行节点）后，向 Bun `agentRuntime` 回传执行结果或错误信息。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，非空 |
  | `callId` | `string (uuid)` | 是 | 对应 `canvasCall` 事件的 `callId` |
  | `result` | `JSONValue` | 条件必填 | 成功时的返回数据（与 `error` 二选一） |
  | `error` | `string` | 条件必填 | 失败时的错误描述，`trim` 后长度 `1..8000` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`404` 未找到等待中的画布调用。

#### 3.5.9 `GET /api/agent/mentionSource`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`（或由 Spring Boot 3 直接读取工作区画布与资产索引）
- **用途**：为聊天输入框的 `@` 提及菜单提供分页检索与条目解析（支持检索画布、画布内节点、节点输出项以及工作区图片/视频资产）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `operation` | `"canvases" \| "nodes" \| "outputs" \| "selectCanvas" \| "assets" \| "selectAsset"` | 是 | 查询操作类型 |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `canvasId` | `string` | 条件必填 | 当 `operation` 为 `nodes` \| `outputs` \| `selectCanvas` 时必填，长度 `1..1024` |
  | `nodeId` | `string` | 条件必填 | 当 `operation` 为 `outputs` \| `selectCanvas`（定位节点时）必填，长度 `1..256` |
  | `outputId` | `string` | 否 | 当 `operation === "selectCanvas"` 且定位具体输出项时传入，长度 `1..256` |
  | `path` | `string` | 条件必填 | 当 `operation === "selectAsset"` 时必填，资产相对路径，长度 `1..4096` |
  | `query` | `string` | 否 | 搜索关键字，最大长度 `200` |
  | `cursor` | `string` | 否 | 分页游标，最大长度 `64` |
  | `limit` | `number` | 否 | 每页条数，整数 `1..50`，默认 `20` |
- **响应结构（`200 OK`）**：
  - 列表操作（`canvases` / `nodes` / `outputs` / `assets`）：返回 `{ items: MentionCandidateItem[], nextCursor: string | null }`；
  - 选中操作（`selectCanvas` / `selectAsset`）：返回解析后的 `AgentMention` 对象。
- **错误处理**：`400` 缺少条件必填参数；`404` 目标画布、节点或资产不存在。

#### 3.5.10 `GET /api/agent/skills`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：获取当前工作区会话可用的技能。同名时依次采用项目技能、账号已安装技能和只读内置技能。账号的启用设置同时作用于个人和内置技能，项目技能由当前工作区提供。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": [
      { "name": "storyboard-writer", "description": "..." }
    ],
    "message": "成功"
  }
  ```

---

### 3.6 第六组：多模态生成与媒体供应商沙箱（14 个接口，Spring Boot 3 协同 Bun `agentRuntime`）

> **鉴权与独立算力隔离规则（`DEC-11`）**：
> 1. 本组全部 14 个接口均须登录鉴权（未登录返回 `401`），Spring Boot 3 注入 `X-TakeOne-User-Id` 协同或转发至 Bun `agentRuntime`。
> 2. 媒体供应商（`.ts` 源码与 API Key 配置）按 `(user_id, provider_id)` 及 `data/users/<userId>/providers/*.ts` 完全按用户隔离；当请求包含工作区 `directory` 参数时（`POST /api/ai/generate` 携带 `references`、`POST /api/ai/media/generate`、以及 `POST /api/ai/media/price` 传入 `directory` 时），网关先校验当前用户为该项目成员（非成员返回 `403`），实际执行生成与计价时 **100% 调用当前登录用户本人账号下配置的供应商与 API Key**。

#### 3.6.1 `POST /api/ai/generate`
- **服务归属**：Spring Boot 3 网关流式代理 → Bun `agentRuntime`
- **用途**：供画布文本生成节点、小说转剧本节点、分镜提取节点等调用的通用流式大语言模型推理接口（支持将工作区内的图片、视频封面帧、文本文件作为多模态 `references` 注入上下文）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `providerId` | `string` | 是 | 语言模型供应商 ID，长度 `1..200` |
  | `modelId` | `string` | 是 | 模型 ID，长度 `1..200` |
  | `context` | `object` | 是 | `{ systemPrompt?: string (max 100000), messages: Message[] (1..2000), tools?: Tool[] (max 32) }`，序列化体积 <= `8MB` |
  | `directory` | `string` | 条件必填 | 当传入非空 `references` 时必填，工作区绝对路径，长度 `1..4096` |
  | `references` | `ReferenceInput[]` | 否 | 最多 `32` 项，支持 `dataType: "STRING" \| "IMAGE" \| "VIDEO" \| "FILE"` |
- **响应协议（SSE `text/event-stream; charset=utf-8`）**：
  - 保活帧（每 20s）：`": keepalive\n\n"`
  - 文本增量帧：`data: {"type":"text","delta":"..."}\n\n`
  - 思考增量帧：`data: {"type":"reasoning","delta":"..."}\n\n`
  - 完成帧：`data: {"type":"done","message":{...}}\n\n`
  - 错误帧：`data: {"type":"error","message":"..."}\n\n`

#### 3.6.2 `GET /api/ai/media/models`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：获取所有已启用媒体供应商下的可用媒体模型列表及其扁平参数约束字段（供画布图片/视频/音频生成节点渲染动态表单）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：`data: MediaModelItem[]`（每项包含 `providerId`、`providerLabel`、`modelId`、`label`、`type: "image" | "video" | "audio"`、`supportsPrice`，以及按类型可选的扁平约束字段：`mode`、`durationResolutionMap`、`audio`（视频模型），`imageSizes`、`imageRatios`（图片模型），`voices`（音频模型）；节点表单直接消费扁平字段，不返回嵌套 `rules` 键，对应源码 [`media/generation.ts`](../apps/agentRuntime/src/media/generation.ts) 的 `listMediaModels`）。

#### 3.6.3 `POST /api/ai/media/generate`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：执行图片、视频或音频多模态生成，自动将生成的远程或 Base64 媒体资产下载并原子落盘至工作区指定目录（默认 `"assets/generated"`）。
- **请求体（`application/json`，按 `mediaType` 区分的 `z.strictObject` 联合 Schema，对应源码 [`tools/mediaGeneration/runtime.ts`](../apps/agentRuntime/src/tools/mediaGeneration/runtime.ts)）**：
  - **公共字段（所有 `mediaType` 均包含）**：
    | 字段名 | 类型 | 必填 | 校验规则与说明 |
    | :--- | :--- | :--- | :--- |
    | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
    | `mediaType` | `"image" \| "video" \| "audio"` | 是 | 媒体类型判别字段 |
    | `providerId` | `string` | 是 | 媒体供应商 ID，`trim` 后长度 `1..200` |
    | `modelId` | `string` | 是 | 媒体模型 ID，`trim` 后长度 `1..200` |
    | `prompt` | `string` | 是 | 正向提示词，`trim` 后长度 `1..100000` |
    | `outputDirectory` | `string` | 否 | 工作区内相对输出目录，默认 `"assets/generated"` |
    | `images` | `Record<string, string[]>` | 否 | 参考图槽位映射（最多 32 个槽位，每槽位最多 32 张工作区相对路径图片） |
    | `ratio` | `string` | 否 | 画面比例，`trim` 后长度 `1..64` |
  - **`mediaType === "image"` 专属可选字段**：
    - `size?: string (1..64)`、`count?: int (1..100)`、`seed?: int`、`guidanceScale?: number (0..100)`、`steps?: int (1..500)`、`style?: string (1..200)`、`strength?: number (0..1)`、`enhancePrompt?: boolean`、`transparent?: boolean`、`optimizePromptMode?: string (1..64)`、`watermark?: boolean`、`negativePrompt?: string (max 100000)`。
  - **`mediaType === "video"` 专属可选字段**：
    - `resolution?: string (1..64)`、`duration?: number (0 < d <= 3600)`、`fps?: int (1..240)`、`seed?: int`、`motionStrength?: number (0..100)`、`cameraMotion?: string (1..128)`、`style?: string (1..200)`、`loop?: boolean`、`generateAudio?: boolean`、`watermark?: boolean`、`camerafixed?: boolean`、`negativePrompt?: string (max 100000)`、`videos?: Record<string, string[]>`、`audios?: Record<string, string[]>`。
  - **`mediaType === "audio"` 专属可选字段**：
    - `duration?: number (0 < d <= 3600)`、`seed?: int`、`style?: string (1..200)`、`voice?: string (1..200)`、`speed?: number (0 < s <= 10)`、`language?: string (1..64)`、`lyrics?: string (max 100000)`、`instrumental?: boolean`、`sampleRate?: int (1..384000)`、`bitrate?: int (1..10000000)`、`channels?: int (1..16)`、`emotion?: string (1..128)`、`pitch?: number (-100..100)`、`volume?: number (0..1000)`、`negativePrompt?: string (max 100000)`、`audios?: Record<string, string[]>`。
- **响应协议（前导 `\n` 保活 Chunked JSON `200 OK`，分帧与错误处理详见 1.3.3 节）**：
  ```ts
  interface GeneratedMediaAsset {
    path: string;     // 工作区内相对路径，如 "assets/generated/..."
    mimeType: string;
    mediaType: "image" | "video" | "audio";
  }
  type MediaGenerateResponse = ApiResponse<GeneratedMediaAsset[]>;
  ```

#### 3.6.4 `POST /api/ai/media/price`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：在画布节点或 Agent 发起生成前，调用对应媒体供应商 `.ts` 脚本可选的 `getPrice(request)` 钩子实时计算本次请求的预计费用（进程内最多缓存 500 项，有效期 30 秒；超时时间 `8,000ms`）。
- **Agent 算力确认**：单次和批量生成工具用实际请求参数取得报价并出卡。供应商返回 `null` 时展示「算力消耗未知」，用户可在卡片上选择是否继续。报价查询失败时暂停生成。工具在确认后复核模型、参数、引用与报价，批量节点在消耗授权前再次复核，每个已批准节点可生成一次。
- **请求体（`application/json`）**：与 `POST /api/ai/media/generate` 结构一致（区别：`directory` 可选，`prompt` 允许为空字符串且最大长度 `100000`）。
- **响应结构（`200 OK`）**：
  ```ts
  /**
   * 若 .ts 供应商返回 { amount: number, unit: string }，运行时自动规范化为：
   * { price: `${amount} ${unit}`, tips: "以实际扣费为准" }
   */
  type MediaPriceData = {
    price: string; // 非空展示字符串，如 "0.15 USD"
    tips: string;  // 提示文本，如 "以实际扣费为准"
  } | null;
  ```

#### 3.6.5 `POST /api/ai/media/balance`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：调用当前用户配置的第三方媒体供应商 `.ts` 脚本中可选的 `getBalance()` 钩子查询该第三方平台自身的账户余额（超时时间 `20,000ms`；**仅用于查询第三方媒体供应商自身余额，不涉及任何自有平台的充值、扣费、套餐或余额账本**）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `providerId` | `string` | 是 | 媒体供应商 ID，正则 `/^[a-z][a-zA-Z0-9]{0,95}$/` |
  | `apiKey` | `string` | 否 | 临时传入用于校验/测试的 API Key，最大长度 `16384`；省略时使用当前用户设置中已保存的该供应商配置 |
- **响应结构（`200 OK`）**：
  ```ts
  interface ProviderBalance {
    balance: number;            // 有限数值 (finite number)
    unit: string;               // 货币/点数单位，trim 后长度 1..64
    keyBalance?: number | null; // 当前 API Key 剩余子额度（可选）
    totalConsumption?: number;  // 累计消耗（可选）
    totalRecharge?: number;     // 累计充值（可选）
  }
  interface BalanceSnapshot {
    /** 基于进程内临时密钥、当前 userId 与供应商配置经 HMAC-SHA256 派生的 64 位十六进制会话账户摘要 ID */
    accountId: string;
    /** 供应商未实现 getBalance 时为 null */
    balance: ProviderBalance | null;
    /** 每次刷新递增的快照版本号 */
    revision: number;
  }
  type MediaBalanceResponse = ApiResponse<BalanceSnapshot>;
  ```
- **错误处理**：`400` 参数错误；`401` 未登录；`404` 媒体供应商不存在；`500` 上游余额查询失败。

#### 3.6.6 `GET /api/ai/media/balanceEvents`
- **服务归属**：Spring Boot 3 网关流式代理 → Bun `agentRuntime`
- **用途**：订阅当前用户所属第三方媒体供应商账户余额变动 SSE 事件流。当该用户的供应商完成一次媒体生成任务后，运行时自动异步调用其 `getBalance()` 钩子并将最新 `BalanceSnapshot` 推送给该用户的已订阅连接。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `accountIds` | `string` | 是 | 1..100 个逗号分隔的 64 位小写十六进制 `accountId`（由 `POST /api/ai/media/balance` 返回，正则 `/^[a-f0-9]{64}(,[a-f0-9]{64}){0,99}$/`，总长 <= `6499`） |
- **响应协议（SSE `text/event-stream; charset=utf-8`）**：
  - **建连首帧**：建连成功后立即针对每个订阅的 `accountId` 发送一条当前内存快照帧：
    `data: {"accountId":"...","balance":{...},"revision":1}\n\n`
  - **保活帧（每 20s）**：`": keepalive\n\n"`
  - **余额更新推送帧**：当媒体生成结束触发后台刷新成功后推送：
    `data: {"accountId":"...","balance":{"balance":98.5,"unit":"USD"},"revision":2}\n\n`
- **错误处理与临时 `accountId` 失效/归属校验机制（已锁定 `DEC-09` + `DEC-11`）**：
  - 保留基于 Bun 进程状态的临时 `accountId`，且每个内存 `accountId` 条目绑定创建时的 `ownerUserId`；
  - 若请求的任一 `accountId` 在当前 Bun `agentRuntime` 进程内存中不存在，**或其绑定的 `ownerUserId` 与当前请求头 `X-TakeOne-User-Id` 不一致（防跨用户猜解订阅）**，在建立 SSE 流之前统一返回 **HTTP `404 Not Found`**（`{"code":404,"data":null,"message":"余额账户已失效，请刷新余额"}`）；
  - 前端收到账户失效的 `404` 响应时，重新调用 `POST /api/ai/media/balance` 获取新的 `accountId` 后重连事件流，并限制自动重试次数以避免无限重连循环。

#### 3.6.7 `GET /api/providers/media/list`
- **服务归属**：Spring Boot 3 协同 Bun `agentRuntime`
- **用途**：列出全部已安装的动态媒体供应商（`.ts`）元数据列表（包含规则、模型列表、能力标记、加载错误及 SHA-256 `revision`，对应源码 [`routes/providers/media/list.ts`](../apps/agentRuntime/src/routes/providers/media/list.ts)）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface MediaProviderMetadata {
    fileName: string;
    id: string;
    label: string;
    icon?: string;
    version?: string;
    readme?: string;
    modelsUrl?: string;
    rules: MediaRules;
    models: MediaModel[];
    supportsPrice: boolean;
    supportsBalance: boolean;
    revision: string;         // 64位十六进制 SHA-256
    loadError: string | null; // 源码解析失败时的错误描述
  }
  type MediaProviderListData = MediaProviderMetadata[];
  ```

#### 3.6.8 `POST /api/providers/media/validate`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **用途**：对用户编写或导入的媒体供应商 `.ts` 源码执行 TypeScript AST 静态安全检查与导出契约校验（不落盘）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | `.ts` 源码文本，非空，UTF-8 字节上限 `2MB`（`2097152` 字节） |
- **响应结构（`200 OK`）**：`data` 为解析出的 `MediaProviderMetadata`，`message: "媒体供应商校验通过"`。
- **错误处理**：`400` 语法错误、使用了被禁用的 API（如 `eval` / `fs` / `process`）或未满足 `MediaProvider` 接口。

#### 3.6.9 `POST /api/providers/media/add`
- **服务归属**：Spring Boot 3 协同 Bun `agentRuntime`
- **用途**：校验并新增一个动态媒体供应商 `.ts` 脚本（`exclusive: true`）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | `.ts` 源码文本，上限 `2MB` |
- **响应结构（`200 OK`）**：`data` 为新增后的 `MediaProviderMetadata`，`message: "媒体供应商已添加"`。
- **错误处理**：`400` 校验不通过；`409` 同名 `id` 或 `fileName` 的供应商已存在。

#### 3.6.10 `PUT /api/providers/media/save`
- **服务归属**：Spring Boot 3 协同 Bun `agentRuntime`
- **用途**：基于 SHA-256 乐观锁（`revision`），通过 AST 精准替换媒体供应商 `.ts` 源码中的 `models` 静态数组字面量并保存。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 是 | 供应商文件名，如 `"fal.ts"`，长度 `1..128` |
  | `models` | `MediaModel[]` | 是 | 更新后的模型数组，最多 `500` 项 |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256（`/^[a-f0-9]{64}$/`） |
- **响应结构（`200 OK`）**：`data` 为更新后的 `MediaProviderMetadata`，`message: "模型列表已保存"`。
- **错误处理**：`404` 供应商文件不存在；`409` `ESTALE`（供应商文件已被外部修改）。

#### 3.6.11 `POST /api/providers/media/models`
- **服务归属**：Spring Boot 3 协同 Bun `agentRuntime`
- **用途**：调用媒体供应商配置的 `modelsUrl` 远程拉取最新模型列表，并在校验 `revision` 一致后写回 `.ts` 源码。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 是 | 供应商文件名，长度 `1..128` |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256 |
- **响应结构（`200 OK`）**：`data` 为更新后的 `MediaProviderMetadata`，`message: "模型列表已刷新"`。
- **错误处理**：`404` 供应商不存在；`409` `ESTALE`。

#### 3.6.12 `DELETE /api/providers/media/delete`
- **服务归属**：Spring Boot 3 协同 Bun `agentRuntime`
- **用途**：校验 `revision` 乐观锁后删除指定的 `.ts` 媒体供应商文件，并同步清理 `settings.mediaProviders` 中的关联配置（对应源码 [`routes/providers/media/delete.ts`](../apps/agentRuntime/src/routes/providers/media/delete.ts)）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 是 | 供应商文件名，长度 `1..128` |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256 |
- **响应结构（`200 OK`）**：`data: null`，`message: "媒体供应商已删除"`。
- **错误处理**：`404` 供应商不存在；`409` `ESTALE`。

#### 3.6.13 `POST /api/providers/debug/inspect`
- **服务归属**：Spring Boot 3 → Bun `agentRuntime`
- **权限要求**：仅系统管理员。未登录返回 `401`，普通成员返回 `403 FORBIDDEN_ROLE`。
- **用途**：在媒体供应商在线调试台中，静态解析当前编辑器内的 `.ts` 源码，返回其供应商元数据（`id`、`label`、`rules`、`models`、`supportsPrice`、`supportsBalance` 等），供调试台动态生成测试入参表单。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | `.ts` 源码文本，上限 `2MB` |
- **响应结构（`200 OK`）**：`data` 为解析出的供应商元数据（不含磁盘 `revision`）。

#### 3.6.14 `POST /api/providers/debug/run`
- **服务归属**：Spring Boot 3 网关流式代理 → Bun `agentRuntime`
- **权限要求**：仅系统管理员。未登录返回 `401`，普通成员返回 `403 FORBIDDEN_ROLE`。
- **用途**：在隔离沙箱中试运行当前编写的媒体供应商 `.ts` 源码，实时流式回传沙箱内每一次 `ctx.fetch` 的网络请求/响应抓包日志及最终生成的媒体资产预览（单次运行最长超时 **`30 分钟`**，生成的调试资产存入系统临时目录并在 6 小时后自动清理，对应源码 [`routes/providers/debug/run.ts`](../apps/agentRuntime/src/routes/providers/debug/run.ts)）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | `.ts` 源码文本，上限 `2MB` |
  | `config` | `Record<string, JSONValue>` | 否 | 调试配置（如 `{ apiKey: "..." }`） |
  | `request` | `Record<string, JSONValue>` | 是 | 模拟生成请求参数（含 `model`、`type`、`prompt` 等） |
- **响应协议（NDJSON `application/x-ndjson; charset=utf-8`）**：
  - 每 20s 发送 `"\n"` 保活心跳，事件行类型如下：
    ```ts
    type DebugRunEvent =
      | {
          type: "log";
          log: {
            id: number;
            method: string;
            url: string;
            request: string;
            state: "running" | "success" | "error";
            status?: number;
            duration?: number;
            response?: string;
            error?: string;
          };
        }
      | {
          type: "result";
          assets: Array<{ url: string; mimeType: string; type: "image" | "video" | "audio" }>;
          response: string;
          duration: number;
        }
      | { type: "error"; message: string; duration?: number }
      | { type: "done" };
    ```

---

### 3.7 第七组：账号认证与个人资料（7 个接口，归属：Spring Boot 3）

**统一密码规则**：注册、本人改密、管理员创建和管理员重置使用相同的 `8..72` 个 Unicode 码点边界。补充平面字符计作一个码点，组合字符按各码点计数；拒绝孤立 UTF-16 代理项，不裁剪、不规范化或按 UTF-8 字节数截断。新密码以 UTF-8 输入 Argon2id v19，使用 19,456 KiB 内存、2 次迭代、1 个并行通道、16 字节随机盐及 32 字节摘要，保存为 `$argon2id$v=19$m=19456,t=2,p=1$<salt>$<digest>`（无填充 Base64）。临时 `pbkdf2-sha256` 散列只用于验证；成功登录在账号锁内升级，不能覆盖并发生成的新散列；等待期间若密码已重置或账号被禁用，原登录凭据不得继续签发会话。

#### 3.7.1 `GET /api/auth/bootstrap`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：公开（免登录）。
- **用途**：供 `/login` 页面初始化时查询全站是否已有注册用户，以及当前是否开启公开自主注册（当 `hasUsers === false` 时，即使配置开关关闭也强制返回 `allowRegistration: true`，确保首个系统管理员账号可顺利初始化）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface AuthBootstrapData {
    /** 系统当前是否已存在至少 1 名用户；为 false 时提示注册首个账号将成为系统管理员 */
    hasUsers: boolean;
    /** 当前是否允许通过 /api/auth/register 公开注册新账号 */
    allowRegistration: boolean;
  }
  ```

#### 3.7.2 `POST /api/auth/register`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：公开（受 `allowRegistration` 开关与防爆破限流器控制）。
- **用途**：使用唯一用户名与密码注册新账号，自动创建服务端登录会话并通过 `Set-Cookie` 种下 `takeOneSession` HttpOnly Cookie。
  - **首个管理员与 v1.0 存量自动接管规则**：当在排他锁下检测到 `sys_user` 表为空时，本次注册的账号自动赋予 `role: "admin"`（不受公开注册开关限制），并在同一数据库事务及后续磁盘迁移中自动认领所有 v1.0 存量无主项目（设为 `owner`）与存量全局配置/供应商/记忆/素材/技能至该管理员名下；此后注册的账号默认赋予 `role: "user"`。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `username` | `string` | 是 | `trim` 后长度 `3..32`，正则 `/^[a-zA-Z0-9_-]{3,32}$/`，服务端按 `LOWER(username)` 判重 |
  | `nickname` | `string` | 否 | 显示昵称，`trim` 后长度 `1..32`；省略或为空时默认等于 `username` |
  | `password` | `string` | 是 | 初始密码，按 3.7 节统一密码规则校验及存储 |
  | `rememberMe` | `boolean` | 否 | 默认 `false`（会话 24 小时）；`true` 时会话有效期 30 天 |
- **响应头**：`Set-Cookie: takeOneSession=<token>; Path=/; Max-Age=<86400|2592000>; HttpOnly; SameSite=Lax[; Secure]`
- **响应结构（`200 OK`）**：
  ```ts
  interface AuthUserProfile {
    id: number;
    username: string;
    nickname: string;
    role: "admin" | "user";
    status: "active";
    createdAt: string;   // ISO 8601
    lastLoginAt: string | null;
    /** 当前账号是否已完成引导或具备可用文本模型 */
    helloCompleted: boolean;
  }
  ```
  - `data` 为 `AuthUserProfile`，`message: "注册成功"`。
- **错误处理**：`400` 用户名格式非法或密码不符合 3.7 节统一密码规则；`403` `{ code: "REGISTRATION_CLOSED" }` 管理员已关闭公开注册；`409` `{ code: "EEXIST" }` 用户名已被占用；`429` 请求过于频繁。

#### 3.7.3 `POST /api/auth/login`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：公开（受客户端 IP + 目标用户名双维度滑动窗口限流保护）。
- **用途**：校验用户名与密码，成功后更新 `last_login_at`、创建 `sys_user_session` 记录并下发 `takeOneSession` HttpOnly Cookie。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `username` | `string` | 是 | 登录用户名（大小写不敏感匹配），`trim` 后长度 `1..64` |
  | `password` | `string` | 是 | 明文密码，长度 `1..128` 个 Unicode 码点，不裁剪 |
  | `rememberMe` | `boolean` | 否 | 默认 `false`（24 小时）；`true` 时延长至 30 天 |
- **响应头**：`Set-Cookie: takeOneSession=<token>; Path=/; Max-Age=<86400|2592000>; HttpOnly; SameSite=Lax[; Secure]`
- **响应结构（`200 OK`）**：`data` 为 `AuthUserProfile`，`message: "登录成功"`。
- **错误处理**：
  - `400`：登录字段格式或长度不合规；
  - `401` `{ code: "INVALID_CREDENTIALS" }`：用户名不存在或密码错误，**`message` 固定统一为 `"用户名或密码不正确"`**（禁止区分账号不存在与密码错误）；
  - `401` `{ code: "USER_DISABLED" }`：密码正确但账号已被管理员禁用（`message: "账号已被禁用，请联系管理员"`）；
  - `429` `{ retryAfterSeconds }`：连续失败次数超限触发冷却。

#### 3.7.4 `POST /api/auth/logout`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：已登录。有效会话精确删除当前 `token_hash` 记录，其他会话保持有效。缺失、过期或已吊销会话返回 `401`。
- **请求体**：无。
- **响应头**：`Set-Cookie: takeOneSession=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax[; Secure]`
- **响应结构（`200 OK`）**：`data: null`，`message: "已退出登录"`。
- **错误处理**：缺失、过期、已吊销或无效 Cookie 返回 `401`，`data: { code: "UNAUTHENTICATED" }`，`message: "未登录或登录已过期"`；关联账号已被禁用时按 1.2 返回 `USER_DISABLED`。错误响应同样下发上述清除 Cookie 的响应头。

#### 3.7.5 `GET /api/auth/me`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：已登录。
- **用途**：前端应用启动或路由守卫校验当前登录态，返回当前用户信息与个人模型初始化状态。
- **请求参数**：无。
- **响应结构（`200 OK`）**：`data` 为 3.7.2 的 `AuthUserProfile`。`helloCompleted` 表示当前账号已完成 `/hello` 或具备可用文本模型。该状态按账号保留，移除最后一个可用模型后仍为 `true`；首次未完成且无可用模型时为 `false`。
- **错误处理**：`401` 未登录、会话已过期或账号已被禁用。

#### 3.7.6 `PATCH /api/auth/profile`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：已登录。
- **用途**：修改当前登录用户的个人展示资料（昵称）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `nickname` | `string` | 是 | `trim` 后长度 `1..32` |
- **响应结构（`200 OK`）**：`data` 为更新后的 `AuthUserProfile`，`message: "个人资料已更新"`。
- **错误处理**：`400` 昵称为空或超长；`401` 未登录。

#### 3.7.7 `PUT /api/auth/password`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：已登录。
- **用途**：校验原密码后修改当前用户密码，并**自动吊销该用户除当前请求 Cookie 会话以外的其他全部历史活跃会话**。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `oldPassword` | `string` | 是 | 当前密码，长度 `1..128` 个 Unicode 码点，不裁剪 |
  | `newPassword` | `string` | 是 | 新密码，按 3.7 节统一密码规则校验及存储（不得与 `oldPassword` 相同） |
- **响应结构（`200 OK`）**：`data: null`，`message: "密码已修改"`。
- **错误处理**：`400` 新密码长度不合规或与原密码相同；`401` `{ code: "INVALID_CREDENTIALS" }` 原密码不正确（`message: "原密码不正确"`）。

---

### 3.8 第八组：系统管理员后台（6 个接口，归属：Spring Boot 3）

> **权限与隐私红线（`DEC-11`）**：本组全部 6 个接口严格仅限 `currentUser.role === "admin"` 调用（普通用户返回 `403 Forbidden` `{ code: "FORBIDDEN_ROLE" }`）。接口返回中**严禁包含任何用户的 `password_hash`、个人模型 API Key、个人记忆或私有项目详情**。

#### 3.8.1 `GET /api/admin/settings`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`admin`）。
- **用途**：读取全站系统级治理配置（来自 `sys_system_config` 表）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：
  ```ts
  interface SystemAdminSettings {
    allowRegistration: boolean;
  }
  ```

#### 3.8.2 `PUT /api/admin/settings`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`admin`）。
- **用途**：更新全站系统级治理配置（如开启/关闭公开自主注册）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `allowRegistration` | `boolean` | 是 | 是否允许未登录用户在 `/login` 公开注册新账号 |
- **响应结构（`200 OK`）**：`data` 为更新后的 `SystemAdminSettings`，`message: "系统设置已保存"`。

#### 3.8.3 `GET /api/admin/users`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`admin`）。
- **用途**：分页与按关键词检索全站用户账号列表及统计计数（供后台用户管理表格展示，以及删除账号前展示其名下拥有的项目数量提示）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `query` | `string` | 否 | 按 `username` 或 `nickname` 模糊匹配，最大长度 `64` |
  | `status` | `"active" \| "disabled"` | 否 | 按账号状态过滤 |
  | `role` | `"admin" \| "user"` | 否 | 按系统角色过滤 |
  | `page` | `number` | 否 | 页码，正整数 `>= 1`，默认 `1` |
  | `pageSize` | `number` | 否 | 每页条数，整数 `1..100`，默认 `20` |
- **响应结构（`200 OK`）**：
  ```ts
  interface AdminUserListItem {
    id: number;
    username: string;
    nickname: string;
    role: "admin" | "user";
    status: "active" | "disabled";
    /** 该用户作为 owner 拥有的项目数量（不含仅受邀参与的协作项目） */
    ownedProjectCount: number;
    /** 该用户作为 manager / editor 参与的他人项目数量 */
    joinedProjectCount: number;
    lastLoginAt: string | null;
    createdAt: string;
  }
  interface AdminUserListData {
    total: number;
    page: number;
    pageSize: number;
    items: AdminUserListItem[];
  }
  ```

#### 3.8.4 `POST /api/admin/users`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`admin`）。
- **用途**：管理员在后台直接创建新用户账号（不受 `allowRegistration: false` 限制，不会替换当前管理员自身的登录 Cookie）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `username` | `string` | 是 | `trim` 后长度 `3..32`，正则 `/^[a-zA-Z0-9_-]{3,32}$/` |
  | `nickname` | `string` | 否 | `trim` 后长度 `1..32`，默认同 `username` |
  | `password` | `string` | 是 | 初始密码，按 3.7 节统一密码规则校验及存储 |
  | `role` | `"admin" \| "user"` | 否 | 默认 `"user"` |
- **响应结构（`200 OK`）**：`data` 为新建用户的 `AdminUserListItem`，`message: "用户已创建"`。
- **错误处理**：`400` 参数不合规；`409` `{ code: "EEXIST" }` 用户名已存在。

#### 3.8.5 `PATCH /api/admin/users/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`admin`）。
- **用途**：管理员修改指定用户的启用/禁用状态、系统角色或为其重置登录密码。
  - **关键安全联动规则**：
    1. 禁止管理员禁用自身账号，禁止将自身或全站最后一名处于 `active` 状态的 `admin` 降级为 `"user"` 或设为 `"disabled"`（违反返回 `400 Bad Request`）；
    2. 一旦将目标用户 `status` 设为 `"disabled"`，或传入了 `resetPassword` 重置其密码，服务端必须在同一事务内**立即清空 `sys_user_session` 中该用户的全部会话记录**，使其在毫秒级内强制下线。
- **Path 参数**：`id`（`number`，目标用户 ID）。
- **请求体（`application/json`，至少传入以下可选字段之一）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `nickname` | `string` | 否 | 修改昵称，`trim` 后长度 `1..32` |
  | `role` | `"admin" \| "user"` | 否 | 调整系统角色 |
  | `status` | `"active" \| "disabled"` | 否 | 启用或禁用账号 |
  | `resetPassword` | `string` | 否 | 管理员为其设置的新密码，按 3.7 节统一密码规则校验及存储 |
- **响应结构（`200 OK`）**：`data` 为更新后的 `AdminUserListItem`，`message: "用户信息已更新"`。
- **错误处理**：`400` 未传任何有效变更字段，或试图禁用自己 / 移除最后一名活跃管理员；`404` 目标用户不存在。

#### 3.8.6 `DELETE /api/admin/users/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **权限要求**：仅系统管理员（`admin`）。
- **用途**：**强制级联物理删除指定用户账号及其名下全部资产**：
  1. 校验不可删除当前登录管理员自身，且删除后系统中仍至少保留 1 名活跃 `admin`；校验请求体 `confirmUsername` 与目标用户的 `username` 精确一致（防误删）；
  2. 立即吊销该用户全部 `sys_user_session` 会话并中断其关联后台任务；
  3. 自动移除该用户在他人项目中作为 `manager` / `editor` 的协作关系及对应的 `.agent/sessions/<id>/` 会话目录（不影响他人项目本身）；
  4. **永久级联删除**该用户作为 `owner` 拥有的全部 `workspace_project` 数据库记录与物理目录 `data/workspaces/<projectDir>`；
  5. 永久删除该用户的个人配置、记忆、供应商、技能数据库记录及物理个人空间目录 `data/users/<id>/`，最后删除 `sys_user` 主记录。
- **Path 参数**：`id`（`number`，待删除用户 ID）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `confirmUsername` | `string` | 是 | 必须与被删用户的 `username` 完全一致（二次确认防呆校验） |
- **响应结构（`200 OK`）**：`data: null`，`message: "用户及其关联数据已永久删除"`。
- **错误处理**：`400` 试图删除自身、试图删除唯一活跃管理员或 `confirmUsername` 不匹配；`401` 未登录；`403` 非系统管理员；`404` 目标用户不存在。

---

## 4. 基准决议台账与剩余待确认事项（TBD List）

### 4.1 已锁定基准决策台账（Resolved Decisions）

| 决议编号 | 关联范围 | 已锁定工程决策内容 |
| :--- | :--- | :--- |
| **DEC-01** | 路由清理 | 删除 `apps/agentRuntime` 目录树中残留的 `/api/singleAgent/*` 描述，同步清理阶段路线图中的过时路由引用。 |
| **DEC-02** | `POST /api/ai/media/balance`<br/>`GET /api/ai/media/balanceEvents` | 保留这两个接口，仅用于查询第三方媒体供应商自身的余额及相关事件（通过 `.ts` 供应商可选的 `getBalance` 钩子），不涉及任何自有平台的充值、扣费、套餐或余额账本。 |
| **DEC-03** | `PUT /api/settings/save` | 不再校验或保存 `desktopUpdateSource`、`desktopUpdateCustomUrl` 和 `mcp` 专属字段；旧客户端若仍传入这些字段，服务端直接忽略且不持久化、不生效。 |
| **DEC-04** | `GET /api/plugins/export` | 接口路径保持不变，`type` 参数仅允许 `"skill"`，不再支持 `"node"`、`"tool"`、`"agent"`、`"ext"`。 |
| **DEC-05** | 双后端配置同步与服务间鉴权 | PostgreSQL 是配置、供应商及元数据的唯一权威数据源，Spring Boot 是唯一写入口；数据库事务提交后通过临时文件+原子替换同步至共享 `data/` 目录（失败必须支持重试与恢复，不能静默忽略；Bun Runtime 必须基于版本检测刷新内存缓存，不得长期使用过期配置）。Java 与 Bun 内部 HTTP 调用通过环境变量 `TOONFLOW_INTERNAL_TOKEN` 鉴权，严禁暴露给前端；MVP 不引入额外 RPC 同步机制。 |
| **DEC-06** | 文件资源管理器定位 | 首发版本不保留 `POST /api/workspaces/files/reveal`，不支持通过宿主 OS 文件管理器定位文件；保留应用内的服务端目录浏览（`GET /api/workspaces/list`）与 `POST /api/workspaces/selectDirectory`。 |
| **DEC-07** | `sys_personalization` 唯一权威表（原 `TBD-01`） | 使用 `sys_personalization` 作为 `memory` 和 `agents` 文本及其 SHA-256 `revision` 的唯一权威数据源，不在 `sys_setting` 中重复存储；`data/users/<userId>/memories/memory.md` 和 `data/users/<userId>/AGENTS.md` 作为派生文件快照。 |
| **DEC-08** | 配置同步重试、启动对账、持续恢复与可观测性（原 `TBD-02`） | 保留同步失败重试、启动时全量对账、后台持续恢复和同步状态可观测的要求；具体重试次数及退避间隔属于实现参数，不在 PRD 中锁死，但必须确保同步失败不会被静默忽略，Bun 不会长期使用过期配置。 |
| **DEC-09** | `balanceEvents` 临时 `accountId` 失效重连机制（原 `TBD-03`） | 保留基于进程状态的临时 `accountId`；当 `GET /api/ai/media/balanceEvents` 返回账户失效的 `404` 时，前端重新调用 `POST /api/ai/media/balance` 获取新的 `accountId` 后重新连接事件流，并限制自动重试次数以避免无限重连；不为此引入持久化账户或确定性密钥机制。 |
| **DEC-10** | 工作区唯一形态为服务端托管（`data/workspaces`） | 项目目录只能由服务端在 `data/workspaces` 下创建，客户端不再提交本机路径；`/api/workspaces/*` 的 `directory` 参数必须落在 `data/workspaces` 内（出界返回 `403`），与 `apps/agentRuntime` 的 `resolveWorkspace` 沙箱边界一致。项目列表权威数据来自 `workspace_project` 与 `workspace_project_member` 关系表（仅首次管理员注册接管 v1.0 存量时扫描补登记未入库目录，日常不再暴露未登记目录，参见 `DEC-11`），`workspace_project.directory` 存相对 `data/workspaces` 的路径（历史绝对路径行按绝对路径兼容）；删除项目会连同 `data/workspaces/<项目目录>` 及其中的画布与素材一并删除（不跟随符号链接，目录已不存在时幂等清理记录）。`POST /api/workspaces/selectDirectory` 保留仅为兼容，前端不再使用其 `native: true` 分支。 |
| **DEC-11** | 多用户账号认证、个人独立算力空间与项目三级 RBAC 协作（`takeOnePrd.md` `v1.1.0`） | 1. **认证与会话**：采用「唯一用户名 + 密码」（免邮箱/短信验证码）+ `takeOneSession` HttpOnly Cookie（服务端存 SHA-256 摘要，默认 24h / 记住我 30d），仅 `auth/bootstrap`、`auth/register`、`auth/login` 公开，其余接口强制登录校验（兼容媒体流与 SSE）。<br/>2. **系统管理员与存量迁移**：首个注册用户自动成为 `admin` 并一次性认领全部 v1.0 存量无主项目与配置；`admin` 管控公开注册开关、用户启停/改密/强制级联删号（即时吊销会话并级联清理其作为 `owner` 的项目与个人空间）及 FFmpeg 下载/取消，**严禁 `admin` 越权穿透他人私有项目与个人 API Key**。<br/>3. **个人空间与算力隔离**：模型供应商、API Key、配置、记忆、个人素材库、自定义技能全面按 `userId` 隔离至 `data/users/<userId>/`，网关剥离伪造头后注入 `X-TakeOne-User-Id` 供 Bun `AsyncLocalStorage` 路由。<br/>4. **项目三级 RBAC 与会话隔离**：项目成员分 `owner` / `manager` / `editor` 三级（新增 5 个成员管理与转让接口，日常不再把未入库目录暴露给普通用户）；同项目多人并发复用 SHA-256 `revision` 乐观锁，Agent 会话按 `<workspace>/.agent/sessions/<userId>/` 独立隔离并消耗操作者个人模型算力。接口总数锁定为 **87 个**（Spring Boot 63 + Bun 协同/代理 24）。 |
| **DEC-12** | v1.1 会话、首次引导、项目归属和密码 | 无效 Cookie 登出清除 Cookie 后返回 `401`；引导完成按账号保留，删光模型后仍可进入工作台；`owned` 按现任 `ownerUserId` 判定，项目台显示「我拥有的」；新密码统一校验 8–72 个 Unicode 码点并存为 Argon2id，集成期 PBKDF2 仅做兼容验证和升级。 |
| **DEC-13** | 首页「导入项目」入口下线 | 项目唯一创建路径为服务端在 `data/workspaces` 下新建（`POST /api/workspaces/projects`），首页不再提供「选择服务器已有目录并打开为项目」的入口：前端删除「导入项目」按钮、`workspacePicker` 组件及 `openProject()` 的目录选择分支，不再调用 `GET /api/workspaces/list`。磁盘目录纳管如确有运维需要，由管理员在服务端侧处理，不作为面向终端用户的产品功能。 |
| **DEC-14** | 彻底清理桌面/移动端遗留接口与桥接 | 下线移除服务端目录浏览接口 `GET /api/workspaces/list` 与宿主机原生文件夹选择接口 `POST /api/workspaces/selectDirectory`（删除 `WorkspaceDirectoryPicker`），全量接口总数锁定为 **85 个**（Spring Boot 61 + Bun 协同/代理 24，其中公开 3 个、需登录 82 个）。前端同步移除桌面/移动端平台桥接（`platform.ts`、`clipboard.ts` 桌面分支、`saveFile.ts` 桌面/移动分支、`browserCapabilities.ts`）、文件树「复制绝对路径」、上游 `api.toonflow.net` 匿名遥测上报及孤立废弃模块；共享包与根目录移除 Android/OHOS 兼容、桌面/移动端 CI 流水线与旧单容器 `Dockerfile`。 |
| **DEC-15** | FFmpeg 系统运维与供应商在线调试权限 | FFmpeg 统一读取部署变量 `TAKEONE_FFMPEG_MODE`（默认 `auto`，另支持 `download`、`system`），个人设置中的遗留字段忽略。普通成员的状态响应只含 `ready`，管理员可读取安装详情和进度并下载、取消。移除全站通知接口，执行依赖缺失返回发起方。供应商 `/api/providers/debug/inspect` 与 `/api/providers/debug/run` 仅限系统管理员。接口共 84 个，其中 3 个公开。 |
| **DEC-16** | AgentScope Java 单后端收敛与异步媒体任务状态机（`takeOnePrd.md` `v1.2.0`） | 1. **单后端收敛**：原由 Bun `apps/agentRuntime` 承载的 24 个接口全部收敛进 `apps/server`（JDK 21 虚拟线程 + Spring Boot 3 + AgentScope Java 2.x），原 Bun 代码归档至 `legacy/bun-agent-runtime` 分支并下线；`DataSnapshotSyncService` 默认关闭（`toonflow.snapshot.enabled=false`），不再依赖共享卷双写。<br/>2. **会话与 Multi-Agent**：`/api/agent/*` 会话与长期记忆落 PostgreSQL（`V3`: `agent_session` / `agent_message` / `agent_memory`），支持跨轮工具调用历史回灌与短剧领域 4 大专职子 Agent 并行/流水线编排。<br/>3. **声明式媒体引擎与异步状态机**：以声明式 JSON 模板 + SSRF 防护取代 `node:vm` 任意脚本执行；新增 4 个异步媒体任务端点：`POST /api/ai/media/tasks`（支持 `Idempotency-Key` 幂等提交）、`GET /api/ai/media/tasks/{id}`、`GET /api/ai/media/tasks`、`POST /api/ai/media/tasks/{id}/cancel`（落库 `V4`: `media_generation_task`），并完整保留原 `POST /api/ai/media/generate` 前导 `\n` 保活 Chunked JSON 兼容。全量接口总数锁定为 **88 个**（全部由 `apps/server` 原生提供，公开 3 个、需登录 85 个）。 |
| **DEC-17** | 彻底去路径化、双层可视化资产库与逻辑创作对象重构（`takeOnePrd.md` `v1.3.0` / `assetLibrarySpec.md` `v1.2.1`） | 1. **下线旧路径接口（-16）**：彻底下线 `/api/workspaces/check`、`/api/workspaces/files/{list,read,write,mkdir,rename,copy,remove,importImage,search}`（共 10 个）与旧路径版 `/api/assets/{list,read,save,mkdir,rename,remove}`（共 6 个），全站接口、前端路由与错误体 100% 移除服务器物理路径 `directory` 与相对路径 `path`。<br/>2. **新增逻辑对象与双层资产库接口（+36）**：落库 Flyway `V5`（8 张表 + 5 条预置短剧标签），新增 `/api/projects/{projectId}/canvases/**`（7 个，新建项目自动建默认「画布 1」、最后 1 张禁删 `400 LAST_CANVAS_FORBIDDEN`、保存同事务同步 `asset_canvas_ref`）、`/api/projects/{projectId}/documents/**`（6 个，含全文检索与 SHA-256 乐观锁）、统一双层 `/api/assets/**`（22 个，含受管内容哈希对象存储、50MB/500MB 可配置上限与魔数校验、5 层虚拟文件夹、5 预设+自定义标签、Range 206 + `X-TakeOne-Asset-Deleted: true`、跨库 `transfer`、`checkRefs`、30 天软删回收站定时清理与 `POST /api/assets/batchDownload` ZIP 打包）以及仅限 `admin` 调用的 `POST /api/admin/assets/migration`（1 个，配合启动期幂等 `ApplicationRunner`）。<br/>3. **存量接口语义化升级**：`/api/ai/media/{generate,tasks,price}`、`/api/ai/generate`、`/api/ffmpeg/execute`（`requestId` 须为 UUID、SSE 帧路径脱敏、自动入库与 `.webp` 首帧缩略图）及 `/api/agent/**`（新增可选 `readOnly` 透传与四大语义化工具包 `DocumentToolkit`/`AssetToolkit`/`MediaGenerationToolkit`/`FfmpegToolkit`）全部切换为 `projectId` + `assetId` / `docId` 驱动。全量接口总数锁定为 **108 个**（公开 3 个、需登录 105 个），详规见 [`assetLibrarySpec.md`](assetLibrarySpec.md)。 |

### 4.2 剩余待确认实现细节（Remaining Implementation-Level TBD Items）

随着 `DEC-16` 落地，原 `TBD-IMP-01`（磁盘快照同步）与 `TBD-IMP-03`（Spring Boot ↔ Bun 内部转发）均已随单后端收敛而退役；保留以下实现级可调参数：

| 编号 | 关联模块 | 实现参数说明 | 基准约束边界 |
| :--- | :--- | :--- | :--- |
| **`TBD-IMP-02`** | 前端 `GET /api/ai/media/balanceEvents` 404 重连控制器 | 前端在收到 `404` 后自动调用 `POST /api/ai/media/balance` 换取新 `accountId` 并重连的最大连续重试次数阈值与冷却时间窗口。 | 必须满足 `DEC-09`：存在明确的重试上限，严禁出现无限 `404 -> balance -> balanceEvents` 死循环。 |
| **`TBD-IMP-04`** | `/api/auth/login` 与 `/api/auth/register` 防爆破限流器 | 单 IP / 单用户名滑动窗口的最大允许失败次数（默认 10 次）、统计窗口时长（300s）与触发 `429` 后的冷却秒数（300s）。 | 通过 `application.yml` 可配置化，触发限流时统一返回 HTTP `429` 与 `{ retryAfterSeconds }`。 |
