import { mediaSample } from '../lib/fixtures.mjs';

/**
 * TAG-*：预设 5 标签禁改删、自定义标签 CRUD、多维组合筛选（类型 + 文件夹 + 多标签 + 关键词）。
 */
const PRESET_KEYS = ['character', 'scene', 'prop', 'storyboard', 'final_cut'];

async function listTags(client, scope = 'personal', projectId) {
  const res = await client.get('/api/assets/tags', { query: { scope, projectId } });
  if (res.status !== 200) throw new Error(`列标签失败：${res.status} ${res.text?.slice(0, 200)}`);
  return res.body.data ?? [];
}

async function search(client, params) {
  const res = await client.get('/api/assets', { query: { scope: 'personal', ...params } });
  if (res.status !== 200) throw new Error(`检索失败：${res.status} ${res.text?.slice(0, 200)}`);
  return res.body.data;
}

export default {
  id: 'tags',
  title: '标签与多维筛选',

  async setup(ctx) {
    const tags = await listTags(ctx.clients.owner);
    ctx.state.presets = tags.filter((tag) => tag.scope === 'preset');
  },

  define(test) {
    test('TAG-01', '预设 5 标签齐备且 presetKey 固定', 'P0', async (ctx, assert) => {
      const presets = ctx.state.presets;
      assert.eq(presets.length, 5, `预设标签数量，实际 ${JSON.stringify(presets)}`);
      const keys = presets.map((tag) => tag.presetKey).sort();
      assert.eq(keys.join(','), [...PRESET_KEYS].sort().join(','), '预设 presetKey 集合');
      ctx.state.presetIds = Object.fromEntries(presets.map((tag) => [tag.presetKey, tag.id]));
    });

    test('TAG-02', '修改 / 删除预设标签返回 403 PRESET_TAG_READONLY', 'P0', async (ctx, assert) => {
      const presetId = ctx.state.presetIds.character;
      const patch = await ctx.clients.owner.patch(`/api/assets/tags/${presetId}`, { json: { name: 'hijack' } });
      assert.status(patch, 403, '修改预设标签');
      assert.code(patch, 'PRESET_TAG_READONLY', '修改预设标签');
      const del = await ctx.clients.owner.delete(`/api/assets/tags/${presetId}`);
      assert.status(del, 403, '删除预设标签');
      assert.code(del, 'PRESET_TAG_READONLY', '删除预设标签');
      const after = await listTags(ctx.clients.owner);
      assert.ok(after.some((tag) => tag.id === presetId && tag.presetKey === 'character'), '预设标签应保持原样');
    });

    test('TAG-03', '与预设重名创建自定义标签返回 409 EEXIST', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.post('/api/assets/tags', {
        json: { scope: 'personal', name: '角色' },
      });
      assert.status(res, 409, '与预设重名');
      assert.code(res, 'EEXIST', '与预设重名');
    });

    test('TAG-04', '自定义标签创建 / 改名改色 / 删除', 'P1', async (ctx, assert) => {
      const created = assert.data(
        await ctx.clients.owner.post('/api/assets/tags', {
          json: { scope: 'personal', name: `qa_tag_${ctx.runId}`, color: '#123456' },
        }),
        '创建自定义标签',
      );
      ctx.state.customTagId = created.id;
      const updated = assert.data(
        await ctx.clients.owner.patch(`/api/assets/tags/${created.id}`, {
          json: { name: `qa_tag_new_${ctx.runId}`, color: '#abcdef' },
        }),
        '修改自定义标签',
      );
      assert.eq(updated.name, `qa_tag_new_${ctx.runId}`, '标签名称');
      assert.eq(updated.color, '#abcdef', '标签颜色');
      const removed = await ctx.clients.owner.delete(`/api/assets/tags/${created.id}`);
      assert.status(removed, 200, '删除自定义标签');
      const list = await listTags(ctx.clients.owner);
      assert.ok(!list.some((tag) => tag.id === created.id), '删除后不应再出现');
    });

    test('TAG-05', '非法 scope / 项目作用域缺 projectId 返回 400', 'P1', async (ctx, assert) => {
      const badScope = await ctx.clients.owner.get('/api/assets/tags', { query: { scope: 'global' } });
      assert.status(badScope, 400, '非法 scope');
      const noProject = await ctx.clients.owner.get('/api/assets/tags', { query: { scope: 'project' } });
      assert.status(noProject, 400, '项目作用域缺 projectId');
    });

    test('TAG-06', '多维组合筛选：类型 + 文件夹 + 多标签 + 关键词', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const prefix = `qa_filter_${ctx.runId}`;
      const folder = assert.data(
        await owner.post('/api/assets/folders', { json: { scope: 'personal', name: `${prefix}_dir` } }),
        '创建筛选目录',
      );
      const tagA = assert.data(
        await owner.post('/api/assets/tags', { json: { scope: 'personal', name: `${prefix}_A`, color: '#111111' } }),
        '创建标签 A',
      );
      const tagB = assert.data(
        await owner.post('/api/assets/tags', { json: { scope: 'personal', name: `${prefix}_B`, color: '#222222' } }),
        '创建标签 B',
      );
      ctx.state.filterTags = { A: tagA.id, B: tagB.id };
      ctx.state.filterFolder = folder.id;

      const image = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: {
            scope: 'personal',
            folderId: folder.id,
            tagIds: `${ctx.state.presetIds.character},${tagA.id}`,
            name: `${prefix}_a`,
          },
          file: { ...mediaSample('image') },
        }),
        '上传 image 样本',
      );
      const imageNoFolder = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', tagIds: tagA.id, name: `${prefix}_b` },
          file: { ...mediaSample('image') },
        }),
        '上传 image 样本（根目录）',
      );
      const video = assert.data(
        await owner.upload('/api/assets/upload', {
          fields: { scope: 'personal', folderId: folder.id, tagIds: tagB.id, name: `${prefix}_c` },
          file: { ...mediaSample('video') },
        }),
        '上传 video 样本',
      );

      const idsOf = (page) => (page.items ?? []).map((item) => item.id).sort();
      const base = { query: prefix };

      const all = await search(owner, base);
      assert.eq(all.total, 3, `关键词作用域命中数，实际 ${JSON.stringify(idsOf(all))}`);

      const images = await search(owner, { ...base, mediaType: 'image' });
      assert.eq(idsOf(images).join(','), [image.id, imageNoFolder.id].sort().join(','), '类型筛选');

      const inFolder = await search(owner, { ...base, folderId: folder.id });
      assert.eq(idsOf(inFolder).join(','), [image.id, video.id].sort().join(','), '文件夹筛选');

      const rootOnly = await search(owner, { ...base, folderId: 'root' });
      assert.eq(idsOf(rootOnly).join(','), imageNoFolder.id, '根目录筛选');

      const tagAOnly = await search(owner, { ...base, tagIds: tagA.id });
      assert.eq(idsOf(tagAOnly).join(','), [image.id, imageNoFolder.id].sort().join(','), '单标签筛选');

      const bothTags = await search(owner, { ...base, tagIds: `${tagA.id},${tagB.id}` });
      assert.eq(bothTags.total, 0, '多标签 AND 语义应无交集');

      const presetTag = await search(owner, { ...base, tagIds: ctx.state.presetIds.character });
      assert.eq(idsOf(presetTag).join(','), image.id, '预设标签筛选');

      const combo = await search(owner, {
        ...base,
        mediaType: 'image',
        folderId: folder.id,
        tagIds: tagA.id,
        query: `${prefix}_a`,
      });
      assert.eq(idsOf(combo).join(','), image.id, '四维组合筛选');

      const missKeyword = await search(owner, { ...base, query: `${prefix}_zzz` });
      assert.eq(missKeyword.total, 0, '无命中关键词');
    });

    test('TAG-07', '未知标签 id 返回空集而非 5xx', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'personal', tagIds: '00000000-0000-0000-0000-0000000000aa' },
      });
      assert.status(res, 200, '未知标签过滤');
      assert.eq(res.body.data.total, 0, '未知标签命中数');
    });

    test('TAG-08', '分页信封 {items,total,page,pageSize} 与边界校验', 'P0', async (ctx, assert) => {
      const prefix = `qa_filter_${ctx.runId}`;
      const page2 = await search(ctx.clients.owner, { query: prefix, page: 2, pageSize: 1, sort: 'name' });
      assert.eq(page2.total, 3, '分页 total');
      assert.eq(page2.page, 2, '分页 page');
      assert.eq(page2.pageSize, 1, '分页 pageSize');
      assert.eq(page2.items.length, 1, '分页 items 长度');

      const tooBig = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'personal', pageSize: 101 },
      });
      assert.status(tooBig, 200, 'pageSize 越界');
      assert.eq(tooBig.body.data.pageSize, 100, 'pageSize 越界应被钳制到上限 100');
      const zeroSize = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'personal', pageSize: 0 },
      });
      assert.eq(zeroSize.body.data.pageSize, 1, 'pageSize=0 应被钳制到 1');
      const zeroPage = await ctx.clients.owner.get('/api/assets', { query: { scope: 'personal', page: 0 } });
      assert.eq(zeroPage.body.data.page, 1, 'page=0 应被钳制到 1');
      const badType = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'personal', mediaType: 'document' },
      });
      assert.status(badType, 400, '非法 mediaType');
    });

    test('TAG-09', '排序 newest / oldest / name / size 生效，非法 sort 返回 400', 'P1', async (ctx, assert) => {
      const prefix = `qa_filter_${ctx.runId}`;
      const byName = await search(ctx.clients.owner, { query: prefix, sort: 'name' });
      const names = byName.items.map((item) => item.name);
      assert.eq(names.join(','), [...names].sort().join(','), 'sort=name 应按名称升序');

      const bySize = await search(ctx.clients.owner, { query: prefix, sort: 'size' });
      const sizes = bySize.items.map((item) => item.byteSize);
      assert.ok(sizes.length === 3, 'size 排序样本数');
      assert.eq(
        JSON.stringify(sizes),
        JSON.stringify([...sizes].sort((a, b) => b - a)),
        'sort=size 应按体积降序',
      );

      for (const sort of ['newest', 'oldest']) {
        const res = await ctx.clients.owner.get('/api/assets', { query: { scope: 'personal', sort } });
        assert.status(res, 200, `sort=${sort}`);
      }
      const bad = await ctx.clients.owner.get('/api/assets', { query: { scope: 'personal', sort: 'random' } });
      assert.status(bad, 400, '非法 sort');
    });
  },
};
