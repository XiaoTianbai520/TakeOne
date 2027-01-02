# 剧本审核、分镜编排与固定批次

以 [ADR 0019](../adr/0019-script-fixed-batch.md) 和[四节点契约](122-four-nodes.md)为准。配对样例见 [agent.json](122/agent.json)。

1. 原画布普通对话提供 draftScript，text 创建剧本文本节点，或用 nodeId 交付已有剧本。返回 id 和 delivery，含项目、画布、节点及正文文件身份。正文编辑复用已有保存流程。未确认不注册拆镜或编排工具。
2. 点击「确认剧本」后 POST /api/agent，沿用 projectId、sessionFile、文本模型、prompt，传 operation="split"、canvas={id:原路径,confirmedScript:{id,revision:已展示的正文版本}}。只读取同一会话成功回执对应的已保存快照。原件不符、正文变动、权限失效均阻断。该轮才提供 draftStoryboard，输入 shots 为 1 至 64 项。每项仅有 description（1 至 2000 字符，不能全为空白）与 duration（1 至 600 整数秒）。返回 {id,path,fileId,revision,shots}，保存在本人的对话工具结果中。此时不能调用 arrangeStoryboard。
3. 前端编辑顺序、描述和时长。点击「确认编排」向 POST /api/agent 提交原 projectId、sessionFile、语言模型、prompt、operation="arrange" 和 canvas={id:原路径,confirmedStoryboard:{id,shots}}。条数保持一致。非法输入返回 400，未匹配本人原会话与画布的清单返回 409。确认消息按服务端核对的清单形成。私人附件和选段的受限阅读轮次不能同时确认。
4. 仅该轮提供 arrangeStoryboard({shots})。同轮其余工具只允许查询画布、读取技能、列出模型，不提供正文或布局修改工具。按数组顺序从 1 编号，每镜至少含 image、video、audio 中一项。设置包含 providerId、modelId、prompt，可选 parameters、mentions。主要提示词保留已确认描述。可调时长的视频沿用清单秒数，不支持的组合须调整。无时长控件的模型在提示词中保留建议。续编用同一画布的 imageNodeId、videoNodeId、audioNodeId。新建的同镜图片和视频自动建立直接提及。
5. 按发送时的编辑器、清单文件身份与版本重新核对，条件保存一次。失败不提交生成。成功返回 {id,path,fileId,shots,revision,nodeIds}，nodeIds 只含本次配置的媒体节点，排除只作引用的节点，id 是服务端签发的本次批次 UUID 并通过 canvasCommitted 通知编辑器重读，版本冲突或断流后先核对原画布，不自动重放。普通问答、脚本和工具不能提交生成或导出。
6. 单节点、历史、直接引用和拼接按现有接口执行。未就绪的输入可编辑，提交缺失输入按 WAITING_FOR_INPUT 拒绝。停止对话不撤回已受理任务。

## 生成

- 用户点击「开始全部生成」时先保存画布，再 POST /api/ai/media/plans/{id}/start。只接受 {projectId,sessionFile,path,fileId,revision}。节点由本人原会话的编排回执确定，模型、参数、提示词和直接提及取自提交版本。禁止客户端另附节点或模型。无权、过期、缺失输入、依赖循环等返回错误，界面显示阻断原因。
- GET /api/ai/media/plans/{id}?projectId=…&fileId=… 返回本人该批次的条目数组，未受理为空。启动成功和重放返回同样结构，每项含 planId、nodeId、mediaType、status、note。waiting 等上游，completed 已交付，failed 失败，cancelled 已取消，skipped 已跳过。处理中沿用媒体任务状态。断线只查询，禁止自动补交。
- POST /api/ai/media/plans/{id}/cancel 只传 {projectId,fileId}，终止等待项和可撤回的排队项。已开始任务沿用单件取消规则。失败或跳过项只由用户单独重试，不续用旧批次。
