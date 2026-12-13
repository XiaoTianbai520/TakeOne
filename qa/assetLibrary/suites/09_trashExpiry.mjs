import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, readdirSync } from 'node:fs';
import { readdir, stat } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { config } from '../lib/env.mjs';
import { mediaSample, pngBuffer } from '../lib/fixtures.mjs';

/**
 * EXP-*：回收站 30 天过期与物理回收（Spec v1.1.0 §3.5）。
 *
 * 物理侧断言依赖 `ASSET_TEST_DATA_DIR`（或 `TOONFLOW_DATA_DIR`）指向被测服务的数据目录：
 *   ${dataDir}/objects/<sha[0..1]>/<sha[2..3]>/<sha>
 * 目录不可见时用例 skip——「看不见文件」不等于「文件已删」，绝不用 skip 冒充通过。
 */
async function objectFiles(sha) {
  const dir = join(config.dataDir, 'objects', sha.slice(0, 2), sha.slice(2, 4));
  try {
    const names = await readdir(dir);
    return names.filter((name) => name.startsWith(sha)).map((name) => join(dir, name));
  } catch {
    return null;
  }
}

async function exists(file) {
  try {
    await stat(file);
    return true;
  } catch {
    return false;
  }
}

async function waitGone(files, timeoutMs = 15000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    const remain = [];
    for (const file of files) if (await exists(file)) remain.push(file);
    if (remain.length === 0) return [];
    await new Promise((resolve) => setTimeout(resolve, 500));
  }
  const remain = [];
  for (const file of files) if (await exists(file)) remain.push(file);
  return remain;
}

/** 定位 postgresql JDBC 驱动 jar：优先显式配置，其次 ~/.m2 下的最新版本。 */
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
 * 把回收站资产的 deleted_at 回拨到保留期之外。
 * 清理仍由服务端 `AssetTrashCleanupJob` 承担，这里只负责造出「已过期」这个 HTTP 无法制造的时间状态。
 */
function backdateTrash(assetId) {
  const jar = resolvePgJar();
  const tool = join(import.meta.dirname, '..', 'tools', 'backdateTrash.java');
  execFileSync(
    'java',
    ['-cp', jar, tool, config.dbUrl, config.dbUser, config.dbPassword, assetId, String(config.trashRetentionDays + 1)],
    // 沙箱内 Node 无法通过管道捕获子进程输出（EPERM），工具结果靠退出码判断。
    { stdio: 'ignore', timeout: 60000 },
  );
}

export default {
  id: 'trashExpiry',
  title: '回收站过期与物理回收',

  define(test) {
    test('EXP-01', '软删除不减引用：去重对象物理文件仍在，另一份仍可读', 'P0', async (ctx, assert) => {
      if (!config.dataDir) assert.skip('未提供 ASSET_TEST_DATA_DIR/TOONFLOW_DATA_DIR，无法核对物理文件');
      const sha = ctx.state.dupAsset.contentSha256 ?? ctx.state.dupSha;
      const files = await objectFiles(sha);
      if (files === null) assert.skip(`数据目录下找不到对象分片（${config.dataDir}）：可能是配置不匹配`);
      assert.gte(files.length, 1, `去重对象物理文件应存在：${sha}`);

      const del = await ctx.clients.owner.delete(`/api/assets/${ctx.state.dupAsset.id}`);
      assert.status(del, 200, '软删除一份去重资产');
      const stillThere = await objectFiles(sha);
      assert.gte(stillThere.length, 1, '软删除不应回收物理对象（30 天内可还原）');
      const survive = await ctx.clients.owner.raw(`/api/assets/${ctx.state.dupAssetTwin.id}/content`);
      assert.status(survive, 200, '另一份去重资产仍可读');
    });

    test('EXP-02', '彻底删除后引用归零并清理物理文件', 'P0', async (ctx, assert) => {
      if (!config.dataDir) assert.skip('未提供 ASSET_TEST_DATA_DIR/TOONFLOW_DATA_DIR，无法核对物理文件');
      const sha = ctx.state.soloAsset.contentSha256 ?? ctx.state.soloSha;
      const before = await objectFiles(sha);
      if (before === null || before.length === 0) assert.skip(`物理对象不可见（${config.dataDir}），无法验证清理`);

      const del = await ctx.clients.owner.delete(`/api/assets/${ctx.state.soloAsset.id}`);
      assert.status(del, 200, '软删除独占资产');
      assert.gte((await objectFiles(sha)).length, 1, '回收站期间对象必须保留');

      const purge = await ctx.clients.owner.delete('/api/assets/trash', {
        json: { scope: 'personal', assetIds: [ctx.state.soloAsset.id] },
      });
      assert.status(purge, 200, '彻底删除独占资产');

      const remain = await waitGone(before, 15000);
      assert.eq(remain.length, 0, `彻底删除后物理文件应被清理（异步），仍残留：${remain.join(', ')}`);
      const gone = await ctx.clients.owner.get(`/api/assets/${ctx.state.soloAsset.id}`);
      assert.status(gone, 404, '彻底删除后详情应 404');
      const content = await ctx.clients.owner.raw(`/api/assets/${ctx.state.soloAsset.id}/content`);
      assert.status(content, 404, '彻底删除后内容应 404');
    });

    test('EXP-03', '超过保留期由清理任务自动彻底删除并回收物理文件', 'P0', async (ctx, assert) => {
      if (config.expirySweepMs <= 0) {
        assert.skip(
          '未开启快速清理实测：以 TOONFLOW_ASSETS_TRASH_CLEANUP_CRON="*/10 * * * * *" 启动后端，'
          + '并设置 ASSET_QA_EXPIRY_SWEEP_MS=10000（默认 cron 每天 3 点，无法在本轮观察到过期清理）',
        );
      }
      if (!resolvePgJar()) assert.skip('未找到 postgresql JDBC 驱动：设置 ASSET_QA_PG_JDBC_JAR 或确保 ~/.m2 有 postgresql 依赖');
      if (!config.dbPassword) assert.skip('未提供 ASSET_QA_DB_PASSWORD / TOONFLOW_DB_PASSWORD，无法回拨 deleted_at');

      const asset = ctx.state.expiringAsset;
      const sha = asset.contentSha256 ?? ctx.state.expiringSha;
      const del = await ctx.clients.owner.delete(`/api/assets/${asset.id}`);
      assert.status(del, 200, '软删除待过期资产');

      // 保留期是服务端常量（30 天），HTTP 无法造出「已过期」，把 deleted_at 回拨到保留期之外，
      // 清理动作本身仍然交给服务端定时任务执行。
      try {
        backdateTrash(asset.id);
      } catch (error) {
        assert.ok(false, `回拨 deleted_at 失败：${error.stderr?.toString() || error.message}`);
      }

      const deadline = Date.now() + Math.max(6 * config.expirySweepMs, 20000);
      let inTrash = true;
      let detailStatus = 200;
      while (Date.now() < deadline) {
        const trash = await ctx.clients.owner.get('/api/assets/trash', {
          query: { scope: 'personal', pageSize: 100 },
        });
        const items = trash.body?.data?.items ?? [];
        inTrash = items.some((item) => item.id === asset.id);
        detailStatus = (await ctx.clients.owner.get(`/api/assets/${asset.id}`)).status;
        if (!inTrash && detailStatus === 404) break;
        await new Promise((resolve) => setTimeout(resolve, Math.min(2000, config.expirySweepMs)));
      }
      assert.ok(!inTrash, `过期后资产应被清理任务移出回收站（等待 ${Math.round(Math.max(6 * config.expirySweepMs, 20000) / 1000)}s 后仍在）`);
      assert.status({ status: detailStatus }, 404, '过期清理后详情应 404');
      const content = await ctx.clients.owner.raw(`/api/assets/${asset.id}/content`);
      assert.status(content, 404, '过期清理后内容应 404');

      if (config.dataDir) {
        const files = await objectFiles(sha);
        if (files && files.length) {
          const remain = await waitGone(files, 15000);
          assert.eq(remain.length, 0, `过期清理后物理文件应被回收：${remain.join(', ')}`);
        }
      }
    });
  },

  async setup(ctx) {
    const image = mediaSample('image');
    const dupA = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_exp_dup_a_${ctx.runId}` },
      file: { ...image },
    });
    const dupB = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_exp_dup_b_${ctx.runId}` },
      file: { ...image },
    });
    if (dupA.status !== 200 || dupB.status !== 200) throw new Error('去重夹具上传失败');
    ctx.state.dupAsset = dupA.body.data;
    ctx.state.dupAssetTwin = dupB.body.data;
    ctx.state.dupSha = createHash('sha256').update(image.buffer).digest('hex');

    // 独占引用对象：随机长度的 PNG 载荷保证 SHA-256 不被历史 run 去重命中。
    const soloBuffer = pngBuffer(1024 + Math.floor(Math.random() * 512 * 1024));
    const solo = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_exp_solo_${ctx.runId}` },
      file: { buffer: soloBuffer, filename: 'qa_exp_solo.png', type: 'image/png' },
    });
    if (solo.status !== 200) throw new Error(`独占夹具上传失败：${solo.status} ${solo.text}`);
    ctx.state.soloAsset = solo.body.data;
    ctx.state.soloSha = createHash('sha256').update(soloBuffer).digest('hex');

    // 过期清理要验证物理回收，因此同样使用随机长度载荷，避免与历史 run 的同名样本去重共享对象。
    const expiringBuffer = pngBuffer(1536 + Math.floor(Math.random() * 256 * 1024));
    const expiring = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_exp_timed_${ctx.runId}` },
      file: { buffer: expiringBuffer, filename: 'qa_exp_timed.png', type: 'image/png' },
    });
    if (expiring.status !== 200) throw new Error(`过期待测夹具上传失败：${expiring.status} ${expiring.text}`);
    ctx.state.expiringAsset = expiring.body.data;
    ctx.state.expiringSha = createHash('sha256').update(expiringBuffer).digest('hex');
  },
};
