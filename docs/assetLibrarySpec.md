# TakeOne 资产库重构技术规范与多 Agent 协同契约（Spec v1.0）

> **状态**：生效中（`feat/asset-library` 分支协同唯一技术基准，M1/M2 已验收通过，M3 终局收口补丁 v1.2.1）
> **产品基准**：[`docs/assetLibraryPrd.md`](assetLibraryPrd.md)
> **架构与风格基准**：[`AGENTS.md`](../AGENTS.md)（严格遵守 TakeOne 品牌规范、前端小驼峰命名、仅桌面浏览器 Web 端、唯一远程 PostgreSQL `192.168.1.102:5432/toonflow` 约定）
> **协同角色**：
> - **编排者（Orchestrator）**：维护本规范与里程碑、拆解派发任务单、审核各方代码与测试报告并把关验收；
> - **后端（Gemini）**：负责 `apps/server`（Flyway `V5`、对象存储、REST API、媒体/FFmpeg 自动入库、Agent 工具语义化、存量迁移）；
> - **前端（Codex）**：负责 `apps/web`（去 `directory` 化路由与接口层、项目台个人资产库、工作台创作对象与资产库面板、详情抽屉、画布拖拽与节点资产选择器、回收站与冲突弹窗）；
> - **测试（DeepSeek）**：负责 API 契约测试、RBAC 越权与路径零泄露安全测试、前端 E2E 自动化验证、性能压测与存量迁移回归验收。

---

## 1. 全局硬性红线（所有 Agent 必读）

1. **彻底去路径化**：任何新增或改造的 REST 接口、Web 路由、前端状态、错误提示与 Agent 工具参数/返回值中，**绝对禁止**出现服务器物理目录 `directory`、绝对路径或相对文件路径 `path`。一切均以 `projectId`、`canvasId`、`docId`、`assetId`、`folderId`、`tagId` 逻辑标识寻址。
2. **品牌与命名规范**：
   - 用户可见文案一律使用 `TakeOne`，禁止出现旧品牌名；
   - 前端 `apps/web` 新建文件/文件夹/组件名/模板标签/Props/DOM 类名一律**小驼峰（lowerCamelCase）**，`.vue` 顺序严格为 `<template>` → `<script>` → `<style>`；
   - 后端 `apps/server` 遵循 Java `UpperCamelCase` 类名、小驼峰方法/字段名、`ApiResponse<T>` 统一响应信封与 `takeOneSession` Cookie 鉴权。
3. **设备范围**：仅面向 1280px–1920px 桌面浏览器，禁止编写任何手机端断点布局或桌面客户端代码。
4. **数据库唯一约定**：所有后端运行、迁移验证与集成测试一律只连接远程服务器 PostgreSQL（`192.168.1.102:5432/toonflow`），严禁启动或连接本机 Postgres/H2/SQLite。
5. **不擅自偏离契约**：如实现中发现本规范有缺失或冲突，必须先汇报编排者修订本文档后再改代码，禁止前后端私下约定字段。

---

## 2. 数据库模型与 Flyway `V5__assetLibraryAndObjects.sql`

> 文件路径：`apps/server/src/main/resources/db/migration/V5__assetLibraryAndObjects.sql`

### 2.1 `storage_object`（受管物理对象表）
用于内容去重与物理存储管理，前端永不直接感知 `storage_key`。
- `id VARCHAR(36) PRIMARY KEY`（UUID）
- `content_sha256 VARCHAR(64) NOT NULL UNIQUE`（SHA-256 十六进制小写）
- `storage_key VARCHAR(128) NOT NULL UNIQUE`（如 `ab/cd/<sha256>`，映射到 `data/objects/ab/cd/<sha256>`）
- `mime_type VARCHAR(128) NOT NULL`
- `extension VARCHAR(16) NOT NULL`（归一化小写，如 `png`、`mp4`、`mp3`，不含点号）
- `byte_size BIGINT NOT NULL CHECK (byte_size >= 0)`
- `width INTEGER`（图片/视频宽，可空）
- `height INTEGER`（图片/视频高，可空）
- `duration_ms BIGINT`（音视频时长毫秒，可空）
- `thumbnail_key VARCHAR(128)`（可选缩略图相对对象键，如 `thumb/ab/cd/<sha256>.webp`）
- `ref_count INTEGER NOT NULL DEFAULT 0 CHECK (ref_count >= 0)`（被未彻底删除的 `asset_item` 引用的次数；归零时由清理任务删除物理文件）
- `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`

### 2.2 `workspace_canvas`（逻辑画布表）
- `id VARCHAR(36) PRIMARY KEY`（UUID）
- `project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE`
- `name VARCHAR(120) NOT NULL`
- `content JSONB NOT NULL DEFAULT '{}'::jsonb`（完整画布节点/边/视口 JSON，其中媒体节点仅存 `assetId`）
- `revision VARCHAR(64) NOT NULL`（`content` 规范化序列化后的 SHA-256，用于乐观锁）
- `sort_order INTEGER NOT NULL DEFAULT 0`
- `created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `updated_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- 索引：`(project_id, updated_at DESC)`、`UNIQUE (project_id, name)`

### 2.3 `workspace_document`（逻辑剧本与文档表）
- `id VARCHAR(36) PRIMARY KEY`（UUID）
- `project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE`
- `title VARCHAR(160) NOT NULL`
- `doc_type VARCHAR(16) NOT NULL DEFAULT 'markdown'`（`CHECK (doc_type IN ('markdown', 'text'))`）
- `content TEXT NOT NULL DEFAULT ''`
- `revision VARCHAR(64) NOT NULL`（`content` UTF-8 字节的 SHA-256，用于乐观锁）
- `created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `updated_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- 索引：`(project_id, updated_at DESC)`、`UNIQUE (project_id, title)`

### 2.4 `asset_folder`（虚拟文件夹表）
- `id VARCHAR(36) PRIMARY KEY`（UUID）
- `scope VARCHAR(16) NOT NULL CHECK (scope IN ('project', 'personal'))`
- `project_id BIGINT REFERENCES workspace_project(id) ON DELETE CASCADE`（`scope='project'` 时必填，`scope='personal'` 时为 `NULL`）
- `owner_user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE`（`scope='personal'` 时必填，`scope='project'` 时为 `NULL`）
- `parent_id VARCHAR(36) REFERENCES asset_folder(id) ON DELETE CASCADE`（根目录子文件夹为 `NULL`）
- `name VARCHAR(80) NOT NULL`
- `depth INTEGER NOT NULL CHECK (depth BETWEEN 1 AND 5)`（**最大嵌套层级严格限制为 5 层**）
- `created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- 约束：
  - `CHECK ((scope = 'project' AND project_id IS NOT NULL AND owner_user_id IS NULL) OR (scope = 'personal' AND owner_user_id IS NOT NULL AND project_id IS NULL))`
  - 同一作用域同一 `parent_id` 下 `name` 唯一（处理 `parent_id IS NULL` 的部分唯一索引）。

### 2.5 `asset_item`（双层资产主表）
- `id VARCHAR(36) PRIMARY KEY`（UUID）
- `scope VARCHAR(16) NOT NULL CHECK (scope IN ('project', 'personal'))`
- `project_id BIGINT REFERENCES workspace_project(id) ON DELETE CASCADE`
- `owner_user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE`
- `folder_id VARCHAR(36) REFERENCES asset_folder(id) ON DELETE SET NULL`（根目录为 `NULL`）
- `object_id VARCHAR(36) NOT NULL REFERENCES storage_object(id)`
- `media_type VARCHAR(16) NOT NULL CHECK (media_type IN ('image', 'video', 'audio'))`
- `name VARCHAR(160) NOT NULL`（展示名称，不含强制扩展名）
- `source_type VARCHAR(24) NOT NULL DEFAULT 'upload'`（`CHECK (source_type IN ('upload', 'ai_generated', 'video_frame', 'ffmpeg_export', 'copied', 'migrated'))`）
- `generation_meta JSONB NOT NULL DEFAULT '{}'::jsonb`（结构：`{ prompt?, modelId?, providerId?, ratio?, resolution?, duration?, batchId?, sourceTaskId?, sourceVideoAssetId?, params? }`）
- `source_canvas_id VARCHAR(36)`（来源画布 ID，可空）
- `source_node_id VARCHAR(128)`（来源节点 ID，可空）
- `created_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `deleted_at TIMESTAMPTZ`（非空表示在回收站中，默认保留 30 天）
- `deleted_by BIGINT REFERENCES sys_user(id) ON DELETE SET NULL`
- `original_folder_id VARCHAR(36)`（删除前所属文件夹 ID，用于回收站还原）
- 索引：
  - `(project_id, deleted_at, media_type, created_at DESC)` WHERE `scope = 'project'`
  - `(owner_user_id, deleted_at, media_type, created_at DESC)` WHERE `scope = 'personal'`
  - `(folder_id)` WHERE `deleted_at IS NULL`
  - `(deleted_at)` WHERE `deleted_at IS NOT NULL`（供 30 天定时清理任务扫描）

### 2.6 `asset_tag` 与 `asset_item_tag`（业务标签表）
- `asset_tag`：
  - `id VARCHAR(36) PRIMARY KEY`
  - `scope VARCHAR(16) NOT NULL CHECK (scope IN ('preset', 'project', 'personal'))`
  - `project_id BIGINT REFERENCES workspace_project(id) ON DELETE CASCADE`
  - `owner_user_id BIGINT REFERENCES sys_user(id) ON DELETE CASCADE`
  - `name VARCHAR(40) NOT NULL`
  - `preset_key VARCHAR(32) UNIQUE`（仅 `scope='preset'` 使用，V5 迁移脚本预置 5 条记录：`character`→`角色`、`scene`→`场景`、`prop`→`道具`、`storyboard`→`分镜`、`final_cut`→`成片`）
  - `color VARCHAR(24)`（可选语义色值）
  - `created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()`
- `asset_item_tag`：
  - `asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE`
  - `tag_id VARCHAR(36) NOT NULL REFERENCES asset_tag(id) ON DELETE CASCADE`
  - `PRIMARY KEY (asset_id, tag_id)`

### 2.7 `asset_canvas_ref`（画布引用索引表）
用于删除资产前 `< 500ms` 精确检测被哪些画布/节点引用：
- `project_id BIGINT NOT NULL REFERENCES workspace_project(id) ON DELETE CASCADE`
- `canvas_id VARCHAR(36) NOT NULL REFERENCES workspace_canvas(id) ON DELETE CASCADE`
- `node_id VARCHAR(128) NOT NULL`
- `asset_id VARCHAR(36) NOT NULL REFERENCES asset_item(id) ON DELETE CASCADE`
- `PRIMARY KEY (canvas_id, node_id, asset_id)`
- 索引：`(asset_id)`、`(project_id, asset_id)`
- **维护规则**：每次保存 `workspace_canvas`（`PUT /api/projects/{projectId}/canvases/{canvasId}`）时，服务端在同一事务内递归解析 `content.nodes[]` 中所有键名为 `assetId`（字符串）或 `assetIds`（字符串数组）的字段，过滤掉非当前项目或已彻底删除的 ID 后，全量差量同步该 `canvas_id` 对应的 `asset_canvas_ref` 行。

---

## 3. 受管对象存储与上传校验规范

1. **物理存储路径**：统一落盘在 `${TOONFLOW_DATA_DIR}/objects/<sha256[0..1]>/<sha256[2..3]>/<sha256>`，写入必须采用同目录临时文件 + `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` 原子替换。
2. **文件大小硬上限（支持配置项覆盖以便测试环境快速校验 413）**：
   - 图片（`image`）：默认最大 **50 MB**（`52,428,800` 字节，配置项 `toonflow.assets.max-image-bytes`），超限返回 `413 Payload Too Large`；
   - 视频 / 音频（`video` / `audio`）：默认最大 **500 MB**（`524,288,000` 字节，配置项 `toonflow.assets.max-media-bytes`），超限返回 `413 Payload Too Large`。
3. **全局数量上限常量（前后端与测试统一对齐，均按去重后的唯一 ID 数量计数）**：
   - `MAX_PAGE_SIZE = 100`（分页参数越界采用 clamp：`page >= 1`、`pageSize` 夹在 `1..100`，不返回 400）；
   - `MAX_BATCH_SIZE = 200`（`POST /api/assets/batch`、`restore`、`purge`、`checkRefs` 去重后单次最多 200 项，超限返回 `400`）；
   - `MAX_BATCH_DOWNLOAD_SIZE = 100`（`POST /api/assets/batchDownload` 去重后单次最多 100 项，超限返回 `400`）。
3. **双层类型校验**：服务端必须同时校验扩展名白名单与文件头 Magic Bytes，拒绝 `.exe` / `.sh` / `.js` / `.html` / `.svg`（若含脚本风险或不支持）等非受支持格式，不合法返回 `415 Unsupported Media Type`：
   - 图片白名单：`png`, `jpg`, `jpeg`, `webp`, `gif`, `bmp`, `avif`
   - 视频白名单：`mp4`, `webm`, `mov`, `mkv`, `m4v`
   - 音频白名单：`mp3`, `wav`, `ogg`, `m4a`, `aac`, `flac`, `opus`
4. **流式读取与缓存**：`GET /api/assets/{assetId}/content` 必须支持 `Range` 断点续传（返回 `206 Partial Content`、`Accept-Ranges: bytes`、`Content-Range`）与 `ETag: "<contentSha256>"`、`Cache-Control: private, max-age=3600`。
5. **去重与物理回收**：
   - 上传/入库计算 SHA-256，若 `storage_object` 已存在则复用对象并原子 `ref_count = ref_count + 1`；
   - 资产软删除进入回收站时 **不减少** `ref_count`（保证 30 天内可随时 100% 还原）；
   - 彻底删除（手动或 30 天定时清理任务）时，在数据库事务内删除 `asset_item` 并原子 `ref_count = ref_count - 1`；当 `ref_count == 0` 时删除 `storage_object` 记录并异步清理物理文件与缩略图。

---

## 4. 全量去路径化 REST API 契约

> 所有接口均需携带 `takeOneSession` HttpOnly Cookie 鉴权，统一返回 `ApiResponse<T>`（二进制流接口除外）。错误码沿用 `docs/apiContract.md` §1.2（400/401/403/404/409/413/415）。

### 4.1 创作对象 API（画布与文档）

| 方法与路径 | 权限 | 说明与核心请求/响应字段 |
| :--- | :--- | :--- |
| `GET /api/projects/{projectId}/canvases` | 项目成员 | 返回画布摘要列表 `[{ id, projectId, name, revision, sortOrder, updatedAt }]`（不含大 `content`）；**（M2 补充）** `POST /api/workspaces/projects` 新建项目时必须在同事务内自动创建 1 张默认画布（名称 `画布 1`） |
| `POST /api/projects/{projectId}/canvases` | 项目成员 | 请求 `{ name?, initialContent? }`；返回新建画布完整对象（含 `id, revision`） |
| `GET /api/projects/{projectId}/canvases/{canvasId}` | 项目成员 | 返回画布详情 `{ id, projectId, name, content, revision, updatedAt }` |
| `PUT /api/projects/{projectId}/canvases/{canvasId}` | 项目成员 | 请求 `{ content, expectedRevision }`；校验乐观锁（不匹配返回 `409 ESTALE`），事务内同步 `asset_canvas_ref`，返回 `{ id, revision, updatedAt }` |
| `PATCH /api/projects/{projectId}/canvases/{canvasId}` | 项目成员 | 请求 `{ name?, sortOrder? }`；重命名/排序（重名返回 `409 EEXIST`） |
| `POST /api/projects/{projectId}/canvases/{canvasId}/duplicate` | 项目成员 | 复制画布（自动生成不冲突名称），同步复制 `asset_canvas_ref` |
| `DELETE /api/projects/{projectId}/canvases/{canvasId}` | 项目成员 | 删除画布；若为项目最后 1 张画布返回 `400`（`data: { code: "LAST_CANVAS_FORBIDDEN" }`） |
| `GET /api/projects/{projectId}/documents` | 项目成员 | Query `?query=`（支持按标题与正文全文检索）；返回 `[{ id, projectId, title, docType, revision, excerpt?, updatedAt }]` |
| `POST /api/projects/{projectId}/documents` | 项目成员 | 请求 `{ title, docType?, content? }`；重名返回 `409 EEXIST` |
| `GET /api/projects/{projectId}/documents/{docId}` | 项目成员 | 返回 `{ id, projectId, title, docType, content, revision, updatedAt }` |
| `PUT /api/projects/{projectId}/documents/{docId}` | 项目成员 | 请求 `{ content, expectedRevision }`；乐观锁冲突返回 `409 ESTALE` |
| `PATCH /api/projects/{projectId}/documents/{docId}` | 项目成员 | 请求 `{ title }`；重命名 |
| `DELETE /api/projects/{projectId}/documents/{docId}` | 项目成员 | 删除文档 |

### 4.2 双层资产库 API（统一 `/api/assets`）

> 作用域规则：凡涉及列表/创建文件夹/上传/标签的接口，均通过 `scope`（`project` | `personal`）和可选 `projectId`（`scope=project` 时必填）定位；单资产操作通过 `assetId` 自动解析其所属 `scope` 与权限（`project` 校验项目成员、`personal` 校验 `owner_user_id == currentUserId`，越权一律返回 `403`）。

#### 资产核心数据模型 `AssetItemVO`
```ts
export interface AssetItemVO {
  id: string;
  scope: "project" | "personal";
  projectId: number | null;
  folderId: string | null;
  mediaType: "image" | "video" | "audio";
  name: string;
  mimeType: string;
  extension: string;
  byteSize: number;
  contentSha256: string;   // (M2 增补) 底层存储对象 SHA-256，便于去重校验与身份比对
  width: number | null;
  height: number | null;
  durationMs: number | null;
  contentUrl: string;      // 固定为 /api/assets/{id}/content
  thumbnailUrl: string;    // 固定为 /api/assets/{id}/thumbnail
  sourceType: "upload" | "ai_generated" | "video_frame" | "ffmpeg_export" | "copied" | "migrated";
  generationMeta: Record<string, unknown>;
  sourceCanvasId: string | null;
  sourceNodeId: string | null;
  tags: Array<{ id: string; name: string; scope: "preset" | "project" | "personal"; presetKey: string | null; color: string | null }>;
  createdBy: number | null;
  createdByName: string | null;
  createdAt: string;
  updatedAt: string;
  deletedAt: string | null;
  deletedByName: string | null;
  remainingDays: number | null; // 仅回收站视图返回 0..30
}
```

#### 资产库接口清单

| 方法与路径 | 权限 | 说明与参数 |
| :--- | :--- | :--- |
| `GET /api/assets` | 成员/本人 | 多维检索：Query `scope`, `projectId?`, `mediaType?` (`all\|image\|video\|audio`), `folderId?` (`root` 表根目录, 省略表全库递归), `tagIds?` (逗号分隔, AND 过滤), `query?` (匹配 `name` 与 `generation_meta->>'prompt'`), `sort?` (`newest\|oldest\|name\|size`), `page` (默认 1), `pageSize` (默认 40, 最大 100)；返回 `{ items: AssetItemVO[], total, page, pageSize }` |
| `POST /api/assets/upload` | 成员/本人 | `multipart/form-data`：`file`, `scope`, `projectId?`, `folderId?`, `name?`, `tagIds?`；**（M3 增补）**可选 `sourceType?`（仅允许 `upload\|video_frame`，默认 `upload`）、`sourceVideoAssetId?`、`sourceCanvasId?`、`sourceNodeId?`（用于浏览器截帧完整写入来源关联）；返回 `AssetItemVO` |
| `GET /api/assets/{assetId}` | 成员/本人 | 返回单个 `AssetItemVO` 详情 |
| `PATCH /api/assets/{assetId}` | 成员/本人 | 请求 `{ name?, folderId?, tagIds? }`（`folderId: null` 表示移回根目录）；返回更新后 `AssetItemVO` |
| `GET /api/assets/{assetId}/content` | 成员/本人 | 二进制媒体流，支持 `Range` 断点续传与 `ETag`（回收站内资产仍返回 `200` 且附带响应头 `X-TakeOne-Asset-Deleted: true` 供前端预览与占位识别；彻底删除后返回 `404`） |
| `GET /api/assets/{assetId}/thumbnail` | 成员/本人 | 返回缩略图流（M1 阶段无 `thumbnail_key` 时统一平滑回退原对象流；M2 补齐视频首帧 `.webp` 缩略图后优先返回 `thumbnail_key`） |
| `POST /api/assets/{assetId}/transfer` | 双侧权限 | 跨库复用：请求 `{ targetScope: "project"\|"personal", targetProjectId?, targetFolderId? }`；在目标库创建独立 `asset_item`（复用 `storage_object` 且 `ref_count+1`），仅自动继承 `scope='preset'` 预设标签（不跨库复制自定义标签），返回新 `AssetItemVO` |
| `POST /api/assets/batch` | 成员/本人 | 批量整理：请求 `{ assetIds: string[], action: "move"\|"addTags"\|"removeTags"\|"delete", folderId?, tagIds? }` |
| `POST /api/assets/batchDownload` | 成员/本人 | **（M2 新增）** 批量打包下载：请求 `{ assetIds: string[] }`（去重后单次最多 100 项），逐项校验可读权限（允许包含本人/成员可读的回收站资产以便彻底删除前备份）后流式返回 `application/zip`（自动去重命名并附带扩展名） |
| `POST /api/assets/checkRefs` | 项目成员 | 删除前引用检测（仅适用于 `scope='project'` 项目资产；`personal` 个人资产不直接被画布引用，删除时无需调用此接口）：请求 `{ projectId, assetIds: string[] }`；返回 `{ refs: Array<{ assetId, refCount, canvases: Array<{ canvasId, canvasName, nodeIds: string[] }> }> }` |
| `DELETE /api/assets/{assetId}` | 成员/本人 | 软删除移入回收站（记录 `deleted_at = NOW()`、`deleted_by`、`original_folder_id`） |
| `GET /api/assets/trash` | 成员/本人 | Query `scope`, `projectId?`, `page`, `pageSize`；返回统一分页信封 `{ items: AssetItemVO[], total, page, pageSize }`（每项含 `remainingDays`） |
| `POST /api/assets/trash/restore` | 成员/本人 | 请求 `{ assetIds: string[] }`；还原资产（若原文件夹不存在则回根目录并返回 `fallbackToRootIds`） |
| `DELETE /api/assets/trash` | `owner`/`manager` 或本人 | 彻底删除：请求 `{ scope, projectId?, assetIds?: string[], emptyAll?: boolean }`；项目回收站彻底删除仅允许 `owner` 与 `manager`（`editor` 返回 `403`） |
| `GET /api/assets/folders` | 成员/本人 | Query `scope`, `projectId?`；返回完整虚拟文件夹树 `[{ id, parentId, name, depth, assetCount, children }]` |
| `POST /api/assets/folders` | 成员/本人 | 请求 `{ scope, projectId?, parentId?, name }`；超过 5 层返回 `400`（`data: { code: "FOLDER_DEPTH_EXCEEDED" }`） |
| `PATCH /api/assets/folders/{folderId}` | 成员/本人 | 请求 `{ name?, parentId? }`；移动时校验目标深度 + 子树高度 <= 5 且无环 |
| `DELETE /api/assets/folders/{folderId}` | 成员/本人 | Query `mode=dissolve\|trash`（非空时必填：`dissolve` 将目标文件夹及其全部后代文件夹内的活跃资产统一移至被删文件夹的 `parentId` 并级联删除空子文件夹；`trash` 连同子资产一并软删除进回收站） |
| `GET /api/assets/tags` | 成员/本人 | Query `scope`, `projectId?`；返回 `preset` 5 大预设标签 + 当前作用域自定义标签列表 |
| `POST /api/assets/tags` | 成员/本人 | 请求 `{ scope, projectId?, name, color? }`；创建自定义标签 |
| `PATCH /api/assets/tags/{tagId}` | 成员/本人 | 修改自定义标签名或颜色（预设标签禁止修改，返回 `403`） |
| `DELETE /api/assets/tags/{tagId}` | 成员/本人 | 删除自定义标签并解除关联（预设标签禁止删除，返回 `403`） |

### 4.3 媒体生成、估价与 FFmpeg 接口升级约定（M2 / M3）

- `POST /api/ai/media/generate`、`POST /api/ai/media/tasks`：
  - 请求体将 `directory` 替换为 `projectId: number`；
  - 参考素材 `images` / `videos` / `audios` / `firstFrame` / `lastFrame` 改为 `{ assetId: string }`；
  - 新增可选参数 `sourceCanvasId?`、`sourceNodeId?`、`folderId?`、`tagIds?`；
  - 生成成功后服务端自动落盘至 `storage_object` 并插入 `asset_item`（`sourceType = 'ai_generated'`，附带完整 `generationMeta`），返回值改为 `assets: AssetItemVO[]`；
  - **错误判定规则（A28）**：`POST /api/ai/media/generate` 采用前导空白保活 Chunked JSON，响应头发出后 HTTP 状态码恒为 `200`，客户端必须解析 JSON 信封内的 `code` 字段判定成败（`code === 200` 为成功，非 200 为业务失败）。
- `POST /api/ai/media/price` 与 `POST /api/ai/generate`（文本节点多模态）：**（M3 补齐去路径化）** 支持传入 `projectId` 与 `{ assetId }` 参考素材，M3 完成切换后彻底移除旧 `directory`/`path` 兼容分支。
- `POST /api/ffmpeg/execute`：
  - 请求体用 `projectId` 替代 `cwd`/`directory`，`requestId` 必须为标准 UUID 格式（A27）；输入素材按 `inputAssetIds` 解析为受管对象临时只读路径执行，合成产物自动入库为 `asset_item`（`sourceType = 'ffmpeg_export'`，自动绑定预设标签 `final_cut`），终结帧返回 `outputAsset: AssetItemVO`。

---

## 5. Agent 工具包语义化契约（M3 阶段）

彻底废除基于物理路径的 `WorkspaceToolkit`（`ls/read/write/edit`）与旧 `AssetToolkit`，升级为四大语义化工具包（所有工具均自动从 `AgentToolContext` 获取 `projectId`、`userId` 与 `readOnly`，**零物理路径参数与输出**；`POST /api/agent` 支持可选请求字段 `readOnly: boolean`，默认 `false`，透传至单智能体与多智能体上下文）：

1. **`DocumentToolkit`**：
   - `listDocuments(query?)` → 返回 `[{ docId, title, docType, updatedAt }]`
   - `readDocument(docId, offset?, limit?)` → 分页读取（默认 500 行，最大 2000 行），同时返回 `revision`
   - `createDocument(title, content, docType?)` → 返回 `{ docId, title, revision }`
   - `editDocument(docId, oldText, newText, expectedRevision?)` → 基于 SHA-256 `revision` 乐观锁局部替换
2. **`AssetToolkit`**：
   - `searchAssets(scope?, mediaType?, tagNames?, folderId?, query?, limit?)` → 默认 `scope="project"`，支持 `scope="personal"`，最多返回 50 条摘要 `[{ assetId, name, mediaType, tags, folderId, prompt, width, height, durationMs }]`
   - `manageAsset(action, assetId?, folderId?, name?, tagNames?, targetScope?)` → 支持 `createFolder` / `move` / `rename` / `setTags` / `importToProject`（只读模式下仅允许 `searchAssets` 与 `importToProject`，其余拦截）
3. **`MediaGenerationToolkit`**：
   - `generateImage` / `generateVideo` / `generateAudio`：参考图/首尾帧/音视频参数统一为 `assetId` 数组或对象，新增可选 `tagNames`（如 `["角色"]`），返回 `[{ assetId, name, mediaType, tags }]`。
4. **`FfmpegToolkit`**：
   - 接收 `inputAssetIds` 列表与剪辑指令，成片自动入库并打上 `成片` 标签，返回 `{ assetId, name, durationMs }`。

---

## 6. 画布 JSON 协议与存量迁移规则

1. **画布媒体节点协议**：
   - `imageNode` / `videoNode` / `audioNode` 及生成节点的输出历史项，统一以 `assetId: string` 作为权威媒体引用字段；
   - 前端渲染时通过 `/api/assets/${assetId}/content` 与 `/api/assets/${assetId}/thumbnail` 加载；若接口返回 `404` 或响应头/状态标记 `X-TakeOne-Asset-Deleted: true`，节点渲染“资源已移入回收站”占位卡片并提供“前往回收站”快捷按钮；
   - **来源画布定位边界**：仅 `scope='project'` 的资产在详情抽屉提供「定位来源画布节点」按钮（通过自身 `projectId` + `sourceCanvasId` + `sourceNodeId` 跳转聚焦）；跨库复制到 `scope='personal'` 的资产已与原项目解耦，仅展示生成元数据，不提供跨项目画布跳转。
2. **存量数据一次性幂等迁移器（`LegacyWorkspaceMigrationService`，M3 阶段）**：
   - 扫描 `workspace_project` 存量项目物理目录：
     - 含 `toonflowCanvas` 标记的 `.json` → 迁入 `workspace_canvas`；
     - `.md` / `.txt` → 迁入 `workspace_document`；
     - 项目内媒体文件 → 计算 SHA-256 迁入 `storage_object` + `asset_item (scope='project', source_type='migrated')`，原目录层级（超过 5 层截断并入第 5 层）映射为 `asset_folder`；
     - 扫描画布 JSON 内所有相对路径引用，替换为新生成的 `assetId`，并回填 `asset_canvas_ref`；
   - 扫描 `data/users/<userId>/assets/` → 迁入 `storage_object` + `asset_item (scope='personal', source_type='migrated')` + `asset_folder`；
   - 在 `sys_system_config` 记录 `assetLibraryMigrationV1Completed: true`，支持幂等重跑，迁移过程只读源目录不删除原文件以便回滚；
   - **触发入口（A30）**：① 启动期幂等 `ApplicationRunner`（受 `toonflow.assets.auto-migrate-on-startup` 控制，默认 `true`，启动时调用 `migrateIfNeeded()`）；② 系统管理员手动触发端点 `POST /api/admin/assets/migration`（仅 `admin` 可调，非管理员返回 `403`，Query `?force=true|false` 默认 `false`，返回迁移统计摘要）。

---

## 7. 分阶段里程碑与验收门槛

| 阶段 | 核心目标 | 后端（Gemini） | 前端（Codex） | 测试（DeepSeek） | 编排者验收标准 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **M1** | **数据底座 + 资产库/创作对象 API + 前端基础层** | 完成 `V5` Flyway 迁移、`storage_object` 受管存储、§4.1 画布/文档全套 API、§4.2 双层资产库/文件夹/标签/回收站全套 API 及单元测试 | 完成 `/workspace/:projectId` 与 `/assets` 路由改造、新建去路径化 API Client（`assetsApi.ts` / `canvasApi.ts` / `documentApi.ts`）与 Pinia Store、项目台个人资产库页面 | 编写并执行 M1 API 契约测试、RBAC 越权矩阵测试、文件大小（50MB/500MB）与魔数校验测试、文件夹 5 层上限与路径零泄露断言 | 1. 远程 PG `V5` 迁移成功；<br/>2. M1 接口全部 200/4xx 符合契约；<br/>3. 越权阻断率 100%，零路径参数泄露 |
| **M2** | **工作台全面替换 + 画布协同 + 自动入库** | 完成 §4.3 媒体生成与 FFmpeg 接入 `assetId` 自动入库、画布保存同步 `asset_canvas_ref`、回收站 30 天定时清理任务 | 完成工作台左侧「创作对象 + 项目/个人资产」面板替换原 `fileTree.vue`、详情元数据抽屉、画布拖拽上画布、节点内资产选择器、回收站与引用冲突弹窗 | 编写并执行全链路 E2E（上传→筛选→拖拽画布→生成自动入库→引用检测删除→回收站还原）、1000 条资产滚动与响应耗时压测 | 1. 工作台完全无文件树与物理路径；<br/>2. 生成 2s 内自动入库；<br/>3. 删除引用检测 < 500ms，性能达标 |
| **M3** | **Agent 语义化重构 + 存量迁移 + 旧代码清理** | 完成 §5 四大 Agent 工具包升级、`LegacyWorkspaceMigrationService` 幂等迁移器、废弃下线旧 `/api/workspaces/files/*` 与旧 `/api/assets/*` 路径接口 | 彻底清理旧 `fileTree.vue`、`assetLibrary.vue`、`workspaceFiles.ts` 等物理路径遗留代码，同步更新 `docs/userManual.md` | 执行存量项目迁移完整性与幂等性测试、Agent 按标签搜图+写剧本+生图端到端测试、全站接口与前端抓包零路径泄露终审 | 1. 存量迁移 100% 无损且可重跑；<br/>2. Agent 全流程无路径依赖；<br/>3. 品牌与代码规范自检通过 |
