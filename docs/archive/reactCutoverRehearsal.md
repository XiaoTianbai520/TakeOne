# TakeOne 现行项目切换演练（#108）

## 范围与复现

2026-12-27，Windows 11，Java 21.0.8，Maven 3.9.4，Bun 1.4.3。集成基线为 `71acb4b`，本次修复与演练用例见 `b8e9248`。演练使用现行公开接口预置代表性数据，在浏览器首次访问项目前就建好成员、内容、权限和配置。未读取生产项目、运行生产迁移或接入真实付费模型。以下命令对应 #108 的独立 React 入口，#109 切换后按该版本的根脚本运行。

1. 在仓库根目录准备 Bun、Java、Maven、Playwright Chromium、系统 ffmpeg 和 ffprobe。仅向当前进程注入开发用 `TOONFLOW_DB_*` 与对象存储环境变量，确认 JDBC 地址为 `jdbc:postgresql://192.168.1.102:5432/TakeOne`。沿用 `AbstractServerIntegrationTest` 的随机 Schema 和独立对象前缀，BrowserIT 使用临时数据目录和随机端口。
2. 在同一个工作树内顺序执行以下命令。有错误时停止并保留本轮报告。请勿同时启动第二个 Maven 编译，或对在途 BrowserIT 的服务额外运行其他测试。

```powershell
bun install --frozen-lockfile
bun run typecheck:react
bun run --cwd apps/react test
bun run test:gate
bun run check:architecture
bun run check:web
bun run test:server
bun run test:integration
bun run build:react
bun run test:react:built
```

3. 复查用例时可用 `bun run test:react:built "-De2e.grep=现行项目切换演练|助手普通模式|对话合成"`，服务端历史详情用 `bun run test:integration "-Dtest=GeneratedAssetCaptureIntegrationTest"`。完成前另跑无筛选的浏览器套件。报告在 `apps/server/target/surefire-reports/` 和 Maven 控制台，失败上下文在 `output/playwright/`，截图在 `.tmp/react/`。测试报告与截图仅供本地核对。

## 执行记录

| 检查 | 结果 |
| --- | --- |
| React 构建、React 与 E2E 类型 | 已通过。React Vitest 2/2，覆盖多字节分包和未收到结束帧的断流 |
| 工程检查 | test:gate 16/16，check:architecture、check:web 通过 |
| 构建后 BrowserIT + Playwright | 全新隔离环境，BrowserIT 1/1，Playwright 38 个文件、120/120 通过，0 跳过，11.1 分钟，Maven 总用时 11 分 25 秒 |
| 服务端远程隔离集成 | 基线 42 份 Surefire 报告，214/214 通过，0 失败、0 错误、0 跳过，6 分 32 秒。未设置真机参数，ComfyUiLiveAcceptanceTest 为 0 项。补强缺失快照断言后单独复跑 GeneratedAssetCaptureIntegrationTest，15/15 通过 |
| 服务端单测 | 基线 136/137，修正模拟对象后 137/137 通过 |

首次浏览器回归串行执行 119 条，116 条通过，3 条失败，共 11.3 分钟。5 分钟只完成约 54 条。React 总时限调至 20 分钟，保留每条默认 45 秒或用例显式上限、动作与断言 10 秒、非零退出阻断和超时清理。原入口仍为 5 分钟。完成前发现并复验的问题如下。

- 慢速初次加载时，普通对话能先于画布发送，生成工具因缺少画布身份而失败。延迟文件列表回包，确认可先编辑消息，加载完才允许发送。继续验证拒绝、取消、确认与重复答复的请求数。
- 额外的定向对账用例在首轮共用服务留下多个 ComfyUI 实例，管理员测试全页匹配了多个“测试连接”。按实例名称限定连接状态、任务与重开检查。复跑全量使用全新隔离环境。
- 首页“创作项目”和素材库“来源项目”同时提供第二集选项。限定到来源项目列表后，保留跨项目筛选、下载、滚动位置和撤权检查。
- 路由单测的 Spring 上下文尝试对模拟媒体引擎执行真实的内部依赖注入。改为预注册该模拟单例，仍由 Spring 装配三个真实控制器并拒绝已废止的配置。生产注入要求未更改。

## 双主题桌面

| 场景 | 可复核结果 |
| --- | --- |
| `appearance.spec.ts` | 1280×720、1600×960、2560×1440 深浅模式设置弹窗完整可见，跟随系统、键盘焦点、减少动态效果与重开持久化通过 |
| `canvas.spec.ts` | 同三档画布贴边、工具和菜单可达。三档宽度另以 720 高度同时展开管理和助手，定位后的节点处于中间可用区。只高亮直接连线，关闭后重开仍关闭 |
| 上传与选材 | 另查 1280×720 深色上传详情的固定操作与 2560×1240 浅色素材库的项目筛选、勾选和上传入口。测试图片为 1×1 白色像素，解码用 naturalWidth 断言 |
| 截图复核 | 1280×720 双主题的 `{dark,light}-1280.png`、`canvas-{dark,light}-1280.png`、`manager-{dark,light}-1280.png`，对照标题、选中行、编辑、定位和助手入口 |

## 存量项目差异清单

[cutover.spec.ts](../../tests/e2e/react/cutover.spec.ts) 在“夜班列车”项目中让编辑者打开、修改并重开第一集，再让所有者独立读取。通过 API 对照前后数据，随后撤销成员资格。只比较业务数据，不比较最近访问时间、登录会话或临时签名。

| 对账对象 | 预期与实测 |
| --- | --- |
| 账号、角色和设置 | 两个账号身份、所有者和编辑者角色、两份设置不变。保留浅色偏好、已存主题色和文本供应商配置 |
| 技能和对话 | 项目技能可共享，个人技能未出现在同事列表。原两条消息不变，编辑者读取该会话为 404。受控文本服务只收到初始化的一次请求 |
| 工作流 | 发布的个人工作流 v1、模型目录及版本 ID 保持一致，编辑者查询版本为 403 |
| 正文 | `assets/story/content.md` 由“列车进站。”改为“列车进站。雨停了。”，文件 ID 保留，revision 更新 |
| 画布 | `第一集/开场.json` 只移动开场节点，从 (120,160) 到 (160,180)。文件 ID 不变，revision 更新。节点、边、端口、路径、视角及文件清单无其他差异 |
| 图片与旧作品 | `assets/station/result.png` 身份、摘要和字节一致，双方均能解码。成品节点未补出提示词，也未新增历史。缺快照作品的接口另由 GeneratedAssetCaptureIntegrationTest 核对 |
| 权限 | 非成员系统管理员读图为 403。撤权后编辑者读正文、画布、图片、项目技能均为 403，所有者仍能读图 |

## 服务端权限、实际输入和计次

浏览器用例位于 `tests/e2e/react/`。不同用例使用独立账号与项目。模型端使用本机受控 HTTP 服务，对照收到的请求或返回的媒体。服务端通过真实远程隔离数据库和对象存储执行鉴权及持久化。

| 场景与依据 | 核对内容 |
| --- | --- |
| 首页与剧本 · assistant、assistantDelivery、script、files | 首页双击和刷新不重复提交，普通进入收起。助手与画布共用正文，独立文件仍可搜索和编辑，并发保存保留先写内容 |
| 生成与主体 · assistantSubject、subjectVideoInput、references | 图与音色按任意完成顺序组装，音色失败重试后可待补，缺图暂停。视频发声才用专属音色，实际引用和关键帧按顺序记录，删除上游不破坏快照 |
| 模型切换 · modelSwitch、modelInput、autonomousSelection、comfyQueue | 纯文生视频遇到四图引用时拦截且实发 0，切回兼容模型按原文、参数和四图顺序实发 1 次。三图上限不能漏图。ComfyUI 预览不入队、断流重开不重复提交 |
| 保存、恢复和离组 · draft、savedWork、composition | 个人作品离组后可恢复草稿与完整参考，原来源不可读，不自动生成。两个测试视频各生成一次，按海、落日顺序合成，解码核对颜色、静音和对白，下载与项目重开字节一致。另一成员离组前保存的镜头可在第二集复用，原项目文件、作业及历史权限已收回 |
| 并发和停止 · assistantGeneration、autonomy、autonomousQuota | 普通拒绝和取消不生成，确认后重放只发 1 次。关闭浏览器后自主任务继续，重登录不重发。单次 4 张计 4 次，重复追加同键只生效一次，主子助手争用不超额，停止后阻断后续调用 |
| Java 集成 | ProjectAssetScopeIntegrationTest、AgentLibraryReuseRuntimeIntegrationTest、GeneratedAssetCaptureIntegrationTest、WorkflowSnapshotIntegrationTest、StorageLifecycleIntegrationTest 核对跨账号、快照和持有。ComfyUiDynamicBindingsIntegrationTest、ComfyUiTaskQueueIntegrationTest、CompositionInputProtectionIntegrationTest 和 CompositionIntegrationTest 核对动态参数、重启及合成授权 |

本轮未发现未解决的数据丢失、越权或重复请求，#108 隔离演练通过。切换分支仍需重新跑工程检查和完整回归。任何未解释的文件、归属、权限或请求数差异，以及未通过的工程检查，均阻断切换。本记录仅覆盖隔离演练，不替代正式环境的数据备份和上线核对。
