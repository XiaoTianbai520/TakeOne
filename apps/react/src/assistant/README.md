# 工作台助手

`AssistantDock` 处于项目级 `EditorContext` 下，与按画布重新挂载的 React Flow 分离。菜单、文件弹窗、切换画布、切换对话和收起助手都只改变视图。账号或项目切换时销毁当前运行时，清理普通对话流和轮询。标签页仅保存按用户与项目区分的会话标识，启动时再经本人的 `/api/agent/list` 校验。

- `runtime.ts` 中的 `assistant.start()` 负责首次打开时读取历史，`assistant.select()` 创建空会话，`assistant.select(file)` 打开已有会话。调用 `assistant.send({ prompt, providerId, modelId, thinkingLevel?, attachments?, mentions? })` 时没有当前会话会先创建。首页携带需求时应先消费一次入口参数并展开，只走发送路径，避免同时恢复旧会话。
- `conversation.tsx` 中的 `Composer` 负责输入，`Message` 展示回复、附件、引用与工具卡。画布操作接入时在发送前通过 `EditorContext` 固定编辑器与路径。向服务端声明工具的请求需处理该次流及其子助手的 `canvasCall`，结果回传 `/api/agent/canvasResult`。当前对话未声明画布编辑工具。
- `question.tsx` 按工具提供的结构化字段收集回答。确认、取消与跳过统一使用 `assistant.answer(callId, input)`。客户端按调用 ID 阻止重复提交，服务端校验当前账号、项目与待回答的问题。
- `stream.ts` 按会话、消息和块归并增量与最终全文。普通流在收到 `done` 前断开只轮询原会话详情，绝不重发提示词。取消后的部分回复带中断标记。服务端自主任务应使用自身的任务标识与停止接口，独立于普通流的生命周期。

在仓库根目录运行 `bun run build:react` 后，用 `bun run test:react:built "-De2e.grep=右侧助手"` 验证。测试仅使用受控本地 HTTP 模型与 BrowserIT 隔离的远程 PostgreSQL Schema。
