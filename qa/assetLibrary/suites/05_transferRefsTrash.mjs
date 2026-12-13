import { mediaSample } from '../lib/fixtures.mjs';

/**
 * TRF-*：跨库 transfer 独立性与标签继承（v1.0.1：仅继承 preset 标签）
 * REF-*：checkRefs 引用检测（画布节点 → 资产）
 * TRS-*：软删除进回收站、分页信封、还原（含原目录已删回根目录）、彻底删除
 */
export default {
  id: 'transfer',
  title: '跨库迁移、引用检测与回收站',

  define(test) {
    test('TRF-01', '个人资产 transfer 到项目库：生成独立副本且仅继承 preset 标签', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const tags = assert.data(await owner.get('/api/assets/tags', { query: { scope: 'personal' } }), '列标签');
      const preset = tags.find((tag) => tag.presetKey === 'scene');
      assert.ok(preset, '缺少预设标签 scene');
      const custom = assert.data(
        await owner.post('/api/assets/tags', { json: { scope: 'personal', name: `qa_trf_tag_${ctx.runId}` } }),
        '创建自定义标签',
      );

      const source = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', tagIds: `${preset.id},${custom.id}`, name: `qa_trf_src_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传源资产',
      );
      ctx.state.transferSource = source;
      ctx.state.transferSourceBytes = mediaSample('image').buffer;

      const res = await owner.post(`/api/assets/${source.id}/transfer`, {
        json: { targetScope: 'project', targetProjectId: ctx.projectId },
      });
      const target = assert.data(res, 'transfer 到项目库');
      ctx.state.transferTarget = target;
      assert.ne(target.id, source.id, '目标资产应是一条新记录');
      assert.eq(target.scope, 'project', '目标作用域');
      assert.eq(target.projectId, ctx.projectId, '目标项目');
      assert.eq(target.sourceType, 'copied', '目标资产 sourceType 应为 copied');
      assert.eq(target.byteSize, source.byteSize, '字节数应一致');
      const targetPresetKeys = (target.tags ?? []).filter((tag) => tag.scope === 'preset').map((tag) => tag.presetKey);
      assert.eq(targetPresetKeys.join(','), 'scene', '仅继承 preset 标签');
      const targetTagIds = (target.tags ?? []).map((tag) => tag.id);
      assert.excludes(targetTagIds, custom.id, '自定义标签不应跨库复制');
    });

    test('TRF-02', '源库删除不影响目标库内容（引用独立）', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const source = ctx.state.transferSource;
      const target = ctx.state.transferTarget;
      const del = await owner.delete(`/api/assets/${source.id}`);
      assert.status(del, 200, '删除源资产');
      const purge = await owner.delete('/api/assets/trash', {
        json: { scope: 'personal', assetIds: [source.id] },
      });
      assert.status(purge, 200, '彻底删除源资产');

      const content = await owner.raw(`/api/assets/${target.id}/content`);
      assert.status(content, 200, '目标库内容应仍可读');
      assert.eq(content.buffer.length, ctx.state.transferSourceBytes.length, '目标库内容长度一致');
      assert.ok(Buffer.compare(content.buffer, ctx.state.transferSourceBytes) === 0, '目标库内容未被破坏');
      const detail = assert.data(await owner.get(`/api/assets/${target.id}`), '读取目标资产');
      assert.eq(detail.byteSize, source.byteSize, '目标库字节数不变');
    });

    test('TRF-03', 'transfer 到不存在/无权限的作用域被拒绝', 'P1', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_trf_bad_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      const badScope = await owner.post(`/api/assets/${asset.id}/transfer`, {
        json: { targetScope: 'global' },
      });
      assert.status(badScope, 400, '非法 targetScope');
      const noProject = await owner.post(`/api/assets/${asset.id}/transfer`, {
        json: { targetScope: 'project' },
      });
      assert.status(noProject, 400, '缺少 targetProjectId');
      const foreignProject = await owner.post(`/api/assets/${asset.id}/transfer`, {
        json: { targetScope: 'project', targetProjectId: 999999999 },
      });
      assert.ok([403, 404].includes(foreignProject.status), `他人/不存在项目应 403/404，实际 ${foreignProject.status}`);
    });

    test('TRF-04', '回收站中的资产不可 transfer（400）', 'P1', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_trf_trash_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      await owner.delete(`/api/assets/${asset.id}`);
      const res = await owner.post(`/api/assets/${asset.id}/transfer`, {
        json: { targetScope: 'project', targetProjectId: ctx.projectId },
      });
      assert.status(res, 400, '回收站资产 transfer');
    });

    test('REF-01', 'checkRefs 检出画布节点引用', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'project', projectId: ctx.projectId, name: `qa_ref_asset_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传项目资产',
      );
      ctx.state.refAssetId = asset.id;
      const canvas = assert.data(
        await owner.post(`/api/projects/${ctx.projectId}/canvases`, {
          json: {
            name: `qa_ref_canvas_${ctx.runId}`,
            initialContent: { nodes: [{ id: 'node-1', type: 'imageNode', assetId: asset.id }], edges: [] },
          },
        }),
        '创建引用画布',
      );
      ctx.state.refCanvasId = canvas.id;

      const res = assert.data(
        await owner.post('/api/assets/checkRefs', {
          json: { projectId: ctx.projectId, assetIds: [asset.id] },
        }),
        'checkRefs',
      );
      const entry = (res.refs ?? []).find((item) => item.assetId === asset.id);
      assert.ok(entry, 'checkRefs 应返回该资产条目');
      assert.eq(entry.refCount, 1, '引用计数');
      assert.eq(entry.canvases[0].canvasId, canvas.id, '引用画布 id');
      assert.includes(entry.canvases[0].nodeIds, 'node-1', '引用节点 id');
    });

    test('REF-02', '删除画布后引用计数归零', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const removed = await owner.delete(`/api/projects/${ctx.projectId}/canvases/${ctx.state.refCanvasId}`);
      assert.status(removed, 200, '删除引用画布');
      const res = assert.data(
        await owner.post('/api/assets/checkRefs', {
          json: { projectId: ctx.projectId, assetIds: [ctx.state.refAssetId] },
        }),
        'checkRefs（画布删除后）',
      );
      const entry = (res.refs ?? []).find((item) => item.assetId === ctx.state.refAssetId);
      assert.ok(entry, 'checkRefs 应返回该资产条目');
      assert.eq(entry.refCount, 0, '删除画布后引用计数应为 0');
    });

    test('REF-03', 'checkRefs 需项目成员身份与必填参数', 'P1', async (ctx, assert) => {
      const missing = await ctx.clients.owner.post('/api/assets/checkRefs', { json: { projectId: ctx.projectId } });
      assert.status(missing, 400, '缺少 assetIds');
      const noProject = await ctx.clients.owner.post('/api/assets/checkRefs', {
        json: { assetIds: [ctx.state.refAssetId] },
      });
      assert.status(noProject, 400, '缺少 projectId');
    });

    test('TRS-01', '软删除进入回收站：主列表消失、回收站出现且 remainingDays=30', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const name = `qa_trash_${ctx.runId}`;
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      ctx.state.trashAssetId = asset.id;

      const del = await owner.delete(`/api/assets/${asset.id}`);
      assert.status(del, 200, '软删除');

      const active = assert.data(await owner.get('/api/assets', { query: { scope: 'personal', query: name } }), '主列表');
      assert.excludes(active.items.map((item) => item.id), asset.id, '软删除后主列表不应出现');

      const trash = assert.data(await owner.get('/api/assets/trash', { query: { scope: 'personal', pageSize: 100 } }), '回收站');
      const item = trash.items.find((entry) => entry.id === asset.id);
      assert.ok(item, '回收站应包含该资产');
      assert.ok(item.deletedAt, '回收站项应带 deletedAt');
      assert.eq(item.remainingDays, 30, '刚删除的资产剩余天数应为 30');

      const again = await owner.delete(`/api/assets/${asset.id}`);
      assert.status(again, 200, '重复软删除应幂等');
      const trashAgain = assert.data(
        await owner.get('/api/assets/trash', { query: { scope: 'personal', pageSize: 100 } }),
        '回收站（幂等后）',
      );
      assert.eq(trashAgain.items.filter((entry) => entry.id === asset.id).length, 1, '幂等软删除不应产生重复项');
    });

    test('TRS-02', '回收站与主列表分页信封完全一致', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const trash = assert.data(await owner.get('/api/assets/trash', { query: { scope: 'personal', page: 1, pageSize: 2 } }), '回收站分页');
      for (const key of ['items', 'total', 'page', 'pageSize']) {
        assert.ok(Object.hasOwn(trash, key), `回收站信封缺少字段 ${key}`);
      }
      assert.eq(trash.page, 1, '回收站 page');
      assert.eq(trash.pageSize, 2, '回收站 pageSize');
      assert.lte(trash.items.length, 2, '回收站 items 长度');
      const active = assert.data(await owner.get('/api/assets', { query: { scope: 'personal', page: 1, pageSize: 2 } }), '主列表分页');
      assert.eq(Object.keys(active).sort().join(','), Object.keys(trash).sort().join(','), '两个列表信封字段应一致');
    });

    test('TRS-03', '已删除资产详情/内容仍可读取并标记删除态，编辑被拒绝', 'P1', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const assetId = ctx.state.trashAssetId;
      const detail = assert.data(await owner.get(`/api/assets/${assetId}`), '读取回收站资产');
      assert.ok(detail.deletedAt, '详情应标记 deletedAt');
      const content = await owner.raw(`/api/assets/${assetId}/content`);
      assert.status(content, 200, '回收站资产内容仍可读（前端回收站预览）');
      assert.ok(content.headers.etag, '内容响应应带 ETag（支持 304 复用）');
      assert.eq(content.headers['x-takeone-asset-deleted'], 'true', '回收站内容应带删除态响应头');

      const patch = await owner.patch(`/api/assets/${assetId}`, { json: { name: 'rename in trash' } });
      assert.status(patch, 400, '回收站内编辑');
    });

    test('TRS-04', '还原回原目录', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const folder = assert.data(
        await owner.post('/api/assets/folders', { json: { scope: 'personal', name: `qa_restore_dir_${ctx.runId}` } }),
        '创建还原目录',
      );
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: folder.id, name: `qa_restore_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      await owner.delete(`/api/assets/${asset.id}`);
      const res = assert.data(
        await owner.post('/api/assets/trash/restore', { json: { assetIds: [asset.id] } }),
        '还原资产',
      );
      assert.includes(res.restoredIds, asset.id, 'restoredIds 应包含该资产');
      const detail = assert.data(await owner.get(`/api/assets/${asset.id}`), '读取还原后资产');
      assert.eq(detail.folderId, folder.id, '应还原到原目录');
      assert.eq(detail.deletedAt, null, '还原后不应处于回收站');
    });

    test('TRS-05', '原目录已删除时还原到根目录并回传 fallbackToRootIds', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const folder = assert.data(
        await owner.post('/api/assets/folders', { json: { scope: 'personal', name: `qa_gone_dir_${ctx.runId}` } }),
        '创建将删除的目录',
      );
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: folder.id, name: `qa_gone_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      await owner.delete(`/api/assets/${asset.id}`);
      const folderRemoved = await owner.delete(`/api/assets/folders/${folder.id}`);
      assert.status(folderRemoved, 200, '删除空目录');

      const res = assert.data(
        await owner.post('/api/assets/trash/restore', { json: { assetIds: [asset.id] } }),
        '还原资产（原目录已删）',
      );
      assert.includes(res.fallbackToRootIds, asset.id, 'fallbackToRootIds 应包含该资产');
      const detail = assert.data(await owner.get(`/api/assets/${asset.id}`), '读取还原后资产');
      assert.eq(detail.folderId, null, '原目录已删时应回根目录');
    });

    test('TRS-06', '彻底删除释放记录并减少回收站总数', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const before = assert.data(await owner.get('/api/assets/trash', { query: { scope: 'personal', pageSize: 100 } }), '回收站基线');
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_purge_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      await owner.delete(`/api/assets/${asset.id}`);
      const res = assert.data(
        await owner.delete('/api/assets/trash', { json: { scope: 'personal', assetIds: [asset.id] } }),
        '彻底删除',
      );
      assert.eq(res.deletedCount, 1, 'deletedCount');
      const gone = await owner.get(`/api/assets/${asset.id}`);
      assert.status(gone, 404, '彻底删除后详情 404');
      const after = assert.data(await owner.get('/api/assets/trash', { query: { scope: 'personal', pageSize: 100 } }), '回收站对比');
      assert.eq(after.total, before.total, '彻底删除后回收站 total 应回落');
    });

    test('TRS-07', 'emptyAll 清空个人回收站；缺参返回 400', 'P1', async (ctx, assert) => {
      const { other } = ctx.clients;
      const asset = assert.data(
        await other.upload('/api/assets/upload', {
          fields: { scope: 'personal', name: `qa_emptyall_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传待清空资产',
      );
      await other.delete(`/api/assets/${asset.id}`);
      const missing = await other.delete('/api/assets/trash', { json: { scope: 'personal' } });
      assert.status(missing, 400, '既无 assetIds 也无 emptyAll');
      const res = assert.data(
        await other.delete('/api/assets/trash', { json: { scope: 'personal', emptyAll: true } }),
        '清空回收站',
      );
      assert.gte(res.deletedCount, 1, '清空条数');
    });
  },
};
