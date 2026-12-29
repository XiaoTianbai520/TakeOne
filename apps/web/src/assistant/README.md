# 工作台助手

`AssistantDock` 处于项目级 `EditorContext` 下，与按画布重新挂载的 React Flow 分离。菜单、文件弹窗、切换画布、切换对话和收起助手都只改变视图。账号或项目切换时销毁当前运行时，清理普通对话流和轮询。标签页仅保存按用户与项目区分的会话标识，启动时再经本人的 `/api/agent/list` 校验。

- `runtime.ts` 中的 `assistant.start()` 负责首次打开时读取历史，`assistant.select()` 创建空会话，`assistant.select(file)` 打开已有会话。调用 `assistant.send({ prompt, providerId, modelId, thinkingLevel?, attachments?, mentions? })` 时没有当前会话会先创建。首页携带需求时应先消费一次入口参数并展开，只走发送路径，避免同时恢复旧会话。
- `conversation.tsx` 中的 `Composer` 负责输入，`Message` 展示回复、附件、引用与工具卡。`AssistantDock` 在发送时通过 `EditorContext` 固定编辑器与路径。`canvas.ts` 的 `run` 处理该次流及其子助手的 `canvasCall`，结果回传 `/api/agent/canvasResult`。
- `question.tsx` 按工具提供的结构化字段收集回答。确认、取消与跳过统一使用 `assistant.answer(callId, input)`。客户端按调用 ID 阻止重复提交，服务端校验当前账号、项目与待回答的问题。
- `stream.ts` 按会话、消息和块归并增量与最终全文。普通流在收到 `done` 前断开只轮询原会话详情，绝不重发提示词。取消后的部分回复带中断标记。服务端自主任务应使用自身的任务标识与停止接口，独立于普通流的生命周期。

在仓库根目录运行 `bun run build` 后，用 `bun run test:e2e:built "-De2e.grep=右侧助手"` 验证。测试仅使用受控本地 HTTP 模型与 BrowserIT 隔离的远程 PostgreSQL Schema。

## 剧本和独立文件交付

点成功工具下方的「打开剧本」可跨画布回到同一个文本节点。关闭后保留原视角。点「打开文件」进入项目文件编辑或预览。交付按钮跟踪原文件的最新版本，移动、删除、同名重建或撤权后都不会猜测新目标。原型分支 `codex/64-80-prototype` 对比工具下方、集中卡片和折叠区三种布局，采用工具下方按钮，窄面板中仍能直接打开。

- 普通模式复用发送时固定的 `canvasCall` 和项目文件客户端。画布查询用纯 TS `canvasQueries.ts` 和 `canvasSchemas.ts`，共享类型来自 `agentTypes.ts`。按 `addNode({type:"textNode", position, label})` 返回的 `node.id` 发现 `getNodeTools`，调用 `nodeTools({nodeId, name:"node:setText", args:{text}})` 首次写入，服务端在同一事务创建正文并绑定节点。已有正文须在 args 加入读取时的 fileId、revision。
- 组装主体时，先查 `getCanvasNodes({nodeIds:[id], fields:["data"], dataKeys:["textPath"]})`，再用 `read({path})` 读取该路径，首行含 fileId 和 revision。画布、对话和项目文件使用相同的工作区授权与版本校验。独立文件 `write` 默认为独占创建，覆盖和 `edit` 都须提供原 fileId 和 revision。
- `delivery.tsx` 只处理成功工具的结构化结果。合成工具可在写入成功后从 FileWriteResult 取值，Java String 返回 JSON `{delivery:{type:"file",projectId,path,fileId,revision,mimeType}}`，在该组件增加工具白名单并校验实际目标。固定成片版本时调用 `openFile(path,{id:fileId,revision})`。不要解析助手回复文字、日志或文件名来定位目标。
- 运行 `bun run test:e2e:built "-De2e.grep=助手交付剧本"`，同时核对实际模型工具目录、改名、移动、选中、适应视口、布局及撤销。用 `bun run test:integration "-Dtest=WorkspaceDocsToolsIntegrationTest"` 复验。

## 普通模式生成

`generateImage`（可传 n）、`generateVideo`、`generateAudio` 与 `generateMediaBatch` 共用一次性确认。普通模式用 `prepareGeneration` 新建节点，`checkGeneration` 在同意后比对文件身份和原版本，先写入本批所有恢复标记。`GenerationAuthorizationGate` 读取项目文件复验内容，`MediaTaskService.submitAgent` 在提交事务锁定画布并绑定节点。前端通过 `/api/ai/media/tasks/by-key` 查本人在本项目的任务。其他成员仅通过 `/api/ai/media/tasks/shared-result` 获取仍绑定于该画布及节点的共享状态和产物。切勿用页面回传的批准标志或模型工具参数代替发起人的确认。

`generateMediaBatch` 接收 1 到 20 个镜头的 shots，逐项以 mediaType、providerId、modelId、prompt 和对应参数描述。工具先逐项入队并允许并发执行，再逐个等待，结果含 nodeId、status 和 files。自主模式应复用服务端任务提交与终态读取，改用持久化授权和服务端画布操作。

图片镜头可额外传入 mentions，每处均为 {sourceId,start,end}，按 UTF-16 左闭右开标出原文里的 @名称。不要与手工传入的 images 混用。前端用 setPrompt 绑定并建立连线。Java 端 GenerationAuthorizationGate 在确认前调用 MediaTaskService.preview，提交时重新执行 CanvasInput.resolve 和供应商输入校验。未绑定的 @名称 仍为普通文字。

## 自主任务

对话输入区的自主模式只授权一次。发送前固定当前编辑器并保存，POST /api/agent/tasks 传 projectId、path、revision、idempotencyKey（UUID）、prompt、providerId、modelId、可选 thinkingLevel 和 sessionFile、limits。limits.image、limits.video、limits.audio 必须分别为非负整数或 "unlimited"。相同键重试不得更改请求内容。sessionFile 仅提供本人历史上下文。任务提示词、汇报、步骤与授权记录独立于普通聊天流。

GET /api/agent/tasks?projectId= 查询当前账号在项目中的自主任务，POST /api/agent/tasks/{id}/stop?projectId= 停止后续推理和生成。收起、断开、重开均不重发任务。已提交请求继续收取终态，未提交的不再派发。服务器和模型服务需保持运行。画布没有本地待保存修改时随进度重新读取。

服务端 agent/autonomy 的 AutonomousRunner 组装最小工具集和受授权约束的文本模型。对生成请求复用 MediaGenerationToolkit 的 validate 以及 MediaTaskService.submitAsync、awaitAgentTask。AutonomousStore.plan 持久化原始步骤，reserve 锁父任务行预留各类次数。排队和校验不计次，media/service/AutonomousDispatch.claim 在 HTTP 或 ComfyUI 发出生成请求前按同一父任务行锁检查身份、授权与步骤，写入 dispatched_at。步骤 request_key 由服务端分配，使用 autonomous: 前缀。恢复已有步骤须按原键和 media_task_id 查回结果，不得另分配键。AutonomousCanvas 只写本次授权的画布文件，读写时校验文件身份、版本及目标数据。

运行 bun run build 后以 bun run test:e2e:built "-De2e.grep=自主任务" 验证。测试启动本机 HTTP 替身，关闭整个浏览器上下文，再以新会话登录检查进度和停止后的真实请求数量。

## 并发计次与追加

自主模式可调用 subAgent({ tasks: [{ name, task, role? }] }) 并行处理独立镜头。主、子助手复用 AutonomousRunner.agent 的授权、工具和角色白名单。子助手不再委派，工作区并发限制与普通模式共用。generateMediaBatch 内部保持顺序，独立分支可以同时生成。图片按请求的 n 占用，未传时为 1，视频和音频按请求各 1 份。排队只预留，HTTP 与 ComfyUI 提交前写 dispatched_at 计次，提交后失败仍计次。停止会取消所有尚未提交的步骤，已提交的继续显示真实结果。

POST /api/agent/tasks/{id}/extend 接收 { projectId, mediaType, amount, idempotencyKey }，发起人可为运行中或等待追加的任务追加一种类型的正整数次数。幂等键为 UUID，网络重发沿用原键和参数。限额按类别独立，只有创建任务时可显式选择不限。追加与预留在同一数据库事务持有父任务锁，按原步骤顺序选取该类可负担且从未提交的步骤，不重跑编排。服务器和模型服务须保持运行。GET 返回的 steps 中 quantity 为请求份数，used 为已提交份数，父任务 paused 表示编排已退出且仍有步骤等待追加。

扩展自主选材或组装时，主、子助手工具在 AutonomousRunner.agent 同一处注册。校验、预览、搜索和草稿操作不调用生成服务。非额度原因暂停的步骤保留 awaiting_quota=false，追加不会重试它们。重新提交失败镜头须新建 Shot，恢复已有任务只能用原键。AutonomousRunner.generateOne 持画布锁准备、验证和提交，释放后等待供应商，回写时重新获取画布锁并核对版本。不要把等待生成放在画布锁或 PostgreSQL 事务内。

运行 bun run test:e2e:built "-De2e.grep=自主任务" 覆盖四张图、独立音视频、并行子助手争用、并发追加、授权隔离与停止在途请求。

自主镜头有画布提及时，AutonomousCanvas.prepare 写入原文、提及和输入边，AutonomousRunner.generateOne 在提交前调用 MediaTaskService.preview 和 requireReady()，再合并 fields。超限步骤保留草稿及原因，没有派发就不计次，后续独立步骤可继续。浏览器回归见 tests/e2e/react/autonomousSelection.spec.ts。

## 自主选材和换模

自主任务通过 mentions 绑定授权画布中的节点，不接受裸文件路径。生成步骤实际执行时和供应商请求发出前均核验选材授权。普通模式仍由创作者确认具体模型和关键帧。

AutonomousSelection 按发起人的当前模型目录试选，优先保留可用的原视频和首选模型。若当前模型容纳不了全部参考，会尝试同类兼容模型。保留可用参数，超出范围时选择目录允许的值，图片张数和发声角色始终不变。视频主体用于生图时，只有无法使用原片才尝试代表性关键帧。成功后可在生成历史核对实际模型、参数、参考顺序和关键帧。

没有兼容模型时，保留完整镜头草稿供后续编辑。缺少画布授权、需要额外共享确认或模型不兼容都会暂停对应步骤，并在任务中显示原因。steps[].awaitingQuota 仅在等待追加次数时为 true。用 `bun run test:e2e:built "-De2e.grep=自主选材"` 核对测试供应商请求和授权。

## 助手主动搜索范围

设置 → 个性化保存 personalization.assetSearch。canvas、saved 允许 ask 或 allow，history、uploads 允许 ask、project 或 all。初始分别为 canvas=allow、history=project、uploads=ask、saved=ask。输入区「本次选材」只向本次 /api/agent 或 /api/agent/tasks 发送 searchGrant 的额外来源。服务端只接受本人提交的结构化授权，聊天文字、委派内容和模型参数均不能扩大范围。手动 @ 仍只选当前画布。

主助手与子助手均用 searchLibraryAssets({ scope, projectId?, query?, mediaType?, page?, limit? })。scope 为 canvas、history、uploads 或 saved。返回 items 和 hasMore，page 从 0 开始。资产身份取 scope 与 assetId，只有 canvas 的 assetId 是当前画布节点 ID。历史和上传的 projectId 只能缩小范围。库中候选没有可直接共享的链接。需私人或其他项目内容时，提示用户在素材库中确认并放入画布。自主任务在这之前不能拿候选 ID 直接合成或绑定。

## 按同一份剧本组装主体

普通模式的主助手和有画布权限的子助手先取文本节点的 textPath，调用 read，再按当前画布的节点 ID 选材。缺少的素材由 generateMediaBatch 经用户确认后并行生成。返回的 nodeId 是素材节点，先完成的音色留在该节点。不要从文件名猜测绑定，也不要将私人库标识或路径当作节点。

assembleSubject 接收 scriptNodeId、正文 fileId 和 revision、name、category、可选 description。图片方案传 imageNodeIds（主图在前，1–4 项）与可选 voiceNodeId。独立视频只传 videoNodeId。缺视觉参考时不写入。可选音色用原文在同一轮工具会话中另开一批重试，两次均失败后可改传 failedVoiceNodeIds（两个失败节点 ID）。此时图片主体仍有效，节点摘要显示「音色待补」。在主体设置或连线中补上音色后清除提示。该状态保存在 data.voicePending，不写入主体描述。原型分支 codex/64-102-prototype 的三个位置中，摘要不增加高度也不超出节点边界。

普通模式在批量生成返回前用 generationBatchSettled 保存各素材节点的终态，避免轮询晚到使下一张确认卡的版本失效。prepareSubject 仅按本人和项目查回选中任务的终态，先保存再返回编辑器文件身份与版本。服务端检查当前选材范围、成员身份及正文版本，调用 SubjectAssembly.append，按原画布的文件 ID、版本与摘要提交。subjectCommitted 复用放入后的加载和撤销。组装不调用生成接口，也不创建历史卡。工具返回主体 nodeId 和实际消歧后的名称，镜头可用这两项绑定完整原文中的 mentions。

在仓库根运行 bun run build 和 bun run test:e2e:built "-De2e.grep=助手按剧本" 复验。

## 自主组装与人工冲突

自主任务的主助手、general 和 canvas_director 通过同一套服务端工具操作本次授权画布。创作者先给出任务和各类次数，后续组装无需打开网页。工具读取和提交均复核任务状态、当前成员资格、选材范围和原文件身份。

- 用 `getCanvas()` 检查节点、产物和 canvasRevision。用 `readCanvasScript({scriptNodeId})` 读取该画布文本节点对应的正文，核对 text、fileId、revision 和 canvasRevision。
- 用 `assembleSubject` 传入与普通模式相同的参数，额外提供检查产物时的 canvasRevision。生成失败后用同一原文重新发起生成，每次真实提交各计一次。只有首次失败后另行安排的同原文音色重试也已提交并失败，才能按顺序提供两个 failedVoiceNodeIds。缺视觉参考会暂停本次组装，继续其他镜头。
- 用 `updateSubject({canvasRevision,nodeId,sourceId})` 采用已连接上游的最新产物，其他组成保持原样。也可传 voiceNodeId 补音色，或传 name、category、description 调整主体。成员先保存时，旧计划会被拒绝，重新读取后按新版本调整。已提交镜头保留锁定输入。生成节点发生写回冲突时，成果可从任务和生成历史查看。
- `discardDraft({canvasRevision,nodeId})` 只清理本次任务中失败、未修改、无连线的临时生成节点，一次清理成功后不能再次自动清理。没有删除资产、历史或项目的工具。私人素材仍须本人确认放入。

GET /api/agent/tasks 返回的 steps 只计算生成步骤。actions 单独记录画布操作，含 tool、name、status、reason 和成功后的 nodeId、canvasRevision。status 为 assembled、updated、discarded 或 paused。summary 汇总模型回复、实际生成问题和画布操作结果。追加额度只会恢复等待次数的镜头。

#108 演练可在构建后运行 `bun run test:e2e:built "-De2e.grep=自主组装"`。assistantSubject.spec.ts 通过受控模型和两个成员会话核对人工先保存、独立结果、音色重试、清理与撤权。autonomousSelection.spec.ts 在第一个请求送达后修改主体，按供应商收到的两组图片比较锁定与后续输入。停止、关闭网页、追加与并行争用另用 `-De2e.grep=自主任务` 验证。

## 成片合成

在已打开的画布对话中按顺序提供视频和配音节点。助手调用 `composeVideo`，`clipsJson` 和 `audioJson` 分别传入含 `nodeId` 的 JSON 数组字符串。画布配音依次接续并替换原声，未提供配音时使用分镜原声。仅使用已获授权的共享项目素材 ID 时，沿用原有多音轨混音规则。私人上传和个人原件需要先确认分享并添加到画布。

`prepareComposition` 仅同步本人的待完成结果并保存原编辑器。服务端按文件 ID 和版本读取绑定的当前画布，确认节点输出及画布持有或生成文件。在提交事务内锁定项目成员和画布，复核选材权限与不可变对象，执行时只读取 `composition_input`。成功事务再锁定成员，在项目根目录独占创建成片，与合成记录共用不可变对象。相同文件名、丢失权限或任务取消均不替换原文件。对话交付实时查询作业，按原文件 ID 与版本打开项目文件预览，原型分支 `codex/64-107-prototype` 选用工具下方按钮。

在仓库根目录用 `bun run build` 和 `bun run test:e2e:built "-De2e.grep=对话合成"` 复验。需要系统可用的 ffmpeg 和 ffprobe。浏览器测试使用本地受控模型、自制分镜、测试音轨及隔离存储。

## 首页创作与对话附件

首页快捷模板追加到正文。选择文本模型后，点「开始创作」或按 Ctrl / ⌘ + Enter 直接创建「未命名项目」和「未命名画布」，使用新对话。只传附件时保持空提示词。「空白项目」单独确认名称。已有项目从卡片或项目列表打开，普通打开、刷新或回到历史页面时助手收起。

- 首页输入框下方保留附件和文本模型入口。切换到素材库或全部项目会保留草稿。离开创作区或打开管理操作后，迟到的创建回包不会触发自动发送。
- `stageCreation` 只在当前账号的内存中暂存正文和附件，导航只带随机标识。工作台验证项目并打开画布后，`takeCreation` 按账号、项目和标识取走需求，仅在初始画布成功打开时执行一次 `assistant.send`。首次打开失败后手动打开画布只恢复草稿。刷新不会恢复未发送的草稿，也不会再次发送。
- 首页和普通对话可点回形针、拖放或粘贴外部媒体。发送时通过 `uploadExternalMedia` 写入本人「我上传的」，用素材 ID 走服务端鉴权读取。图片按现行对话能力内联，视频和音频提供素材引用。取消发送不删除已成功上传的媒体，同一草稿重试沿用原幂等键。私人 Markdown 通过 `/api/workspaces/text/attachments` 上传，已收到的回执留在同一份草稿内供重试。仅进入画布后可预览并确认分享独立副本。
- 画布正文选段通过文件身份、版本与选区引用。附件适用于普通对话，自主模式沿用授权画布选材。

### #108 演练

在隔离环境运行 `bun run build` 和 `bun run test:e2e:built "-De2e.grep=首页创作"`。四个场景使用本机受控文本模型，截图在 `.tmp/react/`。

1. 已有同名项目时，填入模板和正文，选择第二个模型，双击开始创作。只新增一个项目和一张画布，模型收到一次请求。刷新后收起，手动打开不重发。
2. 取消创建空白项目，切换素材库并返回。首页和对话各发送一次媒体和私人文档，取消分享时不生成项目副本。另一成员无法获取原件。
3. 浅色主题先附文档再附图片。延迟图片上传回包，取消时尚无对话或模型调用。重试后文档与图片均复用上传结果，模型只收到一次请求。
4. 初始画布写入失败，手动创建另一张画布后核对草稿和未发送提示。
