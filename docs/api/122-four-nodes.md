# #122 四类节点与视频拼接配对契约

[#123](https://github.com/XiaoTianbai520/TakeOne/issues/123) 定义 [#122](https://github.com/XiaoTianbai520/TakeOne/issues/122) 的目标接口。配对版本 **122.5**，Web 与 Java 均以本文件和同提交的 JSON 为准。版本号仅用于核对交付物，不传给服务端。当前线上接口尚未切换。

## 基线与使用

122.5 在 `codex/122-integration@9fc17f830c8009d45f2a8af0b87e09c032a96903` 的 122.4 样例树 `6ccd2bb393b942442b0f7f29bc3c4ca9e3b7271a` 上补充只读写作预览。suggest 和 save 的请求与响应不变。

122.4 在 `codex/122-integration@5d00f2aa5691186e74f3041ea65c25d9b8835d76` 的 122.3 样例树 `b34546c20127b2404635c8f107af155a11101db2` 上补充个人写作模型的图片和视频输入声明、原件解析与拒绝场景。正文接口和拼接提交格式保持不变。

122.3 在 `codex/122-integration@57beb3285aa77aebd404cbedd34bcf608ac3e30f` 的 122.2 样例树 `f725dc26c748651d3691be6f55ee9448fc4c7e39` 上新增未受理标记撤回，保留原有提交、重放和取消语义。

122.2 在本地集成基线 `codex/122-integration@4487c9dad89909d4c65726f7625df239d593b123` 上补充定向放入、个人保存、同画布复制和编排提交事件。补充前该基线与 #123 的 `db3e7f2d` 共用 122.1 样例树 `e95be36b120e81bb3d2252755cfb71308e800d1f`。合入后两端从同一集成提交开工，每批开发及最终评审前记录集成 SHA 和契约目录树 ID。

```sh
git rev-parse codex/122-integration codex/122-integration:docs/api/122 HEAD:docs/api/122
git diff --exit-code codex/122-integration -- docs/api/ tests/ci/apiContracts.test.mjs
node --test tests/ci/apiContracts.test.mjs
bun run test:gate
```

双方使用包含本票的同一基线。发现差异先核对来源。改字段、单位或错误语义时同一提交修改本文、JSON 和断言，更新配对版本并通知两端复测。遵守 ADR 0007、0008、0014。只接受下述当前格式。切换前另行盘点和确认存量处置，拒绝旧输入不授权迁移或删除。

每个 JSON 顶层为场景名到 `{request,response}` 的映射。登录态和工作区请求头由测试宿主注入。请求使用相对 URL，默认 JSON，省略 body 即无请求体。响应按 HTTP status 与完整 ApiResponse 信封处理，案例列出消费者依赖的 data 字段，沿用接口可有额外非敏感元数据。错误按 HTTP 状态和 `data.code` 判断，展示 message，不解析文案。未登录 401，项目撤权 403 ACCESS_DENIED，个人资源对非本人按原授权隐藏。先验权再解析资源或重放。

## 画布与引用 · #124 / #125

[画布样例](122/canvas.json) 的 save → reload 使用项目 8 的 book.json。预置已有正文绑定和授权媒体。PUT 的 body 字符串直接编码为 UTF-8 字节，禁止再次 JSON 编码。GET 的 data.text 解析一次得到画布。新建用 exclusive=true 且不传 expected 两项，覆盖须同时给 expectedFileId 和十进制字符串 expectedRevision。保存返回 id 作为下次 fileId，使用回执 revision。同名重建或版本失配见 stale，保留本地输入，不能按路径重试覆盖。denied 使用已撤权成员。

- 保留 toonflowCanvas、viewport、nodes 和 edges。节点 id 在同一文件唯一稳定，position 为画布坐标，width、height 为正数画布单位。type 仅 textNode、imageNode、videoNode、audioNode。data.label 为名称，prompt 保留全部空白，mentions 有序，parameters 是模型声明的参数对象，含可选 other 自定义项。providerId 和 modelId 未选时一起省略。保存设置不启动推理。
- 文本路径沿用 [#111](111-text.md)。媒体无结果时省略 outputs，有且仅有一个同类型槽位。value 的 resultId 是服务端签发的稳定媒体标识，version 为正整数，两者与项目、文件、节点及实际持有逐项核验。url 只是授权逻辑路径，不能据此声明归属。音视频 durationMs 为正整数毫秒。上传、选材、历史放回和生成复用该结构。结果替换必须改变身份或版本。禁止客户端自造来源或成片标记。
- 直接参考按 mentions 的 sourceId 绑定本画布上游，start/end 是含 @ 的 UTF-16 半开区间，须有序、不重叠、不切开代理对。保留多次提及，按首次出现顺序去重取材。每对来源和目标恰好一条有向边，不需端口。拖线补提及，最后一次删除才断线，断线只移除该目标对应提及。改名不按名字重绑。自引、重复边、悬空或绑定不一致拒绝为 400 INVALID_REFERENCE。空来源可预连，未就绪不等于身份不存在。
- 复用项目成员与个人副本、分享和删除确认规则。只从有效授权读取，保护已持有副本、任务输入和历史。退役主体节点、主体引用、独立生成节点、candidates、selectedCandidateIndex、剪辑器、时间轴与草稿输入。未知或退役字段、枚举按 400 UNSUPPORTED_FIELD 返回具体 field 路径，见 subject 和 candidate。不得忽略、推断旧别名或接收临时外链。

### 上传、选材和定向放入

[放入样例](122/history.json) 从 canvas.reload 的版本 "9" 独立开始。上传按 [素材库接口](../apiContract.md) 调用 POST /api/asset-library/my-uploads，完成对象上传后向 POST /api/asset-library/uploads/{uploadId}/complete 提交单段空对象或分片清单。uploadComplete 从单段传输完成处开始。取返回素材的 `{id,version}`，选材则直接取已授权素材的同一对字段。两条路径都经过下列预检和提交。

1. POST /api/asset-library/placements/prepare 的请求体可带顶层 targetNodeId。省略时按 prepare 新建节点。指定时必须 create=false，带上当前画布身份和版本，sources 仅一份与目标图片、视频或音频节点同类型的素材，且不得同时传 reference。targetPrepare 预检将私人视频放入 v1，返回目标项目、分享范围及成员，不写画布。类型不符见 invalidTarget，该场景及其他非法目标组合均返回 400 INVALID_TARGET。
2. [本人主动放入媒体](../adr/0015-manual-media-sharing.md)即授权分享。客户端在同一次操作中按 targetConfirm 向 POST /api/asset-library/placements 提交令牌，不弹出分享确认框。复核成员范围、权限、来源版本、目标文件和节点后才可写入。目标丢失或文件身份、版本改变返回 409 FILE_VERSION_CONFLICT。targetMissing 是预检后删除 v1 的独立分支，不能改为新建或按名称匹配。
3. 回执 nodeIds 仅含 targetNodeId。按回执 revision 重读画布，targetReload 在版本 "10" 取得服务端签发的 outputs。空节点直接填入，有结果时直接替换。保留原节点身份、位置、尺寸、名称、提示词、模型、参数、提及和连线。一次撤销恢复原结果或空状态，放入与撤销均不自动触发生成。一次放入绑定一个幂等键、来源及目标。重试复用原键和令牌，主动再次放入换键。替换后旧任务的结果和恢复键不再匹配，迟到结果只留历史，不能覆盖新素材。

### 保存和复制

- saveFromCanvas 从 targetReload 的 v1 保存当前结果。POST /api/asset-library/saved/from-canvas 仅传 `{canvas:{projectId,path,fileId,revision},nodeId,resultId,version,idempotencyKey}`。服务端核对当前成员授权、文件与结果的身份和版本及节点实际持有，存入本人「我保存的」根目录。返回单个 PersonalMediaService.Item，folderId 为 null。同一请求重试复用原键，不重复保存。
- 整画布复制沿用 [#111](111-text.md) 的 POST /api/workspaces/text/duplicate，为副本重新绑定画布、节点和内容身份。普通文本节点复制沿用原正文流程，不复制导入原件路径。
- 媒体节点复制用同画布条件 PUT。仅允许追加新节点，原文件当前版本必须仍持有完全相同的输出。副本不带 generation 和 exportJobId。服务端复核后为新节点独立绑定素材，不能借复制覆盖已有节点、跨文件引用或继承任务与交付身份。copyMedia 从 history.reload 的版本 "11" 复制 out，写入版本 "12"。此分支与下文删除原素材再放回的版本 "12" 分开执行。

## 正文 · #126 / #127

[写作样例](122/writing.json) 沿用 #111 的 read、save、导入、复制、附件与私人讨论边界。新增 POST /api/workspaces/text/suggest，传 source、providerId、modelId 和写作要求 prompt，返回原 source 和建议替换文本 text。服务端只读核对当前画布、正文身份及版本和模型权限。禁止传私人附件作为写入来源。

1. readBody → suggest 在正文版本 "3" 选中 🌙夜，UTF-16 区间 [1,4)。越界、空区间或切断代理对返回 400 INVALID_RANGE。清除选区后省略 range，见 full。建议期间不写正文，放弃不发保存请求。
2. 接受时按 accept 将建议所带的原绑定与选区传给 save，原子复核画布和正文双版本，替换对应片段。after 读回整篇版本 "4"。再提交旧稿见 stale，409 保留原文、建议和本地输入，重新核对后才可再写。切换节点不得套用迟到建议。
3. 独立场景 draft 预置未挂接正文的空节点 empty。起稿成功可直接 firstSave，返回新正文身份与更新后的画布版本。已绑定但正文为空仍用原正文身份和版本保存。

### 写作模型与直接参考

[图文与视频写作样例](122/vision.json) 的 saveSettings → settings → catalog 在隔离账号中执行。测试宿主将 `example.invalid` 和 `<TEST_ONLY>` 替换为受控供应商地址与测试占位值。保存个人设置时，`settings.providers[].models[].writingInputs` 是可选、不重复的字符串数组。文字始终可用，省略字段或传 `[]` 均表示仅文字。可选能力按模型显式声明，不能从名称、协议或上游探测结果推定。

| 语言模型协议 | 允许声明的媒体输入 |
| --- | --- |
| `openai-completions` | `image`、`video`，可单选或同时声明 |
| `openai-responses`、`anthropic-messages` | 仅 `image` |
| 其他已支持的语言模型协议 | 无 |

- PUT /api/settings/save 在写入前拒绝首尾含空白的模型 ID、非数组、重复、未知值与协议不支持的组合，整份设置不变。duplicate、unknown、protocol 沿用设置参数错误 HTTP 400、data 为 null。GET /api/settings/get 保留本人逐个模型的声明。保存响应的 data.models 与 GET /api/ai/models 在各自可见的模型上同步返回 writingInputs，按 providerId 和 modelId 配对，不含密钥。probe 对应 POST /api/providers/models，不返回写作能力，刷新列表不得覆盖已有声明。
- reload 是独立画布种子。suggest 沿用 writing.suggest 的正文、画布身份和选区，仍只传 source、providerId、modelId、原始 prompt。存在提及时 prompt 须与已保存节点一致。服务端复核项目授权、文件与正文双版本、节点绑定和本人可用模型，直接按当前画布的 mentions 解析，核对每份结果的身份、版本及持有关系后才读取原件。客户端不传能力声明、媒体地址、字节或独立参考列表。版本或提示词失配沿用 409 FILE_VERSION_CONFLICT，撤权沿用 403 ACCESS_DENIED。
- preview 调用 POST /api/workspaces/text/preview，请求体与 suggest 完全相同。两者先验项目权限，再核对本人可用模型和能力，共用正文、提及、授权、版本、持有和大小校验及错误语义。预览只返回展开的 prompt、实际指定的正文 text（起稿为空串，选段仅返回该段）和按发送顺序排列的 media 数组（先图片后视频，每项只含来源节点 sourceId、kind、当前节点名称 label、同类从 1 开始的编号 number）。预览不读取媒体原件，不返回存储地址或对象键，不调用供应商，不写入。已绑定但正文空白的文字参考同样返回 WAITING_FOR_INPUT。重新核对只更新就绪状态，不自动写作。失败重试保留同一正文身份和版本的选段，过期则需明确清除或重选。
- openai-responses 写作只向 /responses 发送 input_text 和适用的 input_image（store=false），只接受完整成功的助手 output_text，不回退到其他协议。
- 仅展开直接提及，文字来源按正文展开。图片和视频各自按 sourceId 首次提及顺序去重编号，重复位置复用原编号。样例展开为「结合图1、视频1和视频2，写出图1的夜色」。受控供应商应收到选区「🌙夜」、一份图片 sea 版本 2 和两份视频 film2 版本 2、film1 版本 1。按编号传入带实际 MIME 类型与完整原件内容的 SDK 图片块、视频块，不得用文件路径、外部链接、封面或抽帧代替。成功回传原 source 与建议 text，接受、放弃和冲突处理沿用 writing。
- 按去重后的全部图片与视频原始字节累计，最大 **32 MiB**（33,554,432 字节，含上限），按原件大小计量，不计编码开销。分别用 1、15、16 MiB 验证可提交。tooLarge 在最后一份增加 1 字节，超限定位 v1 并提示缩小或移除素材。
- 错误分支独立预置。waiting 移除 img 的输出并保留提及，返回 400 WAITING_FOR_INPUT，携带 nodeId 和 sourceId。incompatible 选择纯文字模型 plain。audio 将 story 的提示词改为「参考@旁白」，仅保留从 song 到 story 的提及 [2,5) 和对应入线。写作不支持音频。能力不符、音频或超限均返回 400 MODEL_INPUT_INVALID，携带 nodeId、sourceId 和 field（images、videos 或 audios）。所有预检失败均不调用模型、不写正文。恢复上游后由本人重新发起。

## 媒体与助手 · #126 / #127

[媒体样例](122/media.json) 示例使用视频，图片、音频复用 mediaType=image/audio 和对应能力。沿用 [#115](115-storyboard.md) 的预览、恢复键与 canvasInput 身份。只允许一次一份作品，包括支持批量的模型。拒绝 n、batch 和候选下标，即使值为 1。模型 duration 单位为秒，媒体探测及裁剪统一使用毫秒。

1. 在保存版本 "9" 预览。按模型声明验证参数、必填项、参考类型与数量，含 ComfyUI 自定义输入 other。按声明展开 prompt，返回 fields、参考分组和 problem。预览不计次。独立等待场景在 img 移除 outputs 后保留提及和边，waiting 和 blocked 分别验证预览、直接提交均返回 400 WAITING_FOR_INPUT。恢复上游后仅解除等待。模型不支持见 incompatible，指定 sourceId、field 和调整办法。任何阻塞错误都不派发。
2. 明确提交前用条件写把目标 data.generation 设为 `{"owner":12,"key":"make-1"}`，以新版本 "10"、原预览 fields（revision 是模型或工作流版本）、原参数和同一键提交。服务端复核绑定与权限，重新解析比对，禁止信任客户端文件路径。冻结原 prompt、mentions、去重后的参考身份、版本与受保护副本、模型版本、参数和目标旧结果。模型或输入已变返回 409 FILE_VERSION_CONFLICT，重新预览。上游随后改动、改名或删除不改快照。history 在上游更新后仍返回 sea 版本 2 和未展开的原文。
3. 本人按 id 或 by-key 恢复。pending → submitting（可跳过）→ running → completed / failed / cancelled。排队也可取消或失败。progress 为 0–100 整数，取消返回权威状态，终态不回退。completed 的 resultFiles 与 resultAssets 等长且仅一项，assetId 定位历史，去除 assetId 的媒体值可作为当前输出。同键同请求返回同一任务，改参 409 IDEMPOTENCY_CONFLICT。断线先查，404 仅允许原键原包重试。已知终态后主动再生成换键。
4. 仅当项目、文件、节点、旧结果和恢复标记仍匹配时条件写回并清标记，合并最新设置，冲突先重读。迟到结果只留历史，不覆盖新内容，不复活删除节点。处理中、失败、取消不清旧输出。其他成员用 shared-result 按当前画布绑定核实，只返回样例白名单。成功写回清除标记后，仅当该项目、文件、节点仍持有这次交付的同一结果身份和版本时可以查询 completed，复制、改绑或移除后不可继承该回执。私人任务查询和取消对其他成员隐藏。历史按项目授权，不能公开私人任务请求或凭据。

5. withdraw 是独立分支。画布版本 "10" 已保存恢复标记，提交未送达。断线或 HTTP 408 先按原键查询，404 时优先原键原包重试。原包无法核验或重试被明确拒绝时，由本人明确选择撤回。POST /api/ai/media/tasks/withdraw-draft 仅传 `{projectId,path,fileId,revision,nodeId,idempotencyKey}`，revision 为当前画布十进制版本字符串。服务端先验权，再在提交共用的画布锁内核对文件身份和版本、节点、本人标记和原键，确认该键尚未受理后只删除该标记，保留旧结果和现有设置。返回 `{withdrawn:true,revision:"11"}`。已入队或绑定不符见 withdrawConflict，409 FILE_VERSION_CONFLICT。撤权见 withdrawDenied，403 ACCESS_DENIED。两者不返回任务信息。冲突、超时或未确认时按原键复查。撤回成功后重读画布、重新预览，只有本人主动再次生成才换键，不自动重发。

[助手样例](122/agent.json) 沿用 [#113](113-approval.md)。response.events 为按序解码的 NDJSON 关键帧，模拟时逐项 JSON 编码并追加换行。question 后等待 answer 或停止，再结束流。流内失败发 error 后 done。stop 是独立分支。

- arrangeStoryboard 在已绑定画布上准备普通节点。shots 每项传 `{shotNumber,imageNodeId?,videoNodeId?,image?,video?}`，shotNumber 为字符串。image 和 video 可分别提供，结构均为 `{providerId,modelId,prompt,parameters?,mentions?}`。续编按节点 ID 校验，不按名称查找，不收 editorId。返回 `{shots,revision}`，每项含 shotNumber、实际的 imageNodeId 或 videoNodeId 及 status。
- 服务端条件写入成功后通过 canvasCall 通知 canvasCommitted，取代 subjectCommitted。args 的 expected 与 committed 分别是写入前后的画布 revision 字符串。arrange 在独立分支从 "9" 写至 "10"，前端核对原画布后加载该版本，按同一 callId 经 POST /api/agent/canvasResult 回传版本或错误再继续流。只编排不发审批卡、媒体任务或合成。generationFailed 不写入画布。
- execute 仍须明确授权。generateStoryboard 传 nodeIds，逐个预检。required 按主会话 callId 一次确认整批，每节点展示 count=1，只有 approve 有效。autonomous 仅跳过获准范围的生成卡。独立就绪节点可并行，每项单独恢复，替代逐镜等待。未就绪不补交。审批后内容改变需重新核对。停止按 sessionFile 和 runId 约束主子助手，未派发项停止，已派发项仍可查。[助手代放媒体](113-approval.md#助手代放媒体)单独核对分享授权。私人附件分享及永久删除另行确认。

## 拼接 · #128 / #129

[拼接样例](122/splice.json) 复用 [#119](119-export.md) 的作业、成员授权、原件访问和成片定位。替换 [#117](117-timeline.md) 的剪辑草稿和 #119 的提交体。唯一入口为 POST /api/compositions。显式开始前的排序、裁剪、预览只在本地进行。助手仅在明确获准拼接时以同一身份、输入和幂等规则调用 composeVideo，沿用 getComposition、cancelComposition 和 canvasVideo 交付，不调用草稿工具。

| 请求字段 | 规则 |
| --- | --- |
| Idempotency-Key 请求头 | 必填，8–128 个 ASCII 字母、数字或 `_.:-`。正文不再传键。按提交人核对原请求，含项目、画布版本、有序数组和设置。 |
| projectId、canvasPath、canvasFileId、canvasRevision | 项目正整数、相对路径、文件身份、十进制版本字符串。受理前校验成员和目标，失配 409 FILE_VERSION_CONFLICT。 |
| clips | 至少两个不同视频节点。每项只传 nodeId、resultId、version、startMs、endMs。先按画布 x 再按 y 初始化，拖动后以数组为准。版本为正整数，过期 409 RESULT_VERSION_CONFLICT。只读该画布授权结果，禁止 URL、跨文件或缺失结果。 |
| startMs、endMs | 源视频的整数毫秒区间 [startMs,endMs)，满足 0 ≤ startMs < endMs ≤ 服务端探测时长。界面按 0.1 秒步进，手填精确到 0.001 秒，越界提示并阻止提交。服务端拒绝越界或小数毫秒，返回 400 INVALID_TRIM，个数或类型无效 400 INVALID_CLIPS。核对现有 maxClips、maxDurationMs，默认 32 段和 600000 毫秒，超限在入队前拒绝。 |
| keepOriginalAudio | 必填布尔值。true 同步裁剪原声并为无声段补等长静音，false 全局静音。禁止外部音轨、音量和字幕。 |
| aspectRatio | 必填。first 跟随排序后首段的显示比例，按旋转和像素宽高比校正，短边 1080，长边按比例取最近偶数。固定 16:9、9:16、1:1 分别为 1920×1080、1080×1920、1080×1080，重排不改固定选项。等比缩放、居中补黑，统一 MP4、30 fps。 |

**验收素材** 使用画布样例版本 "9" 的 v1、v2、v3，分别预置红色横屏 24 fps 有声、绿色竖屏 30 fps 无声、蓝色方形 25 fps 有声，各 6000 毫秒。submit → poll → complete 应得到绿 [0,6000)、红 [6000,10000)、蓝 [10000,16000)，红色从源第 2000 毫秒开始。预期竖屏 1080×1920，480 帧，前 6 秒静音。核对解码画面、声音切点与容器时长，允许一帧编码取整误差。mute 是独立的静音方形成片请求。

- queued → running → succeeded / failed / cancelled，排队也可失败或取消。按 id 查询状态展示进度。项目成员可查、可取消，仅发起人可读回键。受理时锁定实际媒体副本和顺序。失败以 HTTP 200 内的 failed、errorCode、errorMessage 表达，区别于入队前的 4xx。未成功时 outputAssetId 与 result 为 null。清除临时输出，不改原片。
- 交付前复核授权与文件身份，失权或同名重建则失败，禁止写入另一文件。同一文件有并发修改时在最新版本追加，条件冲突需重新核对。取消和交付以先提交的终态为准，取消先赢见 cancel，完成先赢见 lateCancel。成功原子发布一份资产、一个独立 videoNode、一条合成历史。保留已有边，不新增边。
- 同一提交重试先复核当前成员资格，再按原键和请求匹配，优先于重新校验旧画布版本。返回同一作业当前状态且 replayed=true，包括失败或取消，禁止重新编码或交付。请求不同返回 409 IDEMPOTENCY_CONFLICT。原请求丢失响应时原样重发。主动重做使用新键和最新版本。客户端只按 result.canvasFileId、canvasRevision 和 exportedNodeId 刷新定位，保护未保存内容。

## 历史与复用 · #125 / #128 / #129

[历史样例](122/history.json) 与 splice.complete、replay 共用同一作业。隔离项目原无合成历史。拼接时另一成员移动 story 至 x=20，画布升至 "10"。交付后 reload 在 "11" 保留该移动。list 与 detail 通过 outputAssetId 指向唯一 origin=composed 记录。仅定位仍持有相同成片的节点，移除编辑器定位、回填上游提示词和恢复剪辑草稿入口。

1. 移除原素材和其他输入，仅保留 out，得到 "12"。按历史 id 调用 GET /api/asset-library/assets/{id}/raw。沿用 #119 的 200 完整下载、206 单段 Range、416 无效范围，每次先验权，撤权后禁止返回内容和文件大小。
2. prepare 用 sources 传历史身份与版本，预检不写入。本人手动放回成片时，跨项目同样直接提交。confirm 复核权限、版本及成员范围。重放同一令牌返回同一次放回回执，主动再放回重新预检。禁止传 editorId、subjectEdit、savedSubject 或 draft。
3. restored 在 "13" 读到普通视频 copy，持有可独立授权的完整成片，不复制原作业的交付身份，不产生第二条历史。原片或原节点删除不影响有效副本。

## 两端接入与回归

短 ID 是隔离种子。前端按名称选例匹配请求并回放 response，Java 使用 Jackson 从同一文件读取 request 与预期 response。动态 ID、令牌、摘要与版本按真实种子一致替换，同一身份跨步骤复用，禁止跳过绑定断言。冲突、取消、失权、失败等分支从对应前置状态独立启动，勿串接相斥终态。

```sh
node --input-type=module -e "import {readFileSync} from 'node:fs'; const cases=JSON.parse(readFileSync('docs/api/122/splice.json','utf8')); console.log(cases.submit.request,cases.complete.response.body.data.result)"
```

| 工单 | 配对验证 |
| --- | --- |
| #124 / #125 | canvas 往返、预连空节点、引用删除与撤销、同名替换、本人手动放入私人及跨项目媒体无二次分享弹窗、成员变更拒绝写入。断言零任务。 |
| #126 / #127 | writing、vision、media、agent。验证选区冲突、个人能力声明、原件内容与顺序、大小边界、原键恢复、共享脱敏、快照和过期写回。受控供应商核对仅授权节点各调用一次，编排、放弃、等待和拒绝均零次。 |
| #128 / #129 | splice、history。覆盖非法边界、三种固定比例及跟随首段、撤权、取消竞态、失败清理、原件 Range、重复提交与放回。按同一作业统计实际节点、历史与对象数。 |
| #130 | 构建后工作台连接 Java、真实 FFmpeg、受控模型和远程 PostgreSQL 隔离 Schema。执行 #122 的三个联合场景，记录版本、解码和历史复用证据。 |

本票门禁校验共享样例间的关系，不证明真实服务已实现。两端切换时在对应票同步替换 #117–#120 旧编辑器、候选及草稿断言，保留文件身份、审批、权限、恢复键、历史筛选、单次交付与禁止客户端伪造成片的验证，不能以放宽断言或兼容旧请求过关。
