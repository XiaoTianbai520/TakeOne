import { scanResponse, VALUE_PATTERNS } from '../lib/leak.mjs';
import { mediaSample } from '../lib/fixtures.mjs';

/**
 * LEAK-*：路径零泄露断言。
 * 这里不复用 client 的自动扫描，而是显式对「已知会走错误分支」的响应再做一次独立扫描，
 * 保证不仅是 2xx 正常链路，4xx/5xx 分支也逐条校验。
 */
const STACK_PATTERNS = [
  'com.toonflow.server',
  'jdbc:postgresql',
  'SQLException',
  'Caused by:',
  'TOONFLOW_DATA_DIR',
  'org.springframework',
  'java.io.FileNotFoundException',
  'at java.',
];

export default {
  id: 'pathLeak',
  title: '路径零泄露与错误信息安全',

  define(test) {
    test('LEAK-01', '资产 / 文件夹错误分支响应不含服务器路径特征', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const probes = [
        { label: '资产详情 404', run: () => owner.get('/api/assets/00000000-0000-0000-0000-00000000dead') },
        { label: '资产内容 404', run: () => owner.raw('/api/assets/00000000-0000-0000-0000-00000000dead/content') },
        { label: '资产 PATCH 404', run: () => owner.patch('/api/assets/00000000-0000-0000-0000-00000000dead', { json: { name: 'x' } }) },
        { label: '资产 DELETE 404', run: () => owner.delete('/api/assets/00000000-0000-0000-0000-00000000dead') },
        { label: '文件夹删除 404', run: () => owner.delete('/api/assets/folders/00000000-0000-0000-0000-00000000dead') },
        { label: '文件夹移动 404', run: () => owner.patch('/api/assets/folders/00000000-0000-0000-0000-00000000dead', { json: { name: 'x' } }) },
        { label: '非法 id 格式', run: () => owner.get('/api/assets/not-a-uuid') },
        { label: '非法 pageSize', run: () => owner.get('/api/assets', { query: { scope: 'personal', pageSize: 9999 } }) },
        { label: '非法作用域', run: () => owner.get('/api/assets', { query: { scope: 'nowhere' } }) },
        { label: '上传魔数不匹配', run: () => owner.upload('/api/assets/upload', { fields: { scope: 'personal' }, file: { ...mediaSample('mismatch') } }) },
        { label: '上传到不存在目录', run: () => owner.upload('/api/assets/upload', { fields: { scope: 'personal', folderId: '00000000-0000-0000-0000-00000000dead' }, file: { ...mediaSample('image') } }) },
        { label: 'Range 越界', run: () => owner.raw('/api/assets/00000000-0000-0000-0000-00000000dead/content', { headers: { Range: 'bytes=99999999-' } }) },
        { label: '预设标签改名', run: () => owner.patch('/api/assets/tags/00000000-0000-0000-0000-000000000001', { json: { name: 'x' } }) },
        { label: 'checkRefs 缺参', run: () => owner.post('/api/assets/checkRefs', { json: { projectId: ctx.projectId } }) },
        { label: '项目不存在', run: () => owner.get('/api/projects/999999999/canvases') },
      ];

      const problems = [];
      for (const probe of probes) {
        let res;
        try {
          res = await probe.run();
        } catch (error) {
          problems.push(`${probe.label}：请求异常 ${error.message}`);
          continue;
        }
        const found = scanResponse({ ...res, label: probe.label });
        if (found.length) {
          problems.push(`${probe.label}(${res.status})：${found.map((hit) => `${hit.where}=${hit.sample}`).join('; ')}`);
        }
      }
      assert.eq(problems.length, 0, `错误响应泄露路径\n${problems.join('\n')}`);
    });

    test('LEAK-02', '成功响应不含磁盘路径字段或路径字面量', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const assetId = ctx.state.leakAssetId;
      const probes = [
        { label: 'GET /api/assets', run: () => owner.get('/api/assets', { query: { scope: 'personal', pageSize: 100 } }) },
        { label: 'GET /api/assets/trash', run: () => owner.get('/api/assets/trash', { query: { scope: 'personal', pageSize: 100 } }) },
        { label: 'GET /api/assets/{id}', run: () => owner.get(`/api/assets/${assetId}`) },
        { label: 'GET /api/assets/folders', run: () => owner.get('/api/assets/folders', { query: { scope: 'personal' } }) },
        { label: 'GET /api/assets/tags', run: () => owner.get('/api/assets/tags', { query: { scope: 'personal' } }) },
        { label: 'GET canvases', run: () => owner.get(`/api/projects/${ctx.projectId}/canvases`) },
        { label: 'GET documents', run: () => owner.get(`/api/projects/${ctx.projectId}/documents`) },
        { label: 'POST checkRefs', run: () => owner.post('/api/assets/checkRefs', { json: { projectId: ctx.projectId, assetIds: [assetId] } }) },
        { label: 'POST transfer', run: () => owner.post(`/api/assets/${assetId}/transfer`, { json: { targetScope: 'project', targetProjectId: ctx.projectId } }) },
        { label: 'POST trash/restore', run: () => owner.post('/api/assets/trash/restore', { json: { assetIds: [ctx.state.leakTrashId] } }) },
        { label: 'GET upload 目录树含 project scope', run: () => owner.get('/api/assets/folders', { query: { scope: 'project', projectId: ctx.projectId } }) },
      ];

      const problems = [];
      for (const probe of probes) {
        const res = await probe.run();
        if (res.status >= 400) {
          problems.push(`${probe.label}：预期 2xx，实际 ${res.status} ${res.text?.slice(0, 160)}`);
          continue;
        }
        const found = scanResponse({ ...res, label: probe.label });
        if (found.length) {
          problems.push(`${probe.label}：${found.map((hit) => `${hit.where}=${JSON.stringify(hit.sample)}`).join('; ')}`);
        }
      }
      assert.eq(problems.length, 0, `成功响应泄露路径/内部字段\n${problems.join('\n')}`);
    });

    test('LEAK-03', '错误信息不含堆栈、SQL 或内部包名', 'P0', async (ctx, assert) => {
      const { owner, stranger } = ctx.clients;
      const bodies = [
        await owner.get('/api/assets/00000000-0000-0000-0000-00000000dead'),
        await owner.post('/api/assets/checkRefs', { json: {} }),
        await owner.get('/api/assets', { query: { scope: 'personal', mediaType: 'nope' } }),
        await stranger.get(`/api/assets/${ctx.state.leakAssetId}`),
      ];
      const problems = [];
      for (const res of bodies) {
        const text = `${res.text ?? ''}${res.body?.message ?? ''}`;
        for (const pattern of STACK_PATTERNS) {
          if (text.toLowerCase().includes(pattern.toLowerCase())) {
            problems.push(`${res.method} ${res.path}(${res.status}) 命中 "${pattern}"`);
          }
        }
        assert.ok(res.body && typeof res.body === 'object', `${res.path} 响应应为 JSON 信封`);
        assert.ok(Object.hasOwn(res.body, 'code'), `${res.path} 缺 code 字段`);
        assert.ok(Object.hasOwn(res.body, 'message'), `${res.path} 缺 message 字段`);
      }
      assert.eq(problems.length, 0, `错误信息泄露内部细节\n${problems.join('\n')}`);
    });

    test('LEAK-04', '路径扫描规则自检：正样本必须命中、负样本必须干净', 'P1', async (ctx, assert) => {
      const positives = [
        '/var/data/objects/ab/cd/0123.png',
        'C:\\toonflow\\data\\workspaces\\proj',
        'data/objects/ab/cd/file.mp4',
        '\\\\fileserver\\share\\asset',
        '/home/app/data/users/7/a.png',
        'file:///C:/tmp/x',
      ];
      for (const sample of positives) {
        const hits = scanResponse({ label: 'self-check', status: 400, body: { message: sample }, headers: {} });
        assert.ok(hits.length > 0, `规则应命中正样本 ${sample}`);
      }
      const negatives = [
        '当前用户不是该项目成员',
        '目标已存在',
        '内容已被其他位置修改或删除，请刷新后再试',
        'https://example.com/api/assets/x/content',
      ];
      for (const sample of negatives) {
        const hits = scanResponse({ label: 'self-check', status: 400, body: { message: sample }, headers: {} });
        assert.eq(hits.length, 0, `规则不应命中负样本 ${sample}，实际 ${JSON.stringify(hits)}`);
      }
      assert.gte(VALUE_PATTERNS.length, 10, '规则条目数');
    });

    test('LEAK-05', '全量运行累积零泄露（终局门禁）', 'P0', async (ctx, assert) => {
      const leaks = ctx.leaks ?? [];
      const summary = leaks.map((hit) => `${hit.label} ${hit.status} ${hit.where}=${JSON.stringify(hit.sample)}`);
      assert.eq(leaks.length, 0, `本轮累计泄露 ${leaks.length} 处\n${summary.join('\n')}`);
    });
  },

  async setup(ctx) {
    const asset = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_leak_${ctx.runId}` },
      file: { ...mediaSample('image') },
    });
    if (asset.status !== 200) throw new Error(`路径泄露夹具上传失败：${asset.status}`);
    ctx.state.leakAssetId = asset.body.data.id;

    // 另备一份进回收站，避免「活跃资产」被软删除后无法 transfer / 详情语义混淆。
    const trashFixture = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_leak_trash_${ctx.runId}` },
      file: { ...mediaSample('video') },
    });
    if (trashFixture.status !== 200) throw new Error(`回收站夹具上传失败：${trashFixture.status}`);
    ctx.state.leakTrashId = trashFixture.body.data.id;
    const removed = await ctx.clients.owner.delete(`/api/assets/${ctx.state.leakTrashId}`);
    if (removed.status !== 200) throw new Error(`回收站夹具软删除失败：${removed.status}`);
  },
};
