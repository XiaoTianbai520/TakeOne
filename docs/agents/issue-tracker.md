# 工单跟踪

TakeOne 的工单和需求规格使用 GitHub Issues。使用 `gh` 在 `XiaoTianbai520/TakeOne` 操作。写入前可用 `gh repo view --json nameWithOwner` 核对目标。`gh issue` 命令均可显式传入 `--repo XiaoTianbai520/TakeOne`。

## 工单操作

- 发布工单或需求规格时，使用 `gh issue create --title "标题" --body-file <文件>`。
- 读取工单时，使用 `gh issue view <编号> --json number,title,body,labels,comments`。
- 查询待处理工单时，使用 `gh issue list --state open --label <标签>`，按任务调整状态和标签。
- 创建子工单时，传入 `--parent <父工单编号>`。关联已有子工单时，使用 `gh issue edit <父工单编号> --add-sub-issue <子工单编号>`。
- 使用 GitHub 原生依赖记录阻塞关系。创建工单时传入 `--blocked-by <阻塞工单编号>`，或使用 `gh issue edit <工单编号> --add-blocked-by <阻塞工单编号>`。使用 `gh issue view <工单编号> --json blockedBy` 查看阻塞工单，全部关闭后即可开始。
- 添加或移除标签时，使用 `gh issue edit <编号> --add-label <标签>` 或 `--remove-label <标签>`。标签映射见 [分诊标签](triage-labels.md)。
- 评论使用 `gh issue comment <编号> --body-file <文件>`。关闭前先评论说明，再运行 `gh issue close <编号>`。

## Pull requests as a triage surface

**PRs as a request surface: no.**

## Wayfinder

- 使用带 `wayfinder:map` 标签的工单记录计划、已定事项和待澄清问题。将任务关联为子工单，并使用 `wayfinder:research`、`wayfinder:prototype`、`wayfinder:grilling` 或 `wayfinder:task` 标明类型。
- 按计划顺序选择第一条开放、未分配且没有开放阻塞项的子工单。用 `gh issue edit <编号> --add-assignee @me` 认领。
- 完成后在子工单留言说明结果并关闭，再把结论与工单链接补到计划工单的 `Decisions so far` 章节。
