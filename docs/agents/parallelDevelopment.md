# 多工单并行与本地合并

## 先确认基线

并行任务默认各用一棵托管工作树。开始前在主检出运行 `git status -sb` 和 `git worktree list`，确认目标分支、已有草稿及同一文件的并行改动。交付到远端时，先更新目标分支的远端跟踪引用，用 `git log --oneline --left-right origin/main...HEAD` 核实分叉。仅交付本次任务时，从已核实的目标提交创建本地基线分支，再传给下方 `--base`。不要把其他未发布的提交一起推送。

先执行 `node scripts/agentWorktree.mjs status --brief`。已有同工单时用 `status <id>` 核对完整路径、基线 SHA、分支和依赖。确认任务一致、工作树为 active、原执行者已交接且草稿归属明确后复用，保留原有修改。已登记的 planned 工单从 create 继续，只有新工单需要 plan。

## 先登记，再创建

从主检出根目录统一使用 `node scripts/agentWorktree.mjs`（全平台通用，避免 Windows `ExecutionPolicy` 拦截；若使用 [agentWorktree.ps1](../../scripts/agentWorktree.ps1) 须传 `-ExecutionPolicy Bypass`）。以下示例以已有的本地 `main` 为集成分支，实际操作时替换为本次选定的本地分支。

```powershell
node scripts/agentWorktree.mjs plan 51-api
node scripts/agentWorktree.mjs plan 52-ui --depends 51-api
node scripts/agentWorktree.mjs status --brief
$base = git rev-parse refs/heads/main
node scripts/agentWorktree.mjs create 51-api --base main --expect $base
node scripts/agentWorktree.mjs install 51-api
```

先登记前置工单。多个依赖用带引号的逗号分隔字符串。工具根据本地登记计算 `blockedBy`，不写 GitHub。每个 ID 对应 `agent/<id>`，树放在主检出旁的 `<仓库名>.agents/trees/<id>`。将返回的绝对路径、基线 SHA、负责范围和验收命令交给实施者。`status --brief` 输出精简状态（不含归档清单与依赖哈希），适合高频查看。

`install` 使用冻结锁文件，禁用安装脚本，共用 `<仓库名>.agents/bun-cache`。每棵树独立安装依赖并记录文件指纹。首棵树预热缓存后，同批独立工单可并发运行 `install`。不要复制主检出的凭据文件。已变动的依赖可能阻止重装或清理，先核实变化来源。

## 前后端配对契约

前后端并行实施同一规格时，配对接口约定统一写入 `docs/api/<工单编号>-*.md`。在启动每批前端/后端实施前及最终双轴评审前，主动只读核对配对集成分支的 `docs/api/`，并同步更新 `tests/ci/apiContracts.test.mjs`（随 `bun run test:gate` 执行），避免请求字段或响应结构漂移。

## 最终提交验收

提交前重新确认目标分支，用 `git rev-parse <目标引用>` 对照登记的基线 SHA，用 `git log --oneline <基线SHA>..HEAD` 检查已有提交。目标前移或范围不符时先重新确定集成基线。在工单树执行 `git status -sb`、`git diff --cached --check` 和 `git diff --cached`，逐项核对范围，共用文件按区块暂存。提交后对准备交付的干净检出执行[最终提交验证](verification.md#最终提交验证)。合并、变基、挑选提交或换基线后，用新提交重跑受影响的验证。补丁相同不能证明两个检出的依赖和调用方相同。

获授权推送前重新查询远端目标和来源分支，确认基线未前移、提交列表和差异均在交付范围内。推送完成后用 `git ls-remote --heads origin <分支>` 核对尖端与通过验证的完整 SHA 一致。

## 合入、归档与清理

先由合并者完成[验证](verification.md)和获授权的 Git 合并。目标分支有本地草稿时先走下节预检。以下 `merged` 仅登记已经发生的合并。

```powershell
$merged = git rev-parse refs/heads/main
node scripts/agentWorktree.mjs merged 51-api --target main --sha $merged
node scripts/agentWorktree.mjs create 52-ui --base main --expect $merged
node scripts/agentWorktree.mjs archive 51-api --file .tmp/ui-smoke --file output/playwright
node scripts/agentWorktree.mjs cleanup 51-api --wait
node scripts/agentWorktree.mjs status 51-api --brief
```

- 只指定已存在的相对路径。按实际情况归档 `build`、`apps/server/target`、`.tmp`、`output/playwright`、`test-results` 或 `playwright-report` 下的证据。运行 Web 单测后，若存在 Vitest 结果缓存，再执行 `.\scripts\agentWorktree.ps1 archive 51-api --file apps/web/node_modules/.vite/vitest`。
- 每次归档保存在主检出旁的 `<仓库名>.agents/evidence/`。清理前核对所有未跟踪文件，包含 Git 忽略的文件。工具检查文件名和链接，不会脱敏文件内容。测试截图、原始错误上下文和日志可能包含私有数据，仅限本地留存。
- 合并记录要求工单尖端可从指定提交追溯，且提交已进入目标分支。后继工单的创建还会检查基线是否包含前置成果。压缩合并或挑选提交无法证明祖先关系时，保留原树供人工核查。
- 每票合入后即可单独清理；在受作业对象托管的 Windows Agent Shell 中优先使用 `cleanup <id> --wait` 前台同步完成清理，避免父 Shell 退出时终止后台子进程导致状态停留在 `running`。先停止开发服务、测试、编辑器自动保存和其他写入者。脚本会复核内容和文件身份，但最后检查与 Git 移除之间没有排他锁。从归档开始到 `cleanup.state` 为 `done`，不要再写入该树。遇到 `blocked` 先核对错误、分支和文件，保留用户内容。不要强制删除、清扫其他工作树或删除分支。
- 如果无 `--wait` 的后台清理长期停留在 `running`，先用 `status 51-api` 核对 `cleanup.pid` 和 `cleanup.job`。确认后台进程和相关 Git 操作都已退出、树仍完整后，可运行 `node scripts/agentWorktree.mjs recover 51-api --job <完整任务编号>`。只有匹配该任务且系统确认进程不存在时才转为 `blocked`，核对无误后再显式运行 `cleanup 51-api --wait`。

## 合并前保护本地草稿

从有本地改动的目标检出根目录调用 [protectMerge.mjs](../../scripts/protectMerge.mjs)。先确认当前分支及上游、目标提交和授权范围。工具只处理快进合并，不会替你提交、推送或决定文本冲突的取舍。

若多个工单已分叉，在独立的干净集成树上从目标分支当前提交开始，依次合入工单并解决冲突，验证通过后再回到有草稿的检出，以下面的流程快进到集成分支。预检前暂停会自动写入文件的编辑器或服务。

```powershell
git status --short --branch
git fetch origin main
node scripts/protectMerge.mjs plan codex/64-integration
```

将示例分支替换为实际的合并来源。当前分支需要有可读取的远端上游。独立保存预检输出的 `directory` 和 `sha256`。核对仓库外目录中 `manifest.json`、`original/`、`staged/` 和 `result/`。有文本冲突时只编辑 `conflicts` 列出的文件，保留双方有效内容并清除冲突标记。暂存层冲突或未跟踪文件会被覆盖时先停下核查。基线或草稿变动后重新预检。

如遇暂存层冲突，保留提示的预检目录，分别比对 `staged/` 的暂存版本、`original/` 的工作副本和目标分支。先与改动所有者确认哪些内容应保留在暂存区，在独立检出验证处理方案。只有在原检出的冲突条件已解除后才能重新预检。没有完整清单的目录不能用于 `apply`。

```powershell
node scripts/protectMerge.mjs apply "<预检目录>" "<清单SHA-256>"
node scripts/protectMerge.mjs verify "<预检目录>" "<清单SHA-256>"
git status --short --branch
git diff --cached --stat
```

确认暂存、未暂存、未跟踪内容和原件校验结果符合预期。远端仍在合并前的提交时，本地合并和公开交付是两个状态。仅在明确授权推送后执行相应 Git 操作，并再次运行 `verify` 核对远端。妥善保管仓库外备份，其中可能包含私人文件。

执行中断或磁盘写入失败时，先核对 `git status` 和 `git rev-parse HEAD`，比对清单的 `head`、`target` 和原稿。若已开始写入，检查 `apply-*/index.original` 和恢复提示，避免用硬重置覆盖需要保留的修改。
