# 资产库 M1+M2 自动化验收（qa/assetLibrary）

TakeOne 资产库重构（`feat/asset-library`）M1+M2 阶段的接口级验收脚本。零依赖，只用 Node 24 原生 `fetch`/`FormData`/`Blob`，**不是**项目测试模块：不新增 `*.test.*`、不引入测试框架、不进构建与 CI。

- M1 用例矩阵与契约歧义：见 [`testPlan.md`](./testPlan.md)；M2 计划与矩阵：见 [`m2Plan.md`](./m2Plan.md)
- 入口：`run.mjs`；套件：`suites/*.mjs`；公共库：`lib/*.mjs`

套件一览（11 个，97 条用例）：`rbac`(9)、`canvas`(15)、`upload`(12)、`folders`(10)、`tags`(9)、`transfer`(14)、`batchDownload`(8)、`mediaIngest`(7)、`trashExpiry`(3)、`perf`(5，默认关闭)、`pathLeak`(5，终局门禁)。

## 1. 前置条件

1. `apps/server` 已启动并可访问（默认 `http://127.0.0.1:3000`）。
2. 数据库指向远程服务器，**严禁本机库**：

```powershell
# 建议专用测试库，不污染 toonflow 真实配置
$env:TOONFLOW_DB_URL       = "jdbc:postgresql://192.168.1.102:5432/toonflow_asset_test"
$env:TOONFLOW_DB_PASSWORD  = "<DB_PASSWORD>"
$env:TOONFLOW_DATA_DIR     = "../../data"
```

3. Node ≥ 24（`node -v` 应为 `v24.x`）。仓库默认包管理器是 bun，本脚本**不依赖 pnpm/bun 脚本**，直接 `node` 运行。

## 2. 运行

```powershell
# 列出套件
node qa/assetLibrary/run.mjs --list

# 全量跑（含路径零泄露终局门禁）
node qa/assetLibrary/run.mjs

# 只跑指定套件（pathLeak 自动排到最后）
node qa/assetLibrary/run.mjs --suite=rbac,upload

# 保留夹具便于人工排查（不删测试项目与回收站）
node qa/assetLibrary/run.mjs --keep

# 换目标地址 / 加大超时（上传 51MB 用例需要充足时间）
node qa/assetLibrary/run.mjs --base-url=http://127.0.0.1:3000 --timeout=180000

# M2：物理文件类用例需与服务端共享数据目录（值必须等于服务端 TOONFLOW_DATA_DIR）
$env:ASSET_TEST_DATA_DIR = "D:\data\toonflow"
node qa/assetLibrary/run.mjs --suite=trashExpiry

# M2：性能门槛（造 1000 条资产，请用独立测试库或压测后清理）
$env:ASSET_QA_PERF = "1"
node qa/assetLibrary/run.mjs --suite=perf
```

> 在仓库根目录执行。`qa/assetLibrary/lib/context.mjs` 会在空库时自注册首管理员并自建 5 个测试身份；已有用户库时用下面的管理员变量提供凭据。

## 3. 环境变量

| 变量 | 默认 | 说明 |
| --- | --- | --- |
| `ASSET_TEST_BASE_URL` | `http://127.0.0.1:3000` | 被测后端地址 |
| `ASSET_TEST_RUN_ID` | 自动生成 | 夹具前缀；固定它可复现同一批资源名 |
| `ASSET_TEST_PASSWORD` | `QaPassw0rd!23` | 所有测试身份的密码（8–72 位） |
| `ASSET_ADMIN_USER` / `ASSET_ADMIN_PASSWORD` | 空 | 已有用户库时的管理员账号，用于创建测试身份 |
| `ASSET_TEST_SUITE` | 空 | 等价于 `--suite=`，逗号分隔 |
| `ASSET_TEST_TIMEOUT_MS` | `120000` | 单请求超时 |
| `ASSET_TEST_REPORT_DIR` | `qa/assetLibrary/reports` | 报告 JSON 输出目录 |
| `ASSET_TEST_FAIL_FAST` | `0` | `1` 时首个失败即停止 |
| `ASSET_TEST_DATA_DIR` | 空（回退 `TOONFLOW_DATA_DIR`） | 服务端数据目录，用于核对对象物理文件（`objects/<aa>/<bb>/<sha>`）；为空时物理类用例 skip |
| `ASSET_QA_MAX_IMAGE_BYTES` | `52428800` | 对齐 `toonflow.assets.max-image-bytes`，413 用例按其 +1 字节造样本 |
| `ASSET_QA_MAX_BATCH_DOWNLOAD` | `100` | 批量下载上限；BDL-03 用 101 个**不同** id 触发（后端先去重再计数） |
| `ASSET_QA_TRASH_RETENTION_DAYS` | `30` | 服务端保留期常量；EXP-03 据此把 `deleted_at` 回拨 `保留期+1` 天 |
| `ASSET_QA_EXPIRY_SWEEP_MS` | `0` | 清理 cron 间隔（毫秒），>0 才执行 EXP-03；用 `TOONFLOW_ASSETS_TRASH_CLEANUP_CRON="*/10 * * * * *"` 启动后端 |
| `ASSET_QA_DB_URL` / `ASSET_QA_DB_USER` / `ASSET_QA_DB_PASSWORD` | 远程测试库 / `root` / 空 | EXP-03 回拨 `deleted_at` 用；密码留空则该用例 skip |
| `ASSET_QA_PG_JDBC_JAR` | 空（自动搜 `~/.m2`） | EXP-03 调起 `tools/backdateTrash.java` 所需驱动 |
| `ASSET_QA_PERF` / `ASSET_QA_PERF_COUNT` | 空 / `1000` | 开启性能套件与造数规模 |
| `ASSET_QA_MOCK_MEDIA_URL` | 空 | `tools/mockMediaServer.mjs` 地址（默认 `http://127.0.0.1:4599`）；开启 GEN-01..03 与 FF-01/02 |
| `ASSET_QA_MOCK_LLM_URL` | 空 | `tools/mockLlmServer.mjs` 地址（默认 `http://127.0.0.1:4600`）；开启 AGT-01..05 |

## 4. 退出码与产物

| 退出码 | 含义 |
| --- | --- |
| `0` | 全部用例通过（SKIP 不计失败）且零路径泄露 |
| `1` | 有用例失败，或检出路径泄露 |
| `2` | 参数错误 |
| `3` | 夹具准备失败（后端不可达、账号不可用、注册关闭且无管理员） |

报告：`qa/assetLibrary/reports/<runId>.json`，含 `mode`（`bootstrap-admin` / `admin` / `self-register`）、逐用例 `status/ms/error`、`leaks` 明细、耗时与汇总。`reports/` 已 gitignore。

## 5. 夹具与清理

- 每个身份一个 `ApiClient`（独立会话 Cookie），身份：`owner`（项目 owner）、`manager`、`editor`、`stranger`（非成员）、`other`（另一个普通用户，用于跨用户越权）。
- 一个测试项目 `QA-<runId>`，owner 建、manager/editor 入组。
- 结束时删除该项目（项目目录 + 记录），并清空各身份个人回收站；`--keep` 可跳过。
- 全部资源名带 `runId` 前缀，可对同一测试库重复执行而互不干扰。

## 6. 路径零泄露断言

`lib/leak.mjs` 对**每个**响应（含 4xx/5xx、响应头、原始文本）做递归扫描，命中即计入 `leaks` 并使进程退出码为 1：

- 值特征：`data/workspaces`、`data/objects`、`data/users`、`objects/<xx>/<xx>/`、`C:\`、UNC、`/var/ /home/ /Users/ /tmp/`、`.tmp`、`file://`、`TOONFLOW_DATA_DIR`、`.toonflow`、`storageKey/objectKey/realPath`。
- 键名：`path`、`realPath`、`storageKey`、`objectKey`、`directory` 等 13 个。
- 例外：旧 workspace 契约的 `ProjectView.path/directory` 在 `context.mjs` 里显式 `allowLeak` 豁免（属 `docs/apiContract.md` §1.2 合法字段，不在资产库红线内）。

新增接口时，只要走 `ApiClient`，扫描自动生效；`suites/06_pathLeak.mjs` 额外对 15 个错误分支与 11 个成功响应做独立复核，并校验扫描规则本身（正样本必命中、负样本必干净）。

## 7. 桌面浏览器 E2E（`e2e/desktopE2E.mjs`）

```powershell
node qa/assetLibrary/e2e/desktopE2E.mjs                  # 1280/1440/1920 依次跑
node qa/assetLibrary/e2e/desktopE2E.mjs --viewport=1920  # 单视口
node qa/assetLibrary/e2e/desktopE2E.mjs --headed         # 可视化
```

- 前置：前端 dev server（默认 `http://127.0.0.1:5173`，`ASSET_QA_WEB_URL` 可改）、后端 `ASSET_TEST_BASE_URL`、Mock LLM 与媒体服务；Chromium 可执行文件优先取 `ASSET_QA_CHROMIUM`，否则用本机 Playwright 缓存。
- 账号：每个视口注册独立账号（`qa_<runId>_<width>`），并通过 `tools/seedLanguageProvider.java` + `PUT /api/settings/save` 写入可用模型与 `helloCompleted`，以便直接登录而非走引导页。
- 断言：登录、无横向溢出、上传图片、搜索过滤、建子文件夹并上传视频、批量移入回收站（剩余天数）、卡片内联还原、页面文本零泄露、网络抓包零泄露（URL + 响应体 + `Set-Cookie`）、控制台无 error、项目工作台「项目资产」页签可取用。
- 产物：`reports/e2e-<runId>.json`（逐视口用例结果与 `leaks`）。

## 8. 已知限制

- 缩略图仅校验 M1 回退与 M2 webp 命中，不校验转码质量与首帧正确性。
- 性能套件默认关闭；`PERF-*` 阈值由测试侧定义（Spec 尚未收录，见 `m2Plan.md` A22）。
- 生成/FFmpeg 用例依赖本机 FFmpeg 静态包与本地 Mock 供应商，缺失时 SKIP 并在报告注明探测结论；`m3Plan.md` §1 记录安装位置。
- `lib/zip.mjs` 只解析 store/deflate，不支持 ZIP64 与加密 ZIP；后端输出 ZIP64 时明确报错。
- 并发仅覆盖画布/文档「同 revision 双请求」竞态与批量上传造数，不做容量/洪峰压测。
- `assetCount`、`remainingDays` 等派生值按响应声明断言，不做跨服务端时钟的边界推演。
- 契约歧义（深度口径、413 归属、`folderId=root` 等 15 条）见 `testPlan.md` §4；裁定后先改脚本再实测。
