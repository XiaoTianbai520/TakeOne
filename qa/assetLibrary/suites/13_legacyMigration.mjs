import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readdirSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { homedir } from 'node:os';
import { dirname, join, relative, sep } from 'node:path';
import { config } from '../lib/env.mjs';
import { mediaSample } from '../lib/fixtures.mjs';

/**
 * M3、A30「存量物理工作区 → 资产库」幂等迁移验收。
 *
 * 手法：在 QA 项目的物理目录里铺一套「旧世界」文件（画布 JSON + md/txt 文档 + 根级与深层媒体），
 * 再调 admin 迁移接口，最后只通过新接口（画布 / 文档 / 资产 / 文件夹 / checkRefs）断言迁移结果。
 * 源文件是否被改动，用迁移前后的全目录 SHA-256 快照比对证明（A30 要求源目录只读）。
 */

const MIGRATION_PATH = '/api/admin/assets/migration';

function sha256(buffer) {
  return createHash('sha256').update(buffer).digest('hex');
}

/** 递归快照目录：相对路径 → sha256，用于证明迁移不写源目录。 */
function snapshot(root) {
  const files = new Map();
  const walk = (dir) => {
    for (const entry of readdirSync(dir, { withFileTypes: true })) {
      const full = join(dir, entry.name);
      if (entry.isDirectory()) {
        walk(full);
      } else if (entry.isFile()) {
        files.set(relative(root, full).split(sep).join('/'), sha256(readFileSync(full)));
      }
    }
  };
  walk(root);
  return files;
}

function isPresetFolder(folder) {
  return Boolean(folder?.children);
}

/** 与 AGT 套件同源的 postgresql 驱动定位逻辑。 */
function resolvePgJar() {
  if (config.pgJdbcJar) return existsSync(config.pgJdbcJar) ? config.pgJdbcJar : '';
  const root = join(homedir(), '.m2', 'repository', 'org', 'postgresql', 'postgresql');
  try {
    const versions = readdirSync(root)
      .filter((version) => existsSync(join(root, version, `postgresql-${version}.jar`)))
      .sort((a, b) => a.localeCompare(b, undefined, { numeric: true }));
    return versions.length ? join(root, versions.at(-1), `postgresql-${versions.at(-1)}.jar`) : '';
  } catch {
    return '';
  }
}

/**
 * 迁移接口仅 admin 可调，而 QA 账号是普通注册用户。
 * 这里把 owner 账号临时置为 admin、跑完立刻还原，避免为测试在业务侧开口子。
 */
function setRole(jar, userId, role) {
  execFileSync(
    'java',
    ['-cp', jar, join(import.meta.dirname, '..', 'tools', 'setUserRole.java'), config.dbUrl, config.dbUser, config.dbPassword, String(userId), role],
    { stdio: 'ignore', timeout: 60000 },
  );
}

function collectFolders(tree, out = []) {
  for (const folder of tree) {
    out.push(folder);
    if (isPresetFolder(folder)) collectFolders(folder.children, out);
  }
  return out;
}

function folderDepth(folders, folderId) {
  const byId = new Map(folders.map((folder) => [folder.id, folder]));
  let depth = 0;
  let cursor = byId.get(folderId);
  const guard = new Set();
  while (cursor && !guard.has(cursor.id)) {
    guard.add(cursor.id);
    depth += 1;
    cursor = cursor.parentId ? byId.get(cursor.parentId) : null;
  }
  return depth;
}

function writeLegacyTree(root, runId, samples) {
  mkdirSync(join(root, '素材'), { recursive: true });
  mkdirSync(join(root, 'l1', 'l2', 'l3', 'l4', 'l5', 'l6'), { recursive: true });

  const canvasName = `MIG画布${runId}`;
  const canvas = {
    toonflowCanvas: true,
    nodes: [
      { id: 'n1', type: 'imageNode', position: { x: 0, y: 0 }, data: { imagePath: '素材/legacy.png', label: 'legacy' } },
      { id: 'n2', type: 'textNode', position: { x: 240, y: 0 }, data: { text: '迁移画布' } },
    ],
    edges: [],
  };
  writeFileSync(join(root, `${canvasName}.json`), JSON.stringify(canvas, null, 2), 'utf8');
  writeFileSync(join(root, 'notes.md'), '# 迁移文档\n\n夜雨。\n', 'utf8');
  writeFileSync(join(root, '素材', 'legacy.png'), samples.image.buffer);
  writeFileSync(join(root, 'clip.mp4'), samples.video.buffer);
  writeFileSync(join(root, 'voice.wav'), samples.wav.buffer);
  // 末尾追加一个字节，避免与「素材/legacy.png」字节相同而被 SHA-256 去重合并（PNG 魔数不受尾部影响）。
  writeFileSync(join(root, 'l1', 'l2', 'l3', 'l4', 'l5', 'l6', 'deep.png'), Buffer.concat([samples.image.buffer, Buffer.from('deep')]));
  return canvasName;
}

export default {
  id: 'legacyMigration',
  title: 'M3 存量物理工作区迁移（A30）',

  async setup(ctx) {
    const root = ctx.projectDirectory ? ctx.projectDirectory : '';
    ctx.state.migRoot = root;
    ctx.state.migReady = Boolean(root) && existsSync(root);
    if (!ctx.state.migReady) {
      ctx.state.migRootReason = `root=${JSON.stringify(root)} exists=${Boolean(root) && existsSync(root)} dataDir=${JSON.stringify(config.dataDir)}`;
      return;
    }

    const adminProbe = { allowLeak: true, label: '探测 admin 权限' };
    let adminOk = (await ctx.clients.owner.get('/api/admin/users', adminProbe)).status === 200;
    if (!adminOk) {
      const jar = resolvePgJar();
      const ownerId = ctx.session?.owner?.id;
      if (!jar || !ownerId) {
        ctx.state.migMigrationDenied = jar ? '缺少 owner 用户 id' : '未找到 postgresql JDBC 驱动';
      } else {
        try {
          setRole(jar, ownerId, 'admin');
          ctx.state.migPromotedOwnerId = ownerId;
          await ctx.relogin();
          adminOk = (await ctx.clients.owner.get('/api/admin/users', adminProbe)).status === 200;
          if (!adminOk) ctx.state.migMigrationDenied = '提升为 admin 后仍不可调用 admin 接口';
        } catch (error) {
          ctx.state.migMigrationDenied = `无法临时提升 admin：${error.message}`;
        }
      }
    }
    if (!adminOk) return;

    ctx.state.migSamples = {
      image: mediaSample('image'),
      video: mediaSample('video'),
      // 注意 mediaSample('audio') 是 MP3，写进 .wav 会被魔数校验挡下；这里用真正的 WAV。
      wav: mediaSample('wav'),
    };
    ctx.state.migCanvasName = writeLegacyTree(root, ctx.runId, ctx.state.migSamples);
    ctx.state.migSnapshot = snapshot(root);
    if (!ctx.state.migSnapshot.size) throw new Error('旧世界夹具落盘失败：目录快照为空');
  },

  async teardown(ctx) {
    if (!ctx.state.migPromotedOwnerId) return;
    const jar = resolvePgJar();
    if (!jar) return;
    try {
      setRole(jar, ctx.state.migPromotedOwnerId, 'user');
      await ctx.relogin();
    } catch (error) {
      console.warn(`  ! QA owner 角色还原失败：${error.message}`);
    }
  },

  define(test) {
    const ready = (ctx, assert) => {
      if (!ctx.state.migReady) assert.skip(`无法铺设旧世界夹具：${ctx.state.migRootReason ?? '未提供项目物理目录'}`);
      if (ctx.state.migMigrationDenied) assert.skip(`admin 迁移接口不可用：${ctx.state.migMigrationDenied}`);
    };

    test('MIG-01', '迁移覆盖画布 / 文档 / 媒体三类存量文件（force=true）', 'P0', async (ctx, assert) => {
      ready(ctx, assert);
      const res = await ctx.clients.owner.post(MIGRATION_PATH, { query: { force: 'true' }, label: '触发存量迁移' });
      assert.status(res, 200, 'admin 迁移接口应 200');
      const report = res.body?.data ?? {};
      ctx.state.migFirstReport = report;
      assert.ok(report.canvasesMigrated >= 1, `应迁移至少 1 张画布，实际 ${report.canvasesMigrated}`);
      assert.ok(report.documentsMigrated >= 1, `应迁移至少 1 篇文档，实际 ${report.documentsMigrated}`);
      const canvases = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`);
      const canvasList = canvases.body?.data ?? [];
      const migrated = canvasList.find((item) => item.name === ctx.state.migCanvasName);
      assert.ok(migrated, `迁移画布应出现在画布列表：${JSON.stringify(canvasList.map((item) => item.name))}`);
      const canvasDetail = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${migrated.id}`);
      const content = canvasDetail.body?.data?.content;
      const doc = typeof content === 'string' ? JSON.parse(content) : content;
      const node = (doc?.nodes ?? []).find((item) => item.id === 'n1');
      assert.ok(node, '迁移画布应保留 n1 节点');
      assert.ok(node.data?.assetId, `n1 节点应写入 assetId，实际：${JSON.stringify(node.data)}`);
      assert.ok(!node.data?.imagePath, '迁移后不应残留 imagePath 物理键');

      const docs = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`);
      const docList = docs.body?.data ?? [];
      assert.ok(docList.some((doc) => doc.title === 'notes'), `文档应迁移为 notes：${JSON.stringify(docList.map((doc) => doc.title))}`);

      const assets = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, pageSize: 100 },
      });
      const items = assets.body?.data?.items ?? [];
      assert.ok(
        report.projectAssetsMigrated >= 4,
        `应迁移至少 4 个媒体资产，实际 ${report.projectAssetsMigrated}；报告=${JSON.stringify(report)}；资产=${JSON.stringify(items.map((item) => item.name))}`,
      );
      assert.ok(report.canvasRefsBackfilled >= 1, `应回填至少 1 条画布引用，实际 ${report.canvasRefsBackfilled}`);
      for (const name of ['legacy', 'clip', 'voice', 'deep']) {
        assert.ok(items.some((item) => String(item.name ?? '').includes(name)), `资产库应含迁移文件 ${name}`);
      }
    });

    test('MIG-02', '深层目录超过 5 层时截断到第 5 层（不建第 6 层）', 'P0', async (ctx, assert) => {
      ready(ctx, assert);
      const folders = await ctx.clients.owner.get('/api/assets/folders', {
        query: { scope: 'project', projectId: ctx.projectId, depth: 10 },
      });
      const tree = folders.body?.data ?? [];
      const flat = collectFolders(tree);
      assert.ok(!flat.some((folder) => folder.name === 'l6'), `不应创建第 6 层文件夹：${JSON.stringify(flat.map((f) => f.name))}`);

      const assets = await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, pageSize: 100 },
      });
      const deep = (assets.body?.data?.items ?? []).find((item) => String(item.name ?? '').includes('deep'));
      assert.ok(deep, 'deep 媒体应已入库');
      assert.ok(deep.folderId, 'deep 媒体应落进虚拟文件夹而非根目录');
      if (flat.length) {
        const depth = folderDepth(flat, deep.folderId);
        assert.ok(depth === 5, `deep 媒体所在目录应正好 5 层（实际 ${depth}）`);
      }
    });

    test('MIG-03', '画布节点路径重写并回填 asset_canvas_ref（checkRefs 可查）', 'P0', async (ctx, assert) => {
      ready(ctx, assert);
      const canvases = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`);
      const canvas = (canvases.body?.data ?? []).find((item) => item.name === ctx.state.migCanvasName);
      assert.ok(canvas, '迁移画布应存在');
      const canvasDetail = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${canvas.id}`);
      const content = canvasDetail.body?.data?.content;
      const doc = typeof content === 'string' ? JSON.parse(content) : content;
      const node = (doc?.nodes ?? []).find((item) => item.id === 'n1');
      const assetId = node?.data?.assetId;
      assert.ok(assetId, `n1 节点应有 assetId，实际节点=${JSON.stringify(node)}`);

      const refs = await ctx.clients.owner.post('/api/assets/checkRefs', {
        json: { scope: 'project', projectId: ctx.projectId, assetIds: [assetId] },
        label: 'checkRefs 校验迁移引用',
      });
      assert.status(refs, 200, 'checkRefs 应 200');
      const entry = (refs.body?.data?.refs ?? []).find((item) => item.assetId === assetId);
      assert.ok(entry, 'checkRefs 应包含迁移资产条目');
      assert.ok(entry.refCount >= 1, `迁移资产应被画布引用，实际 refCount=${entry.refCount}`);
      const canvasRef = (entry.canvases ?? []).find((item) => item.canvasId === canvas.id);
      assert.ok(canvasRef, '引用应指向迁移画布');
      assert.ok((canvasRef.nodeIds ?? []).includes('n1'), '引用应记录节点 n1');
    });

    test('MIG-04', '重复触发迁移幂等：第二次迁移零新增、零重复', 'P0', async (ctx, assert) => {
      ready(ctx, assert);
      const beforeCanvases = (await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`)).body?.data ?? [];
      const beforeDocs = (await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`)).body?.data ?? [];
      const beforeAssets = (await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, pageSize: 100 },
      })).body?.data?.total;

      const res = await ctx.clients.owner.post(MIGRATION_PATH, { query: { force: 'true' }, label: '重复触发迁移' });
      assert.status(res, 200, '重复迁移应 200');
      const report = res.body?.data ?? {};
      assert.ok(report.canvasesMigrated === 0, `重复迁移不应新增画布（实际 ${report.canvasesMigrated}）`);
      assert.ok(report.documentsMigrated === 0, `重复迁移不应新增文档（实际 ${report.documentsMigrated}）`);
      assert.ok(report.projectAssetsMigrated === 0, `重复迁移不应新增资产（实际 ${report.projectAssetsMigrated}）`);

      const afterCanvases = (await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`)).body?.data ?? [];
      const afterDocs = (await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`)).body?.data ?? [];
      const afterAssets = (await ctx.clients.owner.get('/api/assets', {
        query: { scope: 'project', projectId: ctx.projectId, pageSize: 100 },
      })).body?.data?.total;
      assert.ok(afterCanvases.length === beforeCanvases.length, `画布数量应不变（前 ${beforeCanvases.length} / 后 ${afterCanvases.length}）`);
      assert.ok(afterDocs.length === beforeDocs.length, `文档数量应不变（前 ${beforeDocs.length} / 后 ${afterDocs.length}）`);
      assert.ok(afterAssets === beforeAssets, `资产数量应不变（前 ${beforeAssets} / 后 ${afterAssets}）`);
    });

    test('MIG-05', '迁移不改写源目录（源文件哈希与数量完全一致）', 'P0', async (ctx, assert) => {
      ready(ctx, assert);
      const before = ctx.state.migSnapshot;
      const after = snapshot(ctx.state.migRoot);
      assert.ok(after.size === before.size, `源目录文件数量应不变（前 ${before.size} / 后 ${after.size}）`);
      for (const [path, hash] of before) {
        assert.ok(after.has(path), `源文件应仍在：${path}`);
        assert.ok(after.get(path) === hash, `源文件内容不应被改写：${path}`);
      }
      for (const path of ['素材/legacy.png', 'clip.mp4', 'voice.wav', 'notes.md']) {
        assert.ok(existsSync(join(ctx.state.migRoot, path)), `原始媒体应保留在物理目录：${path}`);
      }
      assert.ok(statSync(join(ctx.state.migRoot, 'clip.mp4')).size > 0, '原始视频不应被清空');
    });

    test('MIG-06', '非管理员调用迁移接口返回 403', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.editor.post(MIGRATION_PATH, { query: { force: 'true' }, label: 'editor 调迁移' });
      assert.status(res, 403, 'editor 调 admin 迁移接口应 403');
    });
  },
};
