import assert from "node:assert/strict";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../../", import.meta.url));
const read = file => readFileSync(join(root, file), "utf8");

test("配对契约文档全部存在（#111–#119）", () => {
  for (const doc of [
    "docs/api/111-text.md",
    "docs/api/113-approval.md",
    "docs/api/115-storyboard.md",
    "docs/api/117-timeline.md",
    "docs/api/119-export.md",
  ]) {
    assert.ok(existsSync(join(root, doc)), `缺少配对契约文档: ${doc}`);
  }
});

test("#115/#116 契约：media preview 与 media tasks 的 canvasInput 均携带 fileId", () => {
  const refInput = read("apps/web/src/canvas/referenceInput.ts");
  assert.match(refInput, /canvasInput\s*:\s*\{[^}]*\bfileId\b/s, "referenceInput.ts 必须在 canvasInput 中传入 fileId");

  const recovery = read("apps/web/src/canvas/generationRecovery.ts");
  assert.match(recovery, /canvasInput\s*:\s*\{[^}]*\bfileId\b/);
  assert.match(recovery, /editor\.identity\(\),nodeId:id,attempt/);
  assert.doesNotMatch(recovery, /sessionStorage|withdraw-draft/);
  assert.doesNotMatch(read("apps/web/src/canvas/generationTask.ts"), /withdraw-draft/);
});

test("#111/#119 契约：assistant/delivery.tsx 支持 writeCanvasText 与 canvasVideo 交付定位", () => {
  const delivery = read("apps/web/src/assistant/delivery.tsx");
  assert.match(delivery, /["']writeCanvasText["']/, "delivery.tsx 必须处理 writeCanvasText 正文交付");
  assert.match(delivery, /["']canvasVideo["']/, "delivery.tsx 必须解析 canvasVideo 导出交付");
});

test("对话只接受本人逐批确认，停止接口不依赖模式", () => {
  const runtime = read("apps/web/src/assistant/runtime.ts");
  assert.doesNotMatch(runtime, /approvalMode|approval-mode/);
  assert.match(runtime, /\/api\/agent\/stop/, "runtime.ts 必须调用 POST /api/agent/stop");
  assert.doesNotMatch(runtime, /\/api\/agent\/tasks/, "ADR 0013 禁止保留旧 /api/agent/tasks 调用");
});

test("#124 画布定向填入作品，拒绝退役的剪辑器与主体放入方式", () => {
  const placement = read("apps/web/src/library/placement.tsx");
  assert.match(placement, /\btargetNodeId\b/);
  assert.doesNotMatch(placement, /\b(editorId|subjectEdit|savedSubject|draft)\b/);
  assert.match(read("apps/web/src/canvas/nodeMedia.tsx"), /\/from-canvas/);
});

test("#119/#120 契约：导出成片使用 Idempotency-Key 且不在客户端伪造 origin=composed 节点，历史支持 origin 筛选", () => {
  const exportMod = read("apps/web/src/canvas/videoEditorExport.ts");
  assert.match(exportMod, /Idempotency-Key/, "videoEditorExport.ts 必须传递 Idempotency-Key 请求头");
  assert.match(exportMod, /\/api\/compositions/, "videoEditorExport.ts 必须提交至 /api/compositions");
  assert.doesNotMatch(
    exportMod,
    /origin\s*:\s*["']composed["']/,
    "videoEditorExport.ts 不得在客户端伪造 origin='composed' 视频节点",
  );

  const libraryDialog = read("apps/web/src/library/dialog.tsx");
  assert.match(libraryDialog, /\borigin\b/, "library/dialog.tsx 必须支持生成历史 origin 来源筛选");
});

test("#111/#112 契约：画布复制文本节点须剥离 originalPath 避免 409 冲突", () => {
  const actions = read("apps/web/src/canvas/assetActions.tsx");
  assert.match(actions, /delete\s+data\.originalPath/, "assetActions.tsx 复制文本节点时必须剥离 originalPath");
});

const contract122 = "docs/api/122-four-nodes.md";
const samples = group => JSON.parse(read(`docs/api/122/${group}.json`));
const dataOf = sample => sample.response.body.data;
const keysOf = (value, fields) => assert.deepEqual(Object.keys(value).sort(), fields.split(" ").sort());

function exchange(sample, method, url, status = 200, error) {
  const { request, response } = sample;
  assert.equal(request.method, method);
  assert.equal(request.url, url);
  assert.equal(response.status, status);
  keysOf(response.body, "code data message");
  assert.equal(response.body.code, status);
  assert.ok(response.body.message?.trim());
  if (status !== 200) assert.equal(response.body.data.code, error);
  return response.body.data;
}

test("#122 画布条件写与快照重读保留四类节点、结果身份、原文与多次提及", () => {
  assert.match(read(contract122), /122\/canvas.json/);
  const { save, reload, stale, denied } = samples("canvas");
  const write = "/api/workspaces/files/write?projectId=8&path=book.json&expectedFileId=canvas-id&expectedRevision=8";
  const receipt = exchange(save, "PUT", write);
  const snapshot = exchange(reload, "GET", "/api/workspaces/files/read?projectId=8&path=book.json&snapshot=true");
  assert.equal(save.request.headers["Content-Type"], "application/octet-stream");
  const bytes = save.request.body;
  assert.equal(snapshot.text, bytes);
  assert.equal(receipt.sizeBytes, Buffer.byteLength(bytes));
  assert.deepEqual([receipt.id, receipt.revision, snapshot.fileId, snapshot.revision], ["canvas-id", "9", "canvas-id", "9"]);
  const canvas = JSON.parse(bytes);
  assert.equal(canvas.toonflowCanvas, true);
  assert.deepEqual([...new Set(canvas.nodes.map(node => node.type))].sort(), ["audioNode", "imageNode", "textNode", "videoNode"]);
  for (const node of canvas.nodes) {
    keysOf(node, "id type position width height data");
    assert.ok(node.width > 0 && node.height > 0);
    const { outputs } = node.data;
    if (!outputs) continue;
    const type = node.type.slice(0, -4);
    keysOf(outputs, type);
    assert.equal(outputs[type].dataType, type.toUpperCase());
    const result = outputs[type].value;
    assert.ok(result.resultId && Number.isSafeInteger(result.version) && result.version > 0);
    assert.equal(result.mimeType.split("/")[0], type);
  }
  const target = canvas.nodes.find(node => node.id === "v1").data;
  assert.equal(target.prompt, "  @海 回望\n@海 ");
  assert.deepEqual(target.mentions, [{ sourceId: "img", start: 2, end: 4 }, { sourceId: "img", start: 8, end: 10 }]);
  assert.deepEqual(target.mentions.map(m => [m.sourceId, target.prompt.slice(m.start, m.end)]), [["img", "@海"], ["img", "@海"]]);
  assert.deepEqual(canvas.edges, [{ id: "e1", source: "img", target: "v1" }]);
  assert.deepEqual(target.parameters, { ratio: "16:9", duration: 6 });
  exchange(stale, "PUT", write, 409, "FILE_VERSION_CONFLICT");
  exchange(denied, "PUT", write, 403, "ACCESS_DENIED");
});

test("#122 建议不改稿，接受沿用原正文版本和 UTF-16 选区，过期或切开代理对拒绝", () => {
  const { readBody, suggest, accept, after, stale, split, full, draft, firstSave } = samples("writing");
  const base = "/api/workspaces/text/";
  const before = exchange(readBody, "POST", base + "read");
  assert.deepEqual(before.source, { kind: "canvasText", nodeId: "story", fileId: "body-id", revision: "3",
    canvas: { projectId: 8, path: "book.json", fileId: "canvas-id", revision: "9" } });
  assert.deepEqual(readBody.request.body, before.source);
  const proposal = exchange(suggest, "POST", base + "suggest");
  keysOf(suggest.request.body, "source providerId modelId prompt");
  keysOf(proposal, "source text");
  const selected = { ...before.source, range: { start: 1, end: 4 } };
  assert.equal(before.text.slice(1, 4), "🌙夜");
  assert.deepEqual(suggest.request.body.source, selected);
  assert.deepEqual(proposal.source, selected);
  const { kind, ...binding } = selected;
  assert.equal(kind, "canvasText");
  assert.deepEqual(accept.request.body, { ...binding, text: "月夜" });
  assert.equal(proposal.text, accept.request.body.text);
  const saved = exchange(accept, "POST", base + "save");
  assert.deepEqual(saved, { ...before.source, revision: "4" });
  assert.deepEqual(after.request.body, saved);
  assert.deepEqual(exchange(after, "POST", base + "read"), { source: saved, text: "海月夜归" });
  assert.deepEqual(stale.request, accept.request);
  exchange(stale, "POST", base + "save", 409, "FILE_VERSION_CONFLICT");
  assert.equal(split.request.body.source.range.start, 2);
  exchange(split, "POST", base + "suggest", 400, "INVALID_RANGE");
  assert.deepEqual(full.request.body.source, before.source);
  assert.deepEqual(exchange(full, "POST", base + "suggest").source, before.source);
  const first = exchange(draft, "POST", base + "suggest");
  assert.deepEqual(firstSave.request.body, { canvas: before.source.canvas, nodeId: "empty", text: first.text });
  assert.equal(exchange(firstSave, "POST", base + "save").revision, "1");
});

test("#122 个人写作能力按模型保存，目录与设置一致，探测不猜测能力", () => {
  assert.match(read(contract122), /122\/vision.json/);
  const { saveSettings, settings, catalog, probe } = samples("vision");
  const saved = exchange(saveSettings, "PUT", "/api/settings/save");
  const personal = exchange(settings, "GET", "/api/settings/get");
  assert.deepEqual(personal.providers, saveSettings.request.body.settings.providers);
  const [provider] = personal.providers;
  assert.equal(provider.protocol, "openai-completions");
  assert.deepEqual(provider.models.map(m => [m.id, m.writingInputs]), [
    ["write", ["image", "video"]], ["plain", undefined], ["empty", []],
  ]);
  const configured = exchange(catalog, "GET", "/api/ai/models");
  assert.deepEqual(saved.models, configured);
  assert.deepEqual(configured, provider.models.map(({ id, label, writingInputs }) => ({
    providerId: provider.id, providerLabel: provider.label, protocol: provider.protocol,
    modelId: id, label, contextWindow: 128000, maxOutputTokens: 16384,
    ...(writingInputs && { writingInputs }),
  })));
  const { apiUrl, protocol, apiKey } = provider;
  assert.deepEqual(probe.request.body, { apiUrl, protocol, apiKey });
  assert.deepEqual(exchange(probe, "POST", "/api/providers/models"), [{ id: "write", label: "写作" }]);
});

test("#122 拒绝重复、未知与当前协议不支持的写作能力", () => {
  const vision = samples("vision");
  for (const [name, protocol, inputs] of [
    ["duplicate", "openai-completions", ["image", "image"]],
    ["unknown", "openai-completions", ["audio"]],
    ["protocol", "openai-responses", ["video"]],
  ]) {
    const { request, response } = vision[name];
    const invalid = structuredClone(vision.saveSettings.request);
    const provider = invalid.body.settings.providers[0];
    provider.protocol = protocol;
    provider.models = [{ ...provider.models[0], writingInputs: inputs }];
    assert.deepEqual(request, invalid);
    assert.equal(response.status, 400);
    assert.equal(response.body.code, 400);
    assert.equal(response.body.data, null);
    assert.ok(response.body.message.trim());
  }
});

test("#122 写作请求只传原提示词与身份，直接提及按类型首次出现编号", () => {
  const { reload, suggest, catalog } = samples("vision");
  const snapshot = exchange(reload, "GET", samples("canvas").reload.request.url);
  const { nodes, edges } = JSON.parse(snapshot.text);
  const { source } = samples("writing").suggest.request.body;
  assert.deepEqual([snapshot.fileId, snapshot.revision], [source.canvas.fileId, source.canvas.revision]);
  const story = nodes.find(n => n.id === source.nodeId).data;
  const model = dataOf(catalog).find(m => m.modelId === story.modelId && m.providerId === story.providerId);
  assert.deepEqual(model.writingInputs, ["image", "video"]);
  assert.deepEqual(suggest.request.body, { source, providerId: "studio", modelId: "write", prompt: story.prompt });
  assert.deepEqual(exchange(suggest, "POST", "/api/workspaces/text/suggest"), { source, text: "月夜" });
  assert.deepEqual(story.mentions.map(({ sourceId, start, end }) => [sourceId, story.prompt.slice(start, end)]),
    [["img", "@海"], ["v2", "@镜头2"], ["v1", "@镜头1"], ["img", "@海"]]);
  const ids = [...new Set(story.mentions.map(m => m.sourceId))];
  assert.deepEqual(edges.filter(e => e.target === source.nodeId).map(e => e.source).sort(), [...ids].sort());
  const media = ids.map(id => nodes.find(n => n.id === id).data.outputs);
  assert.deepEqual([media[0].image, media[1].video, media[2].video].map(({ value }) => [value.resultId, value.version]),
    [["sea", 2], ["film2", 2], ["film1", 1]]);
});

test("#122 只读写作预览沿用建议请求，返回实际选段与按发送顺序去重的参考", () => {
  const { preview, suggest } = samples("vision");
  assert.deepEqual(preview?.request.body, suggest.request.body);
  assert.deepEqual(exchange(preview, "POST", "/api/workspaces/text/preview"), {
    prompt: "结合图1、视频1和视频2，写出图1的夜色",
    text: "🌙夜",
    media: [
      { sourceId: "img", kind: "image", label: "海", number: 1 },
      { sourceId: "v2", kind: "video", label: "镜头2", number: 1 },
      { sourceId: "v1", kind: "video", label: "镜头1", number: 2 },
    ],
  });
});

test("#122 写作参考未就绪、能力不符、原件过大和音频不支持均定位到来源", () => {
  const v = samples("vision");
  const url = "/api/workspaces/text/suggest";
  const body = v.suggest.request.body;
  assert.deepEqual(v.waiting.request.body, body);
  assert.deepEqual(exchange(v.waiting, "POST", url, 400, "WAITING_FOR_INPUT"),
    { code: "WAITING_FOR_INPUT", nodeId: "story", sourceId: "img" });
  for (const [name, sourceId, field, change] of [
    ["incompatible", "img", "images", { modelId: "plain" }],
    ["tooLarge", "v1", "videos", {}],
    ["audio", "song", "audios", { prompt: "参考@旁白" }],
  ]) {
    assert.deepEqual(v[name].request.body, { ...body, ...change });
    assert.deepEqual(exchange(v[name], "POST", url, 400, "MODEL_INPUT_INVALID"),
      { code: "MODEL_INPUT_INVALID", nodeId: "story", sourceId, field });
  }
  assert.match(v.tooLarge.response.body.message, /32 MiB/);
});

test("#122 预连等待，正式提交冻结原文和参考，恢复与重放只交付一个结果", () => {
  const m = samples("media");
  const preview = "/api/ai/media/preview", tasks = "/api/ai/media/tasks";
  const canvas = JSON.parse(dataOf(samples("canvas").reload).text);
  const target = canvas.nodes.find(node => node.id === "v1").data;
  const bound = { path: "book.json", fileId: "canvas-id", revision: "9", nodeId: "v1" };
  const ready = exchange(m.preview, "POST", preview);
  assert.deepEqual(m.preview.request.body, { projectId: 8, mediaType: "video", providerId: "studio", modelId: "clip",
    ...target.parameters, canvasInput: bound });
  assert.deepEqual(ready.fields, { prompt: "  图1 回望\n图1 ", mode: "singleImage",
    images: [{ path: "assets/canvas-media/sea" }], revision: "model-5" });
  assert.equal(ready.images.length, 1);
  assert.deepEqual(ready.images[0].file, canvas.nodes.find(node => node.id === "img").data.outputs.image.value);
  const waiting = exchange(m.waiting, "POST", preview, 400, "WAITING_FOR_INPUT");
  assert.deepEqual(m.waiting.request, m.preview.request);
  assert.deepEqual(m.blocked.request, m.submit.request);
  assert.equal(waiting.sourceId, "img");
  exchange(m.blocked, "POST", tasks, 400, "WAITING_FOR_INPUT");
  exchange(m.incompatible, "POST", tasks, 400, "MODEL_INPUT_INVALID");
  exchange(m.batch, "POST", tasks, 400, "UNSUPPORTED_FIELD");
  assert.deepEqual(m.batch.request.body, { ...m.submit.request.body, n: 2 });
  const pending = exchange(m.submit, "POST", tasks);
  assert.deepEqual(m.submit.request.body, { ...m.preview.request.body, ...ready.fields,
    canvasInput: bound, idempotencyKey: "make-1" });
  assert.deepEqual(pending, {requestId:"make-1",projectId:8,fileId:"canvas-id",nodeId:"v1",
    canvasRevision:"10",attempt:1,state:"accepted",taskId:"t1"});
  const recovered = exchange(m.recover, "GET", tasks + "/by-key?projectId=8&idempotencyKey=make-1");
  assert.equal(recovered.status, "running");
  const done = exchange(m.complete, "GET", tasks + "/t1");
  assert.equal(done.status, "completed");
  assert.deepEqual([pending.taskId, recovered.id, done.id], ["t1", "t1", "t1"]);
  for (const task of [recovered, done, dataOf(m.cancel), dataOf(m.fail)]) {
    assert.deepEqual([task.id, task.projectId, task.mediaType, task.idempotencyKey], ["t1", 8, "video", "make-1"]);
  }
  assert.deepEqual(m.replay.request, m.submit.request);
  assert.deepEqual(exchange(m.replay, "POST", tasks), {...pending,canvasRevision:"11"});
  assert.equal(done.resultAssets.length, 1);
  assert.deepEqual(done.resultFiles, [done.resultAssets[0].url]);
  const history = exchange(m.history, "GET", "/api/asset-library/generation-history/art-1");
  assert.equal(history.id, done.resultAssets[0].assetId);
  assert.equal(history.originalPrompt, target.prompt);
  assert.deepEqual(history.mentions, target.mentions);
  assert.deepEqual(history.parameters, target.parameters);
  assert.deepEqual(history.references.map(ref => [ref.sourceId, ref.resultId, ref.version]), [["img", "sea", 2]]);
  const shared = exchange(m.shared, "GET", tasks + "/shared-result?projectId=8&path=book.json&fileId=canvas-id&nodeId=v1");
  assert.deepEqual(shared, { mediaType: "video", status: "completed", resultFiles: done.resultFiles, resultAssets: done.resultAssets });
  exchange(m.privateTask, "GET", tasks + "/t1", 404, "NOT_FOUND");
  exchange(m.changed, "POST", tasks, 409, "IDEMPOTENCY_CONFLICT");
  assert.deepEqual(m.changed.request.body, { ...m.submit.request.body, duration: 5 });
  for (const [result, status] of [[exchange(m.cancel, "POST", tasks + "/t1/cancel"), "cancelled"],
    [exchange(m.fail, "GET", tasks + "/t1"), "failed"]]) {
    assert.equal(result.status, status);
    assert.deepEqual([result.resultFiles, result.resultAssets], [[], []]);
  }
});

test("未受理生成请求按本人键查询，按尝试序号重试", () => {
  const {requestStatus,retry,submit} = samples("media");
  const url = "/api/ai/media/requests/make-1";
  const view = exchange(requestStatus,"GET",url+"?projectId=8");
  assert.deepEqual(view,{requestId:"make-1",projectId:8,fileId:"canvas-id",nodeId:"v1",
    canvasRevision:"11",attempt:1,state:"retryable"});
  assert.deepEqual(retry.request.body,{projectId:8,...submit.request.body.canvasInput,revision:"11",attempt:1});
  assert.deepEqual(exchange(retry,"POST",url+"/retry"),{...view,state:"accepted",attempt:2,taskId:"t1"});
});

test("#122 剧本确认引用已编辑正文版本，启动批次不能携带额外工作", () => {
  const { script, split, batch, start } = samples("agent");
  assert.equal(script.name, "draftScript");
  assert.equal(split.request.body.operation, "split");
  assert.deepEqual(split.request.body.canvas.confirmedScript, { id: script.result.id, revision: "2" });
  assert.equal(start.request.url, "/api/ai/media/plans/" + batch.id + "/start");
  assert.deepEqual(start.request.body, { projectId: 8, sessionFile: "a.jsonl",
    path: batch.path, fileId: batch.fileId, revision: batch.revision });
});

test("#122 原清单确认后只编排，保留修改的描述和时长，不提交媒体任务", () => {
  const { draft, arrange, stop, execute, answer } = samples("agent");
  assert.equal(execute, undefined);
  assert.equal(answer, undefined);
  assert.equal(draft.name, "draftStoryboard");
  assert.deepEqual(draft.result.shots, draft.args.shots);
  assert.equal(arrange.request.url, "/api/agent");
  assert.equal(arrange.request.method, "POST");
  assert.equal(arrange.response.status, 200);
  const [session] = arrange.response.events;
  assert.equal(session.type, "session");
  assert.equal(arrange.response.events.at(-1).type, "done");
  const { id, confirmedStoryboard } = arrange.request.body.canvas;
  assert.equal(id, draft.result.path);
  assert.equal(confirmedStoryboard.id, draft.result.id);
  assert.deepEqual(confirmedStoryboard.shots, [draft.result.shots[0], { description: "少女撑红伞等车", duration: 6 }]);
  assert.equal(arrange.request.body.operation, "arrange");
  assert.equal(arrange.response.events.some(event => event.type === "question"), false);
  const calls = arrange.response.events.filter(event => event.type === "canvasCall");
  assert.equal(calls.length, 1);
  assert.match(calls[0].callId, /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i);
  assert.equal(calls[0].name, "canvasCommitted");
  assert.deepEqual(calls[0].args, { expected: "9", committed: "10" });
  assert.equal(calls[0].args.expected, draft.result.revision);
  assert.equal("approvalMode" in session, false);
  assert.equal("approvalMode" in arrange.request.body, false);
  assert.deepEqual(stop.request.body, { projectId: 8, sessionFile: session.file, runId: session.runId });
  assert.deepEqual(exchange(stop, "POST", "/api/agent/stop"), { stopped: true });
});

test("#122 拼接按结果版本和整数毫秒提交，首段决定画幅，同键重放与取消竞态只交付一次", () => {
  const s = samples("splice");
  const url = "/api/compositions";
  const queued = exchange(s.submit, "POST", url);
  const { body, headers } = s.submit.request;
  assert.deepEqual(headers, { "Idempotency-Key": "join-001" });
  keysOf(body, "projectId canvasPath canvasFileId canvasRevision clips keepOriginalAudio aspectRatio");
  assert.deepEqual([body.projectId, body.canvasPath, body.canvasFileId, body.canvasRevision], [8, "book.json", "canvas-id", "9"]);
  assert.deepEqual([body.keepOriginalAudio, body.aspectRatio], [true, "first"]);
  const { nodes } = JSON.parse(dataOf(samples("canvas").reload).text);
  const order = body.clips.map(clip => {
    keysOf(clip, "nodeId resultId version startMs endMs");
    const video = nodes.find(node => node.id === clip.nodeId).data.outputs.video.value;
    assert.deepEqual([clip.resultId, clip.version], [video.resultId, video.version]);
    assert.equal(video.durationMs, 6000);
    assert.ok(Number.isSafeInteger(clip.startMs) && Number.isSafeInteger(clip.endMs));
    assert.ok(0 <= clip.startMs && clip.startMs < clip.endMs && clip.endMs <= video.durationMs);
    return [clip.nodeId, clip.startMs, clip.endMs];
  });
  assert.deepEqual(order, [["v2", 0, 6000], ["v1", 2000, 6000], ["v3", 0, 6000]]);
  const job = url + "/00000000-0000-4000-8000-000000000001";
  const running = exchange(s.poll, "GET", job);
  const done = exchange(s.complete, "GET", job);
  assert.equal(job, url + "/" + done.id);
  assert.equal(done.replayed, false);
  assert.deepEqual([queued.status, running.status, done.status], ["queued", "running", "succeeded"]);
  assert.deepEqual(done.result, { assetId: "00000000-0000-4000-8000-000000000002", exportedNodeId: "out", canvasRevision: "11",
    canvasPath: "book.json", canvasFileId: "canvas-id", durationMs: 16000, width: 1080, height: 1920, fps: 30, format: "mp4" });
  assert.equal(done.outputAssetId, done.result.assetId);
  assert.equal(done.idempotencyKey, headers["Idempotency-Key"]);
  assert.deepEqual(s.replay.request, s.submit.request);
  assert.deepEqual(exchange(s.replay, "POST", url), { ...done, replayed: true });
  assert.deepEqual(exchange(s.lateCancel, "POST", job + "/cancel"), done);
  const cancelled = exchange(s.cancel, "POST", job + "/cancel");
  const failed = exchange(s.fail, "GET", job);
  assert.equal(cancelled.status, "cancelled");
  assert.deepEqual([failed.status, failed.errorCode], ["failed", "INVALID_MEDIA"]);
  for (const record of [queued, running, cancelled, failed]) {
    assert.equal(record.id, done.id);
    assert.equal(record.result, null);
    assert.equal(record.outputAssetId, null);
  }
  assert.deepEqual(s.changed.request.body, { ...body, keepOriginalAudio: false });
  assert.deepEqual(s.changed.request.headers, headers);
  exchange(s.changed, "POST", url, 409, "IDEMPOTENCY_CONFLICT");
  exchange(s.stale, "POST", url, 409, "RESULT_VERSION_CONFLICT");
  assert.deepEqual(s.stale.request.body, { ...body, clips: [{ ...body.clips[0], version: 1 }, ...body.clips.slice(1)] });
  assert.deepEqual(s.revoked.request, s.submit.request);
  exchange(s.revoked, "POST", url, 403, "ACCESS_DENIED");
  exchange(s.badRange, "POST", url, 400, "INVALID_TRIM");
  assert.equal(s.badRange.request.body.clips[0].endMs, 6001);
  exchange(s.editor, "POST", url, 400, "UNSUPPORTED_FIELD");
  assert.equal(s.editor.request.body.editorNodeId, "cut");
});

test("#122 完成和重放后仅一条合成历史、一张独立卡片，原片删除后仍能授权放回", () => {
  const h = samples("history");
  const { result, id } = dataOf(samples("splice").complete);
  const library = "/api/asset-library/";
  const history = library + "generation-history";
  const page = exchange(h.list, "GET", history + "?projectId=8&mediaType=video&origin=composed&page=0&size=36");
  assert.equal(page.total, 1);
  assert.deepEqual(page.items.map(item => item.id), [result.assetId]);
  const detail = exchange(h.detail, "GET", history + "/" + result.assetId);
  assert.deepEqual([detail.id, detail.origin, detail.mediaType, detail.durationMs, detail.exportedNodeId],
    [result.assetId, "composed", "video", 16000, result.exportedNodeId]);
  for (const field of ["width", "height", "fps", "format", "canvasFileId", "canvasPath"]) assert.equal(detail[field], result[field]);
  assert.equal(detail.originalPrompt, null);
  assert.deepEqual(detail.references, []);
  const { reload } = samples("canvas");
  const before = JSON.parse(dataOf(reload).text);
  const snapshot = exchange(h.reload, "GET", reload.request.url);
  assert.equal(snapshot.revision, result.canvasRevision);
  const after = JSON.parse(snapshot.text);
  assert.deepEqual(after.edges, before.edges);
  const deliveries = after.nodes.filter(node => node.data.exportJobId === id);
  assert.deepEqual(deliveries.map(node => node.id), [result.exportedNodeId]);
  const [output] = deliveries;
  before.nodes.find(node => node.id === "story").position.x = 20;
  assert.deepEqual(after.nodes.filter(node => node.id !== result.exportedNodeId), before.nodes);
  assert.equal(after.nodes.length, before.nodes.length + 1);
  assert.equal(output.type, "videoNode");
  assert.equal(output.data.exportJobId, id);
  assert.equal(output.data.origin, "composed");
  assert.equal(output.data.outputs.video.value.durationMs, 16000);
  const plan = exchange(h.prepare, "POST", library + "placements/prepare");
  assert.deepEqual(h.prepare.request.body, { projectId: 8, path: "book.json", create: false,
    expectedFileId: result.canvasFileId, expectedRevision: "12", idempotencyKey: "place-01",
    sources: [{ id: result.assetId, version: detail.version }] });
  assert.deepEqual(h.confirm.request.body, { token: plan.token, confirm: true });
  const receipt = exchange(h.confirm, "POST", library + "placements");
  assert.deepEqual(receipt, { projectId: 8, path: "book.json", revision: "13", nodeIds: ["copy"] });
  assert.deepEqual(h.replay.request, h.confirm.request);
  assert.deepEqual(h.revoked.request, h.confirm.request);
  assert.deepEqual(exchange(h.replay, "POST", library + "placements"), receipt);
  const restoredSnapshot = exchange(h.restored, "GET", reload.request.url);
  assert.equal(restoredSnapshot.revision, receipt.revision);
  const restored = JSON.parse(restoredSnapshot.text);
  assert.deepEqual(restored.nodes.map(node => node.id), ["out", "copy"]);
  assert.deepEqual(restored.edges, []);
  assert.deepEqual(restored.nodes[0], output);
  assert.equal(restored.nodes[1].type, "videoNode");
  assert.equal(Object.hasOwn(restored.nodes[1].data, "exportJobId"), false);
  assert.deepEqual(restored.nodes[1].data.outputs.video, output.data.outputs.video);
  exchange(h.denied, "GET", history + "/" + result.assetId, 403, "ACCESS_DENIED");
  exchange(h.revoked, "POST", library + "placements", 403, "ACCESS_DENIED");
});

test("#122 上传完成后确认分享，把一份同类型素材放入原节点，重读保留设置和连线", () => {
  const h = samples("history");
  const { reload } = samples("canvas");
  const before = dataOf(reload);
  const url = "/api/asset-library/placements";
  const asset = exchange(h.uploadComplete, "POST", "/api/asset-library/uploads/00000000-0000-4000-8000-000000000005/complete");
  assert.deepEqual(h.uploadComplete.request.body, {});
  assert.deepEqual([asset.mediaType, asset.mimeType, asset.durationMs, asset.version], ["video", "video/mp4", 4200, 1]);
  const plan = exchange(h.targetPrepare, "POST", url + "/prepare");
  assert.deepEqual(h.targetPrepare.request.body, {
    projectId: 8, path: "book.json", create: false, expectedFileId: before.fileId, expectedRevision: before.revision,
    idempotencyKey: "fill-v1-01", targetNodeId: "v1", sources: [{ id: asset.id, version: asset.version }],
  });
  assert.equal(plan.sharing, true);
  assert.equal(plan.memberCount, plan.members.length);
  assert.deepEqual(plan.members, ["director", "editor"]);
  assert.deepEqual(h.targetConfirm.request.body, { token: plan.token, confirm: true });
  const receipt = exchange(h.targetConfirm, "POST", url);
  assert.deepEqual(receipt, { projectId: 8, path: "book.json", revision: "10", nodeIds: ["v1"] });
  const snapshot = exchange(h.targetReload, "GET", reload.request.url);
  assert.deepEqual([snapshot.fileId, snapshot.revision], [before.fileId, receipt.revision]);
  const expected = JSON.parse(before.text);
  expected.nodes.find(node => node.id === "v1").data.outputs = {
    video: { dataType: "VIDEO", value: { resultId: "tide", version: 1, url: "assets/canvas-media/tide",
      mimeType: asset.mimeType, durationMs: asset.durationMs } },
  };
  assert.deepEqual(JSON.parse(snapshot.text), expected);
});

test("#122 素材类型不符时拒绝预检，确认前目标已删除返回画布版本冲突", () => {
  const h = samples("history");
  const url = "/api/asset-library/placements";
  assert.deepEqual(h.invalidTarget.request.body, { ...h.targetPrepare.request.body, targetNodeId: "img" });
  exchange(h.invalidTarget, "POST", url + "/prepare", 400, "INVALID_TARGET");
  assert.deepEqual(h.targetMissing.request, h.targetConfirm.request);
  exchange(h.targetMissing, "POST", url, 409, "FILE_VERSION_CONFLICT");
});

test("#122 画布当前结果按文件和结果双版本保存到个人根目录，返回单份独立素材", () => {
  const { targetReload, saveFromCanvas } = samples("history");
  const { fileId, revision, text } = dataOf(targetReload);
  const current = JSON.parse(text).nodes.find(node => node.id === "v1").data.outputs.video.value;
  const item = exchange(saveFromCanvas, "POST", "/api/asset-library/saved/from-canvas");
  assert.deepEqual(saveFromCanvas.request.body, {
    canvas: { projectId: 8, path: "book.json", fileId, revision }, nodeId: "v1",
    resultId: current.resultId, version: current.version, idempotencyKey: "save-v1-01",
  });
  assert.ok(item.id && item.id !== current.resultId);
  assert.deepEqual([item.version, item.folderId, item.folderName], [1, null, null]);
  assert.deepEqual([item.mediaType, item.mimeType, item.durationMs], ["video", current.mimeType, current.durationMs]);
});

test("#122 同画布复制成片只追加新节点，独立持有当前输出且不继承作业身份", () => {
  const { reload, copyMedia } = samples("history");
  const source = dataOf(reload);
  const write = "/api/workspaces/files/write?projectId=8&path=book.json&expectedFileId=canvas-id&expectedRevision=11";
  const receipt = exchange(copyMedia, "PUT", write);
  assert.equal(copyMedia.request.headers["Content-Type"], "application/octet-stream");
  assert.deepEqual([receipt.id, receipt.revision, receipt.sizeBytes], [source.fileId, "12", Buffer.byteLength(copyMedia.request.body)]);
  const canvas = JSON.parse(copyMedia.request.body);
  const copy = canvas.nodes.pop();
  assert.deepEqual(canvas, JSON.parse(source.text));
  const original = canvas.nodes.find(node => node.id === "out");
  assert.ok(copy.id && !canvas.nodes.some(node => node.id === copy.id));
  assert.equal(copy.type, original.type);
  assert.deepEqual(copy.data.outputs, original.data.outputs);
  assert.equal(Object.hasOwn(copy.data, "generation"), false);
  assert.equal(Object.hasOwn(copy.data, "exportJobId"), false);
});

test("#122 退役输入定位到具体字段，裁剪小数和不足两段拒绝，静音使用独立作业", () => {
  const c = samples("canvas"), s = samples("splice"), h = samples("history");
  assert.deepEqual(JSON.parse(c.candidate.request.body).nodes[0].data.candidates, []);
  assert.equal(JSON.parse(c.subject.request.body).nodes[0].type, "subjectNode");
  assert.deepEqual(s.tracks.request.body, { ...s.submit.request.body, audio: [] });
  assert.deepEqual(h.draft.request.body, { ...h.prepare.request.body, sources: [], draft: h.prepare.request.body.sources[0] });
  for (const [sample, field, method, url] of [
    [c.candidate, "nodes[0].data.candidates", "PUT", c.save.request.url],
    [c.subject, "nodes[0].type", "PUT", c.save.request.url],
    [s.editor, "editorNodeId", "POST", "/api/compositions"],
    [s.tracks, "audio", "POST", "/api/compositions"],
    [h.draft, "draft", "POST", "/api/asset-library/placements/prepare"],
  ]) {
    assert.equal(exchange(sample, method, url, 400, "UNSUPPORTED_FIELD").field, field);
  }
  const url = "/api/compositions";
  exchange(s.one, "POST", url, 400, "INVALID_CLIPS");
  assert.equal(s.one.request.body.clips.length, 1);
  exchange(s.fraction, "POST", url, 400, "INVALID_TRIM");
  assert.equal(s.fraction.request.body.clips[0].endMs, 5000.5);
  assert.deepEqual(s.mute.request.body, { ...s.submit.request.body, keepOriginalAudio: false, aspectRatio: "1:1" });
  assert.notEqual(exchange(s.mute, "POST", url).id, dataOf(s.submit).id);
  assert.notEqual(s.mute.request.headers["Idempotency-Key"], s.submit.request.headers["Idempotency-Key"]);
});
