# M3 终局验收：测试方案与执行记录

分支 `feat/asset-library`；后端测试库唯一为远程 PostgreSQL `192.168.1.102:5432/toonflow`（严禁本机库）。

## 1. 环境闭环（M2 遗留 4 条跳过的关闭手段）

| 能力 | 做法 | 落点 |
| --- | --- | --- |
| FFmpeg | 解压 gyan.dev `ffmpeg-release-essentials` 静态包，取 `ffmpeg.exe`/`ffprobe.exe` 落到 `{TOONFLOW_DATA_DIR}/ffmpeg/win32-x64/`（`FfmpegCatalog.java:88` 按 `platform-arch` 解析） | `/api/ffmpeg/status` 变为 available |
| 真实可解码短片 | `fixtures/qaClip.mp4`（1s/96x96/H.264，8.2KB） | GEN-02/03、FF-01/02 不再依赖伪 mp4 |
| Mock 声明式媒体供应商 | `tools/mockMediaServer.mjs`（PNG/MP4 直出）+ `POST /api/providers/media/add` | 模板模型键必须是 `type`（image/video），不是 `mediaType` |
| Mock LLM（Agent 链路） | `tools/mockLlmServer.mjs`（OpenAI 兼容，`/v1/chat/completions` 流式 tool_call） | 服务器需 `toonflow.media.allow-private-network=true` |
| 供应商配置落库 | `tools/seedLanguageProvider.java`（最小 SQL upsert，`ai_language_provider` 复合主键 user_id+provider_id） | 仅测试环境，鉴权仍走服务端 |

Mock 服务独立进程，需与应用同机可访问：

```powershell
node qa/assetLibrary/tools/mockMediaServer.mjs   # 4599
node qa/assetLibrary/tools/mockLlmServer.mjs     # 4600
```

## 2. 套件清单（14 套 / 114 用例 + 桌面 E2E 30 条）

| 套件 | 用例 | 覆盖 |
| --- | --- | --- |
| rbac | RBAC-01..09 | 401 全接口、跨用户 403、非成员 403、editor 禁彻底删除、路径零泄露 |
| canvas | CAN-01..10、DOC-01..05 | 画布/文档 CRUD、409 ESTALE、最后一张画布 400、全文检索 |
| upload | UP-01..14 | 图片/视频/音频、去重、413、415、Range 206、截帧 `video_frame`+`sourceVideoAssetId` |
| folders | FLD-01..10 | 5 层边界/第 6 层 400、dissolve/trash、orphan 探测 |
| tags | TAG-01..09 | 预设禁改删 403、自定义 CRUD、多维筛选 |
| transfer | TRF-01..04 | 跨库独立性、仅继承 preset 标签 |
| batchDownload | BDL-01..08 | 批量 ZIP、去重、回收站排除 |
| mediaIngest | GEN-01..03、FF-01..02、THM-01..02 | 生图/生视频/FFmpeg 入库、`generationMeta`、`final_cut`、`.webp` 首帧 |
| trashExpiry | EXP-01..03 | 软删除不减引用、彻底删除释放、30 天过期自动清理 |
| perf | PERF-01..05 | 1000 条目录/检索/批量门槛 |
| legacy | LEG-01..04 | 旧 `/api/workspaces/files/*`、`/api/assets/list|read|save` 下线（404/405） |
| agent | AGT-01..05 | 工具 schema 语义化、按标签检索、建/编辑文档（revision 乐观锁）、入参零物理路径、`readOnly` 拦截写工具 |
| legacyMigration | MIG-01..06 | 存量迁移：画布/文档/项目与个人资产入库、画布素材引用回填、幂等重跑不重复、迁移后可回收站/可检索 |
| pathLeak | LEAK-01..05 | 全量累积零泄露门禁 |

## 3. 执行命令

```powershell
$env:TOONFLOW_DB_PASSWORD='<DB_PASSWORD>'
$env:TOONFLOW_DATA_DIR="$env:TEMP\toonflow_qa_data"
$env:ASSET_QA_MOCK_MEDIA_URL='http://127.0.0.1:4599'
$env:ASSET_QA_MOCK_LLM_URL='http://127.0.0.1:4600'
$env:ASSET_QA_EXPIRY_SWEEP_MS='10000'   # 需服务端 cron */10 * * * * *
$env:ASSET_QA_PERF='1'
node qa/assetLibrary/run.mjs
```

服务端启动参数（本机实测）：

```
TOONFLOW_DB_PASSWORD=<DB_PASSWORD>
TOONFLOW_DATA_DIR=%TEMP%\toonflow_qa_data
TOONFLOW_ASSETS_TRASH_CLEANUP_CRON='*/10 * * * * *'
TOONFLOW_MEDIA_ALLOWPRIVATENETWORK=true
```

## 4. 结果（终局）

- API 全量：`reports/m1mxlwakbon90a.json` — **14 套件、114 用例，通过 114、失败 0、跳过 0；路径零泄露 0 处**，总耗时 64.8s（PERF-01 116ms、PERF-02 90ms、PERF-03 38ms、PERF-04 113ms）。
- 桌面 E2E：`reports/e2e-e2e_mxlw21b5wn8v.json` — **1280×800 / 1440×900 / 1920×1080 各 10/10，合计 30/30**；每个视口独立抓包，URL、响应体、`Set-Cookie` 与页面文本零泄露（`leaks: []`）。
- M2 遗留 4 条跳过已全部关闭：GEN-02/03、FF-01/02 全绿；UP-13 截帧字段（`sourceType=video_frame` + `sourceVideoAssetId`）实测通过。
- 修复红线 D-01：FFmpeg SSE `start` 帧回吐绝对路径 → `FfmpegExecuteController` 增加 `sanitizeArgs` 脱敏（工作根替换为 `.`，残留绝对路径替换为 `<data>`）。
- 环境侧两处非产品缺陷已排除：① QA 数据目录被系统清理后，历史 `storage_object` 行仍指向已删除文件，导致同内容视频去重命中孤儿对象（`THM-01` 曾 404）→ 视频样本改为追加 `free` 盒保证每次唯一；② 报告目录按脚本位置解析，避免不同工作目录下生成重复层级。

## 5. 已关闭的裁定项

1. **A29 只读模式**：后端已接受 `/api/agent` 请求体 `readOnly: true` 并透传到工具上下文，AGT-05 验证「查询类工具可用、写类工具被拦截且零副作用」。
2. **A30 存量迁移触发器**：已提供 `POST /api/admin/assets/migration`（admin-only，`force` 可选）与启动期 `ApplicationRunner`（`toonflow.assets.auto-migrate-on-startup` 默认 true），MIG-01..06 覆盖幂等重跑与引用回填。
3. **Agent 语义化工具 E2E**：由本地 Mock LLM（OpenAI 兼容）驱动 AgentScope，真实走「工具选择 → 工具调用 → 结果入库」，未 Mock 后端、未直连改业务数据。

## 6. 桌面浏览器 E2E（新增）

```powershell
node qa/assetLibrary/e2e/desktopE2E.mjs                 # 三个视口依次执行
node qa/assetLibrary/e2e/desktopE2E.mjs --viewport=1440 # 单视口
node qa/assetLibrary/e2e/desktopE2E.mjs --headed        # 可视化调试
```

覆盖：登录（HashRouter `/#/login`）→ 个人资产上传图片 → 搜索过滤 → 新建子文件夹并上传视频 → 批量移入回收站（校验「剩余 N 天」）→ 卡片内联还原 → 页面文本零泄露 → 网络抓包零泄露 → 控制台无 error → 项目工作台「项目资产」页签可取用，并在 1280/1440/1920 三档断言无横向溢出。
