# 画布执行

> **模型路由与 Seedance 使用边界：** 本文件只负责画布与真实模型参数/引用的执行，不参与 Seedance prompt 的创作。若命中主 `SKILL.md`「视频模型路由总则」的本地 ComfyUI、其他 H3 或其他非 Seedance 路线，按所选模型的规范完成提示词；若命中 Seedance 路由（已有可执行剧本/时间轴且未指定非 Seedance 模型），必须先由主 `SKILL.md` 的「Seedance 路由锁存」进入 [PART A](seedanceDirection.md)，**不得把五个画布读取工具、`listMediaModels` 或配置询问当作 Seedance 之前的入口步骤。** 正式提示词必须先由 PART A 规划/定稿；本文件不得重新分段、改写 A9.1/A9.2 格式、替换 Timeline、补表演/运镜/连续性规则。用户对画幅、分辨率、模式、音频等配置问题的回答只补充当前 Seedance 任务参数，不解除或重置 Seedance 路由。

只用本轮实际提供的工具操作当前 TakeOne 画布。下面是当前合约；实时 `parameters` 是调用依据，宿主文档中的旧例不覆盖它。制作流程见入口，版本和结果记录见[状态与交付](stateAndDelivery.md)。

## 发现与绑定

`getCanvas({})` 只返回激活画布概览；需要类型或画布列表时传 `include: ["nodeTypes"]` 或 `["canvases"]`。用 `findCanvasNodes` 按名称、类型或选择状态定位目标；已知节点 ID 时直接用 `getCanvasNodes` 读取必要字段，`getCanvasEdges` 读取局部连接，`getNodeTools` 发现函数与完整 schema。节点类型可能带运行时前缀，不硬编码。

五个画布读取工具受条数和 64 KiB 体积限制，按 `hasMore` / `nextCursor` 继续分页；节点和连线每页最多扫描 2000 项，空结果但 `hasMore: true` 仍需继续。`totalNodes/totalEdges` 是画布总量而非命中数；`selectedOnly` 现场筛选，不是冻结快照。保持原查询参数，仅替换游标；游标失效重新查询。全图任务分批处理，上下文仅保留当前批次、摘要和游标。`getCanvasNodes` 默认只读 `label/type/position`，端口、正文和输出须显式选择 `ports/data/outputs`；`dataKeys` 仅在选择 `data` 时筛选字段。详情和函数查询的 `nodeIds` 每批最多 20 个，须先去重。

顶层 `nextCursor` 仅用于保持原参数继续节点分页。处理节点任一 `truncated` 时，仅查询所属节点，使用该项路径及偏移，不携带原 `cursor`：`text` 用该项 `path` 和 `nextOffset` 作为 `textOffset` 续读；`entries` 改用 `valueOffset`，没有 `nextOffset` 表示该路径已到末尾。`depth/budget` 沿该项 `path` 缩小范围重新查询，不携带旧 `cursor`；对象/数组的 `valueLimit` 最多 100，字符串的 `textLimit` 最多 4000，正偏移必须指定 `path`。路径最多 64 层和 2048 JSON UTF-8 字节，每段最多 256 字符；`pathDepthLimit/pathBytesLimit/circular` 不可靠重复请求补齐，`keyTooLong` 可用返回的 `nextOffset` 作为 `valueOffset` 跳过该键继续，但被跳过的值仍未读取。不把截断内容当完整证据。

固定发送时的画布。只操作实际授权的目标，读取和版本核对见[画布操作手册](../../canvas/SKILL.md)。切换项目或画布后重新核对绑定。

## 内容与素材节点

- 剧本通过 `addNode({type:"textNode",position:{x,y},label})` 创建。用返回的 `node.id` 查询 `getNodeTools`，按当前参数定义调用 `nodeTools({nodeId,name:"node:setText",args:{text}})` 首次写入完整正文。
- 改稿时用 `readCanvasText({path,canvasFileId,nodeId,start,end})` 读取约定范围，`path` 和 `canvasFileId` 属于本轮画布。`start` 与 `end` 按 UTF-16 左闭右开计数，整篇读取时省略两者。用 `writeCanvasText({source,text})` 原样传回读取结果中的 `source`，只替换授权范围。冲突时停止写入，重新核对人工修改。
- `searchLibraryAssets` 按授权查询 `canvas`、`history`、`uploads` 或 `saved`。只有当前画布已有的节点可直接绑定。用户点名要求放入当前画布时，调用 `placeCanvasMedia`，无需传候选。助手自行选择时提交 `assetId` 和 `version` 并等待确认。遇到同名或目标不明先澄清，仅查询时不放入。不得用素材 ID、同名文件或猜测的路径替代画布节点 ID。

## 按剧本组装主体

提供 `assembleSubject` 时，用 `readCanvasText` 读取用户指定的剧本。先确定每个主体需要的素材。复用当前画布已有节点，或用 `generateMediaBatch` 汇总缺少的图片和音频。需审批时整批确认一次。逐项登记恢复键，等上一项到达终态再派发下一项。重试同样受本对话的审批模式约束。按返回的节点 ID 核对每项终态，不拿私人素材标识、文件名或裸路径代替节点 ID。

- 全部就绪后调用 `assembleSubject({scriptNodeId,fileId,revision,name,category,description,imageNodeIds,voiceNodeId})`。fileId 和 revision 取自正文读取结果的 source。图片按主图、辅助图排序，音色可选。独立视频方案用 videoNodeId 替代图片与音色。工具会创建主体和所有输入连线。不要预建空主体，先完成的音色留在音频节点。
- 缺少任何计划使用的视觉参考，暂停该主体及其依赖镜头。仅缺音色且已明确要求重试时，按本轮授权用原文重试。单次音色生成失败也会返回节点 ID 和状态。依然失败可去掉 voiceNodeId，传 `failedVoiceNodeIds` 指定两次失败的音频节点，结果会标明待补。继续独立步骤并汇报缺失项和原因。
- 使用返回的实际名称和 nodeId，通过镜头的 `mentions` 标明完整原文中每处提及的 UTF-16 区间，保留上游产物和主体的独立身份。正文或画布变化时先重读再决定后续步骤。

## 真实引用与提示词

先用 `getCanvasNodes` 的 `ports` 检查源/目标端口的 ID、方向、类型，用 `getCanvasEdges` 检查已有连接。用生成工具的绑定参数指定本段采用的媒体，系统据此建立连接，不用连线表示阶段、批准或依赖索引。上游还在生成或未采用的候选不能成为正式参考。

每一项生成都使用当前镜头的完整原文 `prompt`。保留空格、换行、标点和提及名称，排除私人指令。用 `mentions:[{sourceId,start,end}]` 绑定当前画布副本，每次出现都要标注。区间按 UTF-16 从 0 计算，包含 @，左闭右开。例如“@夏禾 走过车站”的提及范围是 [0,3)。

平台按首次提及顺序展开直接参考，同一副本重复出现时共用一套参考。供应商编号只在本次模型输入中有效，不按连线顺序手填。确认实际输入的类型、数量、用途和顺序，有缺项或超出模型限制时暂停。不要混传 `mentions` 和裸文件或首尾帧。角色需要发声时同时核实模型支持音色参考、开启音轨，并在 `speakers` 中列出发声主体 ID。

首帧、尾帧有明确语义，顺序变化可能交换作用。**资产设定图直连视频节点仅适用于多参参考模式（`imageReference` / Seedance 多参 / `h3R2v`），绝对禁止将多视角角色三视图/四视图设定板或 2×2 道具拼板接入首帧/尾帧模式（`singleImage`、`startEndRequired`、`endFrameOptional`、`startFrameOptional`，如 `h3I2v`、`h3Fl2v`、`h3L2v`）。** 首尾帧模式只能接收该镜头的单帧完整构图画面或上一段视频截取的真实尾帧；若要直接以角色/场景设定图作为身份参考，必须切换至 `h3R2v` 等支持 `imageReference` 的多参模型。只有用户选择首尾帧路线且真实能力支持时才使用首尾帧，核对具体输入槽位；不强制所有片段抽尾帧。连接或参考来源变化后重新核对引用和提示词，原授权不自动覆盖变化后的执行方案。

## 配置询问不得截断 Seedance

- 本文件中的配置核实只允许发生在主 `SKILL.md` 已经锁存 Seedance 路由、并完成 A0 目标模型确认之后；若用户未指定 2.0/2.5，主 PART A 必须先用一次简短提问确认“Seedance 2.0 还是 2.5”。这个模型确认问题由主 PART A 负责，本文件不得自行选择默认模型，也不得重复询问。
- 若宿主必须向用户确认 `ratio`、`resolution`、`mode`、`generateAudio`、provider 等执行参数，提问和用户回答都属于同一 Seedance 任务的执行参数补充。回答后继续使用 PART A 已规划/定稿的提示词，不重新进入通用工作流。
- 若用户在配置回答中明确把模型改为 2.0/2.5，这属于 A0 输入更新：回到 PART A 按新目标模型重新路由受影响的正式提示词，然后再回本文件执行；不得仅在节点配置层换模型而继续使用另一模型的提示词外壳。
- 若实时能力不支持 PART A 目标模型，报告能力冲突；不得静默采用节点默认模型。

## 生成前准备

1. 用 `listMediaModels` 确认模型、规格和引用能力。工作流自定义参数只按该模型声明传入 `other`。缺必要参考时保留草稿，不静默降级。
2. 按主技能的[生成授权](../SKILL.md#生成授权)调用单项或批量工具。生成工具会准备节点并核对授权，无需预建空媒体节点。需审批时，拒绝后停止，修改方案或重试需再次确认。

## 生成中与结果回读

单项核对返回的文件，批量逐项核对状态与文件。需要继续引用时用 `getCanvasNodes` 复核对应节点的 `outputs`，确认未被替换。只在前一步成功且结果可读后启动依赖步骤。切换项目或遇到超时、取消和断连后先核对已提交任务，避免重复生成。

结果能读取时按实际能力检查；视频采用和下一片段接戏见[状态与交付](stateAndDelivery.md)。只有实际确认采用的文件才固定为素材节点，引用能力不足或用户选择外部制作时，给最少必要导入要求，不强制外部平台。
