# 拼接视频

1. 用只读工具 `getCompositionInputs` 获取当前画布的 `canvasFileId`、`canvasRevision` 与视频列表。按创作者指定的顺序排列，未指定时先按 x 再按 y。缺少两段已有结果的视频时说明缺项并停止。拼接授权不包含生成视频。
2. 仅在明确要求拼接时调用 `composeVideo`。传入原画布身份和版本、`clips`、`keepOriginalAudio`、`aspectRatio`。每段只含 `nodeId`、`resultId`、`version`、`startMs` 和 `endMs`。使用整数毫秒，含起点，不含终点。默认整段、保留原声、跟随排序后第一段画幅 `first`，固定画幅可选 16:9、9:16、1:1。跟随首段时短边为 1080 像素，长边默认上限为 8192 像素。若服务器提示超限，请创作者选定固定画幅后再提交。
3. 作业受理后用 `getComposition` 查询。网络重试保留原始请求和同一 `idempotencyKey`。按要求用 `cancelComposition` 取消，以作业终态为准。版本冲突时重新核对画布和素材，保留人工改动。
4. 成功后用 `canvasVideo` 定位服务端追加的视频节点。完整成片也保存在生成历史，不重复添加节点或参考连线。
