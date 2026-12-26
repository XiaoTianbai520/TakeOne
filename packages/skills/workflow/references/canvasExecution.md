# 画布执行

> **模型路由与 Seedance 使用边界：** 本文件只负责画布与真实模型参数/引用的执行，不参与 Seedance prompt 的创作。若命中主 `SKILL.md`「视频模型路由总则」的本地 ComfyUI、其他 H3 或其他非 Seedance 路线，按所选模型的规范完成提示词；若命中 Seedance 路由（已有可执行剧本/时间轴且未指定非 Seedance 模型），必须先由主 `SKILL.md` 的「Seedance 路由锁存」进入 [PART A](seedanceDirection.md)，**不得把五个画布读取工具、节点的 `node:getConfig` 或配置询问当作 Seedance 之前的入口步骤。** 正式提示词必须先由 PART A 规划/定稿；本文件不得重新分段、改写 A9.1/A9.2 格式、替换 Timeline、补表演/运镜/连续性规则。用户对画幅、分辨率、模式、音频等配置问题的回答只补充当前 Seedance 任务参数，不解除或重置 Seedance 路由。

只用本轮实际提供的工具操作当前 TakeOne 画布。下面是当前合约；实时 `parameters` 是调用依据，宿主文档中的旧例不覆盖它。制作流程见入口，版本和结果记录见[状态与交付](stateAndDelivery.md)。

## 发现与绑定

`getCanvas({})` 只返回激活画布概览；需要类型或画布列表时传 `include: ["nodeTypes"]` 或 `["canvases"]`。用 `findCanvasNodes` 按名称、类型或选择状态定位目标；已知节点 ID 时直接用 `getCanvasNodes` 读取必要字段，`getCanvasEdges` 读取局部连接，`getNodeTools` 发现函数与完整 schema。节点类型可能带运行时前缀，不硬编码。

五个画布读取工具受条数和 64 KiB 体积限制，按 `hasMore` / `nextCursor` 继续分页；节点和连线每页最多扫描 2000 项，空结果但 `hasMore: true` 仍需继续。`totalNodes/totalEdges` 是画布总量而非命中数；`selectedOnly` 现场筛选，不是冻结快照。保持原查询参数，仅替换游标；游标失效重新查询。全图任务分批处理，上下文仅保留当前批次、摘要和游标。`getCanvasNodes` 默认只读 `label/type/position`，端口、正文和输出须显式选择 `ports/data/outputs`；`dataKeys` 仅在选择 `data` 时筛选字段。详情和函数查询的 `nodeIds` 每批最多 20 个，须先去重；移动、重命名、删除和连接每批最多 64 项。

顶层 `nextCursor` 仅用于保持原参数继续节点分页。处理节点任一 `truncated` 时，仅查询所属节点，使用该项路径及偏移，不携带原 `cursor`：`text` 用该项 `path` 和 `nextOffset` 作为 `textOffset` 续读；`entries` 改用 `valueOffset`，没有 `nextOffset` 表示该路径已到末尾。`depth/budget` 沿该项 `path` 缩小范围重新查询，不携带旧 `cursor`；对象/数组的 `valueLimit` 最多 100，字符串的 `textLimit` 最多 4000，正偏移必须指定 `path`。路径最多 64 层和 2048 JSON UTF-8 字节，每段最多 256 字符；`pathDepthLimit/pathBytesLimit/circular` 不可靠重复请求补齐，`keyTooLong` 可用返回的 `nextOffset` 作为 `valueOffset` 跳过该键继续，但被跳过的值仍未读取。不把截断内容当完整证据。

默认复用当前项目和目标画布。有既有台账时核对绑定；用户已明确切换目标则按其授权操作，含糊的“继续”遇到不同绑定先澄清。新建、切换、重命名成功后使用返回的绑定，不沿用旧 ID。

| 工具 | 当前参数形状 |
|---|---|
| `getCanvas` | `{include?:["canvases","nodeTypes"],cursor?,limit?,canvasId?}` |
| `findCanvasNodes` | `{query?,types?,selectedOnly?,cursor?,limit?,canvasId?}` |
| `getCanvasNodes` | `{nodeIds:[...],fields?:["label","type","position","ports","data","outputs"],dataKeys?,path?,valueOffset?,valueLimit?,textOffset?,textLimit?,cursor?,canvasId?}` |
| `getCanvasEdges` | `{nodeIds?:[...],direction?:"incoming"/"outgoing"/"both",cursor?,limit?,canvasId?}` |
| `getNodeTools` | `{nodeIds:[...],names?,cursor?,limit?,canvasId?}` |
| `addNode` | `{type, position:{x,y}, label?}` |
| `nodeTools` | `{nodeId, name:"node:函数名", args:{...}}` |
| `connectNodes` | `{connections:[{source,sourceHandle,target,targetHandle}]}` |
| `moveNodes` | `{moves:[{nodeId,position:{x,y}}]}` |
| `renameNodes` | `{renames:[{nodeId,label}]}` |
| `deleteNodes` / `deleteEdges` | `{nodeIds:[...]}` / `{edgeIds:[...]}` |
| `addCanvas` / `switchCanvas` | `{name?}` / `{canvasId}` |
| `renameCanvas` | `{canvasId?,name}` |
| `fitCanvas` / `arrangeCanvas` | `{nodeIds?}` / `{}` |

批量修改按实际数量限制拆批。`addNode` 不接受任意 `data`、指定 ID 或正文；用返回的 `node.id` 查询 `getNodeTools`，再按完整 schema 用 `nodeTools` 填内容，新增回执不包含函数清单。不要调用旧版单数移动/重命名工具，不直接写画布 JSON。

结构操作的 ID 回执可能缩略为最多 100 项：`arrangeCanvas` 另给 `arrangedCount`，`fitCanvas` 给 `nodeCount`，`deleteNodes` 给 `removedEdgeCount`。`truncated` 只影响返回 ID 列表，不表示只完成预览部分，不为获取完整回执重复操作；改用只读工具核对。`nodeTools` 返回具体业务函数的结果，不受上述五个读取工具的 64 KiB 上限约束。

按现有布局从左到右放内容、资产、片段，同阶段纵向排列，避免覆盖用户节点。用 `fitCanvas` 展示本轮成果；`arrangeCanvas` 会整理全部顶层节点，只在整幅整理属于用户范围时调用。当前没有分组工具，不伪造分组接口。

## 内容与素材节点

- 剧本在画布文本节点上交付。新建时用 `addNode`，取返回的 `node.id`。先查 `getNodeTools`，再通过 `nodeTools` 调用 `node:setText` 写入完整正文。已有剧本先用 `getCanvasNodes({ nodeIds: [目标ID], fields: ["data"], dataKeys: ["textPath"] })` 获取正文路径，再用 `read` 分段读取。按节点函数声明传入 `text` 和读取时的 `fileId`、`revision`。遇到版本冲突时重读并保留人工修改。写入后回读核对，不另存一份可编辑剧本。
- 用户要求独立文档时用 `write` 创建。覆盖或用 `edit` 修订前先 `read`，传回同一份文件的 `fileId`、`revision`。不要通过文件工具修改画布 JSON 或节点正文。
- 正文由节点编辑与保存，不直接写其 `textPath` 绕过界面。状态文件和版本快照用实际文本文件工具保存；快照不作为第二份可编辑正文。
- 素材通过发现的 `node:setImage`、`node:setVideo`、`node:setAudio` 挂载，当前通常为 `{path,mimeType}`。`path` 使用工作区相对路径，指向本工作区实际存在、可读取的文件，不能填写预期输出或外部尚未导入的路径。
- 新图以图片生成节点制作，已采用的图优先用图片素材节点固定。下一版使用新候选生成节点，保留已采用节点和连接；不为重生成替换仍被下游引用的源节点。
- 当前文本节点没有 Agent 可调用的 `generateText`，文字由助手完成后写入。文件工具不保证支持视频理解或二进制复制，具体边界见[交付](stateAndDelivery.md)。

## 按剧本组装主体

普通模式提供 `assembleSubject` 时，按用户指定的画布剧本取 `textPath` 并用 `read` 读取同一份正文。先确定每个主体需要的素材。复用当前画布已有节点，或用 `generateMediaBatch` 将缺少的图片、音频等合并确认、并行生成。每次重试也要确认。按返回的节点 ID 核对每项终态，不拿私人素材标识、文件名或裸路径代替节点 ID。

- 全部就绪后调用 `assembleSubject({scriptNodeId,fileId,revision,name,category,description,imageNodeIds,voiceNodeId})`。fileId 和 revision 取自正文读取结果。图片按主图、辅助图排序，音色可选。独立视频方案用 videoNodeId 替代图片与音色。工具会创建主体和所有输入连线。不要预建空主体，先完成的音色留在音频节点。
- 缺少任何计划使用的视觉参考，暂停该主体及其依赖镜头。仅缺音色时，在同一轮用原文另开一批重试。依然失败可去掉 voiceNodeId，传 `failedVoiceNodeIds` 指定两次失败的音频节点，结果会标明待补。继续独立步骤并汇报缺失项和原因。
- 使用返回的实际名称和 nodeId，通过镜头的 `mentions` 标明完整原文中每处提及的 UTF-16 区间，保留上游产物和主体的独立身份。正文或画布变化时先重读再决定后续步骤。

## 真实引用与提示词

先用 `getCanvasNodes` 的 `ports` 检查源/目标端口的 ID、方向、类型，用 `getCanvasEdges` 检查已有连接。只把本段采用的媒体接给生成节点，不用连线表示阶段、批准或依赖索引。上游还在生成或未采用的候选不能成为正式参考。

生成节点 `prompt` 是本次唯一执行提示词入口，通过 `node:setPrompt({prompt})` 写入。完整剧本和分镜文本节点保留内容依据，不再用 STRING 连线重复挂到生成节点；当前实现会把相连文本全文追加到 prompt。现有无关 STRING 引用在已授权编辑范围内移除，否则说明影响后暂停该生成。

当供应商/画布接口实际使用 `{{ref N}}` 作为传输引用时，`{{ref N}}` 只能对应本次真实连接顺序与类型，不能把计划清单顺序当作真实顺序。**这属于执行层映射，不授权把 PART A 已定稿 `Reference binding` 的原始节点/资产句柄改写成另一套用户可见提示词格式。** 当前需分批读取现场数据还原顺序，不存在 `getReferences` 工具：

1. 用 `getCanvasEdges({ nodeIds: [目标ID], direction: "incoming" })` 分页读取全部入边，保持返回顺序，筛选实际输入端口的边。用 `getCanvasNodes` 显式指定 `fields: ["ports", "outputs"]` 分批核对源节点，确认源端口存在且类型兼容，从 `outputs[sourceHandle]` 取实际内容，按截断信息补齐必要字段。
2. 用 `getCanvasNodes` 的 `fields: ["data"], dataKeys: ["referenceOrder"]` 读取目标排序。以 `encodeURIComponent(JSON.stringify([source,sourceHandle]))` 为键，按 `data.referenceOrder[目标端口]` 中的位置稳定排序；没有列入的排最后并保留原入边顺序。仅在字段完整且确实不存在排序记录时按有效入边顺序。
3. 排序后第 N 项对应 `{{ref N}}`，不同类型共用编号。输出未就绪的输入仍占位并阻止生成，不能把空项删掉后继续套编号。节点/端口类型兼容性以运行时返回为准。

无法取得完整输入或证明顺序时保留提示词草稿并说明待核实项，不猜编号。

当前画布统一给引用编号，而部分供应商适配按图片、视频、音频重新组织请求。默认采用真实图片资产加已确认的原生声音方案；确需混合媒体时，必须核实画布顺序与实际模型/适配的对应关系。不能证明一致时停在“待引用映射确认”，说明具体冲突；不得静默丢掉指定音频、改模式或假称编号正确。

首帧、尾帧有明确语义，顺序变化可能交换作用。**资产设定图直连视频节点仅适用于多参参考模式（`imageReference` / Seedance 多参 / `h3R2v`），绝对禁止将多视角角色三视图/四视图设定板或 2×2 道具拼板接入首帧/尾帧模式（`singleImage`、`startEndRequired`、`endFrameOptional`、`startFrameOptional`，如 `h3I2v`、`h3Fl2v`、`h3L2v`）。** 首尾帧模式只能接收该镜头的单帧完整构图画面或上一段视频截取的真实尾帧；若要直接以角色/场景设定图作为身份参考，必须切换至 `h3R2v` 等支持 `imageReference` 的多参模型。只有用户选择首尾帧路线且真实能力支持时才使用首尾帧，核对具体输入槽位；不强制所有片段抽尾帧。连接或参考来源变化后重新核对引用和提示词，原授权不自动覆盖变化后的执行方案。

## 配置询问不得截断 Seedance

- 本文件中的配置核实只允许发生在主 `SKILL.md` 已经锁存 Seedance 路由、并完成 A0 目标模型确认之后；若用户未指定 2.0/2.5，主 PART A 必须先用一次简短提问确认“Seedance 2.0 还是 2.5”。这个模型确认问题由主 PART A 负责，本文件不得自行选择默认模型，也不得重复询问。
- 若宿主必须向用户确认 `ratio`、`resolution`、`mode`、`generateAudio`、provider 等执行参数，提问和用户回答都属于同一 Seedance 任务的执行参数补充。回答后继续使用 PART A 已规划/定稿的提示词，不重新进入通用工作流。
- 若用户在配置回答中明确把模型改为 2.0/2.5，这属于 A0 输入更新：回到 PART A 按新目标模型重新路由受影响的正式提示词，然后再回本文件执行；不得仅在节点配置层换模型而继续使用另一模型的提示词外壳。
- 若实时能力不支持 PART A 目标模型，报告能力冲突；不得静默采用节点默认模型。

## 生成前准备

1. 调用当前节点的 `node:getConfig`，核实可用模型、模式、参考类型与数量、画幅、图片尺寸或视频时长/分辨率、原生声音及音频输入能力。音频另核实声线、语速、语种、采样率和格式；三类媒体的规格分开判断，不沿用不相关的默认值。
2. 先接好实际素材，再读取当前匹配模式。通过 `node:setConfig` 设置配置：图片字段按 schema 使用 `providerId/modelId/size/ratio`；视频使用 `providerId/modelId/duration/resolution/ratio/mode/generateAudio`；音频按实时 schema 设置模型与声线等字段。只传所需且支持的字段，`providerId` 与 `modelId` 成对提供，mode 使用实际返回值。
3. 写入完整提示词，再读配置与画布，核对实际 prompt、引用、规格和调用前 output。缺必要参考就停该生成并继续文稿；不能静默将图生图或多参改成无参考模式。
4. 固定本次对象、数量、提示词、参数、参考文件与顺序。多节点先完成配置与连线，再调用 `authorizeCanvasGenerationBatch({ nodeIds })`。单节点调用实际生成函数，由工具计算报价和出卡，按主技能的[算力报价与授权](../SKILL.md#算力报价与授权)处理。
5. **临执行复核。** 用户回复后再次读取当前画布与配置，比对授权方案，包含节点、提示词、模式、声音、引用与数量。若发生变化，沿用仍匹配的对象；受影响对象重新展示差异并核对授权。不要以“已确认”执行界面后来被修改的配置。
6. 前置和授权满足时，经 `nodeTools` 调用实际 `node:generateImage`、`node:generateVideo` 或 `node:generateAudio`，参数以 `getNodeTools` 的真实 schema 为准（无参数时为 `{}`）。不绕过画布改走直接媒体工具；用户明确要求直接工具时，`generateImage`、`generateVideo`、`generateAudio` 也必须经过相同硬门控。

读回与执行不是宿主提供的原子操作。复核后仍发生并发编辑时，本次输出不能仅凭当前 prompt 归因；保留尝试快照，标注依据待核实，不能承诺完全消除并发竞态。

## 生成中与结果回读

当前原生节点启动后立即返回 `{status:"generating"}`；`getConfig` 不提供任务终态。记录每次尝试及旧输出。

- **优先使用 `waitForCanvasGeneration` 实现全流程无人值守长等待**：当本轮提供了 `waitForCanvasGeneration` 且任务需要连续推进（如整集多镜生成、前后段依赖、等待视频后进入 FFmpeg 成片）时，调用 `node:generate*` 后**立即调用 `waitForCanvasGeneration({ nodeIds, mode: "all", timeoutSeconds: 5400 })`**（单段超长视频可按需上调至 `14400` 秒 / 4 小时）。该工具在 Java Agent 运行时 内部静默轮询并在终态（`succeeded` / `failed` / `idle`）立即返回，全程零 LLM 回合消耗。**严禁自行循环高频调用 `node:getGenerationStatus`，也严禁短时间等待后擅自停轮要求人工唤醒。**
- **本地 ComfyUI 严格串行**：使用本地模型（Qwen Image 2.1、H3、Breeze TTS）时，同一批已通过 `authorizeCanvasGenerationBatch` 授权的节点仍按“启动 1 个节点 → `waitForCanvasGeneration({ nodeIds: [id] })` 等其完成 → 启动下一个节点”串行推进，避免多任务争抢显存。云端无依赖批次可按已授权范围同时启动并用 `waitForCanvasGeneration({ nodeIds: [...] })` 统一等待。
- **未提供等待工具时的兜底**：若本轮未提供 `waitForCanvasGeneration`，同一已授权批次中不依赖待生成结果的其他节点可继续核对并启动；完成本轮可执行的独立启动和文字工作后，汇总生成中的节点及依赖待办，告诉用户完成后回复并结束本轮，不伪造后台跟进、无限轮询或把旧文件当新结果。

`waitForCanvasGeneration` 返回后（或用户报告完成后），用 `getCanvasNodes` 读取相关节点的 `outputs` 和必要 `data`，核对新输出、实际文件以及期间是否被手动修改或替换。新路径只是证据之一，归属不清时询问这次输出对应哪次生成，先不下游采用。

生成失败、超时或取消先确认结果状态及原因（含本地 ComfyUI 的 `ComfyUI 任务已丢失或队列被清空` 等快失败信息）。工具返回不明确时不盲重试，以免重复消耗算力；改变方案和额外重试超出批次剩余次数时重新确认授权。用户切换画布、项目或关闭页面可能卸载节点并中止请求，恢复后重新发现状态，不保证后台继续。

结果能读取时按实际能力检查；视频采用和下一片段接戏见[状态与交付](stateAndDelivery.md)。只有实际确认采用的文件才固定为素材节点，引用能力不足或用户选择外部制作时，给最少必要导入要求，不强制外部平台。
