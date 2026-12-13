import { mediaSample } from '../lib/fixtures.mjs';

/**
 * FLD-*：虚拟文件夹 5 层深度边界、dissolve / trash 两种非空目录删除模式、树形结构一致性。
 */
function flatten(nodes, depth = 0, out = []) {
  for (const node of nodes ?? []) {
    out.push({ ...node, computedDepth: depth + 1 });
    flatten(node.children, depth + 1, out);
  }
  return out;
}

async function createFolder(client, { scope, projectId, name, parentId }) {
  const res = await client.post('/api/assets/folders', { json: { scope, projectId, name, parentId } });
  return res;
}

async function listFlat(client, scope, projectId) {
  const res = await client.get('/api/assets/folders', { query: { scope, projectId } });
  if (res.status !== 200) throw new Error(`列文件夹失败：${res.status} ${res.text?.slice(0, 200)}`);
  return flatten(res.body.data ?? []);
}

export default {
  id: 'folders',
  title: '虚拟文件夹',

  define(test) {
    test('FLD-01', '5 层嵌套逐层创建成功且 depth 递增', 'P0', async (ctx, assert) => {
      let parentId;
      ctx.state.chain = [];
      for (let level = 1; level <= 5; level += 1) {
        const res = await createFolder(ctx.clients.owner, {
          scope: 'personal',
          name: `qa_d${level}_${ctx.runId}`,
          parentId,
        });
        const folder = assert.data(res, `创建第 ${level} 层文件夹`);
        assert.eq(folder.depth, level, `第 ${level} 层 depth`);
        ctx.state.chain.push(folder.id);
        parentId = folder.id;
      }
      const nodes = await listFlat(ctx.clients.owner, 'personal');
      for (const [index, id] of ctx.state.chain.entries()) {
        const node = nodes.find((item) => item.id === id);
        assert.ok(node, `树形结构缺少第 ${index + 1} 层文件夹`);
        assert.eq(node.depth, index + 1, `树形第 ${index + 1} 层 depth`);
      }
    });

    test('FLD-02', '第 6 层返回 400 FOLDER_DEPTH_EXCEEDED', 'P0', async (ctx, assert) => {
      const res = await createFolder(ctx.clients.owner, {
        scope: 'personal',
        name: `qa_d6_${ctx.runId}`,
        parentId: ctx.state.chain[4],
      });
      assert.status(res, 400, '创建第 6 层');
      assert.code(res, 'FOLDER_DEPTH_EXCEEDED', '创建第 6 层');
    });

    test('FLD-03', '同级重名返回 409 EEXIST，非法名称返回 400', 'P1', async (ctx, assert) => {
      const dup = await createFolder(ctx.clients.owner, {
        scope: 'personal',
        name: `qa_d1_${ctx.runId}`,
      });
      assert.status(dup, 409, '同级重名');
      assert.code(dup, 'EEXIST', '同级重名');
      const illegal = await createFolder(ctx.clients.owner, {
        scope: 'personal',
        name: `qa/${ctx.runId}`,
      });
      assert.status(illegal, 400, '名称含路径分隔符');
    });

    test('FLD-04', '移动文件夹到自身后代被拒绝（400）', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.patch(`/api/assets/folders/${ctx.state.chain[1]}`, {
        json: { parentId: ctx.state.chain[3] },
      });
      assert.status(res, 400, '移动到自身后代');
    });

    test('FLD-05', '非空目录未指定 mode 返回 400 FOLDER_NOT_EMPTY', 'P0', async (ctx, assert) => {
      const root = assert.data(
        await createFolder(ctx.clients.owner, { scope: 'personal', name: `qa_ne_${ctx.runId}` }),
        '创建非空目录根',
      );
      const child = assert.data(
        await createFolder(ctx.clients.owner, { scope: 'personal', name: `qa_ne_child_${ctx.runId}`, parentId: root.id }),
        '创建子目录',
      );
      const asset = assert.data(
        await ctx.clients.owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: child.id, name: `qa_ne_asset_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传到子目录',
      );
      ctx.state.neRootId = root.id;
      ctx.state.neChildId = child.id;
      ctx.state.neAssetId = asset.id;

      const res = await ctx.clients.owner.delete(`/api/assets/folders/${root.id}`);
      assert.status(res, 400, '非空目录无 mode');
      assert.code(res, 'FOLDER_NOT_EMPTY', '非空目录无 mode');
      const still = await listFlat(ctx.clients.owner, 'personal');
      assert.ok(still.some((item) => item.id === root.id), '删除被拒后目录应保留');
    });

    test('FLD-06', 'mode=dissolve：后代活跃资产统一上移到 parentId 并级联删除子目录', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const parent = assert.data(
        await createFolder(owner, { scope: 'personal', name: `qa_dv_parent_${ctx.runId}` }),
        '创建父目录',
      );
      const mid = assert.data(
        await createFolder(owner, { scope: 'personal', name: `qa_dv_mid_${ctx.runId}`, parentId: parent.id }),
        '创建中目录',
      );
      const leaf = assert.data(
        await createFolder(owner, { scope: 'personal', name: `qa_dv_leaf_${ctx.runId}`, parentId: mid.id }),
        '创建叶目录',
      );
      const inMid = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: mid.id, name: `qa_dv_a_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传到中目录',
      );
      const inLeaf = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: leaf.id, name: `qa_dv_b_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传到叶目录',
      );

      const res = await owner.delete(`/api/assets/folders/${mid.id}`, { query: { mode: 'dissolve' } });
      assert.status(res, 200, 'dissolve 非空目录');

      const nodes = await listFlat(owner, 'personal');
      assert.ok(!nodes.some((item) => item.id === mid.id), '被删除目录应消失');
      assert.ok(!nodes.some((item) => item.id === leaf.id), '后代目录应级联删除');
      assert.ok(nodes.some((item) => item.id === parent.id), '父目录应保留');

      for (const asset of [inMid, inLeaf]) {
        const detail = assert.data(await owner.get(`/api/assets/${asset.id}`), `读取 ${asset.name}`);
        assert.eq(detail.folderId, parent.id, `${asset.name} 应上移到 parentId`);
        assert.eq(detail.deletedAt, null, `${asset.name} 不应进回收站`);
      }

      // 树形列表不会挂出孤儿节点，因此必须直接按 id 探测后代目录是否真的被删除。
      const orphan = await owner.delete(`/api/assets/folders/${leaf.id}`, { query: { mode: 'dissolve' } });
      assert.status(orphan, 404, '后代目录应已随 dissolve 级联删除（否则留下孤儿记录）');
    });

    test('FLD-07', 'mode=trash：目录内活跃资产全部进回收站且目录级联删除', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const outer = assert.data(
        await createFolder(owner, { scope: 'personal', name: `qa_tr_outer_${ctx.runId}` }),
        '创建目录',
      );
      const inner = assert.data(
        await createFolder(owner, { scope: 'personal', name: `qa_tr_inner_${ctx.runId}`, parentId: outer.id }),
        '创建子目录',
      );
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: inner.id, name: `qa_tr_asset_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );

      const res = await owner.delete(`/api/assets/folders/${outer.id}`, { query: { mode: 'trash' } });
      assert.status(res, 200, 'trash 模式删除目录');

      const nodes = await listFlat(owner, 'personal');
      assert.ok(!nodes.some((item) => item.id === outer.id || item.id === inner.id), '目录及后代应删除');

      const trash = assert.data(await owner.get('/api/assets/trash', { query: { scope: 'personal', pageSize: 100 } }), '读回收站');
      const item = trash.items.find((entry) => entry.id === asset.id);
      assert.ok(item, '目录内资产应进入回收站');
      assert.ok(item.deletedAt, '回收站项应带 deletedAt');

      const orphan = await owner.delete(`/api/assets/folders/${inner.id}`, { query: { mode: 'dissolve' } });
      assert.status(orphan, 404, '子目录应已随 trash 级联删除（否则留下孤儿记录）');
    });

    test('FLD-08', '空目录直接删除成功；不存在目录 404', 'P1', async (ctx, assert) => {
      const empty = assert.data(
        await createFolder(ctx.clients.owner, { scope: 'personal', name: `qa_empty_dir_${ctx.runId}` }),
        '创建空目录',
      );
      const removed = await ctx.clients.owner.delete(`/api/assets/folders/${empty.id}`);
      assert.status(removed, 200, '删除空目录');
      const again = await ctx.clients.owner.delete(`/api/assets/folders/${empty.id}`, { query: { mode: 'dissolve' } });
      assert.status(again, 404, '重复删除目录');
    });

    test('FLD-09', '非法 mode 返回 400', 'P2', async (ctx, assert) => {
      const res = await ctx.clients.owner.delete(`/api/assets/folders/${ctx.state.neRootId}`, {
        query: { mode: 'explode' },
      });
      assert.status(res, 400, '非法 mode');
    });

    test('FLD-10', '文件夹 assetCount 随资产增删同步', 'P1', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const folder = assert.data(
        await createFolder(owner, { scope: 'personal', name: `qa_count_${ctx.runId}` }),
        '创建计数目录',
      );
      const before = (await listFlat(owner, 'personal')).find((item) => item.id === folder.id);
      assert.eq(before.assetCount, 0, '空目录 assetCount');
      const asset = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: folder.id, name: `qa_count_asset_${ctx.runId}` },
          file: { ...mediaSample('image') },
        }),
        '上传资产',
      );
      const after = (await listFlat(owner, 'personal')).find((item) => item.id === folder.id);
      assert.eq(after.assetCount, 1, '上传后 assetCount');
      await owner.delete(`/api/assets/${asset.id}`);
      const trashed = (await listFlat(owner, 'personal')).find((item) => item.id === folder.id);
      assert.eq(trashed.assetCount, 0, '软删除后 assetCount 回落');
    });
  },
};
