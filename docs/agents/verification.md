# 选择回归范围与定位失败

在仓库根目录用 Node 24、Bun 和 Java 21 运行。普通检出首次执行 `bun install --frozen-lockfile`。[托管工作树](parallelDevelopment.md)由主检出执行 `.\scripts\agentWorktree.ps1 install <工单ID>`，保留清理所需的依赖指纹。

Java 集成与浏览器测试只连接远程 PostgreSQL `192.168.1.102:5432/TakeOne`，使用隔离 Schema、独立存储前缀和受控供应商。通过进程环境注入访问配置，勿把凭据写入工作树、命令行或报告。

## 局部交互回归

已有画布局部交互先定位受影响的操作、失败恢复与共享入口。先运行 `bun run build`，以下命令复用本次构建，用静态页面和受控响应检查浏览器行为，不启动后端或调用供应商。Web 单测不收集 `.tmp` 中的预览副本。根目录构建仅隐藏逐文件体积，失败时查看本地 `.tmp/web-build.log`。修改样式或布局仍按[视觉验收流程](../design/baselines/README.md)检查双主题截图与基准。

| 入口 | 适用范围 |
| --- | --- |
| `bun run test:writing` | 写作、选段、参考、冲突和焦点 |
| `bun run test:creation` | 全部创作场景，1280×720 深色，GitHub Actions 执行 |
| `bun run test:creation:matrix` | 全部创作场景，三种桌面尺寸和深浅主题，发布验证执行 |

加 `--list` 仅查看场景和视口。定位单条路径可用 `node scripts/creationSmoke.mjs .tmp/creation-local writingSwitch,saveLost`，追加 `--matrix` 覆盖全部视口。失败截图保存在相应输出目录。未知场景或空筛选会报错。涉及真实接口配对、数据归属和持久化时，还需按下节运行相应集成验证。

## 异步操作回归清单

写作、生成、助手交付、素材放入等流程改动时，按受影响的边界选测。使用可控延迟和失败响应，断言可见状态、请求目标及实际写入次数。

- 切换节点、画布、账号后再返回，分别放行旧成功和旧失败。新请求、输入、忙碌状态不受干扰。切换失败时检查原操作是否保留。
- 分别只改正文版本、画布版本、同名文件身份。在生成中和等待确认时核对过期结果不可应用，原稿、建议和本地修改可找回。
- 区分明确拒绝、主动取消、回执丢失。拒绝展示具体原因，取消不冒充成功。丢失时按身份与版本读回，或按幂等键查询，无法确认时不重复写入或生成。
- 生成提交断线或 HTTP 408 后，按[生成契约](../api/122-four-nodes.md)用原键查询。已受理则跟踪原任务，明确未受理且可核验时仅用原键原包重试，结果未知时继续查询。核对实际提交次数，防止重复生成。
- 拖延核对或让其失败，检查可用按钮确实响应、关闭与焦点恢复。选段重试不能扩大范围，新选段取代旧选段。

## 按改动选测

先用 `bun run test:changed --list` 查看路径到回归组的映射、Java 类和 Playwright 文件。移除 `--list` 才会执行。默认覆盖暂存、未暂存和未跟踪文件。分支验收使用 `bun run test:changed --base origin/main`，加入共同祖先以来的提交。先确认本地基准与预期远端一致。

| 入口 | 重点行为 |
| --- | --- |
| `bun run test:permissions` | 跨账号访问、撤权、授权到期、同名文件替换 |
| `bun run test:consistency` | 正文原子写入、画布复制、引用持有与回收 |
| `bun run test:generation` | 批量上限、模型预览与实收、历史及快照恢复 |
| `bun run test:autonomy` | 断流、主子助手计次、追加续作及停止 |

手选多组用 `node scripts/regression.mjs permissions consistency`。组间去重后只构建一次，同次 Maven 调用中包含 BrowserIT。分组和路径匹配集中在 [regression.mjs](../../scripts/regression.mjs)。无法分类的代码改动运行全部四组。仅文档或空选择会明确跳过，不能据此宣称测试通过。

## 持久化变更

先运行 `bun run test:gate` 和 `bun run ops:rehearse`。前者检查转换边界及入口接线，后者使用远程独立 Schema 和测试桶，纳入 consistency 与全量集成。发布脚本另在 Linux 运行 `bash tests/ci/site.sh` 检查审批指纹。新增历史格式要扩展[演练样本与断言](../dataRecovery.md)，只用空库新建项目不能覆盖旧项目。

对获准核验的共享环境分别记录 `bun run ops:data`、`bun run ops:compat`，以及目标入口下逐项目的打开结果。SQL 尚未应用时记录版本阻塞，继续做隔离验证。

## 最终提交验证

在独立工作树中指定实际目标基线和待交付的完整提交。下例验证 Web 改动，先列出差异与检查计划，再执行。仅列出计划不算通过。

```powershell
$tip = git rev-parse HEAD
bun run verify:delivery --base origin/main --expect $tip --web --list
bun run verify:delivery --base origin/main --expect $tip --web
```

基线可传已核实的本地引用或完整 SHA，必须是本次提交的祖先。命令核对本地引用，不会自动拉取或推送。默认运行 `verify`，`--web` 运行门禁、架构与 Web 检查、类型检查、Web 单测、构建、UI 冒烟和创作快速回归，追加 `--matrix` 将快速回归换为完整创作矩阵。工作区有草稿、检查失败、提交或基线改变时停止。保留验证输出中的基线、交付 SHA 和实际检查范围。发布和涉及后端的改动继续执行对应检查。

## 确认发布候选

- `bun run verify` 运行快速门禁、类型检查、单测及构建。修改布局时再执行 `bun run test:ui-smoke`，检查 `.tmp/ui-smoke/` 下三个桌面宽度的深浅主题截图。
- `bun run verify:all` 在快速验证后依次执行双主题烟测、完整创作矩阵、远程集成和无筛选浏览器回归。四组业务回归只覆盖部分用例。发布还要遵循[部署手册](../deploymentRunbook.md)中的提交和远端检查。
- 构建与测试用仓库命令，单独运行 Maven 用 `node scripts/maven.mjs -B -ntp -f apps/server/pom.xml test -Dtest=WorkspaceFileIntegrationTest`。同一工作树自动排队，Linux 需要 `flock`。锁由操作系统释放，勿删除 `.tmp/maven.lock`。若中断后仍等待，先检查前一个 Maven 子进程是否退出。
- `dev:stack` 和桌面启动脚本的常驻开发服务使用 `takeone-dev`，类文件单独存放在 `.tmp/dev-stack/target`。直接执行裸 `mvn` 会绕过包装器。锁只覆盖 Maven 阶段，同一树运行浏览器时勿另起前端构建。需要并行验收时用[独立工作树](parallelDevelopment.md)。

## 浏览器失败

1. 终端的 `[e2e]` 事件和 `output/playwright/progress.jsonl` 显示当前用例与进度。用 `summary.json` 核对本次总数、失败和跳过项。进程非零退出或报告停在运行中时，先查看 Maven 输出和 `.tmp/playwright-process.log`。
2. 在 `failures.json` 找到失败文件、行号和对应的 `trace-*.json`。直接按 JSON 阅读步骤位置、耗时，以及页面、协作者和 `request` 夹具最近 200 次 API 请求的状态及白名单错误码。轨迹不包含请求参数、响应正文和凭据。原始进程输出、失败截图和错误上下文只供本机排障，禁止上传 `.tmp/playwright-local/` 或原始日志。
3. 复用已有构建执行 `bun run test:e2e:built "-De2e.grep=助手按剧本缺必要图片时保留音色"`。重跑会更新报告，保留证据时先归档。前端实现变化须先重新构建。
4. 新用例从 [browserTest.ts](../../tests/e2e/browserTest.ts) 导入测试夹具。媒体任务用 [mediaTask.ts](../../tests/e2e/mediaTask.ts) 按项目和幂等键等待。仅在明确测试入队前查询时允许约定的未建任务响应，随后仍须命中同一任务。
