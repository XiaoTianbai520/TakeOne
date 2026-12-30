---
name: canvas
description: TakeOne 画布操作手册。用户要求查看当前画布、查找节点和连接、创建或修订剧本文本、组装主体或生成媒体时使用。
metadata:
  version: "3.0.0"
  displayName: 画布操作手册
  author: TakeOne
  github: https://github.com/HBAI-Ltd/Toonflow-app
---

# 画布操作手册

通过已启用的“画布操作”工具控制当前运行中的画布。工具仅在存在画布上下文时可用；缺少工具时，请用户打开目标项目的画布并确认工具已启用，不通过编辑画布 JSON 绕过工具。

## 操作流程

1. 已知节点 ID 时直接读取目标；否则用 `getCanvas({})` 确认激活画布概览，用 `findCanvasNodes` 按名称、类型或选择状态查找。仅在需要添加节点时用 `getCanvas({ include: ["nodeTypes"] })` 查询类型。
2. 根据用户要求选择下面的操作，逐次等待返回。后续调用使用前一步返回的 ID，不猜测 ID、节点类型、端口或节点函数。
3. 用 `getCanvasNodes` 按需读取目标字段，`getCanvasEdges` 查询局部连接；需要调整节点内容时，用 `getNodeTools` 读取该节点函数的描述和完整 `parameters`，通过 `nodeTools` 调用。
4. 用 `getCanvasNodes` 和 `getCanvasEdges` 核对受影响节点、名称与连接。只报告工具实际完成的操作。

故事或视频制作先读取 [制作阶段与确认](references/videoProduction.md#0-逐阶段协作)。默认只落实当前已确认阶段；先逐步收集信息，再展示阶段成果并询问调整，等用户明确继续。不因用户说“做一个短片”就一次创建全部分镜与生成节点，也不把提问失败、跳过或沉默当作确认。

默认从本次完整剧本准备角色、场景和道具资产，再拆为多镜头片段。一片段对应一份视频提示词和一个视频节点。资产设计与分段使用 `workflow` 技能的[资产制作](../workflow/references/assets.md)和[视频模型路由](../workflow/SKILL.md#视频模型路由总则)。跨技能先确认实际 `name` 与 `scope`，再读取目标文件。

文档内链接相对当前文件目录。跨技能的 `script` 规范按 `available_skills` 中实际 `location` 定位；依赖缺失时说明缺项，仅继续不依赖它的结构操作，不凭简介补造规范。

以下写法表示“工具名（参数对象）”。直接调用对应工具，不额外包一层 `{ name, args }`；只有 `nodeTools` 自身含有 `name` 和 `args` 参数。

## 读取画布

五个读取工具都支持可选 `canvasId`，用于确认当前激活画布，不能用它读取未激活的画布。每次响应最多 64 KiB，不提供全图快照：

| 工具 | 参数与返回 |
| --- | --- |
| `getCanvas` | 默认返回 `id`、节点数、连线数、选中数量和 `viewport`。`include: ["canvases"]` 查询 `{ id, name }` 画布列表，`include: ["nodeTypes"]` 查询 `availableNodeTypes` 的 `{ type, label }`；两类列表共用分页，`limit` 默认 30、最多 100。 |
| `findCanvasNodes` | 按 `query`（ID 或完整名称）、`types`（最多 20 类）、`selectedOnly` 筛选；省略筛选时分页列举。返回 `nodes` 摘要，名称预览最多 512 字符；`limit` 默认 30、最多 100。 |
| `getCanvasNodes` | `nodeIds` 每次 1–20 个、不允许重复；`fields` 默认 `label/type/position`，还可选 `ports/data/outputs`。`dataKeys` 限定需要的 data 自身属性，最多 20 个；返回 `nodes` 投影。 |
| `getCanvasEdges` | `nodeIds` 可选、最多 20 个；`direction` 取 `incoming/outgoing/both`，默认 `both`，省略 ID 才分页遍历全部边。返回 `edges`；`limit` 默认 100、最多 200。 |
| `getNodeTools` | `nodeIds` 每次 1–20 个、不允许重复，`names` 可筛选最多 20 个完整函数名。返回 `nodeTools`（含 `nodeId/name/description/parameters`）；`limit` 默认 20、最多 50。schema 不截断，单项过大则明确报错。 |

分页检查 `hasMore` / `nextCursor`，保留全部原查询参数，仅替换 `cursor`；节点筛选和连线查询每次最多扫描 2000 项，即使当前 `nodes` / `edges` 为空，`hasMore: true` 也表示尚未扫描完。`totalNodes` / `totalEdges` 是整张画布的总量，不是筛选命中数。游标不自行解析或构造，失效后重新查询。`selectedOnly` 按各页读取当时的选择状态筛选，用户编辑可能改变查询结果，不把分页当成冻结快照。

单节点内部也可能很大。`getCanvasNodes` 用 `path` 选择投影内的子路径，例如 `path: ["data", "prompt"]` 或 `["outputs", "text", "value"]`，返回该路径的 `value`；首段只能是六种投影字段，`ports` 对应节点的 `data.handles`。数组和对象用 `valueOffset` / `valueLimit` 分页，默认 0 / 30、最多 100 项；字符串用 `textOffset` / `textLimit` 分段，默认 0 / 1000、最多 4000 字符。`valueOffset` 或 `textOffset` 大于 0 时必须提供 `path`，避免所有投影字段一起错位。路径只访问自身属性，不能读取继承属性。

`path` 最多 64 层，每段最多 256 字符（允许 JSON 对象的空键），整个路径的 JSON UTF-8 长度最多 2048 字节。达到路径深度或字节边界时返回 `pathDepthLimit` / `pathBytesLimit`，不得将该标记误认成已读完整内容；超长键用 `keyTooLong` 标记，并提供 `nextOffset` 以继续读取后续字段。

顶层 `hasMore/nextCursor` 表示还有节点未返回，保持原参数继续节点分页；每个节点的 `truncated` 表示该节点的值未读全。处理任一截断项时仅查询所属节点，使用该项路径及偏移，不携带原 `cursor`；具体规则：

- `text`：用该项 `path` 和 `nextOffset` 作为 `textOffset` 续读；`entries`：用该项 `path` 和 `nextOffset` 作为 `valueOffset` 续读。没有 `nextOffset` 表示该路径已到末尾，标记仍可能存在，因为本次只返回了后半段。
- `depth/budget`：以该项 `path` 发起新的详情查询，缩小读取范围；重新读取路径时不携带原查询的 `cursor`。
- `pathDepthLimit/pathBytesLimit/keyTooLong/circular` 表示无法完整展开。`keyTooLong` 可按返回的 `nextOffset` 跳过该键继续读取后续字段，但被跳过的值仍未取得；不反复重试硬限制或把它当完整内容。

节点内容先读取所需字段，发现截断后再沿路径补齐，不扩大为整图读取。已有文本文件路径交给文件读取工具；核对全文时必须包含已读片段和续读片段。

全局任务逐页处理并记录进度，只在上下文保留当前批次、累计摘要和游标；不要累计全部详情。对全图做增删操作可能使遍历游标失效，重新查询并根据已处理 ID 或结果核对，避免重复执行。节点新增、删除或画布切换后，用 `getNodeTools` 重新发现相关函数。

## 写入和修订剧本

绑定发送消息时的画布。用 `addNode({type:"textNode",position:{x,y},label})` 创建文本节点，读取返回的 `node.id`。通过 `getNodeTools` 获取当前节点的函数定义。

- 首次写入用 `nodeTools({nodeId,name:"node:setText",args:{text}})`，传完整正文。
- 改稿时用 `readCanvasText({path,canvasFileId,nodeId,start,end})` 读取约定范围，`path` 和 `canvasFileId` 属于本轮画布。`start` 与 `end` 按 UTF-16 左闭右开计数，整篇读取时省略两者。用 `writeCanvasText({source,text})` 原样传回读取结果中的 `source`，只替换授权范围。冲突时停止写入，重新核对人工修改。
- 不用文件写入工具直接覆盖画布。

## 整理当前画布

- `moveNodes({moves:[{nodeId,position:{x,y}}]})` 移动节点，组内坐标相对父组。`renameNodes({renames:[{nodeId,label}]})` 修改资产名称及其绑定提及。一次 1–64 项，节点 ID 不重复，失败时先核对目标和冲突。
- `selectNodes({nodeIds})` 选择节点，空数组取消选择。`fitCanvas({nodeIds})` 展示指定节点，省略列表时适应全图。`arrangeCanvas({})` 自动排列并调整视口。视图操作需要打开本次发送时的画布。
- 本轮不提供切换、新建、改名画布、删除节点和直接增删连线。用组装主体及生成工具建立所需连接。

## 当前画布的素材与生成

用 `searchLibraryAssets` 按授权范围搜索。只有当前画布的节点 ID 可以用于绑定，使用 `placeCanvasMedia` 放入媒体。本人点名放入当前画布时不传参数，助手代选时提交候选并等本人确认。按剧本组装主体时调用 `assembleSubject`，用实际返回的节点名和 ID 绑定提示词中的每处提及。详见[画布执行](../workflow/references/canvasExecution.md)。

只编排分镜时用 `listMediaModels` 和 `arrangeStoryboard` 建立各组图片、视频与同一剪辑器的连接。已有生成节点只在用户明确要求时通过 `generateStoryboard` 执行，按当前对话的审批模式处理。新建单项或批量生成见[生成授权](../workflow/SKILL.md#生成授权)。剪辑修改与导出分别处理，详见[剪辑与导出](../workflow/references/ffmpegAssembly.md)。
