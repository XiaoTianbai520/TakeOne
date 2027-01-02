# 对话、生成计划与停止

> 历史记录。新对话由 [ADR 0018](../adr/0018-storyboard-review.md) 取代本流程。以下仅用于核对切换前已受理项和恢复规则。

## 发送消息

会话、会话列表和流不含审批模式，不再提供切换接口。`POST /api/agent` 传 `operation: "arrange"` 表示只编排，本轮不确认、不生成、不导出。常规消息省略 `operation` 或传 `"execute"`。会话首帧示例

```json
{"type":"session","file":"a.jsonl","runId":"run-35077515-25d1-4afd-b963-d9b97f3ffe3f"}
```

## 生成与确认

主助手和子助手共用一份计划。新镜头通过 `prepareGeneration` 保存草稿。已编排镜头用 `generateStoryboard` 一次列出节点 ID，包括需要等待本批上游的下游。确认卡以 `generation` 数组列出每个节点的名称、模型、参数、数量、原文和可选的 `references`、`frames` 及 `dependsOn` 上游节点 ID。子助手沿用 `subAgentEvent` 包装。只允许当前画布节点引用，不能直接传文件路径。

```json
{"type":"question","callId":"afc4b141-8225-4b27-917f-46d2951ce182","toolCallId":"tool-1","title":"生成计划","question":"核对后整批提交，受理后可关闭页面。","options":["确认生成","拒绝"],"generation":[{"nodeId":"shot-1","mediaType":"image","providerId":"studio","modelId":"img","modelLabel":"镜头图","prompt":"  雨夜\n远景","parameters":{"ratio":"16:9"},"count":1}]}
```

用 `POST /api/agent/answer` 提交决定。始终传主对话的 `sessionFile`，包括子助手的卡片。每张卡的 `callId` 仅在原对话流中有效且只能消费一次。

```json
{"projectId":9,"sessionFile":"a.jsonl","callId":"afc4b141-8225-4b27-917f-46d2951ce182","decision":"approve"}
```

仅 `approve` 同意本批，`reject`、`cancel`、`skip` 均保留草稿且不提交。普通提问仍用 `answer`、`values`、`skipped` 或 `cancelled`，不可混用。重新核对时输入、版本或设置已变则停止本次提交，需重新发起确认。生成确认不授予分享或永久删除权限。

`checkGeneration` 核对文件身份、保存版本与整批目标。服务端登记请求和画布标记后，经 `canvasCommitted` 通知浏览器重读。再次核对输入与授权，同一事务受理根任务和等待项。判断受理应使用计划查询或生成工具返回的 `{planId,nodeId,status}`，其中 `status` 为 `accepted` 或 `waiting`。只收到确认回答的 HTTP 响应不足以判断受理。详见[生成请求恢复](generation-recovery.md)。

## 计划查询与取消

- `GET /api/ai/media/plans?projectId=9&fileId=…` 返回本人当前画布进行中的批次和最近一批。每项包含 `planId`、`nodeId`、`mediaType`、`status` 和可空的 `note`。计划状态包含等待上游的 `waiting`、未提交的 `skipped` 及媒体任务状态 `pending`、`submitting`、`running`、`completed`、`failed`、`cancelled`。
- `POST /api/ai/media/plans/{id}/cancel` 请求体为 `{"projectId":9,"fileId":"…"}`。只处理本人本画布计划中等待依赖和仍可撤回的排队任务。已出队的任务继续执行。其他成员不得查询或取消本人的计划。

## 助手选材

主助手和子助手均只按本轮画布的节点 ID 引用素材。服务端不提供访问素材库、代放或通过工作区路径导入媒体的对话工具。缺少素材时请用户手动添加。私人对话附件分享与永久删除仍独立确认。

## 停止与结果恢复

点击停止或 `pagehide` 时用 `POST /api/agent/stop` 发送下例，离开时使用 `fetch(..., {keepalive:true})`，同时中止原对话流。停止绑定主对话及该次流的 `runId`，响应 `data.stopped` 为布尔值，过期的运行标识不能停止新消息。

```json
{"projectId":9,"sessionFile":"a.jsonl","runId":"run-35077515-25d1-4afd-b963-d9b97f3ffe3f"}
```

受理前停止或断连会结束本轮提交，按原恢复机制清理未受理绑定。受理后计划独立于对话，已确认的下游由服务端接续。未选中的节点不会随画布连线启动。上游失败或取消、输入被替换时跳过相关下游，其他分支照常执行。重开仅查询，不补交。追加和重试必须由用户重新发起。
