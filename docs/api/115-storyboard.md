# 分镜编排与按节点生成

适用于 [#115](https://github.com/XiaoTianbai520/TakeOne/issues/115) 与 [#116](https://github.com/XiaoTianbai520/TakeOne/issues/116)。画布仍由 `/api/workspaces/files/write` 条件保存，`/api/workspaces/files/read?snapshot=true` 返回正文、文件身份与版本。编排本身不会创建媒体任务、审批卡、合成作业或生成历史。

下文中的旧剪辑器、候选和节点示例仅记录早期配对。当前编排参数、画布结构与单份作品限制见[四类节点契约](122-four-nodes.md)，生成确认与后台执行见[生成计划契约](113-approval.md)。

## 助手工具

分镜脚本使用普通 `textNode`。可先用 `addNode` 和 `node:setText` 起草。按镜号改稿时，使用 #111 的 `readCanvasText` 读取目标段，`writeCanvasText` 传回原 `source` 与新 `text`。选段为 UTF-16 左闭右开区间。改稿与改生成设置相互独立。

先查 `listMediaModels`，再调用 `arrangeStoryboard`。下面的模型 ID 和选项仅为受控测试样例。

```json
{
  "editorId": "cut",
  "shots": [
    {"shotNumber":"01","image":{"providerId":"studio","modelId":"photo","prompt":"  海面 01\n","n":4,"size":"2K"},"video":{"providerId":"studio","modelId":"clip","prompt":"推镜 01","duration":5,"resolution":"720p"}},
    {"shotNumber":"02","image":{"providerId":"studio","modelId":"photo","prompt":"逆光","n":1},"video":{"providerId":"studio","modelId":"clip","prompt":"跟拍","duration":5,"resolution":"720p"}},
    {"shotNumber":"03","image":{"providerId":"studio","modelId":"photo","prompt":"远帆","n":1},"video":{"providerId":"studio","modelId":"clip","prompt":"拉远","duration":5,"resolution":"720p"}}
  ]
}
```

- 只操作本轮绑定的可写画布。省略 `editorId` 会新建一个剪辑器，续编或修改时传回原 ID。镜号是保留前导零的字符串。新镜头需同时提供图片和视频设置。可另传 `mentions`、`fileInputs`、`ratio`、`other` 等当前模型支持的选项。
- 整批一次保存。返回 `{editorId,revision,shots:[{shotNumber,imageNodeId,videoNodeId,status,reason?}]}`。已有镜号按该剪辑器的实际输入线和同组图片定位。仅修改第二镜视频可传 `{"editorId":"cut","shots":[{"shotNumber":"02","video":{"prompt":"向左跟拍"}}]}`。涉及提及时同步传完整原文和区间。其余镜头、正文、候选与已完成结果保留。
- 客户端 `prepareComposition({nodeIds})` 仅刷新指定结果、保存编辑并返回 `{fileId,revision}`。`subjectCommitted({expected,committed})` 加载已提交画布并保留撤销。两者均不启动合成。版本冲突时须重读后再调整。
- 只有明确要求执行时才调用 `generateStoryboard({"nodeIds":["i1","v1"]})`。一次列出计划内的全部媒体节点，包括依赖本批作品的下游。缺少批外输入时返回缺项列表 `[{nodeId,status:"等待输入",reasons:[...]}]`，整批不提交。本人确认且服务端受理后返回 `[{nodeId,planId,status}]`，就绪项为 `accepted`，等待本批上游的项为 `waiting`。上游成功后由服务端核对并接续，重开画布只查询原计划。工具参数不能代替本人确认。

## 节点及端口

```json
{
  "nodes": [
    {"id":"i1","type":"imageGenerationNode","position":{"x":0,"y":0},"data":{"label":"镜头 01 图片","shotNumber":"01","model":"[\"studio\",\"photo\"]","modelLabel":"底图","prompt":"  海面 01\n","n":4,"size":"2K","mentions":[],"fileInputs":[]}},
    {"id":"v1","type":"videoGenerationNode","position":{"x":360,"y":0},"data":{"label":"镜头 01 视频","shotNumber":"01","model":"[\"studio\",\"clip\"]","modelLabel":"短片","prompt":"推镜 01","duration":5,"resolution":"720p","mentions":[],"fileInputs":[{"sourceId":"i1","role":"参考图"}]}},
    {"id":"cut","type":"videoEditorNode","position":{"x":720,"y":0},"data":{"label":"剪辑器"}}
  ],
  "edges": [
    {"id":"e1","source":"i1","sourceHandle":"image","target":"v1","targetHandle":"in"},
    {"id":"e2","source":"v1","sourceHandle":"video","target":"cut","targetHandle":"in"}
  ]
}
```

这是画布局部。完整文档另含 `toonflowCanvas:true` 与 `viewport:{x,y,zoom}`。提及按 `{sourceId,start,end}` 绑定并校验含 @ 的 UTF-16 区间。显式文件用途用 `fileInputs` 表达，不向原文补写名称。保留一份来源到目标的唯一连线，拒绝自连、跨类型、错误端口与无权引用。

剪辑器左侧 `in` 接受 `videoNode` / `videoGenerationNode` 的 `video` 和 `audioNode` / `audioGenerationNode` 的 `audio`，允许未产出，按 `edges` 接入顺序排列。预览不能作为媒体输出。#117 可用 `CanvasConnections.editorInputs(document, editorId)` 取得顺序，用 `CanvasConnections.selected(node, kind)` 获取所选值，缺失时返回 `MissingNode`。据实际来源节点和连线验证版本，沿用 `CompositionCanvas.Source` 的 `(origin,id,version)`。画布持有为 `(canvas,media_id,1)`，生成结果为 `(generated,assetId,asset_item.version)`。存储键只在后端解析。剪辑草稿已采用的版本由剪辑器独立持有。

## 候选、预览与提交

`data.candidates` 按生成输出顺序存放 `{url,mimeType,assetId,durationMs?}`。当前选择为 `data.outputs.image={dataType:"IMAGE",value:<候选>}`，视频和音频同理。无显式选择时用第一份。保存时核对所有候选的项目、媒体类型、资产与逻辑文件摘要，提交时按所选输入再次核对并在同一事务冻结引用。尚未提交的下游跟随新选择，已提交的参考可在作品历史查看。

`referenceInput.ts` 调用 `POST /api/ai/media/preview`，`generationTask.ts` 调用 `POST /api/ai/media/tasks`。两处的 `canvasInput` 都必须传入 `{path,fileId,revision,nodeId}`。缺少 `fileId` 返回 400，同名重建或版本失配返回 409。先保存恢复键，再用新画布版本、原预览的模型版本与参数提交。依赖未就绪时返回 400 和 `data.code=WAITING_FOR_INPUT`。直接提交也校验实际模型能力、绑定、所选版本与项目权限。

画布独立持有已核实的每一份生成候选，含未选中的候选。删除生成历史后，既有节点依然可以读写和切换候选。不能将已删历史重新挂到另一节点或另一画布。复制整张画布时保留有效持有，撤销仅在对应节点有效。

## 成片继续创作

#119 成功导出时在同一事务调用 `CanvasMedia.holdComposed(fileId, objectKey, mimeType, size, sha256, durationMs)`，将返回的画布路径写入新 `videoNode` 的 `data.outputs.video.value={url,mimeType,durationMs}`，外层 `dataType="VIDEO"`，`data.origin="composed"`。从历史放入时按已验证的 `asset_item.origin='composed'` 走同一持有逻辑。V115 在 `canvas_media` 保留来源，复制和撤销仍可核对。普通视频不能自行声明成片身份。

成片不回填上游提示词。#116 的 `inlinePromptComposer.tsx` 只在视频节点写入新的提示词、模型和参数。后续生成使用独立的 `videoGenerationNode` 草稿，原成片保留原输出；需要引用时按实际授权增加视频连线和对应绑定。
