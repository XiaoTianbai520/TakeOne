import { createHash, randomUUID } from 'node:crypto';
import { config } from '../lib/env.mjs';
import { mediaSample } from '../lib/fixtures.mjs';
import { readZip, isZip } from '../lib/zip.mjs';

/**
 * BDL-*：`POST /api/assets/batchDownload`（Spec v1.1.0 §4.2）。
 * 关键红线：单次最多 100 项、逐项校验可读权限、返回真正可解的 ZIP。
 */
export default {
  id: 'batchDownload',
  title: '批量打包下载',

  define(test) {
    test('BDL-01', '多文件打包返回合法 ZIP 且内容 SHA-256 与原资产一致', 'P0', async (ctx, assert) => {
      const ids = [ctx.state.image.id, ctx.state.video.id];
      const res = await ctx.clients.owner.post('/api/assets/batchDownload', {
        json: { assetIds: ids },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
        label: '批量下载 2 个资产',
      });
      assert.status(res, 200, '批量下载');
      assert.match(res.headers['content-type'], /zip/i, '响应应为 ZIP 类型');
      assert.ok(isZip(res.buffer), `响应不是合法 ZIP（前 4 字节 ${res.buffer.subarray(0, 4).toString('hex')}）`);

      const entries = readZip(res.buffer);
      assert.eq(entries.length, 2, 'ZIP 条目数应等于请求资产数');
      for (const asset of [ctx.state.image, ctx.state.video]) {
        const ext = asset.extension;
        const hit = entries.find((entry) => entry.name.toLowerCase().endsWith(`.${ext.toLowerCase()}`));
        assert.ok(hit, `ZIP 内应含 .${ext} 条目，实际 ${entries.map((e) => e.name).join(', ')}`);
        assert.eq(hit.sha256, asset.contentSha256, `条目 ${hit.name} 内容 SHA-256 应与 AssetItemVO.contentSha256 一致`);
        assert.eq(hit.size, asset.byteSize, `条目 ${hit.name} 字节数应与资产一致`);
      }
    });

    test('BDL-02', '同名资产在 ZIP 内自动去重命名且保留扩展名', 'P1', async (ctx, assert) => {
      const sample = mediaSample('image');
      const names = [`qa_same_${ctx.runId}`, `qa_same_${ctx.runId}`];
      const created = [];
      for (const name of names) {
        const res = await ctx.clients.owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name },
          file: { ...sample },
        });
        created.push(assert.data(res, '上传同名资产'));
      }
      const res = await ctx.clients.owner.post('/api/assets/batchDownload', {
        json: { assetIds: created.map((item) => item.id) },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
      });
      assert.status(res, 200, '批量下载同名资产');
      const entries = readZip(res.buffer);
      assert.eq(entries.length, 2, '两个同名条目都应入包');
      assert.eq(new Set(entries.map((entry) => entry.name)).size, 2, `ZIP 内条目名必须互不相同，实际 ${entries.map((e) => e.name).join(', ')}`);
      for (const entry of entries) assert.match(entry.name, /\.png$/i, '条目应保留 .png 扩展名');
    });

    test('BDL-03', '单次超过 100 项返回 400，且 100 项仍放行', 'P0', async (ctx, assert) => {
      // validateIdList 先去重再计上限，因此超限探针必须用互不相同且彼此无关的 id：
      // 这样上限校验先于逐项解析触发，既能测边界又不需要真的铺 101 个资产。
      const tooMany = Array.from({ length: config.maxBatchDownload + 1 }, () => randomUUID());
      const res = await ctx.clients.owner.post('/api/assets/batchDownload', { json: { assetIds: tooMany } });
      assert.status(res, 400, `批量下载 ${tooMany.length} 个不同资产应被拒绝`);
      assert.match(`${res.body?.message ?? res.text}`, /100/, '400 应说明单次上限为 100');

      const boundary = Array.from({ length: config.maxBatchDownload }, () => randomUUID());
      const atLimit = await ctx.clients.owner.post('/api/assets/batchDownload', { json: { assetIds: boundary } });
      assert.ok(atLimit.status !== 400, `恰好 100 项不应触发条数上限（应进入逐项鉴权），实际 ${atLimit.status}`);
      assert.status(atLimit, 404, '100 个不存在的 id 应在逐项鉴权处返回 404');
    });

    test('BDL-04', '空 assetIds 与缺失参数返回 400', 'P1', async (ctx, assert) => {
      const empty = await ctx.clients.owner.post('/api/assets/batchDownload', { json: { assetIds: [] } });
      assert.status(empty, 400, '空 assetIds');
      const missing = await ctx.clients.owner.post('/api/assets/batchDownload', { json: {} });
      assert.status(missing, 400, '缺少 assetIds');
    });

    test('BDL-05', '跨用户批量下载他人资产返回 403 且不泄露内容', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.stranger.post('/api/assets/batchDownload', {
        json: { assetIds: [ctx.state.image.id] },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
      });
      assert.status(res, 403, '非本人批量下载');
      assert.ok(!isZip(res.buffer), '403 响应不应是 ZIP 流');
    });

    test('BDL-06', '不存在的 assetId 返回 4xx 且整包不落地', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.post('/api/assets/batchDownload', {
        json: { assetIds: [ctx.state.image.id, '00000000-0000-0000-0000-00000000dead'] },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
      });
      assert.ok(res.status === 404 || res.status === 400, `未知资产应 404/400，实际 ${res.status} ${res.text?.slice(0, 120)}`);
      assert.ok(!isZip(res.buffer), '含未知资产的请求不应返回 ZIP');
    });

    test('BDL-07', '回收站资产在批量下载中的语义（A25 待裁定，按现状可下载）', 'P1', async (ctx, assert) => {
      // Spec §4.2 只要求「逐项校验可读权限」，未单独排除回收站；M1 已确认已删除资产详情/内容对本人可读，
      // 故当前实现返回 200 属于一致行为。此处锁定现状并标注歧义，若裁定改为排除则本用例转红。
      const res = await ctx.clients.owner.post('/api/assets/batchDownload', {
        json: { assetIds: [ctx.state.trashAsset.id] },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
      });
      assert.status(res, 200, '回收站资产批量下载（A25：若裁定排除则改为 400/403/404）');
      const entries = readZip(res.buffer);
      assert.eq(entries.length, 1, 'ZIP 应恰好含 1 个条目');
      assert.match(entries[0].name, /\.mp3$/i, '条目应保留原扩展名');
    });

    test('BDL-08', '项目资产跨成员可下载，非成员 403', 'P0', async (ctx, assert) => {
      const ok = await ctx.clients.editor.post('/api/assets/batchDownload', {
        json: { assetIds: [ctx.state.projectAsset.id] },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
      });
      assert.status(ok, 200, '项目成员下载项目资产');
      assert.ok(isZip(ok.buffer), '项目成员应拿到 ZIP');
      const denied = await ctx.clients.stranger.post('/api/assets/batchDownload', {
        json: { assetIds: [ctx.state.projectAsset.id] },
        headers: { accept: 'application/zip, application/octet-stream, */*' },
      });
      assert.status(denied, 403, '非成员下载项目资产');
    });
  },

  async setup(ctx) {
    const upload = async (kind, fields) => {
      const sample = mediaSample(kind);
      const res = await ctx.clients.owner.upload('/api/assets/upload', { fields: { scope: 'personal', ...fields }, file: { ...sample } });
      if (res.status !== 200) throw new Error(`批量下载夹具上传失败(${kind})：${res.status} ${res.text}`);
      const item = res.body.data;
      item.contentSha256 = item.contentSha256 ?? createHash('sha256').update(sample.buffer).digest('hex');
      return item;
    };

    ctx.state.image = await upload('image', { name: `qa_zip_img_${ctx.runId}` });
    ctx.state.video = await upload('video', { name: `qa_zip_vid_${ctx.runId}` });

    const trashFixture = await upload('audio', { name: `qa_zip_trash_${ctx.runId}` });
    const removed = await ctx.clients.owner.delete(`/api/assets/${trashFixture.id}`);
    if (removed.status !== 200) throw new Error(`回收站夹具软删除失败：${removed.status}`);
    ctx.state.trashAsset = trashFixture;

    const projectUpload = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'project', projectId: ctx.projectId, name: `qa_zip_proj_${ctx.runId}` },
      file: { ...mediaSample('image') },
    });
    if (projectUpload.status !== 200) throw new Error(`项目资产夹具上传失败：${projectUpload.status}`);
    ctx.state.projectAsset = projectUpload.body.data;
  },
};
