# 资产库 M2 测试计划与自动化验收方案

- 分支：`feat/asset-library`
- 依据：`docs/assetLibraryPrd.md`、`docs/assetLibrarySpec.md`（**v1.1.0**，含 A10/A11/A15/A16/A17 与 `contentSha256`、上传上限配置项）、`docs/apiContract.md`（v1.3.0）
- 代码位置：`qa/assetLibrary/`（零依赖 Node 24 脚本，不进入 `apps/*` 业务代码，不动 `package.json`）
- 唯一数据库：远程 PostgreSQL `192.168.1.102:5432/toonflow`；**禁止起本机库**。浏览器验收区间：**1280px–1920px 桌面**。

---

## 1. 阶段门禁

| 门禁 | 判定标准 |
| --- | --- |
| G1 契约对齐 | M1 既有 74 条用例在 v1.1.0 语义下全绿（含 CAN-01 改为「新建项目自带默认画布」） |
| G2 M2 接口 | `batchDownload`／生成自动入库／FFmpeg 自动入库／缩略图／过期清理 5 组用例全绿 |
| G3 红线 | 未登录 401、跨用户与非成员 403、批量下载越权 403、**路径零泄露 0 处**（硬门禁，任一命中即整轮失败） |
| G4 性能 | `PERF-01/02/03` 达阈值（列表 < 1500ms、多维筛选 < 500ms、checkRefs < 500ms，1000 条规模） |
| G5 全链路 | 桌面浏览器手动 E2E 走通「上传→筛选→拖拽上画布→生成自动入库→引用冲突删除→还原→批量 ZIP 下载」 |

退出码：`0` 全绿且零泄露；`1` 有失败或泄露；`2` 参数错误；`3` 夹具准备失败。**SKIP 不计为通过**，报告中单列并附跳过原因。

---

## 2. 运行方式

```bash
# 全量（M1 74 条 + M2 23 条；pathLeak 终局门禁自动排最后）
node qa/assetLibrary/run.mjs

# 只跑 M2 新增
node qa/assetLibrary/run.mjs --suite=batchDownload,mediaIngest,trashExpiry

# 物理文件类用例需与被测服务共享数据目录
ASSET_TEST_DATA_DIR=/data/toonflow node qa/assetLibrary/run.mjs --suite=trashExpiry

# 性能压测（会造 1000 条资产，独立库或压测后清理）
ASSET_QA_PERF=1 ASSET_QA_PERF_COUNT=1000 node qa/assetLibrary/run.mjs --suite=perf
```

本机（Windows + 现有 M1 后端）实测命令：

```powershell
$env:ASSET_TEST_DATA_DIR = Join-Path $env:TEMP "toonflow_qa_data"   # 与 TOONFLOW_DATA_DIR 一致
node qa/assetLibrary/run.mjs
```

M2 专用环境变量（`lib/env.mjs`）：

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `ASSET_QA_MAX_IMAGE_BYTES` | `52428800` | 对齐 `toonflow.assets.max-image-bytes`；413 用例按此造「上限 + 1 字节」 |
| `ASSET_QA_MAX_BATCH_DOWNLOAD` | `100` | 批量下载上限；BDL-03 造 101 项 |
| `ASSET_QA_TRASH_RETENTION_DAYS` | `30` | 设 `0` 才执行 EXP-03 |
| `ASSET_QA_EXPIRY_SWEEP_MS` | `0` | 配合 `toonflow.assets.expiry-sweep-ms`，>0 才执行 EXP-03 |
| `ASSET_QA_PERF` | 空 | `1` 开启性能套件 |
| `ASSET_QA_PERF_COUNT` | `1000` | 压测资产条数 |

---

## 3. 用例矩阵

### 3.1 M1 用例按 v1.1.0 校准

| 用例 | 变更 | 依据 |
| --- | --- | --- |
| `CAN-01` | 改为断言新建项目**自动含 1 张 `画布 1`**（`length>=1`、`list[0].name==='画布 1'`、`projectId` 一致）；删除原「空列表补建」逻辑 | Spec §4.1 L169 |
| `UP-03` | 增加 `contentSha256` 为 64 位小写 hex 且等于本地 SHA-256；同字节二次上传必须复用同一对象 | Spec §4.2 L199 |
| `UP-04` | 以 `ASSET_QA_MAX_IMAGE_BYTES` 造「上限 + 1 字节」，不再硬编码 50MB | Spec §3 L142-144 |
| `THM-01/02` | 视频缩略图：M1 回退原对象流、M2 优先首帧 `.webp`，两种实现都合法；图片缩略图必须与内容一致 | Spec §4.2 L229 |

### 3.2 套件 `batchDownload`（8 条）

| ID | 优先级 | 断言要点 |
| --- | --- | --- |
| BDL-01 | P0 | 3 个资产（图片/视频/音频）打包返回 `application/zip`；自研 ZIP 读取器解析成功；条目数与名称、`byteSize` 与解压后长度、`contentSha256` 与解压内容 SHA-256 三者逐一相等 |
| BDL-02 | P1 | 两个同名资产在包内自动去重命名且保留 `.png` 扩展名 |
| BDL-03 | P0 | 101 项（`MAX_BATCH_DOWNLOAD + 1`）→ 400 |
| BDL-04 | P1 | `assetIds: []` 与缺参 → 400 |
| BDL-05 | P0 | 他人个人资产 → 403，响应体不是 ZIP（不得先打包后鉴权） |
| BDL-06 | P1 | 混入未知 id → 4xx，整包不落地 |
| BDL-07 | P1 | 回收站内资产 → 400/403/404，不得混进包内 |
| BDL-08 | P0 | 项目 `editor` 可下项目资产且为合法 ZIP；非成员 403 |

### 3.3 套件 `mediaIngest`（7 条）

| ID | 优先级 | 断言要点 |
| --- | --- | --- |
| THM-01 | P1 | 视频 `/thumbnail`：M2 首帧 `image/webp` 或 M1 原流回退；命中 webp 时 `Content-Type` 必须为 webp |
| THM-02 | P1 | 图片缩略图 200 且字节与 `/content` 一致（回退实现） |
| GEN-01 | P0 | `POST /api/ai/generate` 探针：`projectId` + `images:[{assetId}]` + `sourceCanvasId/sourceNodeId/folderId/tagIds`；返回 `assets[]` 或异步 `taskId`；无供应商时 skip 并记录原因 |
| GEN-02 | P0 | 产物入库：`sourceType='ai_generated'`、`generationMeta` 非空、`sourceCanvasId`/`sourceNodeId` 回填、`contentSha256` 与下载内容一致 |
| GEN-03 | P1 | `folderId`/`tagIds` 落位并在统一列表可见 |
| FF-01 | P0 | `POST /api/ffmpeg/execute` 探针：`projectId` + `inputAssetIds`；未装 FFmpeg 时 skip |
| FF-02 | P0 | 成片入库 `sourceType='ffmpeg_export'`、自动带 `final_cut` 预设标签、内容可下载 |

### 3.4 套件 `trashExpiry`（3 条）

| ID | 优先级 | 断言要点 |
| --- | --- | --- |
| EXP-01 | P0 | 软删除**不减** `ref_count`：去重对象物理文件仍在，另一份仍可读 200 |
| EXP-02 | P0 | 彻底删除独占对象后，最多 15s 内物理文件（含 `-thumb`）消失；详情/内容 404 |
| EXP-03 | P0 | `retention=0` 时软删除即过期，定时任务移出回收站并回收物理文件；未开启配置则 skip（不得当通过） |

### 3.5 套件 `perf`（5 条，默认关闭）

| ID | 阈值 | 口径 |
| --- | --- | --- |
| PERF-01 | 列表首屏 < 1500ms | `pageSize=40&sort=newest`，3 次取中位数 |
| PERF-02 | 多维筛选 < 500ms | 类型 + 文件夹 + 标签 + 关键词四维叠加 |
| PERF-03 | 跨画布 `checkRefs`（100 项）< 500ms | 2 张画布各挂 50 个引用节点 |
| PERF-04 | 分页一致性 + 深分页 < 1500ms | `pageSize=100`，深页消耗 |
| PERF-05 | 规模记录 | 造数条数与实测阈值写入报告，供回归对比 |

### 3.6 红线（跨套件恒久断言）

1. 未登录全接口 401（`rbac` RBAC-01，含 multipart 上传）。
2. 跨用户个人资产库/文件夹/标签/回收站 403（RBAC-02/03/04）。
3. 非项目成员访问项目画布/文档/资产 403（RBAC-05/06）；项目 `editor` 彻底删除 403，`owner`/`manager` 允许（RBAC-07/08）。
4. **路径零泄露**：`lib/leak.mjs` 统一扫描所有响应 JSON 与 4xx/5xx 文本，命中 `data/workspaces`、`data/objects`、对象分片路径、`C:\`、`/var/`、`/home/`、`/tmp/`、`file://`、`storage_object` 等即失败（`pathLeak` LEAK-01..05，含规则自检与终局门禁）。M2 新增的 ZIP 二进制响应只扫描响应头，避免随机字节误报。

---

## 4. 契约歧义与可测试性建议（待裁定）

| 编号 | 问题 | 建议 |
| --- | --- | --- |
| A18 | `batchDownload` 未定义失败语义：越权/未知 id 是整体 403/404 还是跳过并返回部分 ZIP；ZIP 文件名规则（`assets-<timestamp>.zip`？中文名编码）；是否支持 `HEAD`/`Range` | 全部或全不：任一项不可读即整体 403/404，不返回半包；文件名固定 `assets-<yyyymmddHHmmss>.zip`，条目名用 UTF-8 且置 `Content-Disposition` |
| A19 | 生成/FFmpeg「生成成功但入库失败」的语义：整体 5xx 还是返回产物 URL 但 `assets` 缺项 | 入库失败必须整体失败并回滚产物，避免前端拿到不可管理的文件 |
| A20 | 30 天过期口径：`deletedAt + retention` 精确到秒；清理任务扫描频率；`remainingDays` 取整规则（向上取整 / 截断） | 明确「≤0 即过期」、`remainingDays = ceil((deletedAt+retention-now)/86400)`，并把扫描间隔配置项写入 Spec |
| A21 | 批量下载是否计入下载审计、是否支持断点续传 | M2 明确「不支持 Range」，一次性流式输出 |
| A22 | 性能阈值与压测规模（1500/500/500ms、1000 条）目前只在测试侧定义 | 建议写入 Spec 验收标准，否则性能红/绿无契约依据 |
| A23 | 生成/FFmpeg 的权限粒度：`editor` 是否可触发生成与 FFmpeg（写操作） | 建议 `editor` 及以上可触发，`viewer` 403，并在 Spec §5 权限矩阵补一行 |
| A24 | `contentSha256` 是否对非去重对象（如 `ffmpeg_export` 产物）也回填 | 建议全部资产统一回填，便于校验与去重 |
| A25 | `batchDownload` 是否排除回收站资产：Spec 只写「逐项校验可读权限」，而 M1 已确认已删除资产对本人详情/内容可读，故当前实现允许下载回收站资产（`BDL-07` 按现状锁定 200） | 若产品希望「回收站资产不可下载」，需在 Spec §4.2 显式写出并让服务端在 `resolveReadableObject` 处拦 `deletedAt != null`；否则保持现状并在契约写明 |
| A26 | 批量类接口的「单次最多 N 项」按**去重后**计数（`validateIdList` 先 `distinct()` 再判上限），101 个相同 id 只算 1 项 | 契约补一句「assetIds 先去重再计上限」，避免前端/测试对 400 的预期不一致；`BDL-03` 已改为「101 个不同 id → 400、恰好 100 个 → 进入逐项鉴权」 |
| A27 | `POST /api/ffmpeg/execute` 的 `requestId` 实际要求是 **UUID 形态**（`^[0-9a-f]{8}-...$`），Spec/契约注释只写「1..64 字符」 | 契约改为「必须为 UUID」，否则前端自造的 `ffmpeg_xxx` 会被 400 拒绝 |
| A28 | `/api/ai/media/generate` 采用前导 `\n` 保活 Chunked JSON：HTTP 状态**恒为 200**，业务错误写在 `body.code`（如供应商未配置） | Spec 明确「客户端必须按 `body.code` 判定成败，不能只看 HTTP 状态」；测试侧 `classify` 已改为 body-aware，避免把降级误判为通过 |

---

## 5. M2 实测结果（2026-12-13，M2 后端）

全量 11 套件 97 条：**通过 93、失败 0、跳过 4**，路径零泄露通过。报告：`qa/assetLibrary/reports/m1mxljytbeebe4.json`。

| 套件 | 结果 | 关键实测点 |
| --- | --- | --- |
| rbac | 9/9 | 未登录 401；跨用户 403；非成员 403；`editor` 彻底删除 403、`owner`/`manager` 200 |
| canvas | 15/15 | `CAN-01` 转绿：新建项目自带「画布 1」；409 `ESTALE`、400 `LAST_CANVAS_FORBIDDEN`、复制/删除/404 全绿 |
| upload | 12/12 | `UP-03` 转绿：`AssetItemVO.contentSha256` 回填且去重后删一存一；413/415/206/416/304/空文件/越界 folder 全绿 |
| folders | 10/10 | 5 层深成功、第 6 层 400 `FOLDER_DEPTH_EXCEEDED`；dissolve 全部后代资产上移到 `parentId`；trash 模式级联 |
| tags | 9/9 | 预设 5 标签禁改删 403；自定义标签 CRUD；多维组合筛选 |
| transfer | 14/14 | 跨库 transfer 继承预设标签不复制自定义标签；源库删除不影响目标；checkRefs 引用检测；软删/还原/原目录已删回根；彻底删除释放空间 |
| batchDownload | 8/8 | 合法 ZIP 解压后 SHA-256 与原资产一致；同名自动去重命名；跨用户 403；101 个不同 id → 400、恰好 100 → 404（逐项鉴权）；回收站资产按现状可下载（A25） |
| mediaIngest | 3 通过 / 4 跳过 | 缩略图 webp/回退原流；`GEN-01` 契约层通过（已接受 `projectId`+`assetId`，不再索要 `directory`）；`GEN-02/03`、`FF-01/02` 因环境无供应商、无 FFmpeg 跳过 |
| trashExpiry | 3/3 | 软删不减引用、彻底删除引用归零并清理物理文件；`EXP-03` 回拨 `deleted_at` 后由 cron 真实清理，详情/内容 404、物理对象消失 |
| perf | 5/5 | 1000 条夹具：列表首屏 148ms（阈值 1500）、多维筛选 83ms（500）、checkRefs 100 项 25ms（500）、深分页 75ms |
| pathLeak | 5/5 | 递归扫描全部响应与错误体：无 `data/workspaces`、`data/objects`、`C:\`、`/var/` 等路径特征，无堆栈/SQL/内部包名 |

本轮修正的脚本缺陷（已修）：`BDL-03` 原用同一 id 重复 101 次，因后端先去重再计上限而被放过 → 改为 101 个不同 id；`BDL-07` 原断言「回收站资产应被拒绝」与 Spec/M1 语义不符 → 改为锁定现状并记 A25；`GEN-01` 探针缺 `mediaType` 且只看 HTTP 状态（该接口恒 200、错误在 `body.code`）→ body-aware 分类；`FF-01` 探针用 `args` 且 `requestId` 非 UUID → 改为 `calls`/`operation` 结构 + UUID；`EXP-03` 原依赖 `retention=0` 的服务端 → 改用 `tools/backdateTrash.java` 回拨 `deleted_at`，真实清理仍交服务端 cron。

---

## 6. M2 执行方式（已跑通）

1. `mvn -B -DskipTests package`（`apps/server`）；构建前先关掉占用 `target/*.jar` 的旧进程，否则 `spring-boot:repackage` 报 `Unable to rename ...jar to ...jar.original`。
2. 启动（本轮实测参数）：`TOONFLOW_DB_PASSWORD=<DB_PASSWORD>`、`TOONFLOW_DATA_DIR=$env:TEMP\toonflow_qa_data`、`TOONFLOW_SNAPSHOT_ENABLED=false`、`TOONFLOW_ASSETS_TRASH_CLEANUP_CRON='*/10 * * * * *'`。
3. 全量：`ASSET_QA_PERF=1 ASSET_QA_EXPIRY_SWEEP_MS=10000 ASSET_QA_DB_PASSWORD=$env:TOONFLOW_DB_PASSWORD ASSET_TEST_DATA_DIR=$env:TEMP\toonflow_qa_data node qa/assetLibrary/run.mjs`。
4. 过期专项（`EXP-03`）：`AssetTrashCleanupJob` 的保留期是常量 30 天，HTTP 无法造出「已过期」。用例先用 `qa/assetLibrary/tools/backdateTrash.java` 把 `asset_item.deleted_at` 回拨 31 天，再由服务端 cron 执行真实清理；驱动 jar 走 `ASSET_QA_PG_JDBC_JAR` 或 `~/.m2`。沙箱内 Node 无法管道捕获子进程输出（EPERM），工具以 `stdio: 'ignore'` + 退出码判定。
5. 路径零泄露复检：`--suite=pathLeak`（M2 新增接口在扫描面内）。
6. 桌面 E2E（1280/1440/1920 三档）：上传→筛选→拖拽上画布→生成自动入库→引用冲突删除提示→回收站还原→批量 ZIP 下载；本轮未执行（需前端 M2 就绪）。

**环境门禁（会导致 skip，不是后端缺陷）**：服务端未安装 FFmpeg → `FF-01` 返回 `424 FFMPEG_REQUIRED`；`GET /api/ai/media/models` 返回 `[]`（无媒体供应商）→ `GEN-02/03`、`FF-02` 无法实测自动入库链路。

## 7. 已知限制

- ZIP 读取器只支持 store/deflate（非 ZIP64、非加密）；后端若输出 ZIP64，`BDL-01` 会明确报「ZIP64 不支持」而不是误判为格式错误。
- 物理文件断言要求 `ASSET_TEST_DATA_DIR` 与服务端 `TOONFLOW_DATA_DIR` 指向同一目录；不一致时 `EXP-*` skip（不冒充通过）。
- 生成/FFmpeg 用例依赖真实供应商与 FFmpeg 安装；缺失时 skip 并在报告中注明，不得计入通过率分母之外。
- 导出/生成属异步链路，`pollGeneration` 最长等待 90s；超时按 skip 处理并记录探测结论。
