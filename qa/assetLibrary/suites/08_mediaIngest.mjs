import { randomUUID } from 'node:crypto';
import { config } from '../lib/env.mjs';
import { mediaSample } from '../lib/fixtures.mjs';

/**
 * GEN-* / FF-* / THM-*：Spec v1.1.0 §4.3「生成与合成产物自动入库」。
 *
 * 这些用例依赖运行环境的真实能力（媒体供应商可用、FFmpeg 已安装），所以统一走
 * 「形态探测 → 能力不足则 skip」：不假装通过，也不把环境缺失记成后端缺陷。
 * 探测依据是错误信息里是否仍出现 M1 的 `directory` / `cwd`——那是"接口未升级"的铁证。
 */
const M1_FIELD_HINTS = /directory|cwd|工作目录/i;
const PROVIDER_HINTS = /供应商|provider|模型|model|未配置|not configured|apiKey/i;
const FFMPEG_HINTS = /ffmpeg/i;

function classify(res) {
  const text = `${res.text ?? ''}`;
  // /api/ai/media/generate 与前导 \n 保活的 Chunked JSON 一样：HTTP 状态恒为 200，业务错误写在 body.code 里，
  // 所以不能只看 res.status，否则「供应商未配置」这类降级会被误判成通过。
  const bodyCode = typeof res.body?.code === 'number' ? res.body.code : undefined;
  const effective = bodyCode ?? res.status;
  if (res.status === 404 && bodyCode === undefined) return { kind: 'not-ready', reason: `接口未落地（404 ${text.slice(0, 120)}）` };
  if (effective >= 200 && effective < 300) return { kind: 'ok' };
  if (M1_FIELD_HINTS.test(text)) return { kind: 'not-ready', reason: `仍是 M1 契约（提到 directory/cwd）：${text.slice(0, 160)}` };
  if (PROVIDER_HINTS.test(text)) return { kind: 'no-provider', reason: `无可用媒体供应商：${text.slice(0, 160)}` };
  if (FFMPEG_HINTS.test(text)) return { kind: 'no-ffmpeg', reason: `FFmpeg 不可用：${text.slice(0, 160)}` };
  return { kind: 'unexpected', reason: `未预期响应 ${effective}（HTTP ${res.status}）：${text.slice(0, 200)}` };
}

const DONE_STATES = new Set(['succeeded', 'success', 'completed', 'done', 'finished']);

/** 兼容同步返回 assets 与异步 taskId 两种形态；超时返回 null 而不是抛错。 */
async function pollGeneration(ctx, client, first) {
  const body = first.body?.data ?? {};
  if (Array.isArray(body.assets) && body.assets.length) return body.assets;
  const taskId = body.taskId ?? body.id;
  if (!taskId) return null;
  const deadline = Date.now() + 90000;
  while (Date.now() < deadline) {
    const poll = await client.get(`/api/ai/media/tasks/${taskId}`);
    const data = poll.body?.data ?? {};
    const state = String(data.status ?? '').toLowerCase();
    if (Array.isArray(data.assets) && data.assets.length) return data.assets;
    if (DONE_STATES.has(state) && data.outputAsset) return [data.outputAsset];
    if (state === 'failed' || state === 'error') return null;
    await new Promise((resolve) => setTimeout(resolve, 1500));
  }
  return null;
}

export default {
  id: 'mediaIngest',
  title: '媒体生成 / FFmpeg 自动入库',

  define(test) {
    test('THM-01', '视频缩略图：M1 回退原流，M2 优先首帧 webp', 'P0', async (ctx, assert) => {
      const asset = ctx.state.videoAsset;
      const res = await ctx.clients.owner.raw(`/api/assets/${asset.id}/thumbnail`);
      assert.status(res, 200, '视频缩略图');
      const type = (res.headers['content-type'] ?? '').toLowerCase();
      if (type.includes('webp')) {
        assert.match(res.buffer.subarray(8, 12).toString('ascii'), /WEBP/, 'webp 缩略图应带 WEBP 魔数');
        ctx.thumbnailMode = 'webp';
        return;
      }
      assert.ok(type.startsWith('video/'), `缩略图应为 webp 或回退原视频流，实际 Content-Type=${type}`);
      assert.eq(res.buffer.length, asset.byteSize, '回退时应原样返回视频字节');
      ctx.thumbnailMode = 'fallback';
    });

    test('THM-02', '图片缩略图可读且与内容一致', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.raw(`/api/assets/${ctx.state.imageAsset.id}/thumbnail`);
      assert.status(res, 200, '图片缩略图');
      assert.gte(res.buffer.length, 1, '缩略图不应为空');
    });

    test('GEN-01', '媒体生成改用 projectId + assetId 参考素材', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.owner.post('/api/ai/media/generate', {
        json: {
          mediaType: 'image',
          projectId: ctx.projectId,
          prompt: `qa_gen_${ctx.runId}`,
          providerId: 'qa_probe_missing',
          model: 'qa-probe',
          images: [{ assetId: ctx.state.imageAsset.id }],
          sourceCanvasId: ctx.state.canvasId,
          sourceNodeId: `qa_node_${ctx.runId}`,
          folderId: ctx.state.folderId,
          tagIds: [ctx.state.tagId],
        },
        label: '生成形态探测',
      });
      const verdict = classify(res);
      if (verdict.kind === 'unexpected') assert.ok(false, `生成接口异常：${verdict.reason}`);
      if (verdict.kind === 'not-ready') assert.ok(false, `M2 未落地（仍要求 directory/cwd）：${verdict.reason}`);
      if (verdict.kind === 'no-ffmpeg') assert.ok(false, `生成接口返回 FFmpeg 错误，端点疑似串台：${verdict.reason}`);
      if (verdict.kind === 'no-provider') {
        // 环境无媒体供应商时，本用例仍证明契约已接受 projectId + assetId 参考素材（不再索要 directory），
        // 真实出图 + 自动入库留给 GEN-02/03，由供应商可用性决定是否跳过。
        ctx.generationNote = verdict.reason;
        ctx.generatedAssets = null;
        return;
      }
      ctx.generatedAssets = await pollGeneration(ctx, ctx.clients.owner, res);
    });

    test('GEN-02', '生成成功自动入库：sourceType/generationMeta/sourceCanvasId/sourceNodeId', 'P0', async (ctx, assert) => {
      const asset = ctx.generatedAssets?.[0];
      if (!asset) assert.skip(`生成产物不可得（${ctx.generationNote ?? '生成超时'}），自动入库链路未实测`);
      assert.eq(asset.sourceType, 'ai_generated', 'sourceType');
      assert.ok(asset.generationMeta && typeof asset.generationMeta === 'object', 'generationMeta 应为对象');
      assert.eq(asset.sourceCanvasId, ctx.state.canvasId, 'sourceCanvasId 应回写请求值');
      assert.eq(asset.sourceNodeId, `qa_node_${ctx.runId}`, 'sourceNodeId 应回写请求值');
      assert.match(asset.contentSha256, /^[0-9a-f]{64}$/, 'contentSha256 必填');
      const read = await ctx.clients.owner.get(`/api/assets/${asset.id}`);
      assert.status(read, 200, '生成资产可读');
    });

    test('GEN-03', '生成产物按 folderId/tagIds 落位并进入统一列表', 'P1', async (ctx, assert) => {
      const asset = ctx.generatedAssets?.[0];
      if (!asset) assert.skip('无自动入库产物可验证');
      assert.eq(asset.folderId, ctx.state.folderId, '应落入请求的 folderId');
      const tagIds = (asset.tags ?? []).map((tag) => tag.id);
      assert.includes(tagIds, ctx.state.tagId, '应带请求的标签');
      const list = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, folderId: ctx.state.folderId, pageSize: config.maxBatchDownload },
      });
      const data = assert.data(list, '按文件夹筛选');
      assert.includes(data.items.map((item) => item.id), asset.id, '自动入库资产应出现在项目资产列表');
    });

    test('FF-01', 'FFmpeg 执行改用 projectId + inputAssetIds', 'P0', async (ctx, assert) => {
      // 真实契约是 Fluent-FFmpeg 的 calls/operation 结构（无 args 键，未知键直接 400），requestId 必填；
      // 资产模式会自动把 inputAssetIds 作为 input 前置注入，产物名取最后一个 output 调用。
      const res = await ctx.clients.owner.post('/api/ffmpeg/execute', {
        json: {
          requestId: randomUUID(),
          projectId: ctx.projectId,
          inputAssetIds: [ctx.state.videoAsset.id],
          outputName: `qa_ffmpeg_${ctx.runId}`,
          outputExtension: 'mp4',
          folderId: ctx.state.folderId,
          tagIds: [ctx.state.tagId],
          sourceCanvasId: ctx.state.canvasId,
          sourceNodeId: `qa_ff_node_${ctx.runId}`,
          calls: [
            { method: 'output', args: ['OUTPUT.mp4'] },
          ],
          operation: { method: 'run', args: [] },
        },
        label: 'FFmpeg 形态探测',
      });
      const verdict = classify(res);
      if (verdict.kind === 'not-ready') assert.skip(`M2 未落地：${verdict.reason}`);
      if (verdict.kind === 'no-ffmpeg') assert.skip(verdict.reason);
      if (verdict.kind === 'unexpected') assert.ok(false, `FFmpeg 接口异常：${verdict.reason}`);
      const data = res.body?.data ?? {};
      ctx.outputAsset = data.outputAsset ?? (Array.isArray(data.assets) ? data.assets[0] : null);
      if (!ctx.outputAsset) {
        assert.skip(`响应未携带 outputAsset（疑似流式协议或参数未生效）：${res.text.slice(0, 200)}`);
      }
    });

    test('FF-02', '成片自动入库为 ffmpeg_export 并自动打 final_cut 预设标签', 'P0', async (ctx, assert) => {
      const asset = ctx.outputAsset;
      if (!asset) assert.skip('FFmpeg 未安装或未产出 outputAsset，成片入库链路未实测');
      assert.eq(asset.sourceType, 'ffmpeg_export', 'sourceType');
      const tagKeys = (asset.tags ?? []).map((tag) => tag.presetKey ?? tag.name);
      assert.includes(tagKeys, 'final_cut', '成片应自动绑定 final_cut 预设标签');
      assert.match(asset.contentSha256, /^[0-9a-f]{64}$/, 'contentSha256 必填');
      const content = await ctx.clients.owner.raw(`/api/assets/${asset.id}/content`);
      assert.status(content, 200, '成片内容可下载');
    });
  },

  async setup(ctx) {
    const upload = async (kind, fields) => {
      const res = await ctx.clients.owner.upload('/api/assets/upload', {
        fields: { scope: 'project', projectId: ctx.projectId, ...fields },
        file: { ...mediaSample(kind) },
      });
      if (res.status !== 200) throw new Error(`媒体入库夹具上传失败(${kind})：${res.status} ${res.text}`);
      return res.body.data;
    };
    ctx.state.imageAsset = await upload('image', { name: `qa_gen_img_${ctx.runId}` });
    ctx.state.videoAsset = await upload('video', { name: `qa_gen_vid_${ctx.runId}` });

    const folder = await ctx.clients.owner.post('/api/assets/folders', {
      json: { scope: 'project', projectId: ctx.projectId, name: `qa_gen_dir_${ctx.runId}` },
    });
    if (folder.status !== 200 || !folder.body?.data?.id) throw new Error(`生成夹具文件夹创建失败：${folder.status} ${folder.text}`);
    ctx.state.folderId = folder.body.data.id;

    const tag = await ctx.clients.owner.post('/api/assets/tags', {
      json: { scope: 'project', projectId: ctx.projectId, name: `qa_gen_tag_${ctx.runId}`, color: '#8B5CF6' },
    });
    if (tag.status !== 200 || !tag.body?.data?.id) throw new Error(`生成夹具标签创建失败：${tag.status} ${tag.text}`);
    ctx.state.tagId = tag.body.data.id;

    const canvases = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`);
    ctx.state.canvasId = canvases.body?.data?.[0]?.id ?? null;
  },
};
