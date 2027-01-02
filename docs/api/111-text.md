# 文本节点与私人附件配对契约

以下均为已登录用户向 `/api/workspaces/text` 下的 JSON POST 请求，成功响应展示 `ApiResponse.data`。项目 ID 为数字，版本为十进制字符串。示例中的短 ID 代表接口实际返回的 ID。选段按 JavaScript `string.slice(start,end)` 的 UTF-16 半开区间，不能越界、为空或切开代理对。章节由编辑器换算成相同区间，省略 `range` 表示全文。

## 交付、编辑和定位

保存画布后，从 `GET /api/workspaces/files/read?projectId=8&path=book.json&snapshot=true` 获取画布身份与版本。下文用 C 表示如下对象。

```json
{"projectId":8,"path":"book.json","fileId":"canvas-id","revision":"1"}
```

向 `/save` 发送 `{canvas:C,nodeId:"story",text:"# 初章\n雪\n# 终章\n归来🌙\n"}`。首次挂接现有空文本节点并写正文，原子返回以下交付引用 S。

```json
{"kind":"canvasText","canvas":{"projectId":8,"path":"book.json","fileId":"canvas-id","revision":"2"},"nodeId":"story","fileId":"body-id","revision":"1"}
```

- 向 `/read` 直接发送 S，返回 `{source:S,text:"…"}`。定位到最新版本时可省略两个 `revision`，仍须保留两个 `fileId` 和 `nodeId`。从画布首次打开正文可只传 `{kind:"canvasText",canvas:C,nodeId:"story"}`。读取不创建任何副本。
- 再次 `/save` 发送 `{canvas:S.canvas,nodeId:S.nodeId,fileId:S.fileId,revision:S.revision,text:"新稿"}`，返回最新 S。带 `range` 时只替换旧正文该范围，返回整篇新版本的引用。冲突为 `409 FILE_VERSION_CONFLICT`，请保留本地草稿。交付和画布均按同一身份打开，不能根据名称重找。
- `/duplicate` 接收 `{canvas:C,target:"book-2.json"}`，返回新画布对象。整张复制在同一项目内执行，目标路径必须空闲。副本有独立的节点、正文和导入原件身份。原画布撤销删除时保留旧绑定，直接复用其他画布的正文或在原路径重建文件会返回 `409 FILE_VERSION_CONFLICT`。
- `/copy` 接收 `{source:S,canvas:目标画布,label:"尾声",position:{x:100,y:200}}`，返回新 S。可在 source 上附加 `range`。只允许同项目的画布正文，跨项目和私人附件走分享确认。每次操作都用返回的最新画布版本刷新本地状态。

## 导入与对话

`/import` 接收 `{canvas:C,fileName:"原稿.md",mimeType:"text/markdown",base64:"…",position:{x:0,y:0}}`，返回 `{source:S,original:{path,fileId,revision}}`。原件用工作区按身份读取，后续编辑正文不改变原件。文件仅限不超过 20 MiB 的 UTF-8 Markdown，扩展名 `.md` 或 `.markdown`。上传的 `base64` 只传文件字节的标准编码，不含 data URL 前缀。以上两章的编码为 `IyDliJ3nq6AK6ZuqCiMg57uI56ugCuW9kuadpfCfjJkK`。媒体仍用原有上传入口。

画布内 `textNode.data.textPath` 指向 `assets/{nodeId}/content.md`。直接导入同时设置 `originalPath` 指向 `assets/{nodeId}/original.md`，`originalName` 保留上传文件名。整张画布复制时两个路径均重新绑定。普通正文复制和分享的副本仅有正文路径。

向 `/attachments` 发送 `{projectId:8,fileName:"原稿.md",mimeType:"text/markdown",base64:"…"}`，得到私人引用 P。只有上传者在仍具备项目访问权限时能够读取。用 P 调用 `/read` 返回 `{source:P,text:"…"}`。

```json
{"kind":"privateMarkdown","projectId":8,"attachmentId":"b446544e-f04b-4406-835b-96205960f578","revision":"1"}
```

`POST /api/agent` 的 `attachments` 数组中使用 S 或 P，附加选段即可只读该范围。只发送引用，不重复在提示词或提及中发送全文。例如上述正文的末章为 `{...P,range:{start:7,end:17}}`。同一版本同时附上全文和选段时只读取选段。导入原件和正文不出现在助手的独立文档列表里，临时阅读得到的工具结果也不会在下一轮自动重放。

普通媒体附件需要 `{name,path,fileId,revision,mimeType}`，发送前会核对内容格式。画布输出使用 `selectCanvas` 返回的提及，保留 `source.canvasFileId` 和 `source.canvasRevision`，媒体输出还需保留 `source.fileId` 和 `source.revision`。画布或文件版本变化时请重新选择。

每次附上文稿时按当前引用重新建立模型上下文。私人附件只用于讨论，本次和后续追问不注册项目写入、媒体生成或委派工具。删除原附件消息也不放开私稿回复。要回到项目创作，可在同一对话主动附上项目文本节点（包括已确认的项目副本），或另开对话。项目选段当轮只开放针对所选范围的正文工具，普通项目追问恢复常规工具。历史消息仍仅本人可见。

助手的 `readCanvasText({path,canvasFileId,nodeId,start?,end?})` 返回 `{source:S,text}`。调用 `writeCanvasText({source:S,text})` 时，必须原样回传本轮读取或用户明确附上的选段引用。写入成功返回 `{delivery:S′}`，S′ 使用相同画布、节点和正文身份，版本递增且不含旧范围。按结果中的稳定身份重新打开，不解析回复文字。首次正文仍由画布的 `node:setText` 工具挂接。

## 本人确认

1. `/share/prepare` 接收与 `/copy` 同形的请求，source 可为 P 或 S。返回 `{token,expiresAt,projectName,members,source,text,canvas,label,position}`。成员数组包含 `{userId,username,role,joinedAt}`。显示目标项目、成员、实际标签和本次共享的正文。令牌五分钟有效。
2. 本人确认后向 `/share/confirm` 发送 `{token,confirm:true}`。只返回新项目副本的 S。接口不接受追加来源、选段、目标或审批模式。生成授权不能替代分享确认。
3. 取消用 `/share/cancel`，仅发送 `{token}`。取消、过期、成员变化、来源或目标变化后需重新预检。项目副本不含私人原件路径、私人会话或其他章节。

例如在双人项目中向 `/share/prepare` 发送 `{source:{...P,range:{start:7,end:17}},canvas:C,label:"尾声",position:{x:100,y:200}}`。预检返回两名成员及 `text:"# 终章\n归来🌙\n"`。本人确认后，另一成员对结果引用调用 `/read` 只能读到该章，直接用 P 读取原件返回 404。无权访问项目返回 403，确认过期或重复使用返回 `409 SHARE_CONFIRMATION_REQUIRED`。拒绝格式返回 `400 MARKDOWN_REQUIRED`。

工作区与实际模型请求的复现用例见 `CanvasTextIntegrationTest` 和 `GeneratedTextCaptureIntegrationTest`，使用隔离环境及受控文本供应商。
