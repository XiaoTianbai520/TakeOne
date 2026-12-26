# TakeOne 个人素材库现状研究

> 早期调研，仅保留研究背景。文中的代码位置和操作路径对应当时版本。现行行为见[使用手册](userManual.md)与[接口契约](apiContract.md)。

研究日期 2026-12-18。采用现行产品文档、接口契约与仓库源码静态核对，未启动服务、连接数据库或执行浏览器验收。本文为研究记录，功能基准仍由 PRD、接口契约及技术设计维护。

## 1. 产品定位与领域边界

个人素材库是按账号隔离、可跨项目复用的文件空间。用户可分类、命名、查找、预览、移动和删除个人素材，并将已生成的图片、视频、音频从画布保存到个人素材库。项目成员共享放入项目的内容。依据 [PRD 2.7.3](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/docs/archive/takeOnePrdV1.2.md#273-管理个人素材库)（211–217 行）、[技术设计](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/docs/technicalDesign.md)（49、86、145 行）、[用户手册第六章](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/docs/userManual.md#六使用素材库沉淀角色与场景)（217–230 行）。

- 私有目录为 `data/users/<userId>/assets`，数据直接存为文件，通过目录层级组织。当前没有独立素材表、ID、标签或业务元数据模型。接口返回文件名、相对路径、条目类型及目录子项。依据服务端 [SandboxedFiles.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/SandboxedFiles.java#L35-L40)（35–40）、[AssetService.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/AssetService.java#L30-L46)（30–46、101–103）。
- 当前账号由接口层的鉴权身份确定，用户不能通过业务参数指定他人 ID。普通请求使用登录上下文，受信内部请求才可使用身份头。所有六个素材接口均调用身份解析后传入服务。依据 [UserIdentity.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/user/UserIdentity.java#L39-L48)（39–48）、[AssetController.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/controller/asset/AssetController.java#L43-L89)（43–89）、[接口契约](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/docs/apiContract.md)（213、661 行）。
- 路径沙箱限制真实路径处于授权根目录内，禁止路径越界、隐藏系统目录和根目录操作。素材路径最长 4096 字符，禁止空路径、非法文件名。依据 [PathSandbox.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/common/PathSandbox.java#L39-L76)（39–76、242 行）、[SandboxedFiles.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/SandboxedFiles.java#L43-L68)（43–68）。

## 2. 服务端接口

接口契约 [3.3.1–3.3.6](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/docs/apiContract.md#331-get-apiassetslist)（664–733 行），代码见 [AssetController.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/controller/asset/AssetController.java#L43-L95) 和 [AssetService.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/AssetService.java#L30-L102)。

| 方法及路径 | 当前语义 |
| --- | --- |
| GET /api/assets/list | 递归返回整棵当前用户个人素材目录树，按文件名排序，无查询/分页参数 |
| GET /api/assets/read | 相对 path 对应普通文件的二进制流，download=true 时下载；Spring Resource 处理 Range |
| PUT /api/assets/save | application/octet-stream；新建非空文件、递归创建父目录、禁止覆盖，最大 100 MiB |
| POST /api/assets/mkdir | 创建指定目录，父级需存在 |
| POST /api/assets/rename | 移动/改名，目标禁止覆盖，目录不可移入自身或子目录 |
| DELETE /api/assets/remove | 删除文件或递归删除目录，根目录不可删除 |

列表及写入操作使用用户素材根目录的进程内互斥队列。新建使用 CREATE_NEW，并在写入异常时尝试清理已创建文件；递归删除先验证整棵树，再自底向上删除。依据 [AssetService.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/AssetService.java#L30-L98)（30–98 行）、[SandboxedFiles.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/SandboxedFiles.java#L104-L161)（104–161 行）。

## 3. Web 端交互与画布数据流

- 工作区侧栏“素材”和画布独立弹出的素材面板复用同一组件。面板加载全量目录树，本地按文件名模糊过滤，图片缩略图懒加载。图片、视频、音频依靠文件后缀识别并提供预览，音视频由浏览器原生播放器播放，有错误提示。依据 [工作区 index.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/index.vue#L36)（36）、[画布 index.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/index.vue#L69)（69）、[assetLibrary.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetLibrary.vue#L8-L48)（8–48、125–140、165–169、220–244）。
- 新建文件夹、下载、重命名、移动和删除均已实现。UI 禁止删除含子条目的文件夹，服务端 API 支持递归删除，二者操作边界不同。依据 [assetMenu.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetMenu.vue#L5-L20)（5–20、78–151）、[assetLibrary.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetLibrary.vue#L185-L203)（185–203）。
- 保存依赖节点通用底座中的来源端口和非空输出，画布注入保存回调。保存弹窗可选择多输出中的一个、名称、位置并建目录；媒体读取项目中的文件后上传个人素材库，文本值以 Blob 上传。名称默认附加源媒体扩展名或 .txt/.json，创建路径重名由后端拒绝。直接保存的数据是文件内容，不保存整节点、提示词或连线结构。依据 [nodeSkeleton.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/nodes/nodeCore/nodeSkeleton.vue#L444-L457)（444–457）、[画布 index.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/index.vue#L262)（262）、[assetLibrary.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetLibrary.vue#L205-L217)（205–217、281–310）。
- 从素材库拖入画布时，先下载该个人素材的二进制内容，再按 MIME/扩展名创建对应基础节点。媒体复制到当前项目的 `assets/<新节点UUID>/<随机UUID>.<扩展名>`，节点输出保存项目相对路径与 MIME。文本/JSON/XML 等受支持类型转为 textNode 的 textSnapshot（不另存媒体文件）；未知类型提示不支持。导入失败时尝试清理已复制媒体文件。依据 [canvasDrop.ts](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/canvasDrop.ts#L57-L124)（57–124）、[nodeCore/workspaceFiles.ts](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/nodes/nodeCore/workspaceFiles.ts#L21-L37)（21–37）。
- 这是复制语义，项目媒体节点引用自己的文件副本，素材库改名或删除不会重命名、删除之前已复制的项目文件。文本节点同样获得导入时的内容快照。相关代码为 [canvasDrop.ts](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/canvasDrop.ts#L111-L121)（111–121）。当前普通 UI 没有从个人电脑直接批量上传到个人素材库的入口，也没有个人素材文字编辑/覆盖、标签、收藏、版本管理或按角色/场景类别建模；目前通过目录和文件名分类。依据 [assetLibrary.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetLibrary.vue#L1-L84)（1–84）、[assetMenu.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetMenu.vue#L5-L20)（5–20）。

## 4. TakeOne 助手集成

助手具有个人素材的 @ 引用与工具操作两条路径。

### 4.1 @ 引用

- 聊天引用面板通过 GET /api/agent/mentionSource 查询 assets 范围，支持目录导航、递归搜索及游标分页；选择文件时服务端重新检查当前用户下的文件，要求非空且不超过 100 MB。文本返回内容，媒体返回 dataType、相对路径与 MIME，引用来源保存 kind=asset、path。依据 [mentionSources.ts](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/components/agent/mentionSources.ts#L158-L209)（158–209）、[AgentController.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/agent/controller/AgentController.java#L263-L276)（263–276）、[MentionSourceService.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/agent/runtime/MentionSourceService.java#L415-L509)（415–509）。
- 引用缩略图通过个人素材读取接口展示。媒体内容组件亦从该接口读取 Blob；未复制到项目的引用仍依赖原个人素材路径。依据 [mentionThumbnail.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/components/agent/mentionThumbnail.vue#L31)（31）、[mentionContent.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/components/agent/mentionContent.vue#L69-L70)（69–70）、[mentionText.ts](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/components/agent/mentionText.ts#L4-L12)（4–12）。

### 4.2 assetOperator 工具

工具注册于 [AgentToolkitAssembler.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/agent/tools/AgentToolkitAssembler.java#L85)（85、134），通过 AgentToolContext 的 userId、workspaceDir 与已有服务访问。其 action 和参数定义见 [AssetToolkit.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/agent/tools/AssetToolkit.java#L63-L108)（63–108）。

| action | 实现 |
| --- | --- |
| list | 查询指定目录或递归关键词搜索，至多 50 条，返回 total、truncated |
| read | 文本行读取或媒体文件元数据，返回 SHA-256 revision |
| create | 从 UTF-8 内容或当前项目相对路径复制文件，禁止覆盖 |
| update | 校验 revision 后替换内容 |
| mkdir/move/delete | 复用素材服务 |
| import | 复制个人素材到当前工作区，可指定 target；默认 assets/imported/<原文件名主干>-<8位随机UUID>.<扩展名>，使用排他创建 |

依据 [AssetToolkit.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/agent/tools/AssetToolkit.java#L114-L166)（114–166、168–290）。工具只读模式允许 list、read、import（34、81–83 行），其中 import 仍会写入工作区。UI 保存的媒体与 Agent 导入素材共用个人目录，但 Agent 默认导入路径不同于画布的节点目录。

## 5. 实现差异与限制

- PRD 明确三种媒体节点保存和复用验收标准。当前通用底座也支持非空文本输出，画布反向导入支持文本节点，但素材浏览面板仍仅对图片、音频和视频原生预览。参见 PRD 211–217 行、[nodeSkeleton.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/nodes/nodeCore/nodeSkeleton.vue#L448-L453)、[canvasDrop.ts](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/canvasDrop.ts#L104-L119)、[assetLibrary.vue](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/web/src/pages/workspace/panels/canvas/components/assetLibrary.vue#L129-L140)。
- 路径即素材身份，目录树结构没有稳定业务 ID、引用计数或跨项目关系。已导入项目媒体是副本，而按原路径读取的 @ 媒体引用在个人素材被重命名或删除后可能无法预览。依据 AssetService.java 101–103 行、canvasDrop.ts 111–119 行、mentionContent.vue 69–70 行。
- assetOperator 的 update 实际实现先读取并验证当前 revision，然后独立调用 remove、save。两个服务调用分别获得根目录锁，整体操作没有共同锁和原子替换。因此在并发更新、删除、创建或新内容为空/超限、后续写入失败时，存在旧文件丢失或更新竞争窗口。属于静态代码观察，未进行破坏性复现。依据 [AssetToolkit.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/agent/tools/AssetToolkit.java#L217-L234)、[AssetService.java](https://github.com/XiaoTianbai520/TakeOne/blob/2e466b2119978edd3a44f8fae4c570eb05d547ab/apps/server/src/main/java/com/toonflow/server/service/asset/AssetService.java#L49-L67)（49–67、93–99）。
- 普通面板首次加载完整目录树，服务端无素材目录分页，搜索发生在浏览器；助手查询支持独立分页和文件名/路径搜索，但不是向量检索或素材内容检索。依据 AssetService.java 30–42 行、assetLibrary.vue 165–169、220–232 行、MentionSourceService.java 415–479 行。
- 当前个人素材库以跨项目文件沉淀和复用为核心，项目中的实际成果和 Agent 会话保持现行权限与存储边界。没有发现素材级共享对象、审批或版本实体。本文只核对实现现状。
