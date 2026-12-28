# 剪辑与导出

## 从当前画布接续

1. 用 `getVideoEditorDraft({editorId})` 读取本轮画布中指定剪辑器的已保存草稿，核对画布身份、版本、输入连线和实际采用版本。已有剪辑器沿用同一个 ID。输入未就绪先说明缺项，空剪辑器也保留。
2. 按用户指定顺序调整各轨。片段顺序以剪辑器为准。重复使用或分割同一来源时分配不同片段 ID。区分裁剪起止、淡入淡出、静音、字幕时间和音轨位置。只有明确同意替换来源时才传 `adoptSourceIds`。候选更新保留原采用版。
3. 用 `updateVideoEditorDraft` 同次提交 `editorId`、读取时的 `expectedFileId`、`expectedRevision` 和编辑项。局部调整可用 `videoOrder`、`videoUpdates`、`audioUpdates`、`subtitleUpdates` 和 `addSubtitles`。按实时工具定义传参。遇到版本冲突或画布已换身份时停止，重新核对人工调整和目标画布。
4. 只要求剪辑时，报告已经保存的草稿，停在这里。镜头提示词只修改对应生成节点，剪辑器只编排已采用的素材。

## 明确要求导出时

- 重新读草稿，核实镜头与音轨都已就绪。调用 `composeVideo({editorId,expectedFileId,expectedRevision,name,idempotencyKey})`。后两项可选，同一次导出重试复用同一个键。修改草稿后另行导出使用新键。
- 以返回的作业 ID 调用 `getComposition({jobId})`。排队或运行中只汇报实际状态。重开后查原作业，避免重复提交。仅在用户要求取消时用 `cancelComposition({jobId})`。
- `succeeded` 表示服务端已核对输入、用 FFmpeg 编码并校验成片。指出新增的独立视频节点与合成历史，说明可播放、下载或放回画布。原剪辑器保留供后续修改。历史按作品复用，保留各版独立身份。
- 失败或取消时说明原因，保留素材和草稿。环境、权限、输入版本或提交授权不足时停止，禁止另走媒体处理工具绕过核对。
