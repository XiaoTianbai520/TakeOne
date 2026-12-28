# 从剪辑草稿导出成片

适用 #119、#120。先按 [剪辑草稿](117-timeline.md) 保存整个画布，取得文件身份和新版本。导出不会发起模型请求。下面的示例使用该文中的 4 秒草稿，实际请求以保存后读取的字段值为准。

## 提交与重试

`POST /api/compositions`，`Idempotency-Key: book-cut-2`。响应使用标准 `ApiResponse.data`。

```json
{
  "projectId":8, "canvasPath":"book.json", "canvasFileId":"canvas-id", "canvasRevision":"9",
  "editorNodeId":"cut", "name":"剪辑器 · 成片", "idempotencyKey":"book-cut-2",
  "clips":[{"id":"v1","sourceCanvasId":"canvas-id","sourceNodeId":"shot","startMs":0,"trimStartMs":500,"durationMs":4000,"volume":100,"muted":false,"adoptedVersion":1}],
  "audio":[{"id":"a1","trackId":"voice","sourceCanvasId":"canvas-id","sourceNodeId":"line","startMs":1000,"durationMs":2000,"volume":0.8,"fadeInMs":100,"fadeOutMs":100,"muted":false}],
  "subtitles":[{"id":"s1","text":"归来","startMs":1000,"durationMs":2000}],
  "output":{"format":"mp4","width":1280,"height":720,"fps":25},
  "durationMs":4000
}
```

- `clips` 至少一段，音频和字幕可为空数组。时间为整数毫秒。视频起点为时间轴位置，`trimStartMs` 为源起点。视频音量 0–100，音轨音量 0–1（按百分数乘 10 取整后除 1000），静音传 0。总时长包含末尾音频和字幕。
- 已采用的生成作品还须传入对应片段的 `assetId`。画布持有的输出省略该字段。服务端以保存的剪辑器、输入连线和已采用版本为准，逐项核对片段及设置。输出为 1280×720 或 1920×1080 的 MP4，24、25 或 30 fps。
- 响应丢失时原样重发同一请求和键，返回同一作业且 `replayed=true`。已提交的作业不要求画布仍停在提交版本。更改请求须用新键，主动再导出先读取当前版本。成员失权不再可查或重放。版本冲突或幂等键冲突返回 409。
- 主助手和剪辑后期师用 `getVideoEditorDraft` 取得版本。仅在获准执行时调用 `composeVideo({editorId,expectedFileId,expectedRevision,name?,idempotencyKey?})`，使用当前绑定画布和同一套导出规则。可用 `getComposition({jobId})` 查询和 `cancelComposition({jobId})` 取消。不能提交原件标识、临时地址或任意时间轴。

## 助手示例

创作者明确要求导出后，主助手和剪辑后期师都可调用下列工具。只编排、只剪辑、等待本人确认、解释如何导出、引用指令和其他任务重试均不能触发导出。“不要生成视频，直接导出成片到画布”只允许导出。“请重试视频合成”和“视频导出失败，再试一次”不沿用上一轮模型生成授权，先查询已有作业，必要时请创作者明确指定。未经授权、停止或失去画布访问权限时不能继续提交。

```json
{"editorId":"cut","expectedFileId":"canvas-id","expectedRevision":"9","name":"剪辑器 · 成片","idempotencyKey":"book-cut-2"}
```

提交后用 `getComposition({"jobId":"job-id"})` 查询。以下为解码后的成功响应片段。AgentScope 文本块仍编码为 JSON 字符串。交付定位到同一个视频节点，不创建独立项目文件。

```json
{"success":true,"jobId":"job-id","projectId":8,"status":"succeeded","replayed":false,"idempotencyKey":"book-cut-2","outputAssetId":"history-id",
 "delivery":{"type":"canvasVideo","projectId":8,"path":"book.json","fileId":"canvas-id","revision":"11","nodeId":"video-id","exportedNodeId":"video-id","assetId":"history-id","mimeType":"video/mp4","durationMs":4000}}
```

助手错误分为请求被拒和已受理的作业失败。后一种可根据作业 ID 查询，均不创建可用成片。示例如下。

```json
{"success":false,"status":403,"errorCode":"EXPORT_NOT_AUTHORIZED","message":"本轮未获导出授权或对话已停止"}
```

```json
{"success":true,"jobId":"job-id","projectId":8,"status":"failed","errorCode":"INVALID_MEDIA","errorMessage":"无法解析所选片段"}
```

## 状态与交付

`GET /api/compositions/{jobId}` 查询，`POST /api/compositions/{jobId}/cancel` 取消。只有提交者能从作业接口读回 `idempotencyKey`。交付前会再次核验成员资格和原画布身份。同名替换的画布不会收到旧作业的结果。状态为 `queued`、`running`、`succeeded`、`failed`、`cancelled`，取消与完成相遇时以返回终态为准。只有成功会交付。成功响应的关键字段如下。

```json
{
  "id":"job-id","projectId":8,"createdBy":12,"status":"succeeded","replayed":false,
  "idempotencyKey":"book-cut-2","outputAssetId":"history-id",
  "result":{"assetId":"history-id","exportedNodeId":"video-id","canvasRevision":"11",
    "canvasPath":"book.json","canvasFileId":"canvas-id","durationMs":4000,
    "width":1280,"height":720,"fps":25,"format":"mp4"}
}
```

服务器在提交时固定输入和时间轴，按同一裁剪起点保留视频原声的相对延迟。成功时向原画布的最新内容追加独立的 `videoNode`。客户端重载已保存版本并定位 `result.exportedNodeId`，不能补造节点、覆盖未保存修改或复活已删除节点。成片位于剪辑器右侧，无预览连线。组内剪辑器的位置按父组逐层换算为全局坐标，若剪辑器已删除则使用提交时的全局位置。节点数据示例如下。

```json
{"label":"剪辑器 · 成片","origin":"composed","composedFromEditorId":"cut","exportJobId":"job-id",
 "outputs":{"video":{"dataType":"VIDEO","value":{"url":"assets/canvas-media/media-id","mimeType":"video/mp4","durationMs":4000}}}}
```

## 历史与副本

`GET /api/asset-library/generation-history?projectId=8&mediaType=video&origin=composed&page=0&size=36`。省略项目时查本人可访问的全部项目。来源支持 `composed` 和 `generated`，省略时查全部。详情用 `GET /api/asset-library/generation-history/{id}`。

```json
{
  "id":"history-id","version":1,"projectId":8,"projectName":"归来","creator":"director",
  "assistant":false,"displayName":"剪辑器 · 成片","mediaType":"video","mimeType":"video/mp4",
  "origin":"composed","generatedAt":"2026-12-28T10:30:00Z","exportedAt":"2026-12-28T10:30:00Z",
  "width":1280,"height":720,"fps":25,"format":"mp4","durationMs":4000,"sizeBytes":240000,"hasThumbnail":true,
  "canvasPath":"book.json","canvasFileId":"canvas-id","exportedNodeId":"video-id","sourceEditorNodeId":"cut",
  "canLocateOnCanvas":true,"canOpenEditor":true,"canDelete":true,
  "originalPrompt":null,"modelLabel":null,"parameters":{},"mentions":null,"references":[],"canRestore":false
}
```

原视频与原剪辑器的定位分别核验，删除其中一个不会使另一个失效。节点即使保留原编号和导出标记，改用另一份视频后也不再作为原成片的定位目标。打开剪辑器读取当前草稿。

播放与下载使用 `GET /api/asset-library/assets/{id}/raw`，每次都核验当前项目或个人副本的读取权限。完整下载返回 200 和含文件名的 `Content-Disposition`。播放器可用 `Range: bytes=1024-2047`、`bytes=1024-` 或 `bytes=-512` 请求单段，成功返回 206 和对应的 `Content-Range`。无效、多段或越界请求返回 416 和 `Content-Range: bytes */总字节数`。撤权后不能通过分段请求读取原件或探测原件大小。

放入画布沿用选材预检与确认，仅传 `sources:[{id,version}]`，不传 `draft`。个人保存项独立授权，不能通过个人副本定位原项目。删除历史须按现有流程确认，其他合法副本继续可用。
