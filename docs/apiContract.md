# TakeOne API 接口契约

> 当前接口使用 [ADR 0008](adr/0008-current-configuration-only.md) 定义的版本边界。
> **品牌基准**：产品品牌名为 **TakeOne**；文档标题、示例文案中的品牌一律为 `TakeOne`，`@toonflow/*` 等属历史代码标识符不随品牌更名，新增 Cookie 与会话字段统一采用新品牌命名（`takeOneSession`）。
> **配套资料**：[产品基准](takeOnePrd.md)、[技术概览](technicalDesign.md)、[ADR](adr/)。

> [!IMPORTANT]
> **契约维护边界**
> 本文维护 HTTP 方法、路径、鉴权、请求和响应结构、流式协议、错误码与契约变更记录。产品行为见[产品需求](takeOnePrd.md)，实现决策见[技术设计](technicalDesign.md)。
> 接口变更在对应 Spec 或工单中明确行为、调用方兼容性与测试，随实现更新受影响的契约。新的长期架构取舍使用 ADR。逐步采用可验证的接口定义与契约测试，完成覆盖后再精简相应手工 Schema。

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
| `403 Forbidden` | `403` | `{ code?: "EACCES" \| "EPERM" \| "REGISTRATION_CLOSED" \| "FORBIDDEN_ROLE" } \| null` | 1. 公开注册已关闭时调用 `/api/auth/register`（`REGISTRATION_CLOSED`）；<br>2. 非系统管理员调用 `/api/admin/*` 或 `/api/ffmpeg/download`、`/api/ffmpeg/cancel`（`FORBIDDEN_ROLE`）；<br>3. 非项目成员访问 `projectId` 指定的项目 或项目内角色权限不足（如 `editor` 修改项目名/管成员、`manager` 删除项目/修改其他 `manager`）；<br>4. 路径越界（逃逸工作区或受保护目录 `.toonflow`）、禁止删除工作区根目录 |
| `404 Not Found` | `404` | `{ code?: "ENOENT" \| "ENOTDIR" } \| null` | 目标工作区、文件、目录、技能、供应商、用户、项目成员、会话条目或当前用户名下的临时 `accountId` 不存在 |
| `409 Conflict` | `409` | `{ code?: string }` 或 `null` | 包括目标已存在、目录非空、配置修订冲突 `ESTALE`、工作区文件版本或身份冲突 `FILE_VERSION_CONFLICT` 和幂等键冲突。按具体接口区分处理 |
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
  1. **发送响应头前**：校验请求体、`projectId`、项目权限及 `mediaType`。失败时直接返回 HTTP `400` / `401` / `403` / `404` 和标准 JSON `ApiResponse`。
  2. **保活分帧阶段（已 Flush `200 OK` 响应头）**：前置校验通过后，服务端立即调用 `response.flushBuffer()` 发送 `HTTP 200 OK` 响应头，并启动 `20,000ms`（20 秒）定时器；在等待上游多模态模型生成与文件下载落盘期间，每隔 20 秒向响应体写入一个单独的换行符 `"\n"`（`0x0A`）。
  3. **结束标志**：当生成完成或捕获异常后，服务端清除保活定时器，向流中一次性写入 `JSON.stringify(payload)`（单段紧凑 JSON 文本，不含尾随事件帧），随后关闭 HTTP 响应流。整条响应流的字节流形态为：`"\n" * N + JSON.stringify(ApiResponse)`。
- **两阶段错误处理与文件回滚规则**：
  - 发送响应头后发生异常时，服务端应清理本次调用的部分产物，停止保活并在当前响应中写入错误信封。HTTP 状态仍为 `200`，错误信封的 `code` 采用第 1.2 节业务码，`data` 为 `null`。
  - **客户端解析要求**：标准 `await response.json()` 或 `JSON.parse()` 会自动忽略所有前导 `"\n"` 空白字符；客户端解析出 JSON 对象后，**必须检查 `body.code === 200`** 来判断生成是否成功，不能仅凭 HTTP 状态码 `200 OK` 视为成功。

---

### 1.4 文件身份与版本

`GET /api/workspaces/files/read?snapshot=true&projectId=…&path=…` 返回 `{fileId,text,encoding,revision,sha256}`。逻辑文件的 `revision` 为十进制字符串，`sha256` 为原始字节摘要。`fileId` 对应目录条目中的 `id`，可发现同名重建。项目文件与个人记忆、供应商模板分别使用各自的修订号。

- 读取快照、二进制和 Range，覆盖写、条件删除时可同时校验 `expectedFileId`、`expectedRevision`。使用刚读取的文件身份及版本，不以路径代替身份。支持的版本值为十进制版本号或小写 SHA-256 摘要。
- 身份或版本冲突按 `409 FILE_VERSION_CONFLICT` 处理。保留用户改动，重新读取并核对，禁止静默重试覆盖。`exclusive=true` 用于独占新建。
- 项目文件只接收项目 ID 与逻辑路径。不得暴露服务器绝对路径、存储对象键或使用个人身份绕过项目权限。

---

### 1.5 异步任务取消与连接中断传播机制（Abort Propagation）

1. **HTTP 连接断开级联取消**：
   - 客户端断开请求时，服务端须停止关联的流式推理、工具等待、同步媒体轮询或 FFmpeg 进程，释放会话锁与订阅。长连接按用户登记至 `UserStreamRegistry`，管理员禁用或删除账号时关闭该用户的活跃流。
   - 独立提交的媒体任务按 3.6.15–3.6.18 管理，关闭进度查询不会取消已提交的任务。自主创作任务由服务端独立执行，停止与追加见第 3.5.11 节。
2. **显式控制指令取消**：
   - **FFmpeg 下载取消**：调用 `POST /api/ffmpeg/cancel` 终止当前正在进行的二进制包下载。
   - **FFmpeg 任务取消**：调用 `POST /api/ffmpeg/execute` 且 `operation.method === "cancel"`，传入需要取消的 `requestId`，服务端终止对应 FFmpeg 进程并清理临时资源。
   - **Agent 提问取消**：调用 `POST /api/agent/answer` 且 `cancelled: true`，中断当前挂起的 `askUser` 等待。

---

### 1.6 助手普通模式生成确认

主助手和子助手都由生成工具发起确认。普通提问工具 `askUser` 的回答不能授权生成。

1. `POST /api/agent` 的 `canvas.id` 绑定本次发送时的画布相对路径。生成工具通过 `canvasCall` 的 `prepareGeneration` 写入各镜头节点和完整原文，网站保存后经 `POST /api/agent/canvasResult` 返回画布身份与版本。服务端按发起人的项目权限重新读取并核对。
2. `question` 帧的 `generation` 数组逐镜头包含 `nodeId`、`mediaType`、`providerId`、`modelId`、`modelLabel`、`parameters`、`count` 与 `prompt`。卡片由服务端生成。图片按请求张数计，视频和音频每段计一次。次数仅表示规模。
3. `POST /api/agent/answer` 按当前账号、项目和 `callId` 消费待确认问题。只有选择本次问题的确认选项（涉及关键帧时为「确认使用关键帧并生成」）才允许继续。拒绝、取消、跳过或重复提交不会发起新调用。再次保存并核对版本、原文、模型和参数，变化时须重新确认。
4. 同意后服务端发起 `checkGeneration({fileId,revision,jobs:[{nodeId,key}]})`。客户端先保存并核对原版本，将本批各镜头的 `generation:{owner,key}` 一次写入画布后返回文件身份和新版本。服务端核对除标记外的全部内容未变，逐项入队并在同一事务绑定画布文件和节点。中断后重新打开画布只查状态，未入队的镜头须主动重试。拒绝或取消后已写入的草稿仍可编辑。


---

### 1.7 画布实时双向受控桥协议（`canvasCall` Loop）

普通对话把画布操作绑定到发送时的编辑器。通过 `getCanvas`、`findCanvasNodes`、`getCanvasNodes`、`getCanvasEdges` 和 `getNodeTools` 查询。用 `addNode` 建立文本节点，`nodeTools` 调用 `node:setText`。整理操作包括 `moveNodes`、`renameNodes`、`selectNodes`、`fitCanvas` 和 `arrangeCanvas`。移动、改名、布局共用编辑器的冲突检查与撤销历史。读取、写入剧本、准备生成、组装主体和合成按以下回路同步。自主任务按服务端保存的画布身份和版本执行。

1. 服务端 `AgentExecutionService` 在 `POST /api/agent` 的 NDJSON 流中下发扁平事件 `{"type":"canvasCall","callId":"...","name":"...","args":{...}}`，并通过 `CanvasCallBridge` 在内存中挂起 `callId` 对应的 `CompletableFuture`（超时时间：**`300,000ms` / 5 分钟**）。
2. 前端按 `name` 处理当前操作。需要写入时先保存并检查冲突。`prepareGeneration` 和 `checkGeneration` 负责准备、复核与关联任务，只有服务端能提交助手生成。`prepareSubject` 与 `prepareComposition` 返回文件身份和版本，服务端复核后执行。
3. 前端调用 `POST /api/agent/canvasResult` 提交 `{ projectId, callId, result }`（若失败则提交 `error`），唤醒 `CanvasCallBridge` 继续后续推理。

---

### 1.8 用户会话认证、Cookie 协议与项目三级 RBAC 守卫规范（`DEC-11`）

1. **全局登录门槛与公开端点白名单**：
   - 仅以下 **3 个接口**允许未登录公开调用：
     - `GET /api/auth/bootstrap`
     - `POST /api/auth/register`
     - `POST /api/auth/login`
   - 其余受保护接口（涵盖 REST JSON、二进制文件/Range 媒体流、SSE 流、NDJSON 流与 Chunked JSON 流）一律强制校验 `takeOneSession` Cookie：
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
   - 个人设置、凭据、记忆、个人技能、对话与私人素材从服务端鉴权上下文取得所属账号。项目技能与公开工作流分别按项目和实例权限访问。客户端不能指定其他用户替代当前账号。
   - **项目三级 RBAC**：项目请求通过正整数 `projectId` 定位项目，成员角色为 owner、manager 或 editor。
     服务端按 `workspace_project` 与 `workspace_project_member` 复核当前成员和最低角色要求。不可见的资源可按接口返回 `403` 或 `404`。

---

## 2. Java 单后端接口边界及调用约定

### 2.1 接口分组

Web 经 `/api/*` 调用 Java 服务。账号、个人设置、项目、技能、媒体和资产库接口由同一应用执行身份校验。脚本文件不能作为模型供应商导入。ComfyUI 预设和声明式 HTTP 模板按当前用户的权限生效。

### 2.2 调用上下文与数据归属

1. 服务端从已验证的会话取得用户身份，客户端提交的用户标识或内部请求头不能替代鉴权。项目操作按第 1.8 节校验成员和角色。
2. 文件读取接口的 `snapshot=true` 表示返回文本快照和版本摘要。存储与数据归属见[技术设计](technicalDesign.md)。
3. 运行时使用当前用户配置的供应商。第三方余额订阅按 3.6.5 和 3.6.6 处理，账户标识在进程重启后失效。

---

## 3. 接口契约明细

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
  | `settings.personalization.assetSearch` | `object` | 否 | 四类搜索偏好，字段含义见 3.5.11 |
  > 仅接受当前设置字段。保存按账号整份写入。前端串行重读最新配置再合并，保留模型、快捷键、文档扩展和其他有效设置。`ui.theme`、`ui.reduceMotion` 与 `general.canvasEdgeColorMode` 分别控制主题、减少动态效果与直接连线高亮，后者为 `none` 时关闭。移除颜色编辑入口不清空已存值。模型对外仅返回当前支持的配置，拒绝新增生成价格字段。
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
  | `document` | `"memory" \| "agents"` | 是 | 当前用户的记忆或行为准则文档，按账号读取 |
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

### 3.2 工作区、项目与多用户成员管理

> **鉴权与项目三级 RBAC 守卫规则（`DEC-10` + `DEC-11` + `DEC-14`）**：
> 1. 本组接口均须登录鉴权（未登录返回 `401`）。原 `3.2.2 GET /api/workspaces/list` 与 `3.2.3 POST /api/workspaces/selectDirectory` 已按 `DEC-14` 下线移除。
> 2. 所有项目文件操作以 `projectId` 授权，路径限定于该项目的逻辑工作区。

#### 3.2.1 `GET /api/workspaces/check`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：校验当前用户的成员身份并更新最近打开时间。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "projectId": 1,
      "role": "owner"
    },
    "message": "成功"
  }
  ```
- **错误处理**：参数错误返回 400，未登录返回 401，无项目权限返回 403。


#### 3.2.4 `GET /api/workspaces/files/list`
- **服务归属**：Spring Boot 3 (`apps/server`)
- 列出工作区内项目相对路径下的文件与目录。默认一层，`recursive=true` 递归列出。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `path` | `string` | 否 | 工作区内相对路径，最大长度 `4096`，默认 `""` |
- **响应结构（`200 OK`）**：
  ```ts
  interface WorkspaceFilesListData {
    projectId: number;
    /** 当列出工作区根目录且目录内没有任何可见项（且非仅含 .toonflow）时标识是否为空 */
    empty: boolean;
    entries: Array<{
      id: string;
      name: string;
      path: string;
      type: "file" | "directory";
      kind: string;
      mimeType: string;
      sizeBytes: number;
      revision: string | null;
      updatedAt: string;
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `path` | `string` | 是 | 工作区内相对文件路径，最大长度 `4096` |
  | `snapshot` | `"true"` | 否 | 传 `"true"` 时启用文本快照与 `revision` 计算模式 |
  | `maxBytes` | `number` | 否 | 仅 `snapshot="true"` 时生效，正整数 `1..20971520`（最大 20MB），默认 `20971520` |
  | `expectedFileId` | `string` | 否 | 目录条目或已打开文件的身份 |
  | `expectedRevision` | `string` | 否 | 同时保护快照和媒体分段读取，见 1.4 |
- **响应结构**：
  - **模式 A（`snapshot="true"`，`200 OK` JSON）**：
    ```ts
    interface FileSnapshotData {
      text: string;
      encoding: "utf-8" | "utf-8-bom" | "utf-16le" | "utf-16be";
      fileId: string;
      revision: string;
      sha256: string;
    }
    ```
  - **模式 B（未传 `snapshot`，`200 OK` 或 `206 Partial Content` 二进制流）**：
    - 根据文件后缀设置 `Content-Type`，支持 `Range: bytes=0-N` 请求头（供前端 `readText(path, maxBytes)` 探测 JSON 头部标记或音视频拖拽播放）。
- **错误处理**：`400` 参数错误或路径是目录；`403` 路径越界；`404` 文件不存在；`413` 文件体积超过 `maxBytes`；`415` 文件包含二进制字节或非受支持的文本编码。

#### 3.2.6 `PUT /api/workspaces/files/write`
- **服务归属**：Spring Boot 3 (`apps/server`)
- 写入项目文件，支持二进制流、独占新建、编码保持和并发校验。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `path` | `string` | 是 | 工作区内相对文件路径，最大长度 `4096` |
  | `exclusive` | `"true" \| "false"` | 否 | `"true"` 时仅允许新建（文件已存在返回 `409 EEXIST`） |
  | `expectedFileId` | `string` | 否 | 覆盖时核对文件身份 |
  | `expectedRevision` | `string` | 否 | 见 1.4，与 `exclusive="true"` 互斥 |
  | `encoding` | `"utf-8" \| "utf-8-bom" \| "utf-16le" \| "utf-16be"` | 否 | 文本编码；传入时要求请求体为合法 UTF-8 字节并由服务端转换为目标编码落盘 |
- **请求体**：`application/octet-stream`（原始二进制字节流，上限 `100MB`）。
- 成功时 `data` 包含 `{id,path,name,kind,mimeType,sizeBytes,revision,sha256}`，下一次保存使用返回的新版本。
- **错误处理**：`400` 参数冲突（如同时传 `exclusive="true"` 与 `expectedRevision`）或非合法 UTF-8；`403` 越界；`404` 父目录不存在；`409` `EEXIST` 或 `FILE_VERSION_CONFLICT`；`413` 超过 100MB。

首次写剧本用 `POST /api/workspaces/files/script`，提交 `{projectId,path,fileId,revision,nodeId,text}`。服务端在同一事务中检查画布身份和版本、独占创建正文并挂接文本节点。返回 `{fileId,revision,canvasRevision}`，前两项属于正文。既有正文按文件身份和版本修改。

从作品恢复草稿时，显式项目文件参考按原顺序存入生成节点的 `data.fileInputs: {sourceId,role}[]`。每项绑定一份独立副本及对应入线，保留参考图、参考视频、参考音频、首帧或尾帧用途，不改变提示词。断开入线同时解除该项。

#### 3.2.7 `POST /api/workspaces/files/mkdir`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在工作区内创建单层目录（父目录必须已存在，不自动递归创建）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `path` | `string` | 是 | 新目录相对路径，最大长度 `4096` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 路径为空；`403` 越界；`404` 父目录不存在；`409` `EEXIST` 同名文件或目录已存在。

#### 3.2.8 `POST /api/workspaces/files/rename`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：在工作区内重命名或移动文件/目录（非覆盖模式，目标已存在时报错；禁止将目录移动到自身或其子目录下）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `path` | `string` | 是 | 待删除相对路径，最大长度 `4096`（不能为空或指向根目录） |
  | `recursive` | `boolean` | 否 | 默认 `false`；传 `true` 时递归删除目录内容 |
  | `expectedFileId` | `string` | 否 | 条件删除时核对文件身份，防止误删同名重建的文件 |
  | `expectedRevision` | `string` | 否 | 当前文件的十进制版本号或小写 SHA-256 摘要。身份及版本校验见 1.4 |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`400` 参数错误或 `expectedRevision` 格式非法；`403` 试图删除工作区根目录或越界；`404` 目标不存在；`409` `ENOTEMPTY` 目录非空且未传 `recursive: true`；传入 `expectedRevision` 但版本/身份不符时 `409 FILE_VERSION_CONFLICT`（响应含当前 `currentRevision`/`currentSha256`/`currentFileId`/`exists`）。

#### 3.2.11 `POST /api/workspaces/files/importImage`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：将外部 `http(s)://` 图片链接或 `data:image/*` URI 下载/解码后，校验文件头魔数（支持 PNG/JPEG/WEBP/GIF/BMP/ICO/AVIF），重命名（`image-<timestamp>-<random>.<ext>`）并原子保存到工作区 `assets/chatImages/` 目录下。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `url` | `string` | 是 | `http://`、`https://` 或 `data:image/...` 字符串，长度 `1..16384` |
- **响应结构（`200 OK`）**：
  ```json
  {
    "code": 200,
    "data": {
      "fileId": "3484f0a1-2ee1-4cab-b195-6483c0896065",
      "path": "assets/chatImages/image-1730000000000-a1b2c3d4.png",
      "mimeType": "image/png",
      "sizeBytes": 2080,
      "revision": "1"
    },
    "message": "成功"
  }
  ```
- **错误处理**：`400` URL 格式不支持或下载失败；`413` 图片超过 `20MB`；`415` 文件头魔数不是受支持的图片格式。

#### 3.2.12 `GET /api/workspaces/projects`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：列出当前登录用户具备成员身份（`owner` / `manager` / `editor`）的服务端项目列表（关联 `workspace_project` 与 `workspace_project_member`）。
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
- **用途**：创建项目和所有者成员记录，返回项目 ID。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `name` | `string` | 是 | `trim` 后 `1..56` 个 Unicode 字符；禁止控制字符；仅作为显示名称，允许 `/ \ : * ? " < > \|` 等文件名特殊字符 |
- **响应结构（`200 OK`）**：`data` 为单个 `WorkspaceProjectData`（其中 `role: "owner"`, `memberCount: 1`）。
- **行为约定**：数据库分配项目 ID，创建者成为项目所有者。
- **错误处理**：`400` 名称为空、超长或含控制字符；`401` 未登录；`403` 路径越界；`500` 目录创建或入库失败。

#### 3.2.14 `PATCH /api/workspaces/projects/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：修改项目显示名（项目 ID 保持不变）。**权限要求：当前用户必须为该项目的 `owner` 或 `manager`**。
- **Path 参数**：`id`（`number`，`workspace_project.id`）。
- **请求体（`application/json`）**：`{ "name": string }`，校验规则同 3.2.13。
- **响应结构（`200 OK`）**：`data` 为更新后的单个 `WorkspaceProjectData`。
- **错误处理**：`400` 名称非法；`401` 未登录；`403` 非项目成员或角色为 `editor`（`data: { "code": "FORBIDDEN_ROLE" }`）；`404` 项目不存在（`data: { "code": "ENOENT" }`）。

#### 3.2.15 `DELETE /api/workspaces/projects/{id}`
- **服务归属**：Spring Boot 3 (`apps/server`)
- **用途**：项目所有者确认后永久删除项目，由服务端清理关联的逻辑工作区文件、项目素材及元数据。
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
  - 成员被移除或退出后失去该项目访问权限，其他成员的共享成果不受影响。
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

### 3.3 技能管理

技能按当前用户与项目权限加载。素材操作见第 3.9 节。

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
  | `projectId` | `number` | 是 | 正整数项目 ID |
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

### 3.5 主助手会话、普通对话与自主创作

> **鉴权、会话隔离与个人算力规则（`DEC-11`）**：
> 1. 本组接口要求登录，并校验 `projectId` 对应项目的成员身份。
> 2. 会话及消息分别存入 `agent_session` 和 `agent_message`，按当前用户与项目隔离。`sessionFile` 使用 `<sessionId>.jsonl` 作为会话标识，不接受磁盘路径。
> 3. 同项目不同成员可独立运行智能体。提问与画布调用须校验用户、项目和挂起的 `callId`。模型、个人记忆和技能使用发起人的配置，写入项目的剧本、画布和素材由项目成员共享。

#### 3.5.1 `POST /api/agent`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：发起主 Agent 流式对话推理（支持多模态图片附件、`@` 引用画布/节点/资产、重发历史消息、通过 `getNodeTools` 发现绑定画布的 `node:setText` 参数，以及流式输出思考过程、工具调用、子 Agent 状态与 `askUser` 提问）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `prompt` | `string` | 是 | 用户输入文本（当存在非空 `attachments`、非空 `mentions` 或 `resendFrom` 时允许为空字符串 `""`，否则 `trim` 后非空） |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `attachments` | `Array<{ name: string, path: string, mimeType: string, fileId: string, revision: string }>` | 否 | 最多 `20` 个项目文件附件（每项 `path` 为工作区相对路径，图片体积 <= 20MB） |
  | `mentions` | `AgentMention[]` | 否 | 最多 `20` 个 `@` 引用对象（联合类型：`canvas` \| `node` \| `output` \| `asset`） |
  | `searchGrant` | `object` | 否 | 本次任务临时扩展的搜索来源，见 3.5.11 |
  | `providerId` | `string` | 是 | 语言模型供应商 ID |
  | `modelId` | `string` | 是 | 语言模型 ID |
  | `thinkingLevel` | `"off" \| "low" \| "medium" \| "high"` | 否 | 深度思考等级 |
  | `sessionFile` | `string` | 否 | 会话标识，正则 `/^[\w-]+\.jsonl$/`；省略时自动创建新会话 |
  | `resendFrom` | `string` | 否 | 历史消息条目 ID，长度 `1..128`；传入时将该条目及其后续记录标记删除并重新推理 |
  | `canvas` | `{ id: string, tools?: CanvasNodeTool[] }` | 否 | 发送时画布相对路径。当前 Web 仅传 id，动态节点工具名称只支持 `node:setText` |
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
- **响应结构（`200 OK`）**：`data` 为新建会话的 `AgentSessionDetail`（结构同 3.5.4 节）。

#### 3.5.3 `GET /api/agent/list`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：列出当前用户在指定项目中的主会话摘要，按更新时间降序排列。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `sessionFile` | `string` | 是 | 会话标识，正则 `/^[\w-]+\.jsonl$/` |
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `sessionFile` | `string` | 是 | 会话标识，正则 `/^[\w-]+\.jsonl$/` |
  | `name` | `string` | 是 | 新会话名称，`trim` 后长度 `1..80` |
- **响应结构（`200 OK`）**：`data: { name: string }`。
- **错误处理**：`404` 会话不存在；`409` 会话正在运行中。

#### 3.5.6 `DELETE /api/agent/message`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：逻辑删除指定的历史消息或某条用户消息对应的助手回复。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `sessionFile` | `string` | 是 | 会话标识，正则 `/^[\w-]+\.jsonl$/` |
  | `entryIds` | `string[]` | 条件必填 | 待删除条目 ID 数组，长度 `1..1000`（与 `replyTo` 二选一） |
  | `replyTo` | `string` | 条件必填 | 删除该用户消息 ID 之后的紧邻助手回复轮次，长度 `1..128` |
- **响应结构（`200 OK`）**：`data` 为更新后的 `AgentSessionDetail`。
- **错误处理**：`400` 未找到可删除的消息；`404` 会话不存在；`409` 当前会话正在运行中，禁止删除消息。

#### 3.5.7 `POST /api/agent/answer`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：提交生成确认或普通提问的回答，唤醒等待中的工具。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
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
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `callId` | `string (uuid)` | 是 | 对应 `canvasCall` 事件的 `callId` |
  | `result` | `JSONValue` | 条件必填 | 成功时的返回数据（与 `error` 二选一） |
  | `error` | `string` | 条件必填 | 失败时的错误描述，`trim` 后长度 `1..8000` |
- **响应结构（`200 OK`）**：`data: null`。
- **错误处理**：`404` 未找到等待中的画布调用。

#### 3.5.9 `GET /api/agent/mentionSource`
- **服务归属**：Spring Boot 3（`apps/server`）
- 用于检索画布、节点和输出。工作台手动 `@` 仅从当前画布选取。新上传的对话媒体附件和历史消息中的 `kind=asset` 由服务端重新鉴权，不作为手动提及菜单来源。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `operation` | `"canvases" \| "nodes" \| "outputs" \| "selectCanvas"` | 是 | 查询操作类型 |
  | `projectId` | `number` | 是 | 正整数项目 ID |
  | `canvasId` | `string` | 条件必填 | 当 `operation` 为 `nodes` \| `outputs` \| `selectCanvas` 时必填，长度 `1..1024` |
  | `nodeId` | `string` | 条件必填 | 当 `operation` 为 `outputs` \| `selectCanvas`（定位节点时）必填，长度 `1..256` |
  | `outputId` | `string` | 否 | 当 `operation === "selectCanvas"` 且定位具体输出项时传入，长度 `1..256` |
  | `query` | `string` | 否 | 搜索关键字，最大长度 `200` |
  | `cursor` | `string` | 否 | 分页游标，最大长度 `64` |
  | `limit` | `number` | 否 | 每页条数，整数 `1..50`，默认 `20` |
- **响应结构（`200 OK`）**：
  - 列表操作（`canvases` / `nodes` / `outputs`）：返回 `{ items: MentionCandidateItem[], nextCursor: string | null }`；
  - 选中操作（`selectCanvas`）：返回解析后的 `AgentMention` 对象。
- 参数不符合当前操作要求返回 `400`。目标不可用时不得改用同名素材。

#### 3.5.10 `GET /api/agent/skills`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：获取当前工作区会话可用的技能。同名时依次采用项目技能、账号已安装技能和只读内置技能。账号的启用设置同时作用于个人和内置技能，项目技能由当前工作区提供。
- **Query 参数**：
  | 参数名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `projectId` | `number` | 是 | 正整数项目 ID |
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

#### 3.5.11 选材范围与自主创作

普通对话、自主模式和子助手按 `settings.personalization.assetSearch` 限定搜索，再与当前用户的真实读权限取交集。

| 字段 | 可选值 | 默认 |
| --- | --- | --- |
| `canvas` 当前画布 | `ask`、`allow` | `allow` |
| `history` 生成历史 | `ask`、`project`、`all` | `project` |
| `uploads` 我上传的 | `ask`、`project`、`all` | `ask` |
| `saved` 我保存的 | `ask`、`allow` | `ask` |

`ask` 表示仅在明确要求时，`allow` 允许主动检索，`project` 限本项目，`all` 限本人仍有权访问的项目。`searchGrant` 只带本次明确扩大的来源，不修改账号偏好。搜索授权不能代替放入、分享或删除确认。

- `POST /api/agent/tasks` 传 `{projectId,path,fileId,revision,providerId,modelId,prompt,idempotencyKey,limits,thinkingLevel?,sessionFile?,searchGrant?}`。`path` 为画布 JSON 相对路径。幂等键用小写 UUID。`limits` 同时包含 `image`、`video` 和 `audio`，每项为非负整数或 `"unlimited"`。返回任务 UUID。同键同一请求返回原任务，不能重复授权。
- `GET /api/agent/tasks?projectId=…` 查询本人项目内的任务，含 `path`、`status`、`summary`、`limits`、`steps` 和 `actions`。生成步骤与画布操作分开。`awaitingQuota` 区分等待次数与其他暂停原因。关页后服务端继续，重开只查进度。
- `POST /api/agent/tasks/{id}/extend` 传 `{projectId,mediaType,amount,idempotencyKey}`。每次追加一种媒体的正整数次数。相同操作用同一 UUID 重放，只为等待该类次数的步骤预留新增次数，沿用原节点和请求键。恢复成功后读取执行记录继续组装与下游镜头，重复规划的同一有效请求复用原结果。主助手与子助手并发共享同一授权。新提交按请求产物数计次，已提交后失败再发起计新次数，校验失败、预览和查询不计。
- `POST /api/agent/tasks/{id}/stop?projectId=…` 阻止后续调用，已提交项展示真实终态。停止和追加成功均返回任务 UUID。所有操作按当前会话、任务身份和项目权限校验。

### 3.6 多模态生成、声明式媒体供应商与异步任务

> **鉴权与独立算力隔离规则（`DEC-11`）**：
> 1. 本组接口均需登录。供应商调试仅限系统管理员，仍按当前账号隔离配置。带有项目目录的操作校验成员权限。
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
  | `projectId` | `number` | 条件必填 | 正整数项目 ID |
  | `references` | `ReferenceInput[]` | 否 | 最多 `32` 项，支持 `dataType: "STRING" \| "IMAGE" \| "VIDEO" \| "FILE"` |
- **响应协议（SSE `text/event-stream; charset=utf-8`）**：
  - 保活帧（每 20s）：`": keepalive\n\n"`
  - 文本增量帧：`data: {"type":"text","delta":"..."}\n\n`
  - 思考增量帧：`data: {"type":"reasoning","delta":"..."}\n\n`
  - 完成帧：`data: {"type":"done","message":{...}}\n\n`
  - 错误帧：`data: {"type":"error","message":"..."}\n\n`

#### 3.6.2 `GET /api/ai/media/models`
- 画布与助手以此目录为准。HTTP 模型的 `mode` 只返回声明与端点实际适配的交集。只有包含 `"text"` 的模型支持纯文字输入。混合参考数组是一整组模式，各项数量上限不能跨组拼接。`batch` 表示图片端点有 `{{n}}` 数量绑定。缺少所需密钥或没有可用模式的模型不会进入目录。
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：获取所有已启用媒体供应商下的可用媒体模型列表及其扁平参数约束字段（供画布图片/视频/音频生成节点渲染动态表单）。
- **请求参数**：无。
- **响应结构（`200 OK`）**：`data: MediaModelItem[]`（每项包含 `providerId`、`providerLabel`、`modelId`、`label`、`type: "image" | "video" | "audio"`，以及按类型可选的扁平约束字段：`mode`、`durationResolutionMap`、`audio`（视频模型），`imageSizes`、`imageRatios`（图片模型），`voices`（音频模型）；另含 `negativePromptEnabled`、`audioControls`、`numericControls` 等实际参数能力，节点表单直接消费扁平字段，不返回嵌套 `rules` 键）。

#### 3.6.3 `POST /api/ai/media/generate`
- **服务归属**：Spring Boot 3（`apps/server`）
- **用途**：执行图片、视频或音频多模态生成，自动将生成的远程或 Base64 媒体资产下载并原子落盘至工作区指定目录（默认 `"assets/generated"`）。
- **请求体（`application/json`，按 `mediaType` 区分）**：
  - **公共字段（所有 `mediaType` 均包含）**：
    | 字段名 | 类型 | 必填 | 校验规则与说明 |
    | :--- | :--- | :--- | :--- |
    | `projectId` | `number` | 是 | 正整数项目 ID |
    | `mediaType` | `"image" \| "video" \| "audio"` | 是 | 媒体类型判别字段 |
    | `providerId` | `string` | 是 | 媒体供应商 ID，`trim` 后长度 `1..200` |
    | `modelId` | `string` | 是 | 媒体模型 ID，`trim` 后长度 `1..200` |
    | `prompt` | `string` | 是 | 正向提示词，`trim` 后长度 `1..100000` |
    | `outputDirectory` | `string` | 否 | 工作区内相对输出目录，默认 `"assets/generated"` |
    | `images` | `Record<string, string[]>` | 否 | 参考图槽位映射（最多 32 个槽位，每槽位最多 32 张工作区相对路径图片） |
    | `ratio` | `string` | 否 | 画面比例，`trim` 后长度 `1..64` |
  - **`mediaType === "image"` 专属可选字段**：
    - `size?: string (1..64)`、`n?: int (1..100)`、`seed?: int`、`guidanceScale?: number (0..100)`、`steps?: int`、`style?: string (1..200)`、`strength?: number (0..1)`、`enhancePrompt?: boolean`、`transparent?: boolean`、`optimizePromptMode?: string (1..64)`、`watermark?: boolean`、`negativePrompt?: string (max 100000)`。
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

#### 3.6.4 生成授权

普通模式的生成确认见第 1.6 节。生成前不提供报价接口。供应商模板和模型定义不接受生成价格或金额预算，余额查询仍独立可用。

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
    capabilities: Record<string, { modes: (string | string[])[]; reason: string; batch: boolean }>;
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
- 允许从已保存或模板声明的模型中选择并修改显示名称。服务端拒绝客户端扩展能力。设置页按模型 ID 读取 `capabilities`，将未适配原因和可用模式分开展示。提交任务及实际请求前重新检查模型、启用状态、模式和参考数量。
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

> 调试器使用声明式 JSON 模板，运行时校验已安装的供应商及模型。

#### 3.6.13 `POST /api/providers/debug/inspect`

仅系统管理员可用。请求体 `source` 为声明式 JSON 模板字符串。成功返回 `id`、`fileName`、`label`、`baseUrl`、`revision`、`models` 和 `engine`。校验不会安装或执行供应商。

#### 3.6.14 `POST /api/providers/debug/run`

仅系统管理员可用。提交已安装的 `providerId`、`revision`、`modelId`、`mediaType`、`prompt` 与生成参数。使用当前账号已保存的凭据，拒绝直接提交模板和凭据。云供应商调试的参考素材只接受本次上传的 Base64 内容，总计不超过 10 MiB，不能凭本地文件路径读取项目。

响应为 NDJSON，逐行发送 `progress`、`externalTask`、`trace`、`result` 或 `error`，以 `done` 收尾。`result.files` 记录调试产物名称，临时文件在运行结束后清理。

#### 画布模型输入预览

`POST /api/ai/media/preview` 提交 `{projectId,mediaType,providerId,modelId,canvasInput:{path,revision,nodeId}}` 及当前模型支持的参数。服务端读取已保存节点的完整 `data.prompt` 和 `data.mentions: [{sourceId,start,end}]`。区间按 UTF-16 左闭右开计数，包含 `@`。绑定使用节点 ID，粘贴的文本和模型输入编号不建立引用。

- 返回 `{fields,text,images,videos,audios,frames,problem}`。媒体项含 `sourceId,name,role,file`。同一副本按首次出现的顺序传一组参考，重复提及的原文保留。每个图片主体发送主图和全部辅助图。生图不使用音色。视频需要启用音轨、明确 `speakers` 中的角色且模型支持专属音色。
- 视频主体优先使用原片。仅支持图片参考的生图模型可返回临时关键帧 `{sourceId,name,sha256,jpeg}`，手动提交用 `confirmedFrames:[{sourceId,sha256}]` 明确确认。预览不入队、不计次。
- 纯文字的图片、视频和音频也需预览。异步提交携带同一画布目标和当前保存版本的 `canvasInput`、预览解析字段和所用模型或工作流版本 `revision`。反向提示词 `negativePrompt`、语速 `speed`、音量 `volume`、音调 `pitch`、种子 `seed`、采样步数 `steps` 按模型实际绑定校验。服务端重新核对权限、画布版本、模型能力、参数、参考与工作流版本。非空 `problem` 或失效引用须先处理。不能通过删减参考或替换模型绕过校验。历史原文取提交时的节点原文，禁止用解析后的输入、私人聊天内容或完成时的新正文替代。

#### 3.6.15 `POST /api/ai/media/tasks`

- **权限与入参**：已登录且为目标项目成员。JSON 请求体沿用 3.6.3 的生成参数。可选 `Idempotency-Key` 请求头或请求体 `idempotencyKey`，正文字符串优先。去除两端空白后非空键最长 128 个字符。
- **响应**：`ApiResponse<MediaGenerationTask>`。返回任务记录，无需等待生成结束。同一用户以相同幂等键重放原请求时返回原任务，不重复生成。更换项目、类型、来源或正文后沿用旧键将返回 `409`。在失败终态后主动重试须使用新键。
- 图片模型的 `batch` 为 `true` 时可传整数 `n`（1–100），其余模型一次只支持一份。分辨率 `size`、比例 `ratio` 须符合模型声明的可选值。
- 本人任务按 `id`、`projectId`、`mediaType`、`providerId`、`modelId`、`idempotencyKey` 识别。进度与结果使用 `status`、`progress`、`resultFiles` 和 `errorMessage`。跨成员展示作品须读取第 3.9.2 节的历史详情，不能向成员转发内部请求、工作流定义或任务快照。
- **状态**：`pending`、`running`、`completed`、`failed`、`cancelled`。进度为 0–100 的整数。生成成功后 `resultFiles` 包含项目内相对路径。
- **错误处理**：参数无效返回 `400`，未登录返回 `401`，无项目权限返回 `403`。异步执行失败后通过任务状态和错误信息反馈。

##### 按幂等键恢复画布任务

`GET /api/ai/media/tasks/by-key?projectId=…&idempotencyKey=…` 只查询当前成员本人在指定项目发起的画布或助手生成任务。未找到匹配记录时返回 `404`。成功时返回任务 ID、类型、状态与进度、结果路径及素材引用、排队与取消状态、工作流版本及错误信息。查询不会新建或重新提交任务，不返回请求载荷和工作流定义。

`GET /api/ai/media/tasks/shared-result?projectId=…&path=…&fileId=…&nodeId=…` 只同步本项目共享节点的结果。服务端从当前文件取发起人及幂等键，核对任务提交时保存的项目、画布文件、节点和媒体类型。文件身份不一致返回 409，缺失绑定返回 404。成功时只返回 `mediaType` 和 `status`（运行中统一为 `running`），已完成时另含 `resultFiles` 和 `resultAssets`。不含私人配置、任务 ID、取消操作、排队及错误信息。

#### 3.6.16 `GET /api/ai/media/tasks/{id}`

- **权限与入参**：已登录，路径参数 `id` 为任务标识。只查询本人提交的任务。
- **响应**：`ApiResponse<MediaGenerationTask>`，字段同 3.6.15。不存在或不属于当前用户均返回 `404`。

#### 3.6.17 `GET /api/ai/media/tasks`

- 登录后可按 `projectId`、`instanceId` 和 `status` 过滤，`active` 查询活跃任务。`limit` 默认 20，范围 1–100。提供项目 ID 时校验成员资格。
- 返回 `ApiResponse<MediaGenerationTask[]>`，只列出本人符合条件的任务。

#### 3.6.18 `POST /api/ai/media/tasks/{id}/cancel`

- **权限与入参**：仅任务发起人可取消。路径参数 `id` 为任务标识。
- **响应**：`ApiResponse<MediaGenerationTask>`。取消等待中或运行中的任务，已结束的任务原样返回。不存在或不属于当前用户均返回 `404`。

---

#### ComfyUI 实例与工作流

声明式供应商 JSON 的 `models[]` 使用 `id` 标识模型，生成请求使用 `modelId` 引用该值。声明式供应商只支持 HTTP，省略 `protocol` 时默认为 `http`。传入 `protocol: "comfyui"` 或内嵌 `comfyui` 字段会返回 `400`。请通过以下接口管理实例和工作流。

- `GET /api/comfyui/instances` 仅返回有权访问的实例。`GET /api/comfyui/presets` 获取预设目录。
- 向 `/api/comfyui/instances/{instanceId}/presets/{presetId}/install` 或 `/api/comfyui/instances/{instanceId}/preset-families/{familyId}/install` 发送 POST 请求，安装单个预设或整个系列。
- `GET /api/comfyui/instances/{instanceId}/workflows` 列出工作流。使用 `POST /api/comfyui/workflows/{workflowId}/validate` 校验，使用 `POST /api/comfyui/workflows/{workflowId}/publish` 发布。两者均可在请求体中传入保存草稿返回的 `revision`。版本不符或校验期间有其他人更新了草稿时返回 `409 ESTALE`，保留已保存的修改。保存草稿时清空上次验证结果，已发布版本和在途任务保持不变。
- `GET /api/comfyui/instances/{instanceId}/tasks` 查询实例任务，`POST /api/comfyui/tasks/{taskId}/cancel` 取消本人任务。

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
- **首个管理员**：在排他锁下检测用户表为空时，首个注册账号获得系统管理员角色。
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
  3. 移除该用户在他人项目中的成员关系，不影响这些项目本身。
  4. 级联删除其仍拥有的项目，清理关联工作区文件和项目素材。
  5. 清理个人配置、供应商、技能、素材与暂存记录，按存储清理任务追踪对象删除结果。
- **Path 参数**：`id`（`number`，待删除用户 ID）。
- **请求体（`application/json`）**：
  | 字段名 | 类型 | 必填 | 校验规则与说明 |
  | :--- | :--- | :--- | :--- |
  | `confirmUsername` | `string` | 是 | 必须与被删用户的 `username` 完全一致（二次确认防呆校验） |
- **响应结构（`200 OK`）**：`data: null`，`message: "用户及其关联数据已永久删除"`。
- **错误处理**：`400` 试图删除自身、试图删除唯一活跃管理员或 `confirmUsername` 不匹配；`401` 未登录；`403` 非系统管理员；`404` 目标用户不存在；`424 STORAGE_CLEANUP_PENDING` 数据库账号已删除但对象存储清理尚未成功，持久清理任务保留并可由重复删除请求或后台重试继续完成。

---

---

### 3.9 素材库、逻辑文件与成片合成

> 所有项目操作按当前成员关系授权，文件内容使用 RustFS。
>
> **鉴权与数据归属**：
> 1. 全部接口先经 `UserIdentity.resolve(HttpServletRequest)` 解析 `takeOneSession` 会话（未登录 `401 UNAUTHENTICATED`），再由服务层按对象归属与项目成员角色授权；管理员不例外。无权访问时依接口拒绝请求，不泄露私人内容。
> 2. `scope` 为 `personal` 或 `project`。私人上传还须验证上传者。项目成员资格不授予他人的私有内容。系统管理员没有项目授权特例。
> 3. JSON 响应遵循第 1.1 节。媒体字节流、预签名上传与短时跳转按相应接口处理。
> 4. 所有写入均使用服务端生成的对象键与随机 ID；响应**不返回**对象存储 `objectKey` 或预签名 URL 的长时凭据。内容读取走 `GET /api/asset-library/assets/{id}/raw`（同源流式）或 `.../content`、`.../thumbnail`、`.../preview`（短时 `302` 重定向）。

#### 3.9.1 通用素材与传输（`/api/asset-library`）

**通用对象 `AssetView`**（列表项与写操作返回）：`id, scope, ownerUserId, projectId, origin (upload|generated|copied|composed), status (ready|deleted…), mediaType (image|video|audio|text|other), name, mimeType, sizeBytes, width, height, durationMs, folderId, tags[], version, createdAt, updatedAt, lastUsedAt, sha256, hasThumbnail, hasPreview, sourceAssetId, sourceVersion, sourceProjectId, sourceScope, sharedByUserId, sharedByName, sharedAt, generationTaskId, generationMeta, contentPath, thumbnailPath, previewPath, capabilities{canEdit, canDelete, canCopyToProject, canUpdateFromSource}`。其中 `lastUsedAt` 按当前请求的创作者身份读取与返回。`version` 为乐观锁版本号，任何更新/删除确认均以 `expectedVersion` 校验，过期返回 `409 VERSION_CONFLICT`。

##### 3.9.1.1 上传会话
- `POST /api/asset-library/my-uploads` 创建工作台私人媒体上传会话。请求体含 `scope:"project"`、`projectId`、`fileName`、`mimeType`、`sizeBytes` 和 `idempotencyKey`。成功后仅上传者在有权访问该项目期间可读。下面的分片、完成、续签和中止接口共用。
- `POST /api/asset-library/uploads` — 创建指定作用域的上传会话。项目作用域沿用明确共享语义。请求体 `CreateUploadRequest { scope, projectId, folderId?, fileName, mimeType, sizeBytes, idempotencyKey? }`；`idempotencyKey` 也可通过 `Idempotency-Key` 请求头提供。相同 `(用户, 幂等键, 请求体摘要)` 重放返回同一会话；同键不同请求返回 `409 IDEMPOTENCY_CONFLICT`。响应 `UploadSessionView { uploadId, assetId, mode (single|multipart), method, uploadUrl, headers, partSize, partCount, expiresAt, sessionExpiresAt, status }`。
- `POST /api/asset-library/uploads/{uploadId}/parts` — 为分片上传签发分片 URL。请求体 `PartsRequest { partNumbers: number[] }`；响应 `PartsResponse { parts: [{ partNumber, url, expiresAt }] }`。
- `POST /api/asset-library/uploads/{uploadId}/complete` — 完成上传并落库（分片 `CompleteRequest { parts: [{ partNumber, etag }] }`；单段上传可传空体）。服务端校验对象大小、类型与摘要（`413 FILE_TOO_LARGE`；类型/摘要/字节数不符分别返回 `INVALID_MEDIA_TYPE`、`MIME_EXTENSION_MISMATCH`、`UPLOAD_SIZE_MISMATCH`；`400` 结构错误），成功后返回 `AssetView`。
- `POST /api/asset-library/uploads/{uploadId}/abort` — 取消并清理暂存对象；`DELETE /api/asset-library/uploads/{uploadId}` 等价。响应 `AbortResult { uploadId, status }`。
- `POST /api/asset-library/uploads/{uploadId}/renew` — 续期未过期的上传会话并重新签发上传凭据，返回 `UploadSessionView`；已过期/已完成返回 `409` 或 `404`。

##### 3.9.1.2 列表、详情与使用（#24）
- `GET /api/asset-library/assets` — 查询参数：`scope`、`projectId`、`folderId`、`view`（`library` | `artifacts` | `recent`，缺省 `library`）、`mediaTypes`（可重复：`image|video|audio|text|other`）、`tags`（可重复）、`q`（名称/类型关键字）、`sort`（`updated_desc`（缺省）|`updated_asc`|`created_desc`|`created_asc`|`name_asc`|`name_desc`|`size_desc`|`size_asc`|`updated`|`recent`|`created`|`newest`|`name`|`size`）、`cursor`、`page`、`size`（缺省 40，上限 100）。响应 `AssetList { items: AssetView[], total, nextCursor, page, size }`；`nextCursor` 非空时表示还有下一页，游标分页与 `page/size` 分页二选一。
  - `view=library` 保持既有收录范围，`view=artifacts` 查询产物。工作台的三类来源和生成详情使用第 3.9.2 节专用接口。
  - `view=recent`（“最近使用”）的排序为 `last_used_at DESC NULLS LAST, updated_at DESC, id ASC`：按当前创作者自己的使用记录排序，只有真正的使用事件（打开预览、读取正文/原件、下载、复制/复用、助手解析引用、`POST .../use`）会刷新 `last_used_at`；**列表/详情/缩略图/预览图加载与改名、移动、标签等元数据编辑不会提升“最近使用”**。
- `GET /api/asset-library/assets/{id}` — 素材详情（`AssetView`）。**读取详情不刷新 `last_used_at`**；需要记录使用时显式调用下一接口或触发真实使用事件。
- `POST /api/asset-library/assets/{id}/use` — 记录当前创作者的一次使用事件（个人状态 `last_used_at = now`），不修改共享 `version`、不更新 `updated_at`；响应 `AssetUseResult { id, lastUsedAt }`。权限与 `GET` 详情一致（本人/项目成员/分享可见）。
- `GET /api/asset-library/assets/{id}/content?download=0|1` — 302 跳转到短时下载/内容地址（`download=1` 触发附件下载并计为一次使用）。
- `GET /api/asset-library/assets/{id}/raw` — 同源流式读取原始字节（支持 `Range`）；读取正文/原图计为一次使用。
- `GET /api/asset-library/assets/{id}/thumbnail`、`GET /api/asset-library/assets/{id}/preview` — 缩略图/预览图 302 短时跳转；**缩略图加载不计使用**。
- `GET /api/asset-library/assets/{id}/text?maxBytes=` — 文本素材正文 `TextContent { assetId, name, mimeType, encoding, text, truncated, maxBytes }`；读取文本计为一次使用。
- `PATCH /api/asset-library/assets/{id}` 接收 `{expectedVersion,name?,folderId?,tags?}`。`folderId` 或 `tags` 可显式用 `null` 清空。拒绝未知键，版本变化返回 `409 VERSION_CONFLICT`。

##### 3.9.1.3 批量操作（#22/#24）
- `POST /api/asset-library/assets/batch` — 请求体 `BatchAssetsRequest { action: "move"|"addTags"|"removeTags"|"delete", scope, projectId, assetIds: string[], payload: BatchPayload { folderId?, tags?, confirm?, items? } }`。响应 `BatchResult { results: [{ id, ok, error?: { status, code, message }, asset?: AssetView }], total, succeeded, failed }`。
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
   - 成功 → `200 AssetDeleteResult { id, deleted: true, replayed: false }`；级联清理该素材的整理建议和决策，解除本条记录的文件引用。只有最后一份有效引用解除后才回收文件，失败会重试。**同一令牌成功后的重放**返回 `200 { id, deleted: true, replayed: true }`（幂等，不会二次删除）；并发场景下只有一个请求真正执行删除。
3. `POST /api/asset-library/assets/{id}/delete-confirmation/{token}/cancel` — 用户取消确认，幂等作废令牌并保留全部内容与引用。响应 `DeleteCancelResult { assetId, cancelled, alreadyCancelled, expired }`；重复取消返回 `alreadyCancelled=true`；已过期返回 `expired=true`。

##### 3.9.1.5 复制与来源更新（#26/#28/#66）

跨空间保存、复制和从来源更新均按业务记录检查来源读取权与目标写入权。各记录拥有独立 ID 和版本，可以共用不可变的原件、缩略图与预览图。对象键不能代替素材 ID 发起下载或复制。删除账号或项目、删除素材或替换内容均保留其他记录和在途合成使用的文件。

- `POST /api/asset-library/assets/{id}/copy/prepare` 传 `{targetProjectId}`。按计划展示共享范围，确认后 `POST /api/asset-library/assets/{id}/copy` 传 `{targetProjectId,token,confirm:true,idempotencyKey?}`。禁止通过通用复制把私人上传直接交给项目。画布副本使用 3.9.3 的放入接口。
- `POST /api/asset-library/assets/{id}/update-from-source/prepare` 预检选中的项目副本，确认后 `POST /api/asset-library/assets/{id}/update-from-source` 传 `{expectedVersion,sourceVersion,token,confirm:true,idempotencyKey?}`。只改变该副本，保留身份并递增版本。版本冲突或撤权时保留原副本。
- 两种操作均使用服务端签发的确认令牌，复核授权、来源及目标。可用 `Idempotency-Key` 请求头提供幂等键，重试不得重复复制或更新。成功返回 `AssetView`。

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
| `CANNOT_UPDATE_COPY_CONTENT` | 400 | 项目副本禁止直接发起原件内容更新，请使用 `POST /api/asset-library/assets/{id}/update-from-source` 从原件更新 |
| `INVALID_VERSION` / `INVALID_IDEMPOTENCY_KEY` | 400 | `expectedVersion` 非正 / `idempotencyKey` 超长或含控制字符 |

##### 3.9.1.8 公开原件内容更新（#54，3 个接口）
- `POST /api/asset-library/assets/{id}/content-updates` — 创建原件内容更新上传会话（保留原素材 ID，完成后版本 + 1）。请求体 `UpdateAssetContentRequest { expectedVersion, fileName, mimeType, sizeBytes, idempotencyKey? }`；`Idempotency-Key` 请求头可替代 body 的 `idempotencyKey`。
  - 仅可读素材可发起；`origin=copied` 或存在 `sourceAssetId` 的项目副本禁止直接更新原件内容，返回 `400 CANNOT_UPDATE_COPY_CONTENT`（请改用 `POST .../update-from-source`）。
  - `expectedVersion` 必填且 `>= 1`（否则 `400 INVALID_VERSION`），必须等于素材当前 `version`（否则 `409 VERSION_CONFLICT`）；替换文件媒体类型、扩展名与 MIME 必须与原件一致（不一致 `400 CONTENT_TYPE_MISMATCH` / `MIME_EXTENSION_MISMATCH` / `415 UNSUPPORTED_FILE_TYPE`，超限 `413 FILE_TOO_LARGE`）。
  - 显式幂等键按 `(用户, 幂等键)` 严格重放/冲突（同键不同请求 `409 IDEMPOTENCY_CONFLICT`），未过期 pending 会话重放返回同一会话并可继续上传；响应 `UploadSessionView`（含 `uploadUrl`、`uploadId`、`expiresAt`、`status`）。
- `POST /api/asset-library/assets/{id}/content-updates/{uploadId}/complete` — 完成内容更新：校验暂存对象大小、真实类型、扩展名/UTF-8 与 SHA-256，校验会话归属、有效期与 `expectedVersion` 后，在素材行锁事务内 CAS 切换新版本对象指针并递增 `version`、标记会话 `completed`。活跃合成引用期间旧版本对象进入延迟清理队列，既有项目副本不自动同步；已完成会话重复完成幂等返回当前 `AssetView`。失败返回 `409 VERSION_CONFLICT` / `409 UPLOAD_INCOMPLETE` / `409 UPLOAD_EXPIRED` / `400 UPLOAD_SIZE_MISMATCH` / `415 CONTENT_TYPE_MISMATCH` / `502 STORAGE_UNAVAILABLE` 等。
- `DELETE /api/asset-library/assets/{id}/content-updates/{uploadId}` — 中止未完成的内容更新会话并清理暂存对象；已完成会话返回 `409 UPLOAD_ALREADY_COMPLETED`，已中止会话幂等返回 `AbortResult { uploadId, status }`。

#### 3.9.2 三类来源与直接参考

下列相对路径统一以 `/api/asset-library` 开头。列表先按授权和来源筛选再分页，默认 `page=0&size=36`。图片、视频和音频分别取 `image`、`video`、`audio`。文本、画布、主体组装与复制操作不自动登记成新媒体。

| 入口 | 列表及查询参数 | 详情与可见范围 |
| --- | --- | --- |
| 生成历史 | `GET /generation-history`，可选 `projectId`、`mediaType`。按主体筛选时同时传 `canvasFileId` 与 `subjectId` | `GET /generation-history/{id}`。当前项目成员共享，按成功产物分别收录。详情含 `creator`、`assistant`、`generatedAt`、`canDelete` 和快照字段。仍为成员的创作者、所有者和项目管理员可确认删除 |
| 我上传的 | `GET /my-uploads`，可选 `projectId`、`mediaType` | `GET /my-uploads/{id}`。限本人在仍有权限的项目中成功上传的媒体，含文件名、上传人、时间及媒体属性，不含生成信息 |
| 我保存的 | `GET /saved`，可选 `folderId`、`mediaType`。另用 `GET /subjects`，可选 `folderId`、`category` | `GET /saved/{id}` 和 `GET /subjects/{id}`。仅本人可见。合法副本在本人退出来源项目后仍可用 |

不传项目时，生成历史与上传范围仅含当前账号仍有权访问的项目。媒体页返回 `{items,total,page,size}`，主体页返回 `{items,total}`。列表和详情不接受外部用户 ID 提权。

生成历史和个人媒体详情按可用信息返回 `originalPrompt,modelLabel,parameters,mentions,references,canRestore`。模型展示名与白名单参数供展示，原始供应商配置、内部任务载荷和私人对话不随作品下发。缺失的历史信息不补造。`canRestore` 决定是否允许恢复草稿。

- `references[]` 中的 `{sourceId,name,kind,category,description,parts}` 对应当时的直接参考。主体完整保留。`parts[]` 含 `kind,mimeType,durationMs,role,inputIndex,keyframe`。`inputIndex` 按媒体类型从 1 编号，`null` 表示没有送入该次模型。用于生图的关键帧附在相应主体下。
- `GET /assets/{id}/references/{ordinal}/{index}?version=…` 按作品版本和两个从 0 开始的序号读取参考与组成，支持 Range。读取权来自作品，不能借此读取原来源或递归上游。
- `POST /saved` 传 `{folderId?,idempotencyKey,sources:[{id,version,name}]}`。核对每个来源及版本，整批写入个人副本，返回条目数组。保存作品只增加结果卡和关联的直接参考。`POST /saved/from-reference` 传 `{reference:{id,version,ordinal},folderId?,name}` 单独保存普通参考。
- `POST /subjects` 传 `{projectId,path,expectedUserId,expectedFileId,expectedRevision,nodeId,name,folderId?,replace?}` 从已保存画布另存完整主体。`POST /subjects/from-reference` 传 `{reference:{id,version,ordinal},name,folderId?,replace?}` 从作品保存。重名改名或显式提供 `replace:{id,version,confirm:true}`，不影响其他副本。`PATCH /subjects/{id}` 用 `{expectedVersion,name,folderId}` 整理。`GET /subjects/{id}/parts/{index}?version=…` 读取组成。
- 个人主体先 `POST /subjects/{id}/delete-confirmation` 获取影响和令牌。取消用 `POST /subjects/{id}/delete-confirmation/{token}/cancel`，确认用 `DELETE /subjects/{id}?expectedVersion=…&confirm=true&confirmationToken=…`。其他素材用 3.9.1.4 的流程。删除仅释放当前记录持有，其他合法副本、快照、撤销期和在途任务仍受保护。

#### 3.9.3 画布放入与编辑

1. `POST /api/asset-library/placements/prepare` 传 `{projectId,path,create,expectedFileId?,expectedRevision?,idempotencyKey,sources}`。目标为项目内 JSON 画布。新建时省略文件身份与版本，编辑已有画布时必须传选择时的文件身份和版本。幂等键由 1–128 个字母、数字、下划线、点、冒号或短横线组成。
2. 普通添加传 1–100 项 `sources:[{id,version}]`，向已有主体添加时附 `subjectEdit:{targetId,label,subject}`。整份导入、选择作品中的直接参考、恢复草稿三种操作传 `sources:[]`，并分别使用互斥的 `savedSubject:{id,version,targetId?}`、`reference:{id,version,ordinal}` 或 `draft:{id,version}`。
3. 预检返回 `{token,projectName,path,memberCount,sharing,names,references,members}`。显示目标与随附参考，在需要分享时明确告知可见成员。取消不写画布。确认后 `POST /api/asset-library/placements` 传 `{token,confirm:true}`，服务端锁定并复核权限、来源版本、目标文件身份及成员范围。成功返回 `{projectId,path,revision,nodeIds}`。重放同一次操作使用同一令牌，重新主动添加使用新幂等键。
4. 每次主动添加产生独立节点，名称冲突时使用可用数字后缀。恢复草稿重新绑定提及并保留原文、直接参考和可复用参数，不自动生成。复制原始提示词只复制纯文本。

画布主体节点为 `subjectNode`，名称来自 `data.label`。`data.subject` 使用 `category,description,images` 及可选 `voice,video`，音色待补时可标记 `data.voicePending`。名称去除首尾空白后 1–20 字，描述最多 1000 字，类型限角色、场景、服装、道具、产品、风格、其他。可引用的图片主体有 1–4 张图片，首张为主图，可带 2–5 秒音色。独立视频主体只用一段 2–15 秒视频。未完成节点只能作为草稿。

组成引用的 `file` 含画布持有路径 `url` 与 `mimeType`。有上游时固定 `sourceId`，整份导入的内嵌组成由服务端验证持有。上游重新生成不改变已选产物。设置内移除主图可由首张辅助图递补。在画布断开主图或唯一视频输入时，删除主体的全部输入、输出和相应的下游提及。撤销时一并恢复关联和提及位置。已提交的任务保留原输入。

#### 3.9.4 成片合成（base `/api/compositions`，3 个接口，#38）

- `POST /api/compositions` — 提交异步合成作业。请求体（JSON，也支持 `Idempotency-Key` 头）：`{ name?, projectId, clips: [{ assetId, startMs, durationMs?, sourceNodeId?, sourceCanvasId? }], audio?: [{ assetId, startMs, durationMs?, volume?, sourceNodeId?, sourceCanvasId? }], output?: { format?, width?, height?, fps?, videoBitrateKbps?, audioBitrateKbps? }, idempotencyKey? }`。`clips` 至少 1 个且引用项目共享视频素材；`audio` 引用可读音频素材；`projectId` 必须为调用者具 `editor` 权限的项目。服务端规范化默认值（`fps` 缺省 25、`format` 缺省 `mp4`，尺寸缺省取首片段源尺寸并取偶）并计算 `requestHash`。响应 `JobView { id, projectId, createdBy, status, errorCode, errorMessage, idempotencyKey, requestHash, request{name,clips,audio,output,durationMs}, inputs[{position,role,assetId,scope,ownerUserId,projectId,origin,assetVersion,startMs,durationMs,volume,sourceNodeId,sourceCanvasId}], outputAssetId, result{assetId,format,width,height,fps,durationMs,sizeBytes,sha256,hasThumbnail,hasPreview}, outputAsset, createdAt, startedAt, finishedAt, replayed }`。**幂等**：同 `(用户, idempotencyKey)` 且 `requestHash` 一致 → 返回既有作业（`replayed=true`）；同键不同请求 → `409 IDEMPOTENCY_CONFLICT`。输入限同一项目已共享的素材，拒绝私人原件及跨项目 ID；提交后素材被删除/变更按删除阻断规则处理（进行中的合成会阻断素材删除，见 3.9.1.4）。
- `GET /api/compositions/{jobId}` 仅供当前项目成员查询。退出项目后不能凭创建者身份继续访问。
- `POST /api/compositions/{jobId}/cancel` 校验当前成员资格，取消未结束作业，终态幂等返回。成功成片以项目素材和项目文件交付，不返回对象键。
- 助手 `composeVideo` 还可使用当前画布的有权节点，按 `nodeId` 核对文件身份、版本和媒体持有。提交后按锁定输入合成。画布配音按顺序接续替换原声，未提供配音时保留原声。交付按 `projectId,path,fileId,revision` 绑定，不能覆盖同名文件。

#### 3.9.5 逻辑工作区文件增强（base `/api/workspaces`，新增 4 个接口）

项目文件以逻辑文件层为唯一权威。以下请求均需有效的 `projectId`。
- `GET /api/workspaces/files/stat?projectId&path` → `FileView { id, projectId, path, name, type, kind, mimeType, sizeBytes, revision, sha256, encoding, createdBy, updatedBy, createdAt, updatedAt }`。
- `GET /api/workspaces/files/revisions?projectId&path` → `FileRevisionView[] { revision, sha256, sizeBytes, mimeType, encoding, createdBy, createdAt }`（文件历史版本倒序）。
- `GET /api/workspaces/files/stats?projectId` → `WorkspaceStats { files, directories, bytes, canvases }`。
- `GET /api/workspaces/files/search?projectId&q&kind&limit` → `FileView[]`（按名称/路径匹配，`kind` 可过滤 `text|canvas|image|…`）。

目录、读写和并发控制见第 1.4 与 3.2 节。项目技能按成员关系授权。个人技能与账号配置隔离，详见 3.3。媒体生成成功后按任务及产物序号幂等登记。失败、取消、运行中和试运行不创建历史卡。

#### 3.9.6 错误码与语义
| 错误码 | HTTP | 含义 |
| :--- | :--- | :--- |
| `UNAUTHENTICATED` | 401 | 会话缺失/失效（沿用全站统一语义） |
| `FORBIDDEN_ROLE` | 403 | 需要管理员或项目角色不足 |
| `SCOPE_MISMATCH` | 404 | 请求作用域与素材归属不符或不可见 |
| `INVALID_REQUEST` | 400 | 请求体/参数校验失败（含批量删除 items 与 assetIds 不一致） |
| `VERSION_CONFLICT` / `FILE_VERSION_CONFLICT` | 409 | 乐观锁版本/文件修订号过期 |
| `IDEMPOTENCY_CONFLICT` | 409 | 同一幂等键被不同请求体使用 |
| `ASSET_IN_USE` | 409 | 素材被进行中引用阻断删除 |
| `FILE_TOO_LARGE` | 413 | 上传或生成产物体积超限 |
| `NOT_FOUND` | 404 | 资源不存在或对调用者不可见（含他人私有素材、非成员项目） |

当前版本边界见 [ADR 0008](adr/0008-current-configuration-only.md)。
