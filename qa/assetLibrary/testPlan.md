# TakeOne 资产库 M1 测试方案

> 分支 `feat/asset-library`，覆盖 `docs/assetLibrarySpec.md` §4.1（API 契约与核心业务）与 §4.2（安全与权限矩阵）。
> 用例实现见同目录 `suites/*.mjs`，入口 `run.mjs`。共 **7 个套件 / 74 条用例**，其中 P0 红线 46 条。

## 1. 范围与不测项

**在范围内**：M1 新增/改动的 33 个接口——资产（列表/详情/更新/删除/内容/缩略图/上传/迁移/批量/引用检测）、回收站（列表/还原/彻底删除）、虚拟文件夹、标签、项目画布 CRUD、项目文档 CRUD，以及贯穿其中的鉴权、乐观锁、路径零泄露约束。

**不在范围内**：M1 之后的媒体生成落库、缩略图转码质量、前端交互与视觉、性能压测（并发仅覆盖双请求乐观锁竞态）、FFmpeg/媒体供应商链路。

## 2. 环境与前提

| 项 | 约定 |
| --- | --- |
| 后端 | `apps/server` 运行中，默认 `http://127.0.0.1:3000`（`ASSET_TEST_BASE_URL` 可改） |
| 数据库 | **仅** `192.168.1.102:5432`；建议独立测试库 `toonflow_asset_test`，用 `TOONFLOW_DB_URL` 指向，严禁本机库 |
| 账号 | 空库时脚本自注册首管理员并自建 5 个身份；已有用户库时提供 `ASSET_ADMIN_USER/ASSET_ADMIN_PASSWORD` |
| 浏览器 | 无关（本方案为接口级验收；桌面端 UI 验收另行安排） |
| 运行时 | Node ≥ 24（原生 `fetch`/`FormData`/`Blob`），零第三方依赖 |

夹具隔离策略：全部资源名带 `<runId>` 前缀（`ASSET_TEST_RUN_ID`，默认按时间生成），运行结束删除测试项目并清空个人回收站；不依赖任何 reset 接口，可对同一测试库重复执行。

## 3. 用例矩阵

### 3.1 安全与权限矩阵（`suites/00_rbac.mjs`，9 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| RBAC-01 | P0 | 未登录访问 33 个 M1 接口 | 全 401 且 `data.code=UNAUTHENTICATED` |
| RBAC-02 | P0 | 伪造 `takeOneSession` Cookie | 401，不下发业务数据 |
| RBAC-03 | P0 | 跨用户读他人个人资产（详情/内容/改名/删除/迁移） | 全 403 `FORBIDDEN_ROLE`，内容响应不返回文件字节 |
| RBAC-04 | P0 | 跨用户改/删他人文件夹与标签 | 全 403 |
| RBAC-05 | P0 | 上传时引用他人 folderId/tagIds | 400/403/404，不得静默落到他人作用域 |
| RBAC-06 | P0 | 非项目成员访问项目画布/文档/资产/文件夹/标签/回收站/checkRefs | 全 403 `FORBIDDEN_ROLE` |
| RBAC-07 | P0 | 非成员向项目上传/建目录/建标签/建画布 | 全 403 |
| RBAC-08 | P0 | 项目回收站彻底删除角色门禁 | `editor`→403；`stranger`→403；`owner`/`manager`→200 且 `deletedCount=1` |
| RBAC-09 | P1 | `editor` 创作与越权边界 | 可上传项目资产；拉成员 403 |

### 3.2 画布与文档（`suites/01_canvasDocument.mjs`，15 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| CAN-01 | P0 | 项目初始画布与列表字段 | ≥1 张，`revision` 为 64 位小写 hex |
| CAN-02 | P0 | 创建画布 + 详情 | 字段完整、`content` 回读一致 |
| CAN-03 | P0 | 保存画布 | 成功且 `revision` 变化 |
| CAN-04 | P0 | 过期 revision 保存 | 409 `ESTALE` |
| CAN-05 | P0 | 同 revision 并发保存 | 一成一败（200 / 409） |
| CAN-06 | P1 | 缺 `expectedRevision` | 400 |
| CAN-07 | P1 | 重命名 / 重名 | 200；重名 409 `EEXIST` |
| CAN-08 | P1 | 复制画布 | 名称含「副本」，内容一致 |
| CAN-09 | P0 | 删除最后 1 张画布 | 400 `LAST_CANVAS_FORBIDDEN`，数量不变 |
| CAN-10 | P1 | 删除非最后一张 / 不存在的画布 | 200 / 404 `ENOENT` |
| DOC-01 | P0 | 创建文档 + 详情 | `docType`、`revision`、`excerpt` |
| DOC-02 | P0 | 文档全文检索 | 命中标题；无关关键词 0 条 |
| DOC-03 | P0 | 保存 / 过期 revision | 成功；409 `ESTALE` |
| DOC-04 | P1 | 重名 / 重命名 / 删除后读取 | 409 `EEXIST` / 200 / 404 |
| DOC-05 | P2 | 空标题、非法 `docType` | 400 |

### 3.3 资产上传与媒体传输（`suites/02_upload.mjs`，12 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| UP-01 | P0 | 上传图片 | `mediaType/byteSize/extension/sourceType` 正确，`contentUrl` 去路径化 |
| UP-02 | P0 | 上传视频、mp3、wav | `mediaType` 归类正确（`wav`→audio） |
| UP-03 | P0 | SHA-256 去重 | 两条记录、同一 blob；彻底删除一条后另一条内容字节完全一致 |
| UP-04 | P0 | 图片 51MB | 413 `PAYLOAD_TOO_LARGE` |
| UP-05 | P0 | GIF 内容声明 `.png` | 415 `UNSUPPORTED_MEDIA_TYPE` |
| UP-06 | P1 | `.exe` / 无扩展名 | 415 |
| UP-07 | P0 | `Range: bytes=0-9` / 尾部 `bytes=N-` | 206、`Content-Range` 精确、分片字节一致 |
| UP-08 | P1 | 越界 Range | 416 且 `Content-Range: bytes */<size>` |
| UP-09 | P1 | `If-None-Match` 命中强 ETag | 304 且空体 |
| UP-10 | P1 | 上传带 folderId/tagIds | 回显一致 |
| UP-11 | P1 | 不存在的 folderId | 404 `ENOENT` |
| UP-12 | P2 | 空文件 | 400 |

### 3.4 虚拟文件夹层级（`suites/03_folders.mjs`，10 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| FLD-01 | P0 | 逐层创建 5 层 | `depth` 1..5，树结构与列表一致 |
| FLD-02 | P0 | 创建第 6 层 | 400 `FOLDER_DEPTH_EXCEEDED`，父目录不受影响 |
| FLD-03 | P1 | 同级重名 / 名称含 `/` | 409 `EEXIST` / 400 |
| FLD-04 | P1 | 移动到自身后代 | 400，树不变 |
| FLD-05 | P0 | 非空目录未指定 mode | 400 `FOLDER_NOT_EMPTY`，目录仍在 |
| FLD-06 | P0 | `mode=dissolve` | 目录及其后代活跃资产统一移至 `parentId`；子目录级联删除；父目录保留 |
| FLD-07 | P0 | `mode=trash` | 目录内活跃资产进回收站，目录级联删除 |
| FLD-08 | P1 | 空目录删除 / 重复删除 | 200 / 404 |
| FLD-09 | P2 | 非法 mode | 400 |
| FLD-10 | P1 | `assetCount` 同步 | 0→1→0 |

### 3.5 标签与多维筛选（`suites/04_tags.mjs`，9 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| TAG-01 | P0 | 预设 5 标签 | `presetKey` 集合 = 角色/场景/道具/分镜/成片 |
| TAG-02 | P0 | 改 / 删预设标签 | 403 `PRESET_TAG_READONLY`，数据不变 |
| TAG-03 | P1 | 自定义标签与预设重名 | 409 `EEXIST` |
| TAG-04 | P1 | 自定义标签 CRUD | 名称/颜色可改，删除后不可见 |
| TAG-05 | P1 | 非法 scope / 项目作用域缺 projectId | 400 |
| TAG-06 | P0 | 多维组合筛选 | 关键词作用域内：类型、文件夹、`root`、单/多标签 AND、预设标签、四维组合、错关键词 7 组断言 |
| TAG-07 | P1 | 未知 tagId | 200 且 0 条（不得 5xx） |
| TAG-08 | P0 | 分页信封与边界 | 字段 `{items,total,page,pageSize}`；`pageSize=101`/`page=0`/非法 `mediaType` → 400 |
| TAG-09 | P1 | 排序 | `name` 升序、`size` 降序、`newest/oldest` 200、非法 `sort` 400 |

### 3.6 跨库迁移 / 引用检测 / 回收站（`suites/05_transferRefsTrash.mjs`，14 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| TRF-01 | P0 | 个人库 → 项目库迁移 | 新记录、`sourceType=copied`、**仅继承 preset 标签**、自定义标签不复制 |
| TRF-02 | P0 | 源库删除不影响目标库 | 源软删+彻底删后，目标 `content` 200 且字节一致 |
| TRF-03 | P1 | 非法/无权限目标 | 非法 scope 400、缺 targetProjectId 400、他人项目 403/404 |
| TRF-04 | P1 | 回收站资产迁移 | 400 |
| REF-01 | P0 | checkRefs 检出画布引用 | `refCount=1`、`canvasId` 与 `nodeIds` 正确 |
| REF-02 | P0 | 删除画布后 | `refCount=0` |
| REF-03 | P1 | checkRefs 缺参 | 400 |
| TRS-01 | P0 | 软删除进回收站 | 主列表消失、回收站出现、`remainingDays=30`、重复软删幂等 |
| TRS-02 | P0 | 回收站信封 | 与 `GET /api/assets` 字段完全一致 |
| TRS-03 | P1 | 回收站内读取/编辑 | 详情与内容可读、`X-TakeOne-Asset-Deleted: true`、PATCH 400 |
| TRS-04 | P0 | 还原 | 回原 `folderId`，`deletedAt=null` |
| TRS-05 | P0 | 原目录已删 | 回根目录（`folderId=null`）并出现在 `fallbackToRootIds` |
| TRS-06 | P0 | 彻底删除 | `deletedCount=1`，详情 404，回收站 `total` 回落 |
| TRS-07 | P1 | `emptyAll` 清空 | 缺参 400；清空 `deletedCount≥1` |

### 3.7 路径零泄露（`suites/06_pathLeak.mjs`，5 条）

| ID | 优先级 | 用例 | 判定要点 |
| --- | --- | --- | --- |
| LEAK-01 | P0 | 15 个错误分支探针（404/400/415/416/403） | 响应体/头不含磁盘路径特征 |
| LEAK-02 | P0 | 11 个成功响应 | 不含 `path/realPath/storageKey...` 键，也不含路径字面量 |
| LEAK-03 | P0 | 错误信封 | 不含堆栈、SQL、`com.toonflow.server`、`jdbc:`；`code`/`message` 字段齐备 |
| LEAK-04 | P1 | 扫描规则自检 | 6 个正样本必命中、4 个负样本必干净（防规则空转） |
| LEAK-05 | P0 | 终局门禁 | 全轮累积 0 处泄露 |

扫描规则（`lib/leak.mjs`）：`data/workspaces`、`data/objects`、`data/users`、`objects/<xx>/<xx>/` 分片路径、盘符路径、UNC、`/var/ /home/ /Users/ /tmp/`、`.tmp`、`file://`、`TOONFLOW_DATA_DIR`、`.toonflow`、`storageKey/objectKey/realPath` 等 17 条正则 + 13 个禁止键名。**`ProjectView.path/directory` 属旧 workspace 契约（§1.2 合法字段），脚本按白名单豁免，不计入资产库红线**。

## 4. 契约歧义与待裁定项

按影响排序，每条都附「脚本当前假设」——裁定后我按结论一次性改脚本再实测。

| # | 歧义 | 脚本当前假设 | 若不成立的影响 |
| --- | --- | --- | --- |
| A1 | **深度口径**：根目录算第 0 层还是第 1 层？「第 5 层成功、第 6 层失败」中的层号基准 | 顶层目录 `depth=1`，允许到 `depth=5` | 若顶层为 0，FLD-01/FLD-02 整体偏移 1 层，需改断言 |
| A2 | **50MB 上限的归属**：业务校验（`PAYLOAD_TOO_LARGE`）还是容器/multipart 上限（无 `data.code`）？`spring.servlet.multipart` 当前 520MB | 业务校验，413 带 `data.code` | 若走 multipart，413 无 code，UP-04 的 `code` 断言失败 |
| A3 | **415 的判定顺序**：扩展名白名单 vs 魔数。未知扩展名（如 `.exe`）期望 415 还是 400？ | `.exe`/无扩展名 → 415；扩展名合法但魔数不符 → 415 | 若未知扩展名返回 400，UP-06 需放宽为 400/415 |
| A4 | **`folderId=root`** 是否为合法保留字，还是必须传空/不传表示根？ | 保留字 `root` 表示根目录 | 若未实现，TAG-06 的「根目录筛选」需改为不传 folderId |
| A5 | **dissolve 的「空子目录」判定**：子目录里只有回收站资产（活跃为空）是否算空、可否级联删除？（读码现状：非空判定只统计活跃资产 `activeAssetCount`） | 仅看活跃资产，视为空并删除 | 否则 FLD-06 需调整断言 |
| A6 | **transfer 返回体**：是新的 `AssetItemVO` 还是 `{assetId}`？ | 返回 `AssetItemVO`（用于断言 preset 继承） | 若只回 id，TRF-01 需改为再 GET 详情 |
| A7 | **transfer 后源资产去向**：复制保留（脚本假设）还是移动？ | 源保留，目标为独立副本 | 若为移动，TRF-02 语义改为「源已不存在」 |
| A8 | **checkRefs 未知 assetId**：404 还是 200 + `refCount=0`？ | 未断言（REF-03 只测缺参） | 建议统一 200 + 0，便于批量查询 |
| A9 | **editor 的项目资产写权限**：`editor` 是否允许上传/删除项目资产？（仅明确禁止彻底删除） | 允许上传，禁止彻底删除与成员管理 | 若 editor 不可上传，RBAC-09 与 RBAC-08 的夹具需改用 owner 造数据 |
| A10 | **分页越界处理**：`pageSize=101`、`page=0` 是 400 还是自动 clamp？读码现状：**clamp**（`pageSize` 夹到 1..100，`page` 夹到 ≥1） | 已改为断言 clamp（TAG-08）；若裁定应为 400，我改回并请后端补校验 | 契约若写 400 则当前实现不合规，属缺陷 |
| A11 | **回收站内内容的可读性**：软删除后 `GET /content` 是否仍 200？回收站预览依赖它（读码现状：200 + ETag + `X-TakeOne-Asset-Deleted: true`） | 200 + 该响应头（TRS-03 双断言） | 若改为 404/410，TRS-03 需改为断言拒绝并说明前端预览方案 |
| A12 | **`remainingDays` 取整与时区**：删除当天算 30 还是 29？按哪个时区切日？ | 刚删除即 30（`ceil`，Asia/Shanghai） | 若用 `floor` 或 UTC，边界会抖动为 29，TRS-01 需放宽为 29/30 |
| A13 | **去重后的对象生命周期**：两条记录共享 blob，彻底删除一条是否触发引用计数回收？ | 共享且不误删（UP-03 断言另一条仍完整） | 若实现为「删一条即删 blob」，属缺陷，需后端修 |
| A14 | **401 的错误信封**：SessionCookieInterceptor 直接返回 `{code:UNAUTHENTICATED}`，是否保证 HTTP 401 而非 200+信封？ | HTTP 401 | 若为 200 信封，RBAC-01/02 全红 |
| A15 | **项目初始画布**：创建项目是否自动生成 1 张默认画布？（读码现状：`ProjectCanvasService` 只在 `create` 时插入，项目创建不建画布） | 不再假设自动生成：CAN-01 发现空列表即补建 1 张，CAN-09 仍可测「最后一张」 | 若产品要求新建项目自带画布，需后端在项目创建事务内补建，否则前端工作台首屏可能空画布 |
| A16 | **dissolve / trash 的后代目录级联**：v1.0.1 契约要求「级联删除空子目录」，但读码现状 `deleteFolder` 只删被点目录自身，后代目录仅被解绑（父 id 指向已删目录，树形列表因 `buildTree` 只从 `parentId=null` 起挂而不可见，DB 里留下孤儿行） | 按契约断言级联删除：FLD-06/FLD-07 在删除后按 leaf/inner 的 id 再删一次，要求 404 | 这正是我预判会红的点：孤儿目录仍可被上传/改名命中，属数据一致性缺陷，建议后端改为「子树整体删除」或「后代重挂到 parentId」 |
| A17 | **上限常量未进契约**：`MAX_PAGE_SIZE=100`、`MAX_BATCH_SIZE=200` 只存在于服务端常量，契约 §4.1/§4.2 未声明 | 脚本按 100/200 断言边界 | 建议写入契约，否则前端分页器与批量上限会各写一套魔数 |

## 5. 可测试性建议

1. **错误码全覆盖**：`401/403/404/409/413/415` 一律带 `data.code`（当前 413 若走 multipart 则缺失），机器断言才能稳定。
2. **上限可配置**：`toonflow.asset.max-image-bytes` 之类做成配置项，测试环境调到 1MB，413 用例从「发 51MB」降到毫秒级；否则每次跑都要构造 51MB 请求体。
3. **`/api/assets/checkRefs` 支持批量上限**（如 100 个 id/次）并在响应里回未知 id，便于前端批量校验与测试断言。
4. **`GET /api/assets/{id}` 增加 `contentSha256`**：去重、迁移、还原三条链路都能直接比对内容身份，避免脚本下载全量字节。
5. **回收站与主列表共用同一分页封装**（v1.0.1 已定），建议同时共用 `sort` 白名单，避免两处语义漂移。
6. **时间字段统一 ISO-8601 带时区**（`2026-12-13T05:30:45Z`），并在响应里给 `serverTime`，便于 `remainingDays` 边界断言。
7. **`upload` 支持幂等键**（`Idempotency-Key`）可让「双击上传/断线重传」用例具备确定性，避免依赖 SHA-256 去重语义推断。
8. **测试库隔离**：本方案不引入任何 reset/seed 接口，靠 `runId` 前缀 + 运行后清理实现可重复执行——请保持「项目删除会连带清理目录与记录」的行为不被改动。

## 6. 实测结果（后端 M1 / Spec v1.0.2，2026-12-13）

**环境**：`apps/server` 本地 `mvn -DskipTests package` 产物（JDK 21.0.8），`TOONFLOW_DB_URL` 指向远程 `192.168.1.102:5432/toonflow`（未起任何本机库），`TOONFLOW_DATA_DIR=%TEMP%\toonflow_qa_data` 隔离数据目录，端口 3000。

**结论**：`node qa/assetLibrary/run.mjs` → **74/74 通过，退出码 0，路径零泄露 0 处**；报告 `qa/assetLibrary/reports/m1mxlfcqwi4br0.json`。

| 套件 | 用例 | 结果 |
| --- | --- | --- |
| rbac | 9 | 全通过（401 全覆盖、跨用户 403、非成员 403、editor 彻底删除 403） |
| canvas | 15 | 全通过（409 ESTALE/EEXIST、400 LAST_CANVAS_FORBIDDEN、全文检索） |
| upload | 12 | 全通过（413/415、SHA-256 去重、206/416/304） |
| folders | 10 | 全通过（5 层边界、FOLDER_DEPTH_EXCEEDED、dissolve/trash 级联） |
| tags | 9 | 全通过（预设只读 403、多维筛选、分页 clamp） |
| transfer | 14 | 全通过（transfer 仅继承 preset、checkRefs、回收站全链路） |
| pathLeak | 5 | 全通过（含规则自检与终局门禁） |

**歧义裁定回填**：A10 分页越界确认为 clamp（`pageSize` 夹 1..100、`page` 夹 ≥1）；A11 回收站内容仍 `200` 且带 `X-TakeOne-Asset-Deleted: true`；A15 创建项目**不**自动建画布（CAN-01 已改为空列表补建）；A16 级联删除在 v1.0.2 已实现（FLD-06/07 的孤儿目录探测均按预期 404）；A2/A3/A14 均按「业务校验带 `data.code`」实现。

**首轮实测暴露的脚本侧缺陷（已修）**：① `lib/context.mjs` 添加成员少了 `/projects` 段，导致夹具准备 404；② `06_pathLeak.mjs` 误引用未导出的 `VALUE_PATTERNS`，现已在 `lib/leak.mjs` 导出；③ 泄露扫描把参数校验信封里的 `data[0].path`（JSON 字段路径数组）误判为磁盘路径，已改为「`path`/`directory` 仅在取值本身是路径字符串时才判违规」。

**遗留观察**：UP-04 每轮需构造 51MB 请求体（服务端暂无上限配置项）；`MAX_PAGE_SIZE=100` / `MAX_BATCH_SIZE=200` 仍未写入契约。
﻿
---

## 8. M2 阶段（v1.1.0）追加说明

M2 计划、23 条新增用例与 7 项待裁定歧义（A18–A24）见 [`m2Plan.md`](./m2Plan.md)。本节只记录与 M1 结论的差异：

- **CAN-01 语义变更**：由「新建项目画布列表为空」改为「新建项目自带 1 张 `画布 1`」（Spec v1.1.0 §4.1 L169）。当前 M1 后端未实现，故该条为红；其余 14 条画布/文档用例保持全绿。
- **UP-03 增补断言**：`AssetItemVO.contentSha256`（Spec §4.2 L199）为 64 位小写 hex 且等于本地 SHA-256。当前 M1 VO 无此字段，故为红。
- **UP-04 改为配置驱动**：以 `ASSET_QA_MAX_IMAGE_BYTES` 造「上限 + 1 字节」，不再硬编码 50MB（Spec §3 L142-144）。
- **预跑基线（2026-12-13，M2 未合入）**：97 条用例 → 通过 76、失败 12、跳过 9、路径零泄露 0 处，报告 `reports/m1mxlg19exxhq2.json`。12 条失败全部指向 M2 缺口（CAN-01、UP-03、BDL-01..08、GEN-01、FF-01），无 M1 回归；9 条跳过为 `EXP-03`（需 retention=0 服务端）与 `PERF-01..05`（默认关闭）及生成链路缺供应商的 3 条。
- **新增可测试性设施**：`lib/zip.mjs`（零依赖 ZIP 校验器，含 CRC32/长度校验，拒绝 ZIP64 与加密包）、`lib/harness.mjs` 的 `assert.skip()`（SKIP 单列，不计通过）、`lib/fixtures.mjs` 的 `oversizedImage/oversizedVideo`（按服务端上限造样本）。
- **物理文件断言前提**：`EXP-*` 需 `ASSET_TEST_DATA_DIR` 与服务端 `TOONFLOW_DATA_DIR` 指向同一目录，否则 skip 而非通过。
- **M2 实测（2026-12-13，M2 后端）**：97 条 → **通过 93、失败 0、跳过 4、路径零泄露 0 处**，报告 `reports/m1mxljytbeebe4.json`。M1 遗留的两条红（`CAN-01` 默认画布、`UP-03` `contentSha256`）已转绿；`batchDownload` 8 条、`perf` 5 条、`EXP-03` 过期清理全部实测通过（1000 条夹具下列表 148ms、筛选 83ms、checkRefs 25ms）。4 条跳过均为环境门禁：服务端未装 FFmpeg（`424 FFMPEG_REQUIRED`）与无媒体供应商（`GET /api/ai/media/models` 返回 `[]`）。
- **M2 歧义补充（A25–A28）**：A25 `batchDownload` 未排除回收站资产（与「已删除详情可读」一致，`BDL-07` 按现状锁 200）；A26 批量接口上限按去重后计数；A27 FFmpeg `requestId` 实为 UUID 形态；A28 `/api/ai/media/generate` 业务错误在 `body.code`、HTTP 恒 200。详见 [`m2Plan.md`](./m2Plan.md) 第 4 节。
