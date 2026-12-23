# TakeOne Next-Gen API 接口契约规范（API Contract Specification）

> **契约参考版本**：`v1.3.2`（含历史决议 `DEC-01 ~ DEC-17`）
> **最后更新**：`2026-12-23`
> **状态**：持续维护的接口兼容性参考。接口数量为版本统计，可随需求演进。
> **品牌基准**：产品品牌名为 **TakeOne**；文档标题、示例文案中的品牌一律为 `TakeOne`，`@toonflow/*` 等属历史代码标识符不随品牌更名，新增 Cookie 与会话字段统一采用新品牌命名（`takeOneSession`）。
> **配套资料**：[产品基准](takeOnePrd.md)、[技术概览](technicalDesign.md)、[ADR](adr/)。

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
| `v1.3.1` | `2026-12-15` | 落实 `DEC-17`：新项目物理目录统一为 `data/workspaces/<projectId>`，项目名称与目录解耦；项目名称沿用 `trim` 后 `1..56` 字符，仅额外禁止控制字符；改名、成员加入、转让均不移动目录；存量项目目录在服务启动时迁移为项目 ID。无接口数量与请求/响应结构变更，接口总数仍为 **88 个** |
| `v1.3.2` | `2026-12-23` | 合并 `#22`–`#40` 资产库改造（`integration/asset-library-rustfs`）：新增 69 个接口（素材库 28、创意档案 13、自动整理与授权模型分析 14、成片合成 3、逻辑工作区文件增强 4、旧存储离线迁移 7），接口总数 `88 → 157`；素材删除强制“预检签发一次性令牌 → 确认提交”（单条与批量逐项均须 `confirmationToken`，旧无令牌删除路径下线，`400 DELETE_CONFIRMATION_REQUIRED`）；`view=recent` 改按 `last_used_at` 排序并新增 `POST /api/asset-library/assets/{id}/use` 使用事件；授权模型分析先独立提交占用/调用计数再在事务外调用模型，`409 SCOPE_CHANGED` 不再被回滚；新增幂等键请求摘要冲突（`409 IDEMPOTENCY_CONFLICT`）；切换后旧 `/api/assets/**`、`/api/ffmpeg/execute` 返回 `409 LEGACY_STORAGE_DISABLED`，运行时文件读写与媒体任务改走逻辑文件层；技能、助手引用、引用式生成输入等既有接口扩展参数（见 3.9.7）。详见 3.9 节 |
| `v1.3.3` | `2026-12-23` | 补充 `#52/#54/#57` 已实现契约：素材库新增公开原件内容更新会话 3 个接口与生成产物保存/上游工作流快照 2 个接口（素材库接口 `28 → 33`，接口总数 `157 → 162`）；`DELETE /api/workspaces/files/remove`（工作区移除接口）支持可选 `expectedRevision` 乐观锁（不匹配 `409 FILE_VERSION_CONFLICT`）；保存接口仅接受 `generated|composed` 产物，项目副本禁止直接更新原件内容（`400 CANNOT_UPDATE_COPY_CONTENT`） |

> [!IMPORTANT]
> **契约维护边界**
> 本文维护 HTTP 方法、路径、鉴权、请求和响应结构、流式协议、错误码与契约变更记录。产品行为见[产品需求](takeOnePrd.md)，实现决策见[技术设计](technicalDesign.md)。
> 接口变更在对应 Spec 或工单中明确行为、调用方兼容性与测试，随实现更新受影响的契约。第 4 节为历史决议，新的长期架构取舍使用 ADR。逐步采用可验证的接口定义与契约测试，完成覆盖后再精简相应手工 Schema。

---

## 1. 通用协议与核心机制规范

### 1.1 统一响应格式（`ApiResponse<T>`）

除明确标记为**二进制文件流（Binary Stream）**、**SSE 流（`text/event-stream`）**或**NDJSON 流（`application/x-ndjson`）**的接口外，所有 REST 接口均由 `apps/server` 原生返回如下 JSON 信封结构（对应源码 [`ApiResponse.java`](../apps/server/src/main/java/com/toonflow/server/common/ApiResponse.java)）：

```ts
export interface ApiResponse<T = unknown> {
  /** 业务状态码：200 表示成功；非 200 与 HTTP 状态码保持语义一致（如 400/401/403/404/409/413/415/424/429/500/502） */
  code: number;
  /** 成功时为具体业务数据或 null，失败时为接口约定的错误详情或 null */
  data: T | null;
  /** 面向用户或调试的可读提示信息，默认成功为 "成功"，参数校验失败默认为 "参数错误" */
  message: string;
}
```

### 1.2 全局 HTTP 状态码与业务错误码映射

| HTTP 状态码 | 响应 `code` | `data` 结构 | 触发场景与业务语义 |
| :--- | :--- | :--- | :--- |
| `200 OK` | `200` | `T \| null` | 请求正常完成（注：`POST /api/ai/media/generate` 若在响应头发出后发生异常，HTTP 状态码仍为 `200`，但 JSON 信封内 `code` 为 `400/403/404/409/500`，详见 1.3.3 节） |
| `400 Bad Request` | `400` | 接口约定的校验详情或 `null` | 参数校验失败时可返回含 code、path 与 message 的字段错误数组。业务前置条件不满足时可返回 null，如确认用户名不匹配 |
| `401 Unauthorized` | `401` | `{ code?: "UNAUTHENTICATED" \| "USER_DISABLED" \| "INVALID_CREDENTIALS" } \| null` | 1. 未携带 `takeOneSession` Cookie、会话已过期或已被服务端吊销（`UNAUTHENTICATED`）；<br>2. 账号已被管理员禁用（`USER_DISABLED`，同时清除 Cookie）；<br>3. 登录密码错误或修改密码时原密码错误（`INVALID_CREDENTIALS`） |
| `403 Forbidden` | `403` | `{ code?: "EACCES" \| "EPERM" \| "REGISTRATION_CLOSED" \| "FORBIDDEN_ROLE" } \| null` | 1. 公开注册已关闭时调用 `/api/auth/register`（`REGISTRATION_CLOSED`）；<br>2. 非系统管理员调用 `/api/admin/*` 或 `/api/ffmpeg/download`、`/api/ffmpeg/cancel`（`FORBIDDEN_ROLE`）；<br>3. 非项目成员访问目标项目 `directory` 或项目内角色权限不足（如 `editor` 修改项目名/管成员、`manager` 删除项目/修改其他 `manager`）；<br>4. 路径越界（逃逸工作区或受保护目录 `.toonflow` / 他人旧版 `.agent/sessions/<otherUserId>`）、禁止删除工作区根目录 |
| `404 Not Found` | `404` | `{ code?: "ENOENT" \| "ENOTDIR" } \| null` | 目标工作区、文件、目录、技能、供应商、用户、项目成员、会话条目或当前用户名下的临时 `accountId` 不存在 |
| `409 Conflict` | `409` | `{ code?: "EEXIST" \| "ENOTEMPTY" \| "ESTALE" } \| null` | 1. `EEXIST`：注册/创建用户时用户名已被占用（大小写不敏感）、重复添加已存在的项目成员、`exclusive=true` 新建文件或重命名/移动/复制时目标已存在；<br>2. `ENOTEMPTY`：非递归删除非空目录；<br>3. `ESTALE`：**SHA-256 `revision` 乐观锁版本冲突**（目标文件或配置已被其他端修改或删除）；<br>4. 同一工作区下当前用户存在运行中的主 Agent 会话，或存在同名 `requestId` 的 FFmpeg 任务 |
| `413 Payload Too Large` | `413` | `null` | 上传或读取的文件超过接口上限（如快照读取超过 `maxBytes`、技能文件超过 `20MB`、文件写入超过 `100MB`、图片导入超过 `20MB`） |
| `415 Unsupported Media Type` | `415` | `null` | 快照模式读取了含空字节的二进制文件/非受支持文本编码，或导入的图片魔数（Magic Bytes）校验不合法 |
| `424 Failed Dependency` | `424` | `{ code: "FFMPEG_REQUIRED" \| "STORAGE_CLEANUP_PENDING" }` | `POST /api/ffmpeg/execute` 调用时服务器 FFmpeg 或 FFprobe 二进制未安装或不可用，或永久删除项目时业务数据已删但对象存储清理失败待重试（`STORAGE_CLEANUP_PENDING`，所有者可重放 `DELETE` 或等待自动重试） |
| `429 Too Many Requests` | `429` | `{ retryAfterSeconds?: number } \| null` | `POST /api/auth/login` 或 `POST /api/auth/register` 触发防暴力破解滑动窗口频率限制 |
| `500 Internal Server Error` | `500` | `{ code?: string, partial?: boolean, target?: string } \| null` | 服务端内部异常、磁盘写入失败、上游模型调用异常或目录递归复制中断且回滚未完全清理（`ECOPYINCOMPLETE`） |
| `502 Bad Gateway` | `502` | `null` | `POST /api/providers/models` 请求上游供应商 `/v1/models` 失败或上游返回非预期结构 |

---

### 1.3 流式传输协议规范（SSE / NDJSON / Chunked JSON）

三类流式响应均由 `apps/server` 直接输出。服务端按帧刷新，部署层必须关闭响应缓冲。

#### 1.3.1 NDJSON 流（`application/x-ndjson; charset=utf-8`）
- **适用接口**：`POST /api/agent`、`POST /api/providers/debug/run`。
- **响应头**：
  - `Content-Type: application/x-ndjson; charset=utf-8`
  - `Cache-Control: no-cache, no-transform`
  - `Connection: keep-alive`
  - `X-Accel-Buffering: no`
- **数据分帧格式**：每帧为一个紧凑 JSON 对象，结尾追加换行符 `\n`。
- **保活心跳**：服务端每隔 **`20,000ms`（20 秒）** 写入一个单独的换行符 `"\n"`。客户端解析器按 `\n` 切分时必须忽略空行（`line.trim() === ""`）。
- **结束标志与错误处理**：
  - **建连前错误**：参数校验、工作区校验或并发会话锁冲突（`409`）在 `response.flushBuffer()` 前直接返回标准 HTTP `400/403/404/409` JSON `ApiResponse`。
  - **流内错误与结束标志**：响应头一旦以 `200 OK` 发出，后续异常不再修改 HTTP 状态码，而是向流中写入 `{"type":"error","message":"..."}\n`（`debug/run` 若已启动执行还会携带 `duration: number`），最后固定写入终结帧 `{"type":"done"}\n` 并关闭连接。

#### 1.3.2 Server-Sent Events 流（`text/event-stream; charset=utf-8`）与 `POST /api/ffmpeg/execute` 双模式区分机制
- **适用接口**：`POST /api/ai/generate`、`GET /api/ai/media/balanceEvents`、`POST /api/ffmpeg/execute`（执行/查询态）。
- **通用 SSE 响应头**：
  - `Content-Type: text/event-stream; charset=utf-8`
  - `Cache-Control: no-cache, no-transform`
  - `Connection: keep-alive`
  - `X-Accel-Buffering: no`
- **通用帧格式**：
  - 建连首帧：`GET /api/ai/media/balanceEvents` 建连后立即针对每个订阅的 `accountId` 发送首条 `data: ${JSON.stringify(snapshot)}\n\n`；`POST /api/ai/generate` 与 `POST /api/ffmpeg/execute` 在 `response.flushBuffer()` 后随事件产生直接发送 `data:` 帧。
  - 保活注释帧：`": keepalive\n\n"`（`POST /api/ffmpeg/execute` 间隔为 **`1,000ms`**，其余 SSE 接口间隔为 **`20,000ms`**）。
  - 数据帧：`data: ${JSON.stringify(payload)}\n\n`。
- **`POST /api/ffmpeg/execute` 的 JSON / SSE 双模式区分规则（源码依据：[`FfmpegExecuteController.java`](../apps/server/src/main/java/com/toonflow/server/controller/ffmpeg/FfmpegExecuteController.java)、[`packages/ffmpeg/src/remote.ts`](../packages/ffmpeg/src/remote.ts)）**：
  - **模式判别条件**：严格由请求体中的 `operation.method` 决定：
    1. **JSON 模式（当 `operation.method === "cancel"` 或 `"prepare"` 时）**：
       - **`operation.method === "cancel"`**：根据 `cwd + "\0" + requestId` 在进程内 `runningTasks` 中查找运行中的任务并调用 `abort()`，立即返回 `200 OK`（`Content-Type: application/json; charset=utf-8`），响应体为 `{"code":200,"data":null,"message":"成功"}`。
       - **`operation.method === "prepare"`**：校验工作区成员权限与请求结构后，按部署运行方式检查服务器 FFmpeg / FFprobe。就绪时返回 `200 OK` JSON `{"code":200,"data":null,"message":"成功"}`；未就绪时向请求方返回 HTTP `424 Failed Dependency`（`{"code":424,"data":{"code":"FFMPEG_REQUIRED"},"message":"..."}`）。
    2. **SSE 模式（当 `operation.method` 为其余 20 个受支持方法之一时）**：
       - **方法集合**：
         - `runMethods`（11 个）：`"run" | "save" | "saveToFile" | "takeScreenshots" | "thumbnail" | "thumbnails" | "screenshot" | "screenshots" | "mergeToFile" | "concatenate" | "concat"`；
         - `queryMethods`（9 个）：`"ffprobe" | "availableFilters" | "getAvailableFilters" | "availableCodecs" | "getAvailableCodecs" | "availableEncoders" | "getAvailableEncoders" | "availableFormats" | "getAvailableFormats"`。
       - **建连前同步错误**：参数或调用链校验失败返回 `400`；工作区越界或不存在返回 `403`/`404`；同一 `cwd + "\0" + requestId` 已在运行中返回 `409 Conflict`（`"FFmpeg 任务已在运行"`）；FFmpeg 未就绪返回 `424 Failed Dependency`。以上均返回 `application/json`。
       - **SSE 数据帧与结束标志**：前置检查通过后立即 `response.flushBuffer()` 开启 `text/event-stream` 流，每 `1,000ms` 发送 `": keepalive\n\n"`。运行期间推送中间事件帧 `data: {"event":"start"|"codecData"|"progress"|"stderr"|"filenames","args":[...]}\n\n`；任务完成或失败时固定发送以下**唯一一条终结事件帧**并立即调用 `res.end()` 结束流：
         - `runMethods` 成功：`data: {"event":"end","args":[stdout, stderr]}\n\n`
         - `queryMethods` 成功：`data: {"event":"result","args":[data]}\n\n`
         - 执行失败：`data: {"event":"error","args":[{"name":"...","message":"...","code":"..."}, stdout, stderr]}\n\n`
       - **异常断连检测**：请求方若在收到 `"end"` / `"result"` / `"error"` 终结帧之前检测到流关闭且非客户端主动 `abort`，判定为 `"FFmpeg 执行连接意外中断"`。

#### 1.3.3 前导空白保活 Chunked JSON（`POST /api/ai/media/generate`）
- **执行入口**：`MediaGenerationController.generateMedia` 校验工作区后通过 `MediaTaskService` 执行生成。
- **实际响应头**：
  - `Content-Type: application/json; charset=utf-8`
  - `Cache-Control: no-cache, no-transform`
  - `X-Accel-Buffering: no`
  - `Transfer-Encoding: chunked`（由 HTTP/1.1 `response.flushBuffer()` 自动启用）
- **数据分帧格式与结束标志**：
  1. **发送响应头前**：校验请求体、`directory`、项目权限及 `mediaType`。失败时直接返回 HTTP `400` / `401` / `403` / `404` 和标准 JSON `ApiResponse`。
  2. **保活分帧阶段（已 Flush `200 OK` 响应头）**：前置校验通过后，服务端立即调用 `response.flushBuffer()` 发送 `HTTP 200 OK` 响应头，并启动 `20,000ms`（20 秒）定时器；在等待上游多模态模型生成与文件下载落盘期间，每隔 20 秒向响应体写入一个单独的换行符 `"\n"`（`0x0A`）。
  3. **结束标志**：当生成完成或捕获异常后，服务端清除保活定时器，向流中一次性写入 `JSON.stringify(payload)`（单段紧凑 JSON 文本，不含尾随事件帧），随后关闭 HTTP 响应流。整条响应流的字节流形态为：`"\n" * N + JSON.stringify(ApiResponse)`。
- **两阶段错误处理与文件回滚规则**：
  - 发送响应头后发生异常时，服务端应清理本次调用的部分产物，停止保活并在当前响应中写入错误信封。HTTP 状态仍为 `200`，错误信封的 `code` 采用第 1.2 节业务码，`data` 为 `null`。
  - **客户端解析要求**：标准 `await response.json()` 或 `JSON.parse()` 会自动忽略所有前导 `"\n"` 空白字符；客户端解析出 JSON 对象后，**必须检查 `body.code === 200`** 来判断生成是否成功，不能仅凭 HTTP 状态码 `200 OK` 视为成功。

---

### 1.4 文件 SHA-256 `revision` 乐观锁与编码保持协议

为防止前端画布自动保存、用户手动编辑与后台 Agent 工具并发写入发生静默覆盖（Lost Update），所有支持并发保护的文本/配置/模板接口均遵循以下 SHA-256 乐观锁协议：

1. **版本号计算规则**：
   - `revision` 为目标磁盘文件**原始字节（Raw Bytes，含 BOM）**或数据库文本字段 UTF-8 字节的 **64 位小写十六进制 SHA-256 摘要**（正则：`/^[a-f0-9]{64}$/`）。
2. **读取阶段**：
   - 工作区文本文件通过 `GET /api/workspaces/files/read?snapshot=true` 读取，返回 `{ text, encoding, revision }`，其中 `encoding` 自动识别为 `"utf-8" | "utf-8-bom" | "utf-16le" | "utf-16be"`，且返回的 `text` 已剥离 BOM 并解码为标准 UTF-8 字符串。
   - 长期记忆/手册（`GET /api/settings/personalization/get`）与媒体供应商模板（`GET /api/providers/media/list`）同样在读取时返回当前 `revision`。
3. **写入阶段（Compare-And-Swap + 原子替换）**：
   - 调用方在更新时必须携带上次读取获得的 `expectedRevision`（或 `revision` 字段）。
   - 服务端在**进程内同路径互斥队列（Per-Path Mutex Queue）**中重新计算磁盘/数据库当前内容的 SHA-256：
     - 若文件已被删除，或当前 SHA-256 !== `expectedRevision`，立即拒绝写入并返回 **HTTP `409 Conflict`**，响应体为 `{"code": 409, "data": {"code": "ESTALE"}, "message": "...已被其他位置修改，请刷新后再试"}`。
     - 若校验一致，工作区文件按传入的 `encoding` 还原原始字节（包括补回 BOM 或重编码为 UTF-16LE/BE），通过临时文件 + `rename` 原子落盘（`writeAtomic`），并返回新的 `{ revision: "<new_sha256>" }`。

---

### 1.5 异步任务取消与连接中断传播机制（Abort Propagation）

1. **HTTP 连接断开级联取消**：
   - 客户端断开请求时，服务端须停止关联的流式推理、工具等待、同步媒体轮询或 FFmpeg 进程，释放会话锁与订阅。长连接按用户登记至 `UserStreamRegistry`，管理员禁用或删除账号时关闭该用户的活跃流。
   - 独立提交的媒体任务按 3.6.15–3.6.18 管理，关闭进度查询不会取消已提交的任务。
2. **显式控制指令取消**：
   - **FFmpeg 下载取消**：调用 `POST /api/ffmpeg/cancel` 终止当前正在进行的二进制包下载。
   - **FFmpeg 任务取消**：调用 `POST /api/ffmpeg/execute` 且 `operation.method === "cancel"`，传入需要取消的 `requestId`，服务端终止对应 FFmpeg 进程并清理临时资源。
   - **Agent 提问取消**：调用 `POST /api/agent/answer` 且 `cancelled: true`，中断当前挂起的 `askUser` 等待。

---

### 1.6 算力消耗硬性授权门控协议（`askUser` Question-Answer Loop）

根据[产品需求](takeOnePrd.md)第 2.8.3 节，Agent（含主 Agent 与子 Agent）在触发任何高成本媒体生成或批量重绘动作前，**必须通过 `askUser` 工具挂起当前执行协程，向前端发起结构化授权提问**：

```mermaid
sequenceDiagram
    autonumber
    participant Web as Vue 3 前端 (apps/web)
    participant Boot as Spring Boot 3 (apps/server)
    participant Runtime as AgentScope Java（进程内）

    Web->>Boot: POST /api/agent (开启 NDJSON 流)
    Boot->>Runtime: 校验用户与项目后启动会话
    Runtime-->>Boot: 挂起工具并生成提问事件
    Boot-->>Web: NDJSON question（callId、questions）
    Note over Runtime: 等待当前用户对该 callId 的答复
    Web->>Boot: POST /api/agent/answer { directory, callId: "uuid-1", answer: "...", values: {...} }
    Boot->>Runtime: 校验用户、工作区和 callId 后提交答复
    Runtime-->>Boot: 接收答复
    Boot-->>Web: 200 OK
    Note over Runtime: 按授权结果执行或中止媒体生成
    Runtime-->>Boot: 工具执行事件
    Boot-->>Web: NDJSON tool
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
   - 全量 **157 个 API** 中，仅以下 **3 个接口**允许未登录公开调用：
     - `GET /api/auth/bootstrap`
     - `POST /api/auth/register`
     - `POST /api/auth/login`
   - 其余 **154 个接口**（涵盖 REST JSON、二进制文件/Range 媒体流、SSE 流、NDJSON 流与 Chunked JSON 流）一律强制校验 `takeOneSession` Cookie：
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
   - **项目三级 RBAC（`workspace_project_member.role`）**：`"owner" | "manager" | "editor"`。所有携带工作区 `directory` 参数的接口（`/api/workspaces/*`、`/api/agent/*`、`/api/ffmpeg/execute`、`/api/ai/generate` 含 `references` 时、`/api/ai/media/generate`、按项目提交或列出异步任务的 `/api/ai/media/tasks`）均由 Spring Boot 3 网关统一执行：
     1. `PathSandbox` 校验 `directory` 真实路径位于 `data/workspaces` 下的一级项目目录内；
     2. 查询 `workspace_project` 与 `workspace_project_member` 校验当前 `currentUser.id` 具备该项目成员身份且满足操作最低角色要求（不满足一律返回 `403 Forbidden`）；
     3. 普通工作区文件接口（`/api/workspaces/files/*`）除拒绝访问 `.toonflow` 外，还禁止跨用户访问旧版 `.agent/sessions/<otherUserId>` 目录（返回 `403 Forbidden`）。

---

## 2. Java 单后端接口边界及调用约定

### 2.1 接口分组与数量

`apps/web` 通过 `/api/*` 访问 `apps/server`（默认端口 3000）。Spring Boot 3 统一完成会话鉴权、权限校验、业务处理与流式响应。系统拓扑见 [技术设计第 1 节](technicalDesign.md)。

| 章节 | 职责 | 有效接口数 |
| --- | --- | ---: |
| 3.1 | 个人设置与个性化文档 | 5 |
| 3.2 | 工作区、项目与成员管理 | 18 |
| 3.3 | 个人素材、技能管理与导出 | 17 |
| 3.4 | 语言模型与 FFmpeg | 7 |
| 3.5 | AgentScope Java 会话、推理与工具交互 | 10 |
| 3.6 | 多模态生成、声明式供应商与异步媒体任务 | 18 |
| 3.7 | 账号认证与个人资料 | 7 |
| 3.8 | 系统管理 | 6 |
| 3.9 | 资产库、逻辑文件层、成片合成与存储迁移 | 69 |
| 合计 | 3 个公开，154 个需登录 | 157 |

保留 3.2.2、3.2.3、3.4.7 的历史编号供追溯。三个已下线接口均不计入合计。

### 2.2 调用上下文与数据归属

1. 服务端从已验证的会话取得用户身份，客户端提交的用户标识或内部请求头不能替代鉴权。项目操作按第 1.8 节校验成员和角色。
2. 文件读取接口的 `snapshot=true` 表示返回文本快照和版本摘要。存储与数据归属见[技术设计](technicalDesign.md)。
3. 运行时使用当前用户配置的供应商。第三方余额订阅按 3.6.5 和 3.6.6 处理，账户标识在进程重启后失效。

---

## 3. 全量接口契约明细（共 157 个接口）

---

### 3.1 第一组：个人系统设置与个性化（5 个接口，归属：Spring Boot 3）

> **鉴权与用户隔离规则（`DEC-11`）**：本组全部 5 个接口均须通过 `takeOneSession` 登录鉴权（未登录返回 `401`）；除 `GET /api/settings/systemPrompt` 返回系统内置常量模板外，其余读写操作一律从可信会话上下文提取 `currentUser.id`，严格隔离在当前用户名下（PostgreSQL `(user_id, *)` 复合主键），不同用户的设置、模型 API Key 与记忆完全独立、互不可见。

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
- **用途**：完整覆盖保存当前账号设置至 PostgreSQL，在媒体供应商状态变更时同步刷新可用节点菜单配置。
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
- **用途**：从唯一权威表 `sys_personalization` 读取当前用户的个性化文档（长期记忆 `memory` 或全局行为准则 `agents`）内容及其 SHA-256 `revision`。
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
- **用途**：基于 SHA-256 乐观锁保存当前用户的个性化文档（`memory` 或 `agents`）至唯一权威表 `sys_personalization`。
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
> 3. 普通文件读写列表接口（`3.2.4 ~ 3.2.10`）自动隐藏并禁止访问 `.toonflow` 以及旧版 `.agent/sessions/<otherUserId>`（防止跨成员读取或篡改他人私有 Agent 会话）。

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
- **用途**：列出工作区内指定相对路径下的一层文件与子目录（自动过滤隐藏系统目录 `.toonflow` 以及旧版 `.agent/sessions/` 下其他用户的会话子目录；排序规则：目录在前、文件在后，同类型按名称排序）。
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
- **用途**：删除工作区内的文件或目录（禁止删除工作区根目录本身；非空目录必须显式传 `recursive: true`）。`#52` 起支持可选 `expectedRevision` 乐观锁，用于保护并发编辑下的条件删除。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `path` | `string` | 是 | 待删除相对路径，最大长度 `4096`（不能为空或指向根目录） |
  | `recursive` | `boolean` | 否 | 默认 `false`；传 `true` 时递归删除目录内容 |
  | `expectedRevision` | `string` | 否 | 最大长度 `128`；文件当前 revision（十进制版本号或 64 位小写 SHA-256 摘要）。传入时必须与当前文件一致才删除，不匹配（含文件已修改、移动、删除或删除重建）返回 `409 FILE_VERSION_CONFLICT` 且不误删新版本；格式非法返回 `400 INVALID_EXPECTED_REVISION`。 |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 参数错误或 `expectedRevision` 格式非法；`403` 试图删除工作区根目录或越界；`404` 目标不存在；`409` `ENOTEMPTY` 目录非空且未传 `recursive: true`；传入 `expectedRevision` 但版本/身份不符时 `409 FILE_VERSION_CONFLICT`（响应含当前 `currentRevision`/`currentSha256`/`currentFileId`/`exists`）。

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
    /** 相对 data/workspaces 的项目路径，等于项目 id 的十进制字符串，作为工作区标识 key */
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
- **用途**：在 `data/workspaces` 下创建新项目目录，并写入 `workspace_project (owner_user_id = currentUser.id)` 与 `workspace_project_member (role = 'owner')`；客户端不提供路径。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | `trim` 后 `1..56` 个 Unicode 字符；禁止控制字符；仅作为显示名称，允许 `/ \ : * ? " < > \|` 等文件名特殊字符 |
- **响应结构（`200 OK`）**：`data` 为单个 `WorkspaceProjectData`（其中 `role: "owner"`, `memberCount: 1`）。
- **行为约定**：服务端先由数据库自增序列取得 `workspace_project.id`，再独占创建物理目录 `data/workspaces/<projectId>` 并将 `directory` 写为项目 ID 的十进制字符串、`path` 返回同一字符串。`directory` 仍为规范化后的绝对路径。不同用户、同一用户的项目名称均可重复，不再参与目录命名。事务回滚或目录创建失败时只清理本次新建目录。
- **错误处理**：`400` 名称为空、超长或含控制字符；`401` 未登录；`403` 路径越界；`500` 目录创建或入库失败。

#### 3.2.14 `PATCH /api/workspaces/projects/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：修改项目显示名（不重命名磁盘目录，因此不影响已有 `directory` 引用）。**权限要求：当前用户必须为该项目的 `owner` 或 `manager`**。
- **Path 参数**：`id`（`number`，`workspace_project.id`）。
- **请求体（`application/json`）**：`{ "name": string }`，校验规则同 3.2.13。
- **响应结构（`200 OK`）**：`data` 为更新后的单个 `WorkspaceProjectData`。
- **错误处理**：`400` 名称非法；`401` 未登录；`403` 非项目成员或角色为 `editor`（`data: { "code": "FORBIDDEN_ROLE" }`）；`404` 项目不存在（`data: { "code": "ENOENT" }`）。

#### 3.2.15 `DELETE /api/workspaces/projects/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：永久删除项目——按锁序递归删除 `data/workspaces` 下对应的项目目录（含画布、素材与所有成员在该项目下的旧版 `.agent/sessions` 记录，不跟随符号链接）并级联删除 `workspace_project` 与 `workspace_project_member` 记录及关联的会话、消息、项目记忆与媒体任务；若磁盘目录已不存在，仍幂等清理数据库记录。逻辑存储下在删除项目事务内登记其对象清理任务（文件、素材、衍生对象、技能、上传暂存与分片），提交后按稳定项目 ID 清除。存储部分失败返回 `424 STORAGE_CLEANUP_PENDING`，删除任务持久保留并自动重试，原 owner 也可重放 DELETE；保留其他项目与个人原件。**权限要求：严格仅限该项目唯一 `owner` 执行**。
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
  - 成员被移除或退出后，失去该项目的会话访问权限，其曾在该项目旧版 `.agent/sessions/<userId>/` 下产生的个人会话目录一并清理，项目共享画布、文档与 `assets/` 完整保留。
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
      - 终结事件帧（流结束前必发送以下三者之一，随后关闭响应流）：
        - `"end"`：`args: [stdout: string | null, stderr: string | null]`（`runMethods` 执行完成）
        - `"result"`：`args: [data: JSONValue]`（`queryMethods` 如 `ffprobe` 查询完成）
        - `"error"`：`args: [err: { name: string, message: string, code?: string }, stdout?: string | null, stderr?: string | null]`
- **错误处理**：`400` 参数或路径非法；`403`/`404` 工作区越界或不存在；`409` 同一工作区下相同 `requestId` 的任务已在运行中；`424` `{ code: "FFMPEG_REQUIRED" }` FFmpeg 二进制未就绪。

---

### 3.5 第五组：主 Agent 会话与推理（10 个接口，AgentScope Java）

> **鉴权、会话隔离与个人算力规则（`DEC-11`）**：
> 1. 本组全部 10 个接口均须登录鉴权（未登录返回 `401`），且请求参数/请求体中的 `directory` 经 Spring Boot 3 网关校验必须归属当前用户具备成员身份（`owner` / `manager` / `editor`）的项目（否则返回 `403 Forbidden`）。
> 2. 会话及消息分别存入 `agent_session` 和 `agent_message`，按当前用户与项目隔离。`sessionFile` 保留 `<sessionId>.jsonl` 格式作为兼容标识，不接受磁盘路径。
> 3. 同项目不同成员可独立运行智能体。提问与画布调用须校验用户、项目和挂起的 `callId`。模型、个人记忆和技能使用发起人的配置，写入项目的剧本、画布和素材由项目成员共享。

#### 3.5.1 `POST /api/agent`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：发起主 Agent 流式对话推理（支持多模态图片附件、`@` 引用画布/节点/资产、重发历史消息、动态注入当前打开画布的 `node:*` 工具集，以及流式输出思考过程、工具调用、子 Agent 状态与 `askUser` 提问）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `prompt` | `string` | 是 | 用户输入文本（当存在非空 `attachments`、非空 `mentions` 或 `resendFrom` 时允许为空字符串 `""`，否则 `trim` 后非空） |
  | `directory` | `string` | 是 | 工作区绝对路径，非空 |
  | `attachments` | `Array<{ name: string, path: string, mimeType: string }>` | 否 | 最多 `20` 个工作区图片附件（每项 `path` 为工作区相对路径，图片体积 <= 20MB） |
  | `mentions` | `AgentMention[]` | 否 | 最多 `20` 个 `@` 引用对象（联合类型：`canvas` \| `node` \| `output` \| `asset`） |
  | `providerId` | `string` | 是 | 语言模型供应商 ID |
  | `modelId` | `string` | 是 | 语言模型 ID |
  | `thinkingLevel` | `"off" \| "low" \| "medium" \| "high"` | 否 | 深度思考等级 |
  | `sessionFile` | `string` | 否 | 会话兼容标识，正则 `/^[\w-]+\.jsonl$/`；省略时自动创建新会话 |
  | `resendFrom` | `string` | 否 | 历史消息条目 ID，长度 `1..128`；传入时将该条目及其后续记录标记删除并重新推理 |
  | `canvas` | `{ id: string, tools: CanvasNodeTool[] }` | 否 | 当前打开画布绑定的节点工具集（最多 `1000` 个工具，`name` 正则 `/^node:[a-z][a-zA-Z0-9]*$/`） |
- **响应协议（NDJSON `application/x-ndjson; charset=utf-8`）**：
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
- **错误处理**：建连前校验失败返回 JSON `400` / `404` / `409`（如 `"当前用户在该项目已有运行中的对话，请等待完成后再发送"`）；建连后异常通过 `{ "type": "error", "message": "..." }` 帧下发，并以 `{ "type": "done" }` 帧结束。

#### 3.5.2 `POST /api/agent/create`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：为当前用户在指定项目中创建空白会话并返回详情。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
- **响应结构（`200 OK`）**：`data` 为新建会话的 `AgentSessionDetail`（结构同 3.5.4 节）。

#### 3.5.3 `GET /api/agent/list`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：列出当前用户在指定项目中的主会话摘要，按更新时间降序排列。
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
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：读取指定会话的完整历史消息、Token 统计、上下文窗口占用率、模型配置、子 Agent 状态及当前是否正在运行（`running`）。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `sessionFile` | `string` | 是 | 会话兼容标识，正则 `/^[\w-]+\.jsonl$/` |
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
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：重命名指定的主 Agent 会话标题）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `sessionFile` | `string` | 是 | 会话兼容标识，正则 `/^[\w-]+\.jsonl$/` |
  | `name` | `string` | 是 | 新会话名称，`trim` 后长度 `1..80` |
- **响应结构（`200 OK`）**：`data: { name: string }`。
- **错误处理**：`404` 会话不存在；`409` 会话正在运行中。

#### 3.5.6 `DELETE /api/agent/message`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：逻辑删除指定的历史消息或某条用户消息对应的助手回复。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `directory` | `string` | 是 | 工作区绝对路径，长度 `1..4096` |
  | `sessionFile` | `string` | 是 | 会话兼容标识，正则 `/^[\w-]+\.jsonl$/` |
  | `entryIds` | `string[]` | 条件必填 | 待删除条目 ID 数组，长度 `1..1000`（与 `replyTo` 二选一） |
  | `replyTo` | `string` | 条件必填 | 删除该用户消息 ID 之后的紧邻助手回复轮次，长度 `1..128` |
- **响应结构（`200 OK`）**：`data` 为更新后的 `AgentSessionDetail`。
- **错误处理**：`400` 未找到可删除的消息；`404` 会话不存在；`409` 当前会话正在运行中，禁止删除消息。

#### 3.5.7 `POST /api/agent/answer`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：提交用户对 `askUser` 工具提问的回答（包括算力消耗授权确认、多选题/表单回答、跳过或取消），唤醒挂起的 Agent 工具协程）。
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
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：前端画布执行完 `canvasCall`（读取/编辑/运行节点）后，向 Java 画布桥接服务 回传执行结果或错误信息。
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
- **服务归属**：Spring Boot 3（`apps/server`）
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
- **服务归属**：Spring Boot 3（`apps/server`）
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

### 3.6 第六组：多模态生成、声明式媒体供应商与异步任务（18 个接口，Spring Boot 3）

> **鉴权与独立算力隔离规则（`DEC-11`）**：
> 1. 全部 18 个接口均需登录。供应商调试仅限系统管理员，仍按当前账号隔离配置。带有项目目录的操作校验成员权限。
> 2. `ai_media_provider` 按 `(user_id, provider_id)` 保存声明式 JSON 模板及配置。模板包含 `id`、`baseUrl`、模型列表和按协议定义的生成配置。通用 HTTP 模板使用 `endpoints`，ComfyUI 模板由对应适配器校验。服务端校验请求目标并对凭据脱敏，禁止执行上传脚本。

#### 3.6.1 `POST /api/ai/generate`
- **服务归属**：Spring Boot 3（`apps/server`）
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
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：获取所有已启用媒体供应商下的可用媒体模型列表及其扁平参数约束字段（供画布图片/视频/音频生成节点渲染动态表单）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：`data: MediaModelItem[]`（每项包含 `providerId`、`providerLabel`、`modelId`、`label`、`type: "image" | "video" | "audio"`、`supportsPrice`，以及按类型可选的扁平约束字段：`mode`、`durationResolutionMap`、`audio`（视频模型），`imageSizes`、`imageRatios`（图片模型），`voices`（音频模型）；节点表单直接消费扁平字段，不返回嵌套 `rules` 键）。

#### 3.6.3 `POST /api/ai/media/generate`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：执行图片、视频或音频多模态生成，自动将生成的远程或 Base64 媒体资产下载并原子落盘至工作区指定目录（默认 `"assets/generated"`）。
- **请求体（`application/json`，按 `mediaType` 区分）**：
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
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：根据当前用户的声明式供应商模板、模型单价与时长估价。优先使用模板 `priceHint`，否则按模型的 `pricePerSecond` 与时长或 `unitPrice` 计算。
- **Agent 算力确认**：单次和批量生成工具用实际请求参数取得报价并出卡。供应商未提供有效报价时展示「算力消耗未知」，用户可在卡片上选择是否继续。报价查询失败时暂停生成。工具在确认后复核模型、参数、引用与报价，批量节点在消耗授权前再次复核，每个已批准节点可生成一次。
- **请求体（`application/json`）**：与 `POST /api/ai/media/generate` 结构一致（区别：`directory` 可选，`prompt` 允许为空字符串且最大长度 `100000`）。
- **响应结构（`200 OK`）**：
  ```ts
  /** price 用于展示预计消耗，最终费用以第三方供应商为准。 */
  type MediaPriceData = {
    price: string; // 非空展示字符串，如 "0.15 USD"
    tips: string;  // 提示文本，如 "以实际扣费为准"
  } | null;
  ```

#### 3.6.5 `POST /api/ai/media/balance`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：通过当前用户模板中可选的 `balance` 配置查询第三方账户余额，超时 20 秒。仅查询供应商余额，不维护平台充值或扣费账本。
- **模板映射**：`path` 指定查询路径，`balancePath` 指定返回值中的余额字段（默认 `balance`），`currency` 映射为 `unit`（默认 `CNY`）。缺少查询路径时返回空余额，不能将上游解析失败当作余额为零。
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
    /** 供应商未声明 balance.path 时为 null */
    balance: ProviderBalance | null;
    /** 每次刷新递增的快照版本号 */
    revision: number;
  }
  type MediaBalanceResponse = ApiResponse<BalanceSnapshot>;
  ```
- **错误处理**：`400` 参数错误；`401` 未登录；`404` 媒体供应商不存在；`403` 余额请求目标违反网络访问策略；`500` 上游余额查询失败。

#### 3.6.6 `GET /api/ai/media/balanceEvents`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：订阅当前用户的第三方账户余额。媒体生成成功后异步刷新与已保存配置相符的已订阅账户，刷新成功后推送最新 `BalanceSnapshot`。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `accountIds` | `string` | 是 | 1..100 个逗号分隔的 64 位小写十六进制 `accountId`（由 `POST /api/ai/media/balance` 返回，正则 `/^[a-f0-9]{64}(,[a-f0-9]{64}){0,99}$/`，总长 <= `6499`） |
- **响应协议（SSE `text/event-stream; charset=utf-8`）**：
  - **建连首帧**：建连成功后立即针对每个订阅的 `accountId` 发送一条当前内存快照帧：
    `data: {"accountId":"...","balance":{...},"revision":1}\n\n`
  - **保活帧（空闲 20s）**：`": keepalive\n\n"`
  - **余额更新推送帧**：当媒体生成结束触发后台刷新成功后推送：
    `data: {"accountId":"...","balance":{"balance":98.5,"unit":"USD"},"revision":2}\n\n`
- **错误处理与临时 `accountId` 失效/归属校验机制（已锁定 `DEC-09` + `DEC-11`）**：
  - `accountId` 由进程内临时密钥派生，绑定当前用户及供应商配置。重启或未订阅快照被淘汰后，客户端须重新查询。
  - 缺失或格式错误返回 `400`。只要其中一个标识不存在或不属于当前登录用户，在发送 SSE 响应头前统一返回 HTTP `404` 与 `{"code":404,"data":null,"message":"余额账户已失效，请刷新余额"}`。
  - 前端收到账户失效的 `404` 响应时，重新调用 `POST /api/ai/media/balance` 获取新的 `accountId` 后重连事件流，并限制自动重试次数以避免无限重连循环。

#### 3.6.7 `GET /api/providers/media/list`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：列出本人已安装的声明式媒体供应商、模型列表、能力标记、模板加载错误和 SHA-256 `revision`。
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
    loadError: string | null; // 模板解析失败时的错误描述
  }
  type MediaProviderListData = MediaProviderMetadata[];
  ```

#### 3.6.8 `POST /api/providers/media/validate`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：解析并校验供应商 JSON 模板、标识、请求目标及模型列表，不保存配置。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | 声明式 JSON 模板文本，非空，UTF-8 字节上限 `2MB`（`2097152` 字节） |
- **响应结构（`200 OK`）**：`data` 为解析出的 `MediaProviderMetadata`，`message: "媒体供应商校验通过"`。
- **错误处理**：`400` 模板无效，`403` 请求目标违反网络访问策略，`413` 模板超过上限。

#### 3.6.9 `POST /api/providers/media/add`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：校验并新增当前用户的声明式媒体供应商。以 `<id>.json` 作为逻辑文件名，模板与配置保存至 `ai_media_provider`。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | 声明式 JSON 模板文本，上限 `2MB` |
- **响应结构（`200 OK`）**：`data` 为新增后的 `MediaProviderMetadata`，`message: "媒体供应商已添加"`。
- **错误处理**：`400` 校验不通过；`409` 同名 `id` 或 `fileName` 的供应商已存在。

#### 3.6.10 `PUT /api/providers/media/save`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：校验 `revision` 后保存当前用户的供应商模型列表，返回更新后的版本。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 是 | 供应商文件名，如 `"fal.json"`，长度 `1..128` |
  | `models` | `MediaModel[]` | 是 | 更新后的模型数组，最多 `500` 项 |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256（`/^[a-f0-9]{64}$/`） |
- **响应结构（`200 OK`）**：`data` 为更新后的 `MediaProviderMetadata`，`message: "模型列表已保存"`。
- **错误处理**：`404` 供应商不存在；`409` `ESTALE`（供应商配置已被修改）。

#### 3.6.11 `POST /api/providers/media/models`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：校验 `revision` 后重新解析已保存的声明式模板，刷新供应商模型列表。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 是 | 供应商文件名，长度 `1..128` |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256 |
- **响应结构（`200 OK`）**：`data` 为更新后的 `MediaProviderMetadata`，`message: "模型列表已刷新"`。
- **错误处理**：`404` 供应商不存在；`409` `ESTALE`。

#### 3.6.12 `DELETE /api/providers/media/delete`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：校验 `revision` 后删除当前用户的指定供应商及其关联配置。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `fileName` | `string` | 是 | 供应商文件名，长度 `1..128` |
  | `revision` | `string` | 是 | 64 位小写十六进制 SHA-256 |
- **响应结构（`200 OK`）**：`data: null`，`message: "媒体供应商已删除"`。
- **错误处理**：`404` 供应商不存在；`409` `ESTALE`。

> **调试器兼容性**：3.6.13 和 3.6.14 描述对外契约。现有 Web 导入与调试入口仍选择旧脚本文件，Java 引擎只解析声明式 JSON。调试执行请求和结果帧尚需适配，不得通过启用脚本执行来兼容。

#### 3.6.13 `POST /api/providers/debug/inspect`
- **服务归属**：Spring Boot 3（`apps/server`）
- **权限要求**：仅系统管理员。未登录返回 `401`，普通成员返回 `403 FORBIDDEN_ROLE`。
- **用途**：解析当前编辑器中的声明式 JSON 模板，返回供应商元数据供调试台使用。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | 声明式 JSON 模板文本，上限 `2MB` |
- **响应结构（`200 OK`）**：`data` 为模板标识、逻辑文件名、名称、基础地址、版本摘要、模型列表与引擎标识。

#### 3.6.14 `POST /api/providers/debug/run`
- **服务归属**：Spring Boot 3（`apps/server`）
- **权限要求**：仅系统管理员。未登录返回 `401`，普通成员返回 `403 FORBIDDEN_ROLE`。
- **用途**：在隔离的临时工作区调试媒体生成，按 NDJSON 逐帧反馈过程和结果。仅允许声明式模板，禁止执行任意脚本。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `source` | `string` | 是 | 声明式 JSON 模板文本，上限 `2MB` |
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
#### 3.6.15 `POST /api/ai/media/tasks`

- **权限与入参**：已登录且为目标项目成员。JSON 请求体沿用 3.6.3 的生成参数。可选 `Idempotency-Key` 请求头或请求体 `idempotencyKey`，正文字符串优先。去除两端空白后非空键最长 128 个字符。
- **响应**：`ApiResponse<MediaGenerationTask>`。返回任务记录，无需等待生成结束。同一用户复用相同幂等键时返回原任务，不重复生成。
- **任务字段**：`id` 为任务标识。归属与输入包括 `userId`、`projectId`、`workspaceDir`、`mediaType`、`providerId`、`modelId`、`idempotencyKey`、`requestPayload`。状态与结果包括 `status`、`progress`、`externalTaskId`、`resultFiles`、`errorMessage`、`createdAt`、`updatedAt`、`completedAt`。
- **状态**：`pending`、`running`、`completed`、`failed`、`cancelled`。进度为 0–100 的整数。生成成功后 `resultFiles` 包含项目内相对路径。
- **错误处理**：参数无效返回 `400`，未登录返回 `401`，无项目权限返回 `403`。异步执行失败后通过任务状态和错误信息反馈。

#### 3.6.16 `GET /api/ai/media/tasks/{id}`

- **权限与入参**：已登录，路径参数 `id` 为任务标识。只查询本人提交的任务。
- **响应**：`ApiResponse<MediaGenerationTask>`，字段同 3.6.15。不存在或不属于当前用户均返回 `404`。

#### 3.6.17 `GET /api/ai/media/tasks`

- **权限与入参**：已登录且为项目成员。Query 参数 `directory` 必填，`limit` 默认为 20，取值限制在 1–100。
- **响应**：`ApiResponse<MediaGenerationTask[]>`，仅列出当前用户在该项目下的任务，按创建时间倒序排列。无项目权限返回 `403`。

#### 3.6.18 `POST /api/ai/media/tasks/{id}/cancel`

- **权限与入参**：仅任务发起人可取消。路径参数 `id` 为任务标识。
- **响应**：`ApiResponse<MediaGenerationTask>`。取消等待中或运行中的任务，已结束的任务原样返回。不存在或不属于当前用户均返回 `404`。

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
  3. 自动移除该用户在他人项目中作为 `manager` / `editor` 的协作关系及对应的旧版 `.agent/sessions/<id>/` 会话目录（不影响他人项目本身）；
  4. **永久级联删除**该用户作为 `owner` 拥有的全部 `workspace_project` 数据库记录与物理目录 `data/workspaces/<projectId>`；
  5. 永久删除该用户的个人配置、记忆、供应商、个人技能记录（`skill_item`/`skill_file`）、个人素材与上传暂存元数据及物理个人空间目录 `data/users/<id>/`，最后删除 `sys_user` 主记录；个人素材、个人技能与上传暂存的对象前缀在同一删除事务内先登记持久清理墓碑与目标，提交后再删除对象存储对应前缀（进行中的分片上传同步中止，仍有效的预签名上传保留到会话过期后重试清理）。已删除账号的重复请求按持久墓碑确认用户名并幂等重试未完成清理。
- **Path 参数**：`id`（`number`，待删除用户 ID）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `confirmUsername` | `string` | 是 | 必须与被删用户的 `username` 完全一致（二次确认防呆校验） |
- **响应结构（`200 OK`）**：`data: null`，`message: "用户及其关联数据已永久删除"`。
- **错误处理**：`400` 试图删除自身、试图删除唯一活跃管理员或 `confirmUsername` 不匹配；`401` 未登录；`403` 非系统管理员；`404` 目标用户不存在；`424 STORAGE_CLEANUP_PENDING` 数据库账号已删除但对象存储清理尚未成功，持久清理任务保留并可由重复删除请求或后台重试继续完成。

---

---

### 3.9 第九组：资产库、逻辑文件层、成片合成与存储迁移（新增 69 个接口，归属：Spring Boot 3）

> **范围**：本组覆盖 `#22`–`#40`（素材库、创意档案、自动整理与授权模型分析、成片合成、逻辑工作区文件增强、生成物自动收录与旧存储迁移）。接口总数由 88 增至 **157**（新增 `69` 个）；另有若干既有接口在不新增路径的前提下扩展了参数与存储语义，见 3.9.7。
>
> **鉴权与数据归属**：
> 1. 全部接口先经 `UserIdentity.resolve(HttpServletRequest)` 解析 `takeOneSession` 会话（未登录 `401 UNAUTHENTICATED`），再由服务层按对象归属与项目成员角色授权；管理员不例外。不可见的他人个人素材、非成员项目素材一律按 `404` 处理（不泄露对象是否存在）。
> 2. 素材作用域 `scope` 取 `personal`（个人空间，`ownerUserId` 作用域）或 `project`（项目空间，需 `projectId` 且调用者为该项目成员）。`projectId` 缺省时按个人作用域处理；`scope=project` 必须携带 `projectId`，`scope=personal` 不得携带他人标识。`scope` 与 `projectId` 冲突或越权返回 `403` / `404 SCOPE_MISMATCH`。
> 3. 响应一律为 `ApiResponse<T> = { code, data, message }`；错误响应保留同一信封，并携带固定错误码 `code`（形如 `{ "code": "DELETE_CONFIRMATION_REQUIRED", "message": "..." }`）。私有引用只返回聚合计数，不暴露他人会话名或他人私有素材名。
> 4. 所有写入均使用服务端生成的对象键与随机 ID；响应**不返回**对象存储 `objectKey` 或预签名 URL 的长时凭据。内容读取走 `GET /api/asset-library/assets/{id}/raw`（同源流式）或 `.../content`、`.../thumbnail`、`.../preview`（短时 `302` 重定向）。

#### 3.9.1 素材库（base `/api/asset-library`，33 个接口）

**通用对象 `AssetView`**（列表项与写操作返回）：`id, scope, ownerUserId, projectId, origin (upload|generated|copy|import), status (ready|deleted…), mediaType (image|video|audio|text|other), name, mimeType, sizeBytes, width, height, durationMs, folderId, tags[], favorite, curated, version, createdAt, updatedAt, lastUsedAt, sha256, hasThumbnail, hasPreview, sourceAssetId, sourceVersion, sourceProjectId, sourceScope, sharedByUserId, sharedByName, sharedAt, generationTaskId, generationMeta, hasWorkflow, contentPath, thumbnailPath, previewPath, capabilities{canEdit, canDelete, canCurate, canCopyToProject, …}`。其中 `favorite` 与 `lastUsedAt` 按当前请求的创作者身份读取与返回。`version` 为乐观锁版本号，任何更新/删除确认均以 `expectedVersion` 校验，过期返回 `409 VERSION_CONFLICT`。

##### 3.9.1.1 上传会话
- `POST /api/asset-library/uploads` — 创建上传会话。请求体 `CreateUploadRequest { scope, projectId, folderId?, fileName, mimeType, sizeBytes, idempotencyKey? }`；`idempotencyKey` 也可通过 `Idempotency-Key` 请求头提供。相同 `(用户, 幂等键, 请求体摘要)` 重放返回同一会话；同键不同请求返回 `409 IDEMPOTENCY_CONFLICT`。响应 `UploadSessionView { uploadId, assetId, mode (single|multipart), method, uploadUrl, headers, partSize, partCount, expiresAt, sessionExpiresAt, status }`。
- `POST /api/asset-library/uploads/{uploadId}/parts` — 为分片上传签发分片 URL。请求体 `PartsRequest { partNumbers: number[] }`；响应 `PartsResponse { parts: [{ partNumber, url, expiresAt }] }`。
- `POST /api/asset-library/uploads/{uploadId}/complete` — 完成上传并落库（分片 `CompleteRequest { parts: [{ partNumber, etag }] }`；单段上传可传空体）。服务端校验对象大小、类型与摘要（`413 FILE_TOO_LARGE`；类型/摘要/字节数不符分别返回 `INVALID_MEDIA_TYPE`、`MIME_EXTENSION_MISMATCH`、`UPLOAD_SIZE_MISMATCH`；`400` 结构错误），成功后返回 `AssetView`。
- `POST /api/asset-library/uploads/{uploadId}/abort` — 取消并清理暂存对象；`DELETE /api/asset-library/uploads/{uploadId}` 等价。响应 `AbortResult { uploadId, status }`。
- `POST /api/asset-library/uploads/{uploadId}/renew` — 续期未过期的上传会话并重新签发上传凭据，返回 `UploadSessionView`；已过期/已完成返回 `409` 或 `404`。

##### 3.9.1.2 列表、详情与使用（#24）
- `GET /api/asset-library/assets` — 查询参数：`scope`、`projectId`、`folderId`、`view`（`library` | `artifacts` | `favorites` | `recent`，缺省 `library`）、`mediaTypes`（可重复：`image|video|audio|text|other`）、`tags`（可重复）、`q`（名称/类型关键字）、`sort`（`updated_desc`（缺省）|`updated_asc`|`created_desc`|`created_asc`|`name_asc`|`name_desc`|`size_desc`|`size_asc`|`updated`|`recent`|`created`|`newest`|`name`|`size`）、`cursor`、`page`、`size`（缺省 40，上限 100）、`profileId`（按创意档案关联过滤）。响应 `AssetList { items: AssetView[], total, nextCursor, page, size }`；`nextCursor` 非空时表示还有下一页，游标分页与 `page/size` 分页二选一。
  - `view=library`（缺省，“全部素材”）按 `curated` 标记过滤；`view=artifacts`（“项目产物”）展示 `origin IN ('generated','composed')` 的产物，以及从生成产物跨空间保存、保留生成信息的 `origin='copied'` 副本；`view=favorites` 为当前创作者的收藏视图。
  - `view=recent`（“最近使用”）的排序为 `last_used_at DESC NULLS LAST, updated_at DESC, id ASC`：按当前创作者自己的使用记录排序，只有真正的使用事件（打开预览、读取正文/原件、下载、复制/复用、助手解析引用、`POST .../use`）会刷新 `last_used_at`；**列表/详情/缩略图/预览图加载与改名、移动、标签、收藏等元数据编辑不会提升“最近使用”**。
- `GET /api/asset-library/assets/{id}` — 素材详情（`AssetView` + 工作流/生成元数据等补充字段）。**读取详情不刷新 `last_used_at`**；需要记录使用时显式调用下一接口或触发真实使用事件。
- `POST /api/asset-library/assets/{id}/use` — 记录当前创作者的一次使用事件（个人状态 `last_used_at = now`），不修改共享 `version`、不更新 `updated_at`；响应 `AssetUseResult { id, lastUsedAt }`。权限与 `GET` 详情一致（本人/项目成员/分享可见）。
- `POST /api/asset-library/assets/{id}/workflow/reuse` — 复用素材保存的工作流快照（#26/#38 复用链路）。`Idempotency-Key` 请求头或请求体 `idempotencyKey` 可选；相同键 + 相同请求重放返回同一复用结果（含 `replayed=true`），同键不同请求 `409 IDEMPOTENCY_CONFLICT`。响应为复用后的工作流快照（包含来源素材 `id`/`version` 与复用标记），不返回对象键。
- `GET /api/asset-library/assets/{id}/content?download=0|1` — 302 跳转到短时下载/内容地址（`download=1` 触发附件下载并计为一次使用）。
- `GET /api/asset-library/assets/{id}/raw` — 同源流式读取原始字节（支持 `Range`）；读取正文/原图计为一次使用。
- `GET /api/asset-library/assets/{id}/thumbnail`、`GET /api/asset-library/assets/{id}/preview` — 缩略图/预览图 302 短时跳转；**缩略图加载不计使用**。
- `GET /api/asset-library/assets/{id}/text?maxBytes=` — 文本素材正文 `TextContent { assetId, name, mimeType, encoding, text, truncated, maxBytes }`；读取文本计为一次使用。
- `PATCH /api/asset-library/assets/{id}` — 修改元数据：`UpdateAssetRequest { expectedVersion, name?, folderId?, tags?, favorite?, curated? }`（`folderId`/`tags` 允许显式 `null` 清空）。返回更新后的 `AssetView`。**收藏、改名、移动、改标签、整理标记都不改变当前创作者的 `last_used_at`**。仅收藏的 PATCH 和批量收藏/取消收藏不修改共享 `version` 与 `updated_at`。收藏和使用时间按创作者隔离。历史个人素材记录迁至所有者，历史项目共享记录因无法确认行为人而保留原始数据、停止作为个人行为展示。`409 VERSION_CONFLICT` 表示版本过期。

##### 3.9.1.3 批量操作（#22/#24）
- `POST /api/asset-library/assets/batch` — 请求体 `BatchAssetsRequest { action: "favorite"|"unfavorite"|"move"|"addTags"|"removeTags"|"delete", scope, projectId, assetIds: string[], payload: BatchPayload { folderId?, tags?, confirm?, items? } }`。响应 `BatchResult { results: [{ id, ok, error?: { status, code, message }, asset?: AssetView }], total, succeeded, failed }`。
  - `favorite` / `unfavorite`：只写入当前创作者的个人收藏状态，不修改共享 `version`/`updatedAt`、其他成员的收藏或当前创作者的 `lastUsedAt`。
  - `move`：`payload.folderId` 为目标文件夹（`null` 表示根目录）。
  - `addTags` / `removeTags`：`payload.tags` 为待合并/移除的标签字符串数组，仍受单素材标签数量与长度上限约束。
  - `delete`：**每一被删素材都必须携带由预检签发的一次性确认凭据**。`payload.confirm=true` 为必需；`payload.items`（`[{ id, expectedVersion, confirmationToken }]`，或 `assetIds` 中以对象形式给出）必须与去重后的 `assetIds` 一一对应（数量一致、`id` 唯一、顺序不限）。缺少 token/confirm → 整体 `400 DELETE_CONFIRMATION_REQUIRED`；`items` 与 `assetIds` 不匹配 → 整体 `400 INVALID_REQUEST`。逐项校验：令牌无效/不属于该素材 → 该项 `error.code=DELETE_CONFIRMATION_INVALID`（`404`）；已用/已取消/已过期 → `DELETE_CONFIRMATION_CONSUMED` / `DELETE_CONFIRMATION_CANCELLED` / `DELETE_CONFIRMATION_EXPIRED`（`409`）；版本过期 → `VERSION_CONFLICT`；被引用阻断 → `ASSET_IN_USE`（`409`，见 3.9.1.4）。**失败项不删除、不影响其他项**；部分成功时 `succeeded/failed` 计数与逐项结果同时返回。若请求者不是任一素材的可读成员，则整批在作用域校验阶段被拒绝（`403`/`404`），不进入逐项删除。

##### 3.9.1.4 删除确认（#39，强制流程）
删除必须经过“预检 → 用户确认 → 凭条提交”三步，旧的**无 token 单条/批量删除路径已删除**；任何缺少确认凭据的请求固定返回 `400 DELETE_CONFIRMATION_REQUIRED`。

1. `POST /api/asset-library/assets/{id}/delete-confirmation` — 预检并签发一次性令牌。响应 `AssetDeleteImpactView { assetId, token, expectedVersion, expiresAt, expiresInSeconds, target{id,name,mediaType,mimeType,scope,projectId,folderId,version,sizeBytes}, associations{ copies{count}, creativeProfiles{count}, savedWorkflows{count}, curation{pendingSuggestions, decisions} }, references{ canvases{count, items:[{canvasId, canvasName, nodeCount, nodeIds}]}, conversations{sessionCount, messageCount, ownMessageCount}, compositions{activeCount, totalCount}, curationAnalysis{runningCount, pendingCount} }, blocking:[{code,message}], canDelete, recoverable, notice }`。
   - 令牌与素材 ID、`expectedVersion`、作用域（用户）绑定，短期有效（`expiresInSeconds` 为剩余秒数）；**一次性**使用。
   - `blocking` 非空（如被进行中的合成/分析/画布引用等占用，或引用无法确认）时 `canDelete=false`；**仍签发令牌**，便于调用方确认时得到稳定的阻断码而不是 `404`。`canDelete=true` 方可进入用户确认。
   - 引用面只回聚合计数与本用户可见的画布/会话/合成条目（不泄露他人私有内容）。
2. `DELETE /api/asset-library/assets/{id}?expectedVersion=&confirm=true&confirmationToken=` — 确认删除。`expectedVersion`、`confirm=true` 与 `confirmationToken` 三者缺一不可（缺失或 `confirm!=true` → `400 DELETE_CONFIRMATION_REQUIRED`）。校验顺序与结果：
   - 令牌不存在或不属于该素材 → `404 DELETE_CONFIRMATION_INVALID`；
   - 令牌已过期 → `409 DELETE_CONFIRMATION_EXPIRED`（需重新预检确认）；
   - 令牌已取消 → `409 DELETE_CONFIRMATION_CANCELLED`；
   - 令牌已被使用但素材仍在（并发占用等）→ `409 DELETE_CONFIRMATION_CONSUMED`；
   - `expectedVersion` 与当前版本不一致 → `409 VERSION_CONFLICT`（不删除）；
   - 有阻断引用 → `409 ASSET_IN_USE`（附 `blocking` 列表，不删除）；
   - 成功 → `200 AssetDeleteResult { id, deleted: true, replayed: false }`；级联清理该素材的整理建议/决策等关联并删除对象存储内容（软删元数据 + 对象清理）。**同一令牌成功后的重放**返回 `200 { id, deleted: true, replayed: true }`（幂等，不会二次删除）；并发场景下只有一个请求真正执行删除。
3. `POST /api/asset-library/assets/{id}/delete-confirmation/{token}/cancel` — 用户取消确认，幂等作废令牌并保留全部内容与引用。响应 `DeleteCancelResult { assetId, cancelled, alreadyCancelled, expired }`；重复取消返回 `alreadyCancelled=true`；已过期返回 `expired=true`。

##### 3.9.1.5 复制与来源更新（#26/#28）
- `POST /api/asset-library/assets/{id}/copy` — 将个人/项目素材复制为项目内副本。请求体 `CopyAssetRequest { targetProjectId?, projectId?, idempotencyKey? }`（`targetProjectId` 与 `projectId` 为同一目标项目的别名，可只传其一）；`Idempotency-Key` 请求头可替代 body 的 `idempotencyKey`。需要目标项目 `editor` 及以上角色。显式幂等键：同键同请求重放返回同一副本，同键不同请求 `409 IDEMPOTENCY_CONFLICT`；缺省幂等键时按目标项目内活动副本自然去重。响应 `AssetView`（含 `sourceAssetId/sourceVersion/sourceProjectId` 来源信息）。
- `POST /api/asset-library/assets/{id}/update-from-source` — 用原件当前内容更新副本。请求体 `UpdateFromSourceRequest { expectedVersion, sourceVersion?, idempotencyKey? }`：`expectedVersion` 为副本乐观锁版本，`sourceVersion` 为调用方确认看到的原件版本（传入时服务端拒绝过期版本，`409 SOURCE_VERSION_CONFLICT`；副本版本过期 `409 VERSION_CONFLICT`）；`Idempotency-Key` 头或 body 键均可用，语义同上。响应更新后的 `AssetView`。

##### 3.9.1.6 文件夹与标签
- `GET /api/asset-library/folders?scope&projectId` — 扁平文件夹列表 `{ items: FolderView[] }`（`FolderView { id, scope, ownerUserId, projectId, parentId, name, assetCount, createdAt, updatedAt }`）。
- `GET /api/asset-library/folders/tree?scope&projectId` — 树形结构 `{ items: FolderNode[] }`（`FolderNode` 含 `children[]`）。
- `POST /api/asset-library/folders` — `CreateFolderRequest { scope, projectId?, parentId?, name }`；同层重名 `409 FOLDER_NAME_EXISTS`，成环 `400 FOLDER_CYCLE`，层级/名称非法按 `400` 校验码返回。
- `PATCH /api/asset-library/folders/{id}` — `UpdateFolderRequest { name?, parentId? }`；`parentId: null` 表示移到根；环路/重名 `400`/`409`。
- `DELETE /api/asset-library/folders/{id}` — 删除空文件夹，返回 `FolderDeleteResult { id, deleted: true }`；非空 `409 FOLDER_NOT_EMPTY`。
- `GET /api/asset-library/tags?scope&projectId` — 标签计数 `{ items: [{ name, count }] }`。

##### 3.9.1.7 素材库错误码
| 错误码 | HTTP | 含义 |
| :--- | :--- | :--- |
| `DELETE_CONFIRMATION_REQUIRED` | 400 | 删除缺少确认凭据（`confirmationToken`、`confirm=true` 或 `expectedVersion` 缺失）或仍使用已下线的无令牌删除 |
| `DELETE_CONFIRMATION_INVALID` | 404 | 确认令牌不存在或不属于目标素材（伪造/错配） |
| `DELETE_CONFIRMATION_EXPIRED` / `DELETE_CONFIRMATION_CANCELLED` / `DELETE_CONFIRMATION_CONSUMED` | 409 | 令牌过期 / 已被取消 / 已被使用且素材仍存在 |
| `ASSET_IN_USE` | 409 | 素材被进行中引用阻断，需先解除引用后重新预检 |
| `VERSION_CONFLICT` | 409 | `expectedVersion` 过期（并发修改） |
| `SCOPE_MISMATCH` | 404 | 目标素材不在请求作用域/项目权限内 |
| `IDEMPOTENCY_CONFLICT` | 409 | 幂等键已被不同请求体占用 |
| `INVALID_REQUEST` / `INVALID_UPLOAD` | 400 | 参数或上传状态不合法 |
| `FILE_TOO_LARGE` | 413 | 超出上传体积上限 |
| `INVALID_MEDIA_TYPE` / `MIME_EXTENSION_MISMATCH` | 400 / 415 | 媒体类型不在白名单或扩展名与 MIME 不符 |
| `NOT_GENERATED_ASSET` | 400 | 保存接口只接受 `origin` 为 `generated` 或 `composed` 的生成产物；普通上传素材须走共享确认复制 |
| `CANNOT_UPDATE_COPY_CONTENT` | 400 | 项目副本禁止直接发起原件内容更新，请使用 `POST /api/asset-library/assets/{id}/update-from-source` 从原件更新 |
| `WORKFLOW_NOT_AVAILABLE` / `WORKFLOW_ACCESS_DENIED` | 400 / 403 | 产物无可保存的上游工作流 / 当前用户无权访问其私有上游工作流 |
| `INVALID_VERSION` / `INVALID_IDEMPOTENCY_KEY` | 400 | `expectedVersion` 非正 / `idempotencyKey` 超长或含控制字符 |

##### 3.9.1.8 生成产物保存与上游工作流快照（#57，2 个接口）
- `POST /api/asset-library/assets/{id}/save` — 保存生成产物。请求体 `SaveGeneratedAssetRequest { scope (别名 targetScope), projectId (别名 targetProjectId), folderId?, name?, preserveWorkflow?, expectedVersion?, idempotencyKey? }`。
  - 来源必须是可读的生成/合成产物（`origin=generated|composed`），否则 `400 NOT_GENERATED_ASSET`；目标作用域按 `scope`（个人/项目成员）重新授权。
  - 同空间保存：原地设置 `curated=true` 并沿用同一素材 ID，重复保存幂等且不重复递增版本；跨空间保存：复制为独立副本（保留生成信息，不复制个人私有标签，同时记录来源最近使用时间），幂等返回已有副本。
  - `expectedVersion` 可选：传入时须 `>= 1`（否则 `400 INVALID_VERSION`）且必须等于来源当前 `version`（否则 `409 VERSION_CONFLICT`）；同空间更新以该版本做 CAS。`idempotencyKey` 可选：经服务端规范化校验（最长 128 字符且不含控制字符），非法返回 `400 INVALID_IDEMPOTENCY_KEY`。
  - `preserveWorkflow` 仅显式 `true` 时补存/复制脱敏上游工作流快照；无权访问私有上游返回 `403 WORKFLOW_ACCESS_DENIED`，无可保存上游返回 `400 WORKFLOW_NOT_AVAILABLE`。
  - 响应为保存/复制后的 `AssetView`。
- `POST /api/asset-library/assets/{id}/workflow/snapshot` — 生成后再决定保存上游工作流快照（请求体空）。先校验当前用户对素材的整理/精选权限，无权直接返回 `403 FORBIDDEN_ROLE`（不会探测上游工作流是否存在）；随后生成脱敏快照并幂等保存（已有快照直接复用，不改变素材 `version`/`updatedAt`），响应更新后的 `AssetView`；无可保存上游返回 `400 WORKFLOW_NOT_AVAILABLE`，私有上游不可访问返回 `403 WORKFLOW_ACCESS_DENIED`。

##### 3.9.1.9 公开原件内容更新（#54，3 个接口）
- `POST /api/asset-library/assets/{id}/content-updates` — 创建原件内容更新上传会话（保留原素材 ID，完成后版本 + 1）。请求体 `UpdateAssetContentRequest { expectedVersion, fileName, mimeType, sizeBytes, idempotencyKey? }`；`Idempotency-Key` 请求头可替代 body 的 `idempotencyKey`。
  - 仅可读素材可发起；`origin=copied` 或存在 `sourceAssetId` 的项目副本禁止直接更新原件内容，返回 `400 CANNOT_UPDATE_COPY_CONTENT`（请改用 `POST .../update-from-source`）。
  - `expectedVersion` 必填且 `>= 1`（否则 `400 INVALID_VERSION`），必须等于素材当前 `version`（否则 `409 VERSION_CONFLICT`）；替换文件媒体类型、扩展名与 MIME 必须与原件一致（不一致 `400 CONTENT_TYPE_MISMATCH` / `MIME_EXTENSION_MISMATCH` / `415 UNSUPPORTED_FILE_TYPE`，超限 `413 FILE_TOO_LARGE`）。
  - 显式幂等键按 `(用户, 幂等键)` 严格重放/冲突（同键不同请求 `409 IDEMPOTENCY_CONFLICT`），未过期 pending 会话重放返回同一会话并可继续上传；响应 `UploadSessionView`（含 `uploadUrl`、`uploadId`、`expiresAt`、`status`）。
- `POST /api/asset-library/assets/{id}/content-updates/{uploadId}/complete` — 完成内容更新：校验暂存对象大小、真实类型、扩展名/UTF-8 与 SHA-256，校验会话归属、有效期与 `expectedVersion` 后，在素材行锁事务内 CAS 切换新版本对象指针并递增 `version`、标记会话 `completed`。活跃合成引用期间旧版本对象进入延迟清理队列，既有项目副本不自动同步；已完成会话重复完成幂等返回当前 `AssetView`。失败返回 `409 VERSION_CONFLICT` / `409 UPLOAD_INCOMPLETE` / `409 UPLOAD_EXPIRED` / `400 UPLOAD_SIZE_MISMATCH` / `415 CONTENT_TYPE_MISMATCH` / `502 STORAGE_UNAVAILABLE` 等。
- `DELETE /api/asset-library/assets/{id}/content-updates/{uploadId}` — 中止未完成的内容更新会话并清理暂存对象；已完成会话返回 `409 UPLOAD_ALREADY_COMPLETED`，已中止会话幂等返回 `AbortResult { uploadId, status }`。

#### 3.9.2 创意档案与创意素材类型（base `/api/asset-library`，13 个接口）

创意素材类型（`creative-asset-types`）定义可复用的字段 Schema；创意档案（`creative-profiles`）是按类型填写的结构化条目，可关联素材。

- `GET /api/asset-library/creative-asset-types?scope&projectId` → `TypeList { items: TypeView[] }`；`TypeView { id, scope, ownerUserId, projectId, key, name, fields, version, capabilities{canEdit, canDelete, canAssign}, createdAt, updatedAt }`；`fields: FieldDefinition { key, label, type, required, options[] }`。
- `POST /api/asset-library/creative-asset-types` — `CreateTypeRequest { scope, projectId?, name, fields }` → `TypeView`；字段 key 重复/保留字 `400`。
- `PATCH /api/asset-library/creative-asset-types/{id}` — `UpdateTypeRequest { expectedVersion, name?, fields? }` → `TypeView`；版本过期 `409 VERSION_CONFLICT`。
- `DELETE /api/asset-library/creative-asset-types/{id}` — 删除未被档案引用的类型；被引用 `409 TYPE_IN_USE`。
- `GET /api/asset-library/creative-profiles?scope&projectId&typeId&q` — `ProfileList { items: ProfileView[], total, linkedAssetCount }`；`ProfileView { id, typeId, typeKey, typeName, scope, ownerUserId, projectId, name, values, version, capabilities{canEdit, canDelete, canAssign}, createdAt, updatedAt }`。
- `POST /api/asset-library/creative-profiles` — `CreateProfileRequest { scope, projectId?, typeId, name, values }` → `ProfileView`；`values` 按类型字段校验（必填/类型/枚举）。
- `GET /api/asset-library/creative-profiles/{id}` → `ProfileView`。
- `PATCH /api/asset-library/creative-profiles/{id}` — `UpdateProfileRequest { expectedVersion, name?, values? }` → `ProfileView`。
- `DELETE /api/asset-library/creative-profiles/{id}` — 删除档案并解除素材关联，返回 `{ id, deleted: true }`。
- `POST /api/asset-library/creative-profiles/{id}/assets` — `{ assetId }` 关联素材到档案（素材需可读且同作用域）；响应 `{ profileId, assetId, linked: true }` 形态；重复关联幂等。
- `DELETE /api/asset-library/creative-profiles/{id}/assets/{assetId}` — 解除关联。
- `GET /api/asset-library/creative-profiles/{id}/assets` — 档案下素材列表（`AssetList`，支持 `cursor/page/size` 与排序参数同 3.9.1.2）。
- `GET /api/asset-library/assets/{id}/creative-profiles` — 素材关联的档案引用 `ProfileRefList { items: ProfileView[] }`。
- 越权/不存在统一 `404`；`scope=project` 需项目成员角色（`editor` 可写、`viewer` 只读）。

#### 3.9.3 自动整理与授权模型分析（base `/api/asset-library/curation`，14 个接口，#36）

**规则整理（只读素材 + 创意档案，本地规则，不调用外部模型）**
- `POST /api/asset-library/curation/run` — `RunRequest { scope, projectId?, assetIds? }`；对当前空间（或指定素材）运行确定性整理规则。响应 `RunResult { scope, projectId, processedAssets, autoLinked, suggestionsCreated, pendingSuggestions, protectedAssets }`。
- `GET /api/asset-library/curation/suggestions?scope&projectId&assetId` — 待处理建议 `SuggestionList { items: SuggestionView[], total, conflictCount }`；`SuggestionView { id, assetId, assetName, assetMediaType, assetMimeType, assetOrigin, assetVersion, kind, source, status (pending|confirmed|corrected|skipped|dismissed|superseded), profileId, profileName, profileTypeKey, profileTypeName, fieldKey, fieldLabel, proposedValue, confidence, reason, evidence, conflict, analysisRequestId, resolvedProfileId, resolvedFieldKey, resolvedValue, canConfirm, canCorrect, canSkip, canDismiss, createdAt, updatedAt }`。
- `POST /api/asset-library/curation/suggestions/{id}/confirm` — 采纳建议并写入档案字段 → `SuggestionView`。
- `POST /api/asset-library/curation/suggestions/{id}/correct` — `CorrectRequest { profileId?, fieldKey, value }` 人工纠错后写入 → `SuggestionView`。
- `POST /api/asset-library/curation/suggestions/{id}/skip`、`.../dismiss` — 跳过/忽略；幂等，返回 `SuggestionView`。
- `POST /api/asset-library/curation/assets/{assetId}/skip` — 将素材标记为“不再提示整理”；`GET /api/asset-library/curation/assets/{assetId}/decisions` — 该素材的人工决定记录（列表）。
- 人工决定（confirm/correct/skip/dismiss）优先于后续规则或模型建议：重复运行不会覆盖人工结论，冲突建议标为 `superseded`；`canConfirm/canCorrect/canSkip/canDismiss` 由服务端根据当前状态判定（客户端不能代替）。

**授权后模型分析（付费/外部调用前必须显式授权）**
- `GET /api/asset-library/curation/models` — 可用的受控模型列表 `{ items: [...] }`（仅服务端配置的声明式模型；不返回密钥）。
- `POST /api/asset-library/curation/analyses` — 创建分析请求。`AnalysisCreateRequest { assetIds, providerId?, modelId?, idempotencyKey? }`，`assetIds` 1–20 个且须可读。服务端生成估价（`estimate`、`estimateNote`、`costBasis`、`estimateTotalTokens`）并返回 `AnalysisView`（状态 `pending_authorization`）。**幂等**：相同 `idempotencyKey` 且请求体（资产集合、`providerId`、`modelId` 规范化后）一致 → 返回已存在的分析（不重复建单）；同键但请求体不同 → `409 IDEMPOTENCY_CONFLICT`。
- `GET /api/asset-library/curation/analyses?scope&projectId&limit` — 最近分析列表 `{ items: AnalysisView[] }`（`limit` 缺省 20）。
- `GET /api/asset-library/curation/analyses/{id}` → `AnalysisView { id, scope, ownerUserId, projectId, status, createdBy, providerId, modelId, modelLabel, protocol, assetCount, assetIds, items, scopeHash, estimate, estimateNote, costBasis, estimateTotalTokens, expiresAt, authorizedAt, createdAt, updatedAt, completedAt, errorCode, errorMessage, providerCallCount, resultSummary, suggestions, authorizationToken }`。
- `POST /api/asset-library/curation/analyses/{id}/authorize` — 显式授权并执行一次模型分析。`AnalysisAuthorizeRequest { confirm, scopeHash, assetIds, providerId, modelId, idempotencyKey }`：`confirm=true` 且 `scopeHash`、资产集合、供应商、模型与创建时快照一致才可执行。授权对象在授权前发生变化 → `409 SCOPE_CHANGED`（服务端把分析落为 `failed` 并保留 `provider_call_count` 自增，不会“失败又被回滚”）；估价过期 → `409 ANALYSIS_EXPIRED`；状态不允许/重复授权 → `409 ANALYSIS_NOT_AUTHORIZABLE`（或返回当前不可授权的状态说明）；模型已不可用 → `failed` + `MODEL_NOT_AVAILABLE`。授权记录、令牌与调用计数独立于外部调用事务提交：先原子占用（`pending_authorization → running`，令牌一次性消费，`providerCallCount++`），再在事务外调用模型，最后单独提交成功结果或失败态。
- `POST /api/asset-library/curation/analyses/{id}/reject` — `AnalysisRejectRequest { scopeHash?, idempotencyKey? }`，拒绝/作废授权（不产生外部调用）；幂等。

#### 3.9.4 成片合成（base `/api/compositions`，3 个接口，#38）

- `POST /api/compositions` — 提交异步合成作业。请求体（JSON，也支持 `Idempotency-Key` 头）：`{ name?, projectId, clips: [{ assetId, startMs, durationMs?, sourceNodeId?, sourceCanvasId? }], audio?: [{ assetId, startMs, durationMs?, volume?, sourceNodeId?, sourceCanvasId? }], output?: { format?, width?, height?, fps?, videoBitrateKbps?, audioBitrateKbps? }, idempotencyKey? }`。`clips` 至少 1 个且引用可读视频素材；`audio` 引用可读音频素材；`projectId` 必须为调用者具 `editor` 权限的项目。服务端规范化默认值（`fps` 缺省 25、`format` 缺省 `mp4`，尺寸缺省取首片段源尺寸并取偶）并计算 `requestHash`。响应 `JobView { id, projectId, createdBy, status, errorCode, errorMessage, idempotencyKey, requestHash, request{name,clips,audio,output,durationMs}, inputs[{position,role,assetId,scope,ownerUserId,projectId,origin,assetVersion,startMs,durationMs,volume,sourceNodeId,sourceCanvasId}], outputAssetId, result{assetId,format,width,height,fps,durationMs,sizeBytes,sha256,hasThumbnail,hasPreview}, outputAsset, createdAt, startedAt, finishedAt, replayed }`。**幂等**：同 `(用户, idempotencyKey)` 且 `requestHash` 一致 → 返回既有作业（`replayed=true`）；同键不同请求 → `409 IDEMPOTENCY_CONFLICT`。输入素材为“可读”快照；提交后素材被删除/变更按删除阻断规则处理（进行中的合成会阻断素材删除，见 3.9.1.4）。
- `GET /api/compositions/{jobId}` — 查询作业（仅提交者本人或项目成员可见；不可见按 `404`）。
- `POST /api/compositions/{jobId}/cancel` — 取消未完成作业；已结束状态幂等返回当前 `JobView`。成功后成片自动登记为项目素材（`origin=generated` 或合成来源），通过 `outputAssetId` 指回素材库，不返回对象键。

#### 3.9.5 逻辑工作区文件增强（base `/api/workspaces`，新增 4 个接口）

`#33/#40` 之后，项目文件以逻辑文件层（PostgreSQL 元数据 + 对象存储）为唯一权威；`/api/workspaces/files/*` 的读写、重命名、复制、删除、导入图片均在逻辑层完成，不再回读旧本地业务目录。新增：
- `GET /api/workspaces/files/stat?projectId&directory&path` → `FileView { id, projectId, path, name, type, kind, mimeType, sizeBytes, revision, sha256, encoding, createdBy, updatedBy, createdAt, updatedAt }`。`projectId` 缺省按调用者个人空间解析。
- `GET /api/workspaces/files/revisions?projectId&directory&path` → `FileRevisionView[] { revision, sha256, sizeBytes, mimeType, encoding, createdBy, createdAt }`（文件历史版本倒序）。
- `GET /api/workspaces/files/stats?projectId&directory` → `WorkspaceStats { files, directories, bytes, canvases }`。
- `GET /api/workspaces/files/search?projectId&directory&q&kind&limit` → `FileView[]`（按名称/路径匹配，`kind` 可过滤 `text|canvas|image|…`）。
- 既有接口语义同步：`GET /files/list` → `FileListing { directory, empty, entries: FileEntryView[] }`；`GET /files/read?snapshot=true&maxBytes=` → `TextSnapshotView { text, encoding, revision, sha256 }`，否则返回二进制流（支持 `Range`）；`PUT /files/write`（`application/octet-stream`，查询参数 `exclusive`、`expectedRevision`、`encoding`）→ `FileWriteResult { id, path, name, kind, mimeType, sizeBytes, revision, sha256 }`，`expectedRevision` 不匹配 `409 FILE_VERSION_CONFLICT`；`POST /files/mkdir|rename|copy`、`DELETE /files/remove`（`recursive`）、`POST /files/importImage` 保持原路径，底层改为逻辑层实现。个人空间与项目空间的授权规则同前（项目成员 `viewer` 只读、`editor` 可写）。

#### 3.9.6 生成物自动收录（#33，不新增路径）
- 媒体生成任务（`POST /api/ai/media/generate`、`/api/ai/media/tasks/**`）与 ComfyUI 工作流在**项目空间、非试运行**场景下，生成成功后自动把产物登记为项目素材（`origin=generated`，`generationTaskId` 指向任务，`generationMeta` 记录工作流/模型/来源画布等），并把产物写入项目逻辑工作区（`assets/` 等相对路径）。调用方通过素材库列表（`scope=project&projectId=...`，可按 `generationTaskId`/时间过滤）或任务结果中的相对路径访问；不返回本地绝对路径与对象键。试运行（dry-run）不进入素材库。
- 迁移/切换后，媒体任务的 `directory` 若为旧本地绝对路径则不再用于日常执行，服务端改为逻辑工作区 + 临时执行目录；旧本地路径只作为离线迁移/回滚入口（见 3.9.8）。

#### 3.9.7 既有接口的扩展（路径不变）
- **技能（`/api/skills/*`，#30）**：`get`、`list`、`read`、`save`、`install`、`uninstall`、`create`、`move`、`order` 增加可选 `projectId`（或 `scope`）以支持项目级技能；项目技能同名优先于个人技能，项目成员按角色读写；越权项目返回 `403/404`。不传 `projectId` 时保持原有个人技能语义。
- **助手引用（`GET /api/agent/mentionSource`，#24/#30）**：新增可选参数 `scope`、`projectId`、`assetId`，用于把素材库条目解析为会话引用；`projectId` 需成员权限；解析结果不暴露对象键；助手解析/复用素材会记录 `last_used_at`。
- **引用式生成输入（`/api/ai/generate`、`/api/comfyui/**`）**：参考图/工作流等 `path` 参数在切换后从项目逻辑工作区读取（不再回退旧本地目录）；不在当前逻辑工作区的路径被拒绝（`403`/`404`），调用方应传逻辑工作区相对路径。
- **媒体任务 `/api/ai/media/generate`、`/api/ai/media/tasks/**`**：`directory` 语义由本地路径改为逻辑工作区（切换后忽略旧目录）；`GET /api/ai/media/tasks` 返回 `TaskView` 增加生成物素材引用（`outputAssetIds` / 结果内 `assets`）由收录服务回填；试运行仍返回逻辑工作区路径。
- **旧本地存储接口**：`/api/assets/**` 与 `/api/ffmpeg/execute` 仅在 `phase=legacy`（未切换）时可用；`cutover` 后由拦截器统一返回 `409 LEGACY_STORAGE_DISABLED`（“旧本地存储接口已停用，请使用对象存储主读路径”）。回滚后恢复。FFmpeg 二进制的 `status`、`progress`、`download`、`cancel` 接口在切换前后均按 3.4.3–3.4.6 的权限开放。

#### 3.9.8 旧存储离线迁移（base `/api/admin/storage-migration`，7 个接口，#40）

`旧本地目录 → 逻辑文件层/对象存储` 的离线入口，仅系统管理员（`admin`）可调用，非管理员 `403 FORBIDDEN_ROLE`；普通用户访问 `403`。默认 `phase=legacy`（旧接口仍启用）；`cutover` 后旧接口停用，`rollback` 后恢复。

- `GET /api/admin/storage-migration/status` — 迁移状态 `{ phase (legacy|migrating|cutover|rolled_back), legacyEndpointsEnabled, jobId, …当前生效任务与计数 }`。
- `POST /api/admin/storage-migration/jobs` — 创建（或复用）迁移任务，body 可为 `{}`；已有活动任务时 `409 MIGRATION_ALREADY_ACTIVE`；响应包含 `jobId`、`status`。
- `GET /api/admin/storage-migration/jobs/{id}` — 任务详情与报告（`status`、`summary{total,migrated,failed,blocked,pending,objectsVerified}` 等）；`400 INVALID_JOB_ID`（缺失/非法）、`404` 不存在。
- `POST /api/admin/storage-migration/jobs/{id}/run` — 执行或续跑（幂等、可重试；对象丢失/被改动会从旧文件重写再校验）。`cutover` 态禁止重跑 → `409 CUTOVER_ACTIVE`。
- `GET /api/admin/storage-migration/jobs/{id}/items` — `{ items: [...] }` 条目清单（状态 `pending|migrated|failed|blocked`、`itemKind`、`sourceRef`、`targetObjectKey`（仅管理员可见）、`detail` 等）。
- `POST /api/admin/storage-migration/cutover` — body `{ jobId }`；服务端只读复核对象/元数据/归属/引用后切换。不通过 → `409 CUTOVER_BLOCKED`（任务转 `failed`，`phase` 仍为 `legacy`）；成功 → `phase=cutover`、`legacyEndpointsEnabled=false`。已有活动任务/非最新任务等按 `409`（`CUTOVER_ACTIVE`/`JOB_MISMATCH`）。
- `POST /api/admin/storage-migration/rollback` — body `{ jobId }`（须当前生效任务）；成功 → `phase=rolled_back`、`legacyEndpointsEnabled=true`，旧文件原位保留、新对象与逻辑元数据保留（不丢数据）。`409 JOB_MISMATCH`、`409 NOT_IN_CUTOVER`、`404`。
- 常见条目阻断码：`OWNER_NOT_FOUND`、`UNRESOLVED_REFERENCE`、`MENTION_CHANGED`、`CONTENT_CORRUPT`、`UNSUPPORTED_MEDIA`、`EMPTY_CONTENT`、`CONTENT_TOO_LARGE`、`PATH_CONFLICT`、`CANONICAL_CONFLICT`、`VERIFY_OBJECT_MISSING`、`VERIFY_SIZE_MISMATCH`、`VERIFY_CHECKSUM_MISMATCH`、`VERIFY_OWNERSHIP_MISMATCH`、`VERIFY_REFERENCE_*`。

#### 3.9.9 本组新增通用错误码与语义
| 错误码 | HTTP | 含义 |
| :--- | :--- | :--- |
| `UNAUTHENTICATED` | 401 | 会话缺失/失效（沿用全站统一语义） |
| `FORBIDDEN_ROLE` | 403 | 需要管理员或项目角色不足 |
| `SCOPE_MISMATCH` | 404 | 请求作用域与素材归属不符或不可见 |
| `INVALID_REQUEST` | 400 | 请求体/参数校验失败（含批量删除 items 与 assetIds 不一致） |
| `VERSION_CONFLICT` / `FILE_VERSION_CONFLICT` | 409 | 乐观锁版本/文件修订号过期 |
| `IDEMPOTENCY_CONFLICT` | 409 | 同一幂等键被不同请求体使用 |
| `SCOPE_CHANGED` | 409 | 授权分析的对象/范围在授权时已变化（分析落 `failed`，保留调用计数） |
| `ASSET_IN_USE` | 409 | 素材被进行中引用阻断删除 |
| `LEGACY_STORAGE_DISABLED` | 409 | 切换后调用了旧本地存储接口 |
| `CUTOVER_BLOCKED` / `CUTOVER_ACTIVE` / `MIGRATION_ALREADY_ACTIVE` / `JOB_MISMATCH` / `NOT_IN_CUTOVER` | 409 | 迁移状态机冲突 |
| `INVALID_JOB_ID` | 400 | 迁移任务 ID 缺失或格式非法 |
| `FILE_TOO_LARGE` | 413 | 上传或生成产物体积超限 |
| `NOT_FOUND` | 404 | 资源不存在或对调用者不可见（含他人私有素材、非成员项目） |

## 4. 历史决议台账与实现参数（TBD List）

### 4.1 已锁定基准决策台账（Resolved Decisions）

以下记录为历史演进依据，现行接口以相关契约章节及实现核实。决议按版本保留。DEC-16 已取代 DEC-05、DEC-08 及 DEC-11 中有关跨进程转发、配置双写、运行时会话目录和脚本加载的旧规定。认证、权限、个人数据隔离与余额订阅规则继续生效。

| 决议编号 | 关联范围 | 已锁定工程决策内容 |
| :--- | :--- | :--- |
| **DEC-01** | 路由清理 | 删除 `apps/agentRuntime` 目录树中残留的 `/api/singleAgent/*` 描述，同步清理阶段路线图中的过时路由引用。 |
| **DEC-02** | `POST /api/ai/media/balance`<br/>`GET /api/ai/media/balanceEvents` | 保留这两个接口，仅用于查询第三方媒体供应商自身的余额及相关事件（通过 `.ts` 供应商可选的 `getBalance` 钩子），不涉及任何自有平台的充值、扣费、套餐或余额账本。 |
| **DEC-03** | `PUT /api/settings/save` | 不再校验或保存 `desktopUpdateSource`、`desktopUpdateCustomUrl` 和 `mcp` 专属字段；旧客户端若仍传入这些字段，服务端直接忽略且不持久化、不生效。 |
| **DEC-04** | `GET /api/plugins/export` | 接口路径保持不变，`type` 参数仅允许 `"skill"`，不再支持 `"node"`、`"tool"`、`"agent"`、`"ext"`。 |
| **DEC-05** | 历史配置同步与服务间鉴权（已由 DEC-16 取代） | PostgreSQL 是配置、供应商及元数据的唯一权威数据源，Spring Boot 是唯一写入口；数据库事务提交后通过临时文件+原子替换同步至共享 `data/` 目录（失败必须支持重试与恢复，不能静默忽略；Bun Runtime 必须基于版本检测刷新内存缓存，不得长期使用过期配置）。Java 与 Bun 内部 HTTP 调用通过环境变量 `TOONFLOW_INTERNAL_TOKEN` 鉴权，严禁暴露给前端；MVP 不引入额外 RPC 同步机制。 |
| **DEC-06** | 文件资源管理器定位 | 首发版本不保留 `POST /api/workspaces/files/reveal`，不支持通过宿主 OS 文件管理器定位文件；保留应用内的服务端目录浏览（`GET /api/workspaces/list`）与 `POST /api/workspaces/selectDirectory`。 |
| **DEC-07** | `sys_personalization` 唯一权威表（原 `TBD-01`） | 使用 `sys_personalization` 作为 `memory` 和 `agents` 文本及其 SHA-256 `revision` 的唯一权威数据源，不在 `sys_setting` 中重复存储；`data/users/<userId>/memories/memory.md` 和 `data/users/<userId>/AGENTS.md` 作为派生文件快照。 |
| **DEC-08** | 配置同步重试、启动对账、持续恢复与可观测性（原 `TBD-02`） | 保留同步失败重试、启动时全量对账、后台持续恢复和同步状态可观测的要求；具体重试次数及退避间隔属于实现参数，不在 PRD 中锁死，但必须确保同步失败不会被静默忽略，Bun 不会长期使用过期配置。 |
| **DEC-09** | `balanceEvents` 临时 `accountId` 失效重连机制（原 `TBD-03`） | 保留基于进程状态的临时 `accountId`；当 `GET /api/ai/media/balanceEvents` 返回账户失效的 `404` 时，前端重新调用 `POST /api/ai/media/balance` 获取新的 `accountId` 后重新连接事件流，并限制自动重试次数以避免无限重连；不为此引入持久化账户或确定性密钥机制。 |
| **DEC-10** | 工作区唯一形态为服务端托管（`data/workspaces`） | 项目目录只能由服务端在 `data/workspaces` 下创建，客户端不再提交本机路径；`/api/workspaces/*` 的 `directory` 参数必须落在 `data/workspaces` 内（出界返回 `403`），与 `apps/agentRuntime` 的 `resolveWorkspace` 沙箱边界一致。项目列表权威数据来自 `workspace_project` 与 `workspace_project_member` 关系表（不暴露未登记目录，参见 `DEC-11`），`workspace_project.directory` 存相对 `data/workspaces` 的路径（历史绝对路径行按绝对路径兼容，目录命名按 `DEC-17`）；删除项目会连同 `data/workspaces/<projectId>` 及其中的画布与素材一并删除（不跟随符号链接，目录已不存在时幂等清理记录）。`POST /api/workspaces/selectDirectory` 保留仅为兼容，前端不再使用其 `native: true` 分支。 |
| **DEC-11** | 多用户账号认证、个人独立算力空间与项目三级 RBAC 协作（`takeOnePrd.md` `v1.1.0`） | 1. **认证与会话**：采用「唯一用户名 + 密码」（免邮箱/短信验证码）+ `takeOneSession` HttpOnly Cookie（服务端存 SHA-256 摘要，默认 24h / 记住我 30d），仅 `auth/bootstrap`、`auth/register`、`auth/login` 公开，其余接口强制登录校验（兼容媒体流与 SSE）。<br/>2. **系统管理员与存量迁移**：首个注册用户自动成为 `admin` 并一次性认领全部 v1.0 存量无主项目与配置；`admin` 管控公开注册开关、用户启停/改密/强制级联删号（即时吊销会话并级联清理其作为 `owner` 的项目与个人空间）及 FFmpeg 下载/取消，**严禁 `admin` 越权穿透他人私有项目与个人 API Key**。<br/>3. **个人空间与算力隔离**：模型供应商、API Key、配置、记忆、个人素材库、自定义技能全面按 `userId` 隔离至 `data/users/<userId>/`，网关剥离伪造头后注入 `X-TakeOne-User-Id` 供 Bun `AsyncLocalStorage` 路由。<br/>4. **项目三级 RBAC 与会话隔离**：项目成员分 `owner` / `manager` / `editor` 三级（新增 5 个成员管理与转让接口，日常不再把未入库目录暴露给普通用户）；同项目多人并发复用 SHA-256 `revision` 乐观锁，Agent 会话按 `<workspace>/.agent/sessions/<userId>/` 独立隔离并消耗操作者个人模型算力。接口总数锁定为 **87 个**（Spring Boot 63 + Bun 协同/代理 24）。 |
| **DEC-12** | v1.1 会话、首次引导、项目归属和密码 | 无效 Cookie 登出清除 Cookie 后返回 `401`；引导完成按账号保留，删光模型后仍可进入工作台；`owned` 按现任 `ownerUserId` 判定，项目台显示「我拥有的」；新密码统一校验 8–72 个 Unicode 码点并存为 Argon2id，集成期 PBKDF2 仅做兼容验证和升级。 |
| **DEC-13** | 首页「导入项目」入口下线 | 项目唯一创建路径为服务端在 `data/workspaces` 下新建（`POST /api/workspaces/projects`），首页不再提供「选择服务器已有目录并打开为项目」的入口：前端删除「导入项目」按钮、`workspacePicker` 组件及 `openProject()` 的目录选择分支，不再调用 `GET /api/workspaces/list`。磁盘目录纳管如确有运维需要，由管理员在服务端侧处理，不作为面向终端用户的产品功能。 |
| **DEC-14** | 彻底清理桌面/移动端遗留接口与桥接 | 下线移除服务端目录浏览接口 `GET /api/workspaces/list` 与宿主机原生文件夹选择接口 `POST /api/workspaces/selectDirectory`（删除 `WorkspaceDirectoryPicker`），全量接口总数锁定为 **85 个**（Spring Boot 61 + Bun 协同/代理 24，其中公开 3 个、需登录 82 个）。前端同步移除桌面/移动端平台桥接（`platform.ts`、`clipboard.ts` 桌面分支、`saveFile.ts` 桌面/移动分支、`browserCapabilities.ts`）、文件树「复制绝对路径」、上游 `api.toonflow.net` 匿名遥测上报及孤立废弃模块；共享包与根目录移除 Android/OHOS 兼容、桌面/移动端 CI 流水线与旧单容器 `Dockerfile`。 |
| **DEC-15** | FFmpeg 系统运维与供应商在线调试权限 | FFmpeg 统一读取部署变量 `TAKEONE_FFMPEG_MODE`（默认 `auto`，另支持 `download`、`system`），个人设置中的遗留字段忽略。普通成员的状态响应只含 `ready`，管理员可读取安装详情和进度并下载、取消。移除全站通知接口，执行依赖缺失返回发起方。供应商 `/api/providers/debug/inspect` 与 `/api/providers/debug/run` 仅限系统管理员。接口共 84 个，其中 3 个公开。 |
| **DEC-16** | AgentScope Java 单后端收敛与异步媒体任务状态机（`takeOnePrd.md` `v1.2.0`） | 1. **单后端收敛**：原由 Bun `apps/agentRuntime` 承载的 24 个接口全部收敛进 `apps/server`（JDK 21 虚拟线程 + Spring Boot 3 + AgentScope Java 2.x），原 Bun 代码归档至 `legacy/bun-agent-runtime` 分支并下线；`DataSnapshotSyncService` 默认关闭（`toonflow.snapshot.enabled=false`），不再依赖共享卷双写。<br/>2. **会话与 Multi-Agent**：`/api/agent/*` 会话与长期记忆落 PostgreSQL（`V3`: `agent_session` / `agent_message` / `agent_memory`），支持跨轮工具调用历史回灌与短剧领域 4 大专职子 Agent 并行/流水线编排。<br/>3. **声明式媒体引擎与异步状态机**：以声明式 JSON 模板 + SSRF 防护取代 `node:vm` 任意脚本执行；新增 4 个异步媒体任务端点：`POST /api/ai/media/tasks`（支持 `Idempotency-Key` 幂等提交）、`GET /api/ai/media/tasks/{id}`、`GET /api/ai/media/tasks`、`POST /api/ai/media/tasks/{id}/cancel`（落库 `V4`: `media_generation_task`），并完整保留原 `POST /api/ai/media/generate` 前导 `\n` 保活 Chunked JSON 兼容。全量接口总数锁定为 **88 个**（全部由 `apps/server` 原生提供，公开 3 个、需登录 85 个）。 |
| **DEC-17** | 项目物理目录命名与存量迁移 | 项目物理目录统一采用 `data/workspaces/<projectId>`，`workspace_project.directory` 与接口 `path` 返回项目 ID 的十进制字符串，`directory` 仍返回规范化绝对路径。项目名称与物理目录解耦：`name` 仅作为显示名称，`trim` 后为 `1..56` 个 Unicode 字符且不得含控制字符，允许 Windows 文件名特殊字符与同名项目；项目 ID 唯一保证物理目录唯一。改名、成员加入和转让不移动目录。已有项目在服务启动时按数据库记录 `id` 迁移到 `<projectId>` 并同步更新 `workspace_project.directory`；数字目录冲突或互换时先使用 `data/workspaces/.project-migration-<projectId>` 暂存再完成迁移，目录已迁移但数据库未更新时按目标目录恢复。接口数量与字段不变。 |

### 4.2 剩余待确认实现细节（Remaining Implementation-Level TBD Items）

随着 `DEC-16` 落地，原 `TBD-IMP-01`（磁盘快照同步）与 `TBD-IMP-03`（Spring Boot ↔ Bun 内部转发）均已随单后端收敛而退役；保留以下实现级可调参数：

| 编号 | 关联模块 | 实现参数说明 | 基准约束边界 |
| :--- | :--- | :--- | :--- |
| **`TBD-IMP-02`** | 前端 `GET /api/ai/media/balanceEvents` 404 重连控制器 | 当前前端收到 `404` 后间隔 1500 毫秒重新查询余额并订阅，最多连续重试 3 次。收到有效快照后重置计数。 | 必须满足 `DEC-09`：存在明确的重试上限，严禁出现无限 `404 -> balance -> balanceEvents` 死循环。 |
| **`TBD-IMP-04`** | `/api/auth/login` 与 `/api/auth/register` 防爆破限流器 | 单 IP / 单用户名滑动窗口的最大允许失败次数（默认 10 次）、统计窗口时长（300s）与触发 `429` 后的冷却秒数（300s）。 | 通过 `application.yml` 可配置化，触发限流时统一返回 HTTP `429` 与 `{ retryAfterSeconds }`。 |
