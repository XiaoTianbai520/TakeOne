#!/usr/bin/env node
/**
 * TakeOne 资产库 M1 + M2 测试入口（零依赖，Node 24 原生 fetch / FormData）。
 *
 * 用法：
 *   node qa/assetLibrary/run.mjs --list
 *   node qa/assetLibrary/run.mjs                       # 跑全部套件
 *   node qa/assetLibrary/run.mjs --suite=rbac,upload   # 只跑指定套件
 *   node qa/assetLibrary/run.mjs --keep                # 保留夹具（便于人工排查）
 *
 * 退出码：0 全绿且零路径泄露；1 有用例失败或存在路径泄露；2 参数错误；3 夹具准备失败（后端不可达 / 账号不可用）。
 */
import { config, users } from './lib/env.mjs';
import { provision, ProvisionError } from './lib/context.mjs';
import { printResults, runSuite, writeReport } from './lib/harness.mjs';

const SUITES = [
  { id: 'rbac', title: '安全与权限矩阵', load: () => import('./suites/00_rbac.mjs') },
  { id: 'canvas', title: '画布与文档 CRUD / 乐观锁', load: () => import('./suites/01_canvasDocument.mjs') },
  { id: 'upload', title: '资产上传与媒体传输', load: () => import('./suites/02_upload.mjs') },
  { id: 'folders', title: '虚拟文件夹层级与 dissolve/trash', load: () => import('./suites/03_folders.mjs') },
  { id: 'tags', title: '标签与多维筛选', load: () => import('./suites/04_tags.mjs') },
  { id: 'transfer', title: '跨库迁移 / 引用检测 / 回收站', load: () => import('./suites/05_transferRefsTrash.mjs') },
  { id: 'batchDownload', title: 'M2 批量打包下载', load: () => import('./suites/07_batchDownload.mjs') },
  { id: 'mediaIngest', title: 'M2 媒体生成/FFmpeg 自动入库与缩略图', load: () => import('./suites/08_mediaIngest.mjs') },
  { id: 'trashExpiry', title: 'M2 回收站过期与物理回收', load: () => import('./suites/09_trashExpiry.mjs') },
  { id: 'perf', title: 'M2 性能门槛（默认关闭）', load: () => import('./suites/10_performance.mjs') },
  { id: 'legacy', title: 'M3 旧路径接口下线', load: () => import('./suites/11_legacyEndpoints.mjs') },
  { id: 'agent', title: 'M3 Agent 语义化工具端到端', load: () => import('./suites/12_agentTools.mjs') },
  { id: 'legacyMigration', title: 'M3 存量物理工作区迁移', load: () => import('./suites/13_legacyMigration.mjs') },
  // 路径零泄露放最后：LEAK-05 是终局门禁，读取全程累积的 leaks。
  { id: 'pathLeak', title: '路径零泄露与错误信息安全', load: () => import('./suites/06_pathLeak.mjs') },
];

function parseArgs(argv) {
  const options = { suites: [], list: false, keep: false, report: true, failFast: false, baseUrl: null, timeoutMs: null };
  for (const arg of argv) {
    if (arg === '--list') options.list = true;
    else if (arg === '--keep') options.keep = true;
    else if (arg === '--no-report') options.report = false;
    else if (arg === '--fail-fast') options.failFast = true;
    else if (arg === '--help' || arg === '-h') options.list = true;
    else if (arg.startsWith('--suite=')) {
      options.suites.push(...arg.slice('--suite='.length).split(',').map((item) => item.trim()).filter(Boolean));
    } else if (arg.startsWith('--base-url=')) options.baseUrl = arg.slice('--base-url='.length);
    else if (arg.startsWith('--timeout=')) options.timeoutMs = Number(arg.slice('--timeout='.length));
    else throw new Error(`无法识别的参数：${arg}`);
  }
  return options;
}

function selectSuites(names) {
  if (names.length === 0) return SUITES;
  const selected = [];
  for (const name of names) {
    const hit = SUITES.find((suite) => suite.id === name);
    if (!hit) throw new Error(`未知套件 ${name}，可选：${SUITES.map((suite) => suite.id).join(', ')}`);
    selected.push(hit);
  }
  // pathLeak 必须最后执行，即便用户显式点名也挪到末尾。
  return [...selected.filter((suite) => suite.id !== 'pathLeak'), ...selected.filter((suite) => suite.id === 'pathLeak')];
}

function printHeader(options) {
  console.log('');
  console.log('TakeOne 资产库 M1 + M2 自动化验收');
  console.log(`  目标后端 : ${config.baseUrl}`);
  console.log(`  轮次标记 : ${config.runId}`);
  console.log(`  测试身份 : ${Object.values(users).join(', ')}`);
  console.log('');
  void options;
}

function printLeaks(leaks) {
  if (!leaks.length) {
    console.log('  路径零泄露断言：通过（0 处泄露）');
    return;
  }
  console.log(`  \u001b[31m路径零泄露断言：失败，共 ${leaks.length} 处\u001b[0m`);
  for (const hit of leaks.slice(0, 50)) {
    console.log(`    - ${hit.label} ${hit.status} ${hit.where}=${JSON.stringify(hit.sample)}`);
  }
  if (leaks.length > 50) console.log(`    …… 另有 ${leaks.length - 50} 处，见报告 JSON`);
}

async function main() {
  let options;
  try {
    options = parseArgs(process.argv.slice(2));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 2;
    return;
  }
  if (options.list) {
    console.log('可用套件：');
    for (const suite of SUITES) console.log(`  ${suite.id.padEnd(10)} ${suite.title}`);
    return;
  }
  if (options.baseUrl) config.baseUrl = options.baseUrl;
  if (options.timeoutMs) config.timeoutMs = options.timeoutMs;

  const selected = selectSuites(options.suites);
  printHeader(options);

  const leaks = [];
  let provisioned;
  try {
    provisioned = await provision(leaks);
  } catch (error) {
    if (error instanceof ProvisionError) {
      console.error(`\u001b[31m夹具准备失败\u001b[0m：${error.message}`);
      process.exitCode = 3;
      return;
    }
    throw error;
  }

  const ctx = {
    config,
    runId: config.runId,
    projectId: provisioned.projectId,
    projectName: provisioned.projectName,
    projectDirectory: provisioned.projectDirectory,
    clients: provisioned.clients,
    session: provisioned.session,
    mode: provisioned.mode,
    leaks,
    relogin: provisioned.relogin,
  };
  console.log(`  夹具模式 : ${provisioned.mode}；项目 #${provisioned.projectId} ${provisioned.projectName}`);
  console.log('');

  const results = [];
  const startedAt = Date.now();
  for (const entry of selected) {
    console.log(`▶ ${entry.title} (${entry.id})`);
    try {
      const module = await entry.load();
      const suiteResults = await runSuite(module.default, ctx, { failFast: options.failFast });
      results.push(...suiteResults);
      printResults(suiteResults);
    } catch (error) {
      results.push({
        suite: entry.id,
        id: `${entry.id}-LOAD`,
        title: '套件加载/执行异常',
        priority: 'P0',
        status: 'fail',
        ms: 0,
        error: error?.message ?? String(error),
        stack: error?.stack,
      });
      console.log(`  \u001b[31mFAIL\u001b[0m ${entry.id} 套件异常：${error?.message ?? error}`);
    }
    console.log('');
  }

  const summary = results.reduce(
    (acc, item) => {
      acc.total += 1;
      acc[item.status] = (acc[item.status] ?? 0) + 1;
      return acc;
    },
    { total: 0, pass: 0, fail: 0, skip: 0 },
  );

  console.log(`${'='.repeat(76)}`);
  console.log(
    `  套件 ${selected.length} 个，用例 ${summary.total} 条：通过 ${summary.pass}，失败 ${summary.fail}，跳过 ${summary.skip}`,
  );
  printLeaks(leaks);
  console.log(`${'='.repeat(76)}`);
  console.log('');

  const report = {
    runId: config.runId,
    baseUrl: config.baseUrl,
    mode: provisioned.mode,
    projectId: provisioned.projectId,
    startedAt: new Date(startedAt).toISOString(),
    finishedAt: new Date().toISOString(),
    durationMs: Date.now() - startedAt,
    suites: selected.map((suite) => suite.id),
    summary,
    leaks,
    results,
  };
  if (options.report) {
    const file = await writeReport(report, config.reportDir);
    console.log(`  报告：${file}`);
  }

  if (!options.keep) {
    try {
      await provisioned.cleanup();
      console.log('  夹具已清理（项目目录与回收站）');
    } catch (error) {
      console.warn(`  ! 夹具清理异常：${error?.message ?? error}`);
    }
  } else {
    console.log(`  已保留夹具：项目 #${provisioned.projectId}（--keep）`);
  }

  process.exitCode = summary.fail > 0 || leaks.length > 0 ? 1 : 0;
}

main().catch((error) => {
  console.error(error?.stack ?? error);
  process.exitCode = 1;
});
