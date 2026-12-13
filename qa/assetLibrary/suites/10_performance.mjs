import { config } from '../lib/env.mjs';
import { pngBuffer } from '../lib/fixtures.mjs';

/**
 * PERF-*：M2 性能门槛（默认关闭，避免每次回归都造 1000 条数据）。
 *   ASSET_QA_PERF=1 ASSET_QA_PERF_COUNT=1000 node qa/assetLibrary/run.mjs --suite=perf
 * 阈值：列表首屏 < 1500ms、多维筛选 < 500ms、跨画布 checkRefs < 500ms（可由环境变量覆盖）。
 */
const enabled = process.env.ASSET_QA_PERF === '1';

function nowMs() {
  return Number(process.hrtime.bigint() / 1000000n);
}

function median(values) {
  const sorted = [...values].sort((a, b) => a - b);
  return sorted[Math.floor(sorted.length / 2)];
}

async function uploadMany(ctx, client, count, fields) {
  const ids = [];
  const buffer = pngBuffer();
  let cursor = 0;
  const worker = async () => {
    while (cursor < count) {
      const index = cursor;
      cursor += 1;
      const res = await client.upload('/api/assets/upload', {
        fields: { ...fields, name: `qa_perf_${ctx.runId}_${index}` },
        file: { buffer, filename: `qa_perf_${index}.png`, type: 'image/png' },
      });
      if (res.status !== 200) throw new Error(`造数上传失败(${index})：${res.status} ${res.text?.slice(0, 120)}`);
      ids.push(res.body.data.id);
    }
  };
  await Promise.all(Array.from({ length: Math.max(1, config.perf.concurrency) }, worker));
  return ids;
}

export default {
  id: 'perf',
  title: '性能门槛（1000 条资产）',

  define(test) {
    test('PERF-01', `列表首屏（pageSize=40）< ${config.perf.listMs}ms`, 'P0', async (ctx, assert) => {
      if (!enabled) assert.skip('未开启压测：设置 ASSET_QA_PERF=1 后重跑');
      const samples = [];
      for (let round = 0; round < 3; round += 1) {
        const started = nowMs();
        const res = await ctx.clients.owner.get('/api/assets', {
          query: { scope: 'project', projectId: ctx.projectId, pageSize: 40, sort: 'newest' },
        });
        samples.push(nowMs() - started);
        assert.status(res, 200, '列表首屏');
      }
      const cost = median(samples);
      ctx.state.measured = { ...(ctx.state.measured ?? {}), listMs: cost };
      assert.lte(cost, config.perf.listMs, `列表首屏耗时（3 次中位数 ${cost}ms，样本 ${samples.join('/')}）`);
    });

    test('PERF-02', `多维筛选（类型+文件夹+标签+关键词）< ${config.perf.filterMs}ms`, 'P0', async (ctx, assert) => {
      if (!enabled) assert.skip('未开启压测：设置 ASSET_QA_PERF=1 后重跑');
      const started = nowMs();
      const res = await ctx.clients.owner.get('/api/assets', {
        query: {
          scope: 'project',
          projectId: ctx.projectId,
          mediaType: 'image',
          folderId: ctx.state.folderId,
          tagIds: ctx.state.tagId,
          query: `qa_perf_${ctx.runId}`,
          pageSize: 40,
        },
      });
      const cost = nowMs() - started;
      assert.status(res, 200, '多维筛选');
      ctx.state.measured = { ...(ctx.state.measured ?? {}), filterMs: cost };
      assert.lte(cost, config.perf.filterMs, `多维筛选耗时 ${cost}ms`);
    });

    test('PERF-03', `跨画布 checkRefs（100 项）< ${config.perf.checkRefsMs}ms`, 'P0', async (ctx, assert) => {
      if (!enabled) assert.skip('未开启压测：设置 ASSET_QA_PERF=1 后重跑');
      const started = nowMs();
      const res = await ctx.clients.owner.post('/api/assets/checkRefs', {
        json: { projectId: ctx.projectId, assetIds: ctx.state.refAssetIds },
      });
      const cost = nowMs() - started;
      assert.status(res, 200, 'checkRefs');
      const refs = assert.data(res, 'checkRefs').refs;
      assert.eq(refs.length, ctx.state.refAssetIds.length, '应逐项返回引用结果');
      ctx.state.measured = { ...(ctx.state.measured ?? {}), checkRefsMs: cost };
      assert.lte(cost, config.perf.checkRefsMs, `checkRefs 耗时 ${cost}ms`);
    });

    test('PERF-04', '分页一致性与深分页耗时', 'P1', async (ctx, assert) => {
      if (!enabled) assert.skip('未开启压测：设置 ASSET_QA_PERF=1 后重跑');
      const first = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, pageSize: 100, page: 1 },
      });
      const data = assert.data(first, '第一页');
      assert.eq(data.items.length, 100, 'pageSize=100 应返回 100 条');
      assert.gte(data.total, config.perf.count, `项目资产总数应 >= 造数规模 ${config.perf.count}`);
      const started = nowMs();
      const deep = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, pageSize: 100, page: Math.max(2, Math.ceil(config.perf.count / 100 / 2)) },
      });
      const cost = nowMs() - started;
      assert.status(deep, 200, '深分页');
      assert.lte(cost, config.perf.listMs, `深分页耗时 ${cost}ms`);
    });

    test('PERF-05', '压测规模与阈值记录（报告用）', 'P2', async (ctx, assert) => {
      if (!enabled) assert.skip('未开启压测：设置 ASSET_QA_PERF=1 后重跑');
      assert.eq(ctx.state.createdCount, config.perf.count, `应造出 ${config.perf.count} 条资产`);
      ctx.state.measured = { ...(ctx.state.measured ?? {}), count: ctx.state.createdCount };
      assert.gte(ctx.state.createdCount, 1, `规模 ${ctx.state.createdCount}，实测 ${JSON.stringify(ctx.state.measured)}`);
    });
  },

  async setup(ctx) {
    if (!enabled) {
      ctx.state.refAssetIds = [];
      ctx.state.createdCount = 0;
      return;
    }
    const folder = await ctx.clients.owner.post('/api/assets/folders', {
      json: { scope: 'project', projectId: ctx.projectId, name: `qa_perf_dir_${ctx.runId}` },
    });
    if (folder.status !== 200) throw new Error(`压测文件夹创建失败：${folder.status}`);
    ctx.state.folderId = folder.body.data.id;

    const tag = await ctx.clients.owner.post('/api/assets/tags', {
      json: { scope: 'project', projectId: ctx.projectId, name: `qa_perf_tag_${ctx.runId}` },
    });
    if (tag.status !== 200) throw new Error(`压测标签创建失败：${tag.status}`);
    ctx.state.tagId = tag.body.data.id;

    const ids = await uploadMany(ctx, ctx.clients.owner, config.perf.count, {
      scope: 'project',
      projectId: ctx.projectId,
      folderId: ctx.state.folderId,
      tagIds: ctx.state.tagId,
    });
    ctx.state.createdCount = ids.length;

    // 建 2 张画布、每张挂 50 个引用节点，用于跨画布 checkRefs。
    const refIds = ids.slice(0, 100);
    const canvases = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`);
    ctx.state.canvasId = canvases.body?.data?.[0]?.id;

    const canvasIds = [];
    for (let index = 0; index < 2; index += 1) {
      const created = await ctx.clients.owner.post(`/api/projects/${ctx.projectId}/canvases`, {
        json: { name: `qa_perf_canvas_${ctx.runId}_${index}`, initialContent: { nodes: [], edges: [] } },
      });
      if (created.status !== 200) throw new Error(`压测画布创建失败：${created.status}`);
      canvasIds.push(created.body.data.id);
    }

    for (let index = 0; index < canvasIds.length; index += 1) {
      const slice = refIds.slice(index * 50, index * 50 + 50);
      const detail = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${canvasIds[index]}`);
      const revision = detail.body?.data?.revision;
      const content = {
        nodes: slice.map((assetId, nodeIndex) => ({
          id: `qa-node-${index}-${nodeIndex}`,
          type: 'imageNode',
          position: { x: nodeIndex * 220, y: 0 },
          data: { assetId },
        })),
        edges: [],
      };
      const saved = await ctx.clients.owner.put(`/api/projects/${ctx.projectId}/canvases/${canvasIds[index]}`, {
        json: { content, expectedRevision: revision },
      });
      if (saved.status !== 200) throw new Error(`压测画布保存失败：${saved.status} ${saved.text?.slice(0, 160)}`);
    }
    ctx.state.refAssetIds = refIds;
  },
};
