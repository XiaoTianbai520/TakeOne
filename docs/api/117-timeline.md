# 剪辑草稿和采用版本

本约定对应 #117、#118 和 #119。草稿随 `videoEditorNode.data` 在画布中读写。先通过 `/api/workspaces/files/read?snapshot=true` 获取 `fileId` 和 `revision`，更新时用 `/api/workspaces/files/write` 提交整张画布和 `expectedFileId`、`expectedRevision`。冲突返回 409，保留本地编辑，重读后重新规划。一次保存可整体撤销，撤销时用当前版本提交操作前的内容。画布身份、端口及候选沿用 [分镜编排](115-storyboard.md)。

```json
{
  "label":"剪辑器",
  "videoClips":[{"id":"v1","sourceNodeId":"shot","sourceName":"镜一","adoptedVersion":1,"adoptedOutputUrl":"assets/canvas-media/video-id","adoptedMimeType":"video/mp4","trimStartSec":0.5,"trimEndSec":4.5,"sourceDurationSec":5,"volume":100,"muted":false}],
  "audioTracks":[{"id":"voice","name":"配音","kind":"voice"},{"id":"bgm","name":"背景音乐","kind":"bgm"},{"id":"sfx","name":"音效","kind":"sfx"}],
  "audioClips":[{"id":"a1","trackId":"voice","sourceNodeId":"line","name":"台词","adoptedVersion":1,"url":"assets/canvas-media/audio-id","adoptedOutputUrl":"assets/canvas-media/audio-id","mimeType":"audio/wav","startTimeSec":1,"durationSec":2,"volume":80,"muted":false,"fadeInSec":0.1,"fadeOutSec":0.1,"linkedClipId":"v1","offsetFromLinkedSec":1}],
  "subtitles":[{"id":"s1","text":"归来","startTimeSec":1,"durationSec":2,"linkedClipId":"v1","offsetFromLinkedSec":1}],
  "exportSettings":{"resolution":"720P","fps":25,"format":"mp4"},
  "draftInitialized":true
}
```

- 时间用秒，最多三位小数。视频按数组顺序拼接，取用区间为左闭右开，分割或重复使用要分配独立片段 ID。原声随片段，音量为 0–100，静音优先。音频取源的前 `durationSec` 秒，按时间轴 `startTimeSec` 开播，淡入淡出分别在首尾按线性增益相乘。字幕保留原文。
- 配音、音效和字幕可用 `linkedClipId` 关联视频片段。关联后的起点以镜头起点加 `offsetFromLinkedSec` 为准，最早为零。背景音乐独立。移除镜头时解除该关联，保留其他轨道的绝对起点。总时长取主轨、音轨和字幕最晚结束时间。设置支持 720P、1080P，24、25、30 fps 和 mp4。
- 初次接入的就绪输入按连线顺序加入。若候选省略 `durationMs`，服务端优先按已核验的素材记录补齐。移除最后一次使用后断线，撤销只恢复原连线，不补回已删片段。新连线仍会初始化。现有画布更新前后只要一方包含剪辑器，即使仍在等待输入，也须同时提交文件身份与版本。上游改选仅提示替换。显式替换时提交当前选中输出对应的 URL、MIME、版本、时长等字段。生成素材还要带视频的 `adoptedAssetId` 或音频的 `assetId`。音频 `url` 与 `adoptedOutputUrl` 相同。
- `adoptedVersion` 是 #118 的显示版本，初次来自节点版本或候选序号，替换可以递增。服务端按该画布、剪辑器、输入线、来源节点和已选产物核验每次采用，再单独绑定真实素材身份与版本。不得传对象键。断线移除相应剪辑器的全部相关用法。撤销须还原原连线和片段，沿用画布媒体的 30 分钟撤销窗口。复制整张画布时只继承有效绑定。

## 选材与助手

从剪辑器选材或直接连入新音频时，默认使用草稿中第一条 `kind="bgm"` 的轨道，保留自定义轨道 ID。若没有背景音乐轨，追加独立轨道并避开已用 ID。已有的配音、音效和片段关联保持不变。

选材沿用 `POST /api/asset-library/placements/prepare`，在现有请求中加 `editorId`。目标须为已保存的剪辑器，`sources` 仅接受视频和音频。共享确认后向 `/api/asset-library/placements` 提交 `{token,confirm:true}`，在同一事务创建独立副本并连到发起者。取消不提交。已在画布内的节点直接连线。

下面是从当前画布的剪辑器选择两份素材的请求示例。确认前须展示服务端预检返回的项目、成员及分享范围。

```json
{"projectId":8,"path":"book.json","expectedFileId":"canvas-id","expectedRevision":"9","editorId":"cut","idempotencyKey":"pick-1","sources":[{"id":"video-id","version":1},{"id":"audio-id","version":2}]}
```

主助手和剪辑后期师用 `getVideoEditorDraft({editorId})` 读取当前画布的 `{fileId,revision,editorId,draft,connectedSources,replaceableSources}`。每个接入项包含 `edgeId,sourceNodeId,kind,label,ready,version,durationSec`，就绪后还有 `url,mimeType,assetId?`。助手仅使用本轮可读的画布。无权读取的私人原件不能作为草稿输入。

`updateVideoEditorDraft` 一批只提交一次，必须传读取的 `expectedFileId` 和 `expectedRevision`。下面的请求将镜头 v1 排到首位，同时裁剪、调音并增加一句关联字幕。

```json
{
  "editorId":"cut","expectedFileId":"canvas-id","expectedRevision":"10",
  "videoOrder":["v1"],
  "videoUpdates":[{"id":"v1","trimStartSec":1,"volume":45}],
  "audioUpdates":[{"id":"a1","volume":70,"fadeOutSec":0.25}],
  "addSubtitles":[{"text":"稍等一下","startTimeSec":1.5,"durationSec":2,"linkedClipId":"v1"}]
}
```

也可以提交完整的 `videoClips`、`audioClips`、`subtitles`、`audioTracks` 数组，或部分 `exportSettings`。按 ID 局部修改支持 `videoUpdates`、`audioUpdates` 和 `subtitleUpdates`，其中音频和字幕用 `linkedClipId:null` 解除关联。明确替换时传 `adoptSourceIds:["shot"]`，服务端从已保存画布取得该来源的当前选中输出。

助手换版须由创作者在本轮直接指定来源节点 ID 或画布名称，例如“请替换镜一的新版本”或“把 shot 换成当前候选”。可逐句指定多项。只有点名的来源能放入 `adoptSourceIds`。完整数组可分割、重复使用原版本，不能夹带换版。无法确认来源时先请创作者指明。批次中任一来源未获授权，整批都不保存。

两个工具均先通过 `prepareComposition` 保存人工修改，再由服务端读取并核验实际画布。写入成功响应为 `{fileId,revision,editorId}`，`subjectCommitted` 通知客户端加载一次新版本并保留一次整体撤销。冲突时先重新调用 `getVideoEditorDraft`。两者都不提交生成或合成。

## #119 提交事务

在成员授权后读取指定版本的画布，并在同一个提交事务中用 `CanvasMedia.lockFile` 锁定文件及版本。将这一版本的原始文档传入 `CanvasMedia.timeline(String fileId, JsonNode document, String editorId)`，得到 `com.toonflow.server.service.workspacefile.CanvasTimeline`。读取只认当前有效绑定。持久化合成输入、时序和输出设置后方可释放锁。执行器不能回查上游当前选择。以下 Java 访问器中所有时间均为整数毫秒。

| 返回值 | 访问器 |
| --- | --- |
| CanvasTimeline | `videos()`, `audios()`, `subtitles()`, `durationMs()` |
| Video | `id()`, `source()`, `adoptedVersion()` 显示版本，`startMs()` 时间轴位置，`trimStartMs()` 源开始，`durationMs()`, `volume()`, `muted()` |
| Audio | `id()`, `source()`, `trackId()`, `startMs()` 时间轴位置，`durationMs()`, `volume()`, `muted()`, `fadeInMs()`, `fadeOutMs()` |
| Subtitle | `id()`, `text()`, `startMs()`, `durationMs()` |
| Source | `nodeId()`, `id()`, `origin()`, `version()`, `objectKey()`, `mimeType()`, `durationMs()` |

`Source` 中的三元组为 `(canvas, media_id, 1)` 或 `(generated, assetId, asset_item.version)`。时长为 `Long`，无已验证时长时执行侧仍要探测。音量为 `double` 百分数。对象键只供受控后端读取，禁止将这份内部结果返回前端、助手或历史。

## 复验

`composition/TimelineIntegrationTest` 使用真实 HTTP、独立 PostgreSQL Schema 和对象前缀。`MediaTestTools.install` 为隔离服务器准备 FFmpeg，`TimelineMedia` 在 JUnit 临时目录生成 25 fps 的红色 5 秒片段（440 Hz 原声）、蓝色 8 秒片段（无原声）和 660 Hz 的 3 秒 WAV。先蓝后红，红片取 0.5–4.5 秒。关联在红片开始后 1 秒的对白和字幕起点为 9 秒，在前方插入另一段 4 秒红片后起点为 13 秒，独立背景音仍在 1.234 秒。重新读取相同版本后调用 `CanvasMedia.timeline`，对应的整数毫秒分别为 13000 和 1234。
