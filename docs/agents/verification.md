# 选择回归范围与定位失败

在仓库根目录用 Node 24、Bun 和 Java 21 运行。普通检出首次执行 `bun install --frozen-lockfile`。[托管工作树](parallelDevelopment.md)由主检出执行 `.\scripts\agentWorktree.ps1 install <工单ID>`，保留清理所需的依赖指纹。

Java 集成与浏览器测试只连接远程 PostgreSQL `192.168.1.102:5432/TakeOne`，使用隔离 Schema、独立存储前缀和受控供应商。通过进程环境注入访问配置，勿把凭据写入工作树、命令行或报告。

## 按改动选测

先用 `bun run test:changed --list` 查看路径到回归组的映射、Java 类和 Playwright 文件。移除 `--list` 才会执行。默认覆盖暂存、未暂存和未跟踪文件。分支验收使用 `bun run test:changed --base origin/main`，加入共同祖先以来的提交。先确认本地基准与预期远端一致。

| 入口 | 重点行为 |
| --- | --- |
| `bun run test:permissions` | 跨账号访问、撤权、授权到期、同名文件替换 |
| `bun run test:consistency` | 正文原子写入、画布复制、引用持有与回收 |
| `bun run test:generation` | 批量上限、模型预览与实收、历史及快照恢复 |
| `bun run test:autonomy` | 断流、主子助手计次、追加续作及停止 |

手选多组用 `node scripts/regression.mjs permissions consistency`。组间去重后只构建一次，同次 Maven 调用中包含 BrowserIT。分组和路径匹配集中在 [regression.mjs](../../scripts/regression.mjs)。无法分类的代码改动运行全部四组。仅文档或空选择会明确跳过，不能据此宣称测试通过。

## 确认发布候选

- `bun run verify` 运行快速门禁、类型检查、单测及构建。修改布局时再执行 `bun run test:ui-smoke`，检查 `.tmp/ui-smoke/` 下三个桌面宽度的深浅主题截图。
- `bun run verify:all` 在快速验证后依次执行双主题烟测、远程集成和无筛选浏览器回归。四组业务回归只覆盖部分用例。发布还要遵循[部署手册](../deploymentRunbook.md)中的提交和远端检查。
- 构建与测试用仓库命令，单独运行 Maven 用 `node scripts/maven.mjs -B -ntp -f apps/server/pom.xml test -Dtest=WorkspaceFileIntegrationTest`。同一工作树自动排队，Linux 需要 `flock`。锁由操作系统释放，勿删除 `.tmp/maven.lock`。若中断后仍等待，先检查前一个 Maven 子进程是否退出。
- `dev:stack` 和桌面启动脚本的常驻开发服务使用 `takeone-dev`，类文件单独存放在 `.tmp/dev-stack/target`。直接执行裸 `mvn` 会绕过包装器。锁只覆盖 Maven 阶段，同一树运行浏览器时勿另起前端构建。需要并行验收时用[独立工作树](parallelDevelopment.md)。

## 浏览器失败

1. 终端的 `[e2e]` 事件和 `output/playwright/progress.jsonl` 显示当前用例与进度。用 `summary.json` 核对本次总数、失败和跳过项。进程非零退出或报告停在运行中时，先查看 Maven 输出和 `.tmp/playwright-process.log`。
2. 在 `failures.json` 找到失败文件、行号和对应的 `trace-*.json`。直接按 JSON 阅读步骤位置、耗时，以及页面、协作者和 `request` 夹具最近 200 次 API 请求的状态及白名单错误码。轨迹不包含请求参数、响应正文和凭据。原始进程输出、失败截图和错误上下文只供本机排障，禁止上传 `.tmp/playwright-local/` 或原始日志。
3. 复用已有构建执行 `bun run test:e2e:built "-De2e.grep=助手按剧本缺必要图片时保留音色"`。重跑会更新报告，保留证据时先归档。前端实现变化须先重新构建。
4. 新用例从 [browserTest.ts](../../tests/e2e/browserTest.ts) 导入测试夹具。媒体任务用 [mediaTask.ts](../../tests/e2e/mediaTask.ts) 按项目和幂等键等待。仅在明确测试入队前查询时允许约定的未建任务响应，随后仍须命中同一任务。
