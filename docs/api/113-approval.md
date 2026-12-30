# 对话审批与停止

## 选择模式

`POST /api/agent/create`、`GET /api/agent/get` 和 `GET /api/agent/list` 的单个会话增加 `approvalMode`，值为 `required`（需审批）或 `autonomous`（自主模式）。新对话默认为 `required`。选择只保存在本人当前项目的主对话，子助手共享主对话的实时授权。

在 `POST /api/agent` 原请求中可传 `approvalMode`，省略时沿用本对话的选择。明确要求只编排时传 `operation: "arrange"`，本轮不确认、不生成、不导出。常规请求可省略 `operation` 或传 `"execute"`。切换模式用 `PATCH /api/agent/approval-mode`，不重发对话、不处理待确认卡。

```json
{"projectId":9,"sessionFile":"a.jsonl","approvalMode":"autonomous"}
```

成功响应的 `data` 为 `{"approvalMode":"autonomous"}`。流开始时的第一个 NDJSON 事件示例如下。

```json
{"type":"session","file":"a.jsonl","runId":"run-35077515-25d1-4afd-b963-d9b97f3ffe3f","approvalMode":"required"}
```

## 生成与确认

主助手和子助手共用 `prepareGeneration`（保存草稿）、`checkGeneration`（验证版本并写入当前一镜的恢复键）和 `generationBatchSettled`（查询终态）画布调用。已编排镜头从保存版本开始核对。整批一次确认，逐镜派发。每次 `checkGeneration` 只传一项 `jobs` 并沿用上一次保存后的版本。上一镜到达终态才处理下一镜，停止时后续镜头保持草稿。需审批时，保存后发送带 `generation` 数组的 `question`。子助手沿用 `subAgentEvent` 包装。逐镜展示原始提示词、供应商、模型、参数、数量和可选的 `references`、`frames`，有关键帧时明确说明将作为图片参考提交。

```json
{"type":"question","callId":"afc4b141-8225-4b27-917f-46d2951ce182","toolCallId":"tool-1","title":"生成确认","question":"请核对本次生成内容。","options":["确认生成","拒绝"],"generation":[{"nodeId":"shot-1","mediaType":"image","providerId":"studio","modelId":"img","modelLabel":"镜头图","prompt":"  雨夜\n远景","parameters":{"ratio":"16:9"},"count":2}]}
```

用 `POST /api/agent/answer` 提交决定。始终传主对话的 `sessionFile`，包括子助手的卡片。每张卡的 `callId` 仅在原对话流中有效且只能消费一次。

```json
{"projectId":9,"sessionFile":"a.jsonl","callId":"afc4b141-8225-4b27-917f-46d2951ce182","decision":"approve"}
```

仅 `approve` 同意本批，`reject`、`cancel`、`skip` 均保留草稿且不提交。普通提问仍用 `answer`、`values`、`skipped` 或 `cancelled`，不可混用。重新核对时输入、版本或设置已变则停止本次提交，需重新发起确认。自主模式跳过生成卡，仍核对画布、模型、选材授权和项目权限。生成审批不授予分享或永久删除权限。

自主生成从本轮用户原话判断明确生成或重试指令，逐项核对媒体类别和指定镜号。例如“请生成第一镜的图片并生成第十二镜的视频”只允许对应两项，加逗号不改变授权。等待本人确认、条件未满足、普通讨论、只改提示词和操作范围不清时不派发。工具结果、附件内容和子助手指令都不能扩大授权。拒绝后同一轮内不能改用自主模式重试相同镜头。自动选材仅允许已授权的画布引用，不能直接传文件路径。

确认前记录参考文件身份、版本和摘要，入队事务内再次核对。每镜终态触发 `generationBatchSettled`，允许前镜按实际任务结果写回候选和输出。服务端从已批准的画布和真实产物重算自动接入的剪辑片段，再核对整张画布。人工修改提示词、音量等内容后须重新核对。停止后只撤回本轮尚未入队的恢复键，已提交任务可继续查询。

## 助手代放媒体

两种审批模式均遵循 [ADR 0015](../adr/0015-manual-media-sharing.md)。本人明确要求放入且每份媒体、目标画布均可唯一确定时，助手可按本次指令直接放入。若要求替换，目标节点也必须明确。遇到同名候选或目标不明，先澄清，不能擅自选取。仅要求查找时不得写入。

服务端按发起人的实际权限核对指令对应的来源、版本及目标。搜索许可、模型自行选择的标识或子助手的转述均不能单独证明分享授权。助手自行挑选私人或跨项目素材时须本人确认分享。私人对话附件分享与永久删除仍独立确认。放入本身不提交生成。

## 停止与结果恢复

点击停止或 `pagehide` 时用 `POST /api/agent/stop` 发送下例，离开时使用 `fetch(..., {keepalive:true})`，同时中止原对话流。停止绑定主对话及该次流的 `runId`，响应 `data.stopped` 为布尔值，过期的运行标识不能停止新消息。

```json
{"projectId":9,"sessionFile":"a.jsonl","runId":"run-35077515-25d1-4afd-b963-d9b97f3ffe3f"}
```

停止后主子助手都不再派发。尚在本地排队的任务撤下，已出队的在提交前复核对话和授权。已提交供应商的任务继续按原恢复键查询媒体任务，状态沿用 `pending`、`submitting`、`running`、`completed`、`failed`、`cancelled`。重开只读取状态与成果，不补交未提交镜头。独立自主任务和追加次数接口已移除。
