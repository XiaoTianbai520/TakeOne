/**
 * LEG-*：Spec §7「旧路径接口彻底下线」。
 *
 * 旧的物理路径式文件接口（/api/workspaces/files/*、/api/workspaces/list、selectDirectory、reveal）
 * 与旧资产读写接口（/api/assets/list|read|save）必须不再提供业务语义：只允许 404 / 405，
 * 且响应体同样纳入零泄露扫描（不能借 404 把磁盘路径回吐出来）。
 */
const GONE = [404, 405];

export default {
  id: 'legacy',
  title: 'M3 旧路径接口下线',

  define(test) {
    test('LEG-01', '旧 /api/workspaces/files/* 物理路径文件接口已下线', 'P0', async (ctx, assert) => {
      const calls = [
        ['GET', '/api/workspaces/files/list?directory=qa_legacy_dir'],
        ['GET', '/api/workspaces/files/read?directory=qa_legacy_dir&path=qa.txt'],
        ['GET', '/api/workspaces/files/readText?directory=qa_legacy_dir&path=qa.txt'],
        ['POST', '/api/workspaces/files/write'],
      ];
      for (const [method, path] of calls) {
        const res = await ctx.clients.owner.call(method, path, { label: `旧接口 ${method} ${path.split('?')[0]}` });
        assert.status(res, GONE, `${method} ${path} 应已下线`);
      }
    });

    test('LEG-02', '旧 /api/workspaces/list、selectDirectory、files/reveal 已下线', 'P0', async (ctx, assert) => {
      const calls = [
        ['GET', '/api/workspaces/list'],
        ['GET', '/api/workspaces/selectDirectory'],
        ['GET', '/api/workspaces/files/reveal?path=qa.txt'],
      ];
      for (const [method, path] of calls) {
        const res = await ctx.clients.owner.call(method, path, { label: `旧接口 ${method} ${path.split('?')[0]}` });
        assert.status(res, GONE, `${method} ${path} 应已下线`);
      }
    });

    test('LEG-03', '旧 /api/assets/list 不再返回资产分页信封', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.owner.get('/api/assets/list', {
        query: { scope: 'personal', page: 1, pageSize: 10 },
        label: '旧资产列表接口',
      });
      assert.status(res, GONE, '旧 /api/assets/list 应已下线');
      assert.ok(!Array.isArray(res.body?.data?.items), '不得再返回 { items } 分页信封');
    });

    test('LEG-04', '旧 /api/assets/read 与 /api/assets/save 已下线', 'P0', async (ctx, assert) => {
      const read = await ctx.clients.owner.post('/api/assets/read', {
        json: { directory: 'qa_legacy_dir', path: 'qa.txt' },
        label: '旧资产读取接口',
      });
      assert.status(read, GONE, '旧 /api/assets/read 应已下线');
      const save = await ctx.clients.owner.post('/api/assets/save', {
        json: { directory: 'qa_legacy_dir', path: 'qa.txt', content: 'qa' },
        label: '旧资产保存接口',
      });
      assert.status(save, GONE, '旧 /api/assets/save 应已下线');
    });
  },
};
