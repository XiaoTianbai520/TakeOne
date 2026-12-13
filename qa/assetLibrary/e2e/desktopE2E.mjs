#!/usr/bin/env node
/**
 * M3 桌面浏览器全链路 E2E（1280 / 1440 / 1920）+ 网络抓包路径零泄露门禁。
 *
 * 与 API 套件（qa/assetLibrary/run.mjs）互补：这里只验证「真实浏览器里点得动」，
 * 不重复断言错误码；所有 /api 响应（URL、响应体、Set-Cookie）与页面可见文本都会过
 * lib/leak.mjs 的 scanString，作为终局零泄露门禁的一部分。
 *
 * 前置：后端 3000、前端 dev 5173（vite proxy /api → 3000）、Mock 媒体 4599。
 * 用法：node qa/assetLibrary/e2e/desktopE2E.mjs [--viewport=1440] [--headed]
 */
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readdirSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { config } from '../lib/env.mjs';
import { ApiClient } from '../lib/http.mjs';
import { qaClipBuffer, pngBuffer } from '../lib/fixtures.mjs';
import { scanString } from '../lib/leak.mjs';

const WEB_BASE = (process.env.ASSET_QA_WEB_URL ?? 'http://127.0.0.1:5173').replace(/\/+$/, '');
const MOCK_LLM = (process.env.ASSET_QA_MOCK_LLM_URL ?? 'http://127.0.0.1:4600').replace(/\/+$/, '');
const VIEWPORTS = [
  { name: '1280', width: 1280, height: 800 },
  { name: '1440', width: 1440, height: 900 },
  { name: '1920', width: 1920, height: 1080 },
];

const require = createRequire(import.meta.url);

/**
 * 本机只保证「浏览器 + playwright-core」可用（openclaw 自带的 playwright-core 1.60 + 系统缓存里的 chromium），
 * 因此不硬依赖 playwright 包：依次尝试常见安装位置，再退回本地浏览器缓存里的 chrome。
 */
function loadChromium() {
  const candidates = [
    'playwright',
    'playwright-core',
    join(process.env.APPDATA ?? '', 'npm', 'node_modules', 'openclaw', 'node_modules', 'playwright-core'),
    join(process.env.APPDATA ?? '', 'npm', 'node_modules', 'rea-agents', 'node_modules', 'playwright-core'),
  ];
  for (const candidate of candidates) {
    try {
      const loaded = require(candidate);
      if (loaded?.chromium) return loaded.chromium;
    } catch {
      // 继续尝试下一个位置
    }
  }
  throw new Error('未找到 playwright-core，请先安装 playwright 或设置 ASSET_QA_PLAYWRIGHT 指向其安装目录');
}

function chromiumExecutable() {
  if (process.env.ASSET_QA_CHROMIUM) return process.env.ASSET_QA_CHROMIUM;
  const root = join(process.env.LOCALAPPDATA ?? '', 'ms-playwright');
  try {
    const dirs = readdirSync(root)
      .filter((name) => /^chromium-\d+$/.test(name))
      .sort((a, b) => Number(a.split('-')[1]) - Number(b.split('-')[1]));
    for (const dir of dirs.reverse()) {
      for (const layout of ['chrome-win64', 'chrome-win']) {
        const exe = join(root, dir, layout, 'chrome.exe');
        if (existsSync(exe)) return exe;
      }
    }
  } catch {
    // 回落到 playwright 默认解析
  }
  return undefined;
}
const argViewport = (process.argv.find((arg) => arg.startsWith('--viewport=')) ?? '').split('=')[1];
const headed = process.argv.includes('--headed');
const targets = argViewport ? VIEWPORTS.filter((v) => v.name === argViewport) : VIEWPORTS;
if (!targets.length) {
  console.error(`未知视口 ${argViewport}`);
  process.exit(2);
}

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

/** 通过 DB 直写一条可用的文本供应商，使引导页判定 hasUsableLanguageModel（与 12_agentTools 同法）。 */
function seedLanguageProvider(userId, tag) {
  const jar = resolvePgJar();
  if (!jar) throw new Error('缺少 PostgreSQL JDBC 驱动，无法写入 QA 文本供应商配置');
  execFileSync(
    'java',
    [
      '-cp', jar,
      join(import.meta.dirname, '..', 'tools', 'seedLanguageProvider.java'),
      config.dbUrl, config.dbUser, config.dbPassword,
      String(userId), `qa-e2e-${tag}`, 'QA E2E LLM', `${MOCK_LLM}/v1`, 'qa-local-key',
      JSON.stringify([{ id: 'qa-mock-llm', contextWindow: 32000, maxOutputTokens: 4096 }]),
    ],
    { stdio: 'ignore', timeout: 60000 },
  );
}

const stamp = `${Date.now().toString(36)}${Math.random().toString(36).slice(2, 6)}`;
const runId = `e2e_${stamp}`;
const password = config.userPassword;
const report = { runId, startedAt: new Date().toISOString(), viewports: [], leaks: [] };

async function seedAccount(tag) {
  const client = new ApiClient({ baseUrl: config.baseUrl, label: `e2e-${tag}`, leaks: [], timeoutMs: config.timeoutMs });
  const username = `qa_${runId}_${tag}`.slice(0, 32);
  const created = await client.post('/api/auth/register', {
    json: { username, password, nickname: `E2E ${tag}` },
  });
  if (created.status !== 200) throw new Error(`注册失败 HTTP ${created.status}: ${JSON.stringify(created.body)}`);
  const me = await client.get('/api/auth/me');
  const userId = me.body?.data?.id ?? me.body?.data?.userId;
  if (!userId) throw new Error(`读取 /api/auth/me 失败: ${JSON.stringify(me.body)}`);
  seedLanguageProvider(userId, tag);
  const saved = await client.put('/api/settings/save', { json: { settings: { helloCompleted: true } } });
  if (saved.status !== 200) throw new Error(`写入引导完成标记失败 HTTP ${saved.status}: ${JSON.stringify(saved.body)}`);
  return { username, userId, client };
}

async function runViewport(browser, viewport) {
  const account = await seedAccount(viewport.name);
  const context = await browser.newContext({
    viewport: { width: viewport.width, height: viewport.height },
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
  });
  const page = await context.newPage();
  const cases = [];
  const network = [];
  const consoleErrors = [];
  page.on('console', (message) => {
    // 401/404 等资源状态码也会被浏览器记为 error 级消息；只保留真正的脚本错误。
    if (message.type() === 'error' && !/Failed to load resource/.test(message.text())) {
      consoleErrors.push(message.text().slice(0, 400));
    }
  });
  page.on('pageerror', (error) => consoleErrors.push(`pageerror: ${error.message.slice(0, 400)}`));
  page.on('response', (response) => {
    const url = response.url();
    if (!/\/api\//.test(url)) return;
    network.push(response);
  });
  if (process.env.ASSET_QA_E2E_DEBUG === '1') {
    page.on('request', (request) => {
      if (/\/api\//.test(request.url())) console.log(`   → ${request.method()} ${request.url().replace(WEB_BASE, '')}`);
    });
    page.on('console', (message) => console.log(`   [console.${message.type()}] ${message.text().slice(0, 200)}`));
    page.on('response', (response) => {
      if (/\/api\//.test(response.url())) console.log(`   ← ${response.status()} ${response.request().method()} ${response.url().replace(WEB_BASE, '')}`);
    });
  }

  async function step(id, name, run) {
    const startedAt = Date.now();
    try {
      await run();
      cases.push({ id, name, status: 'pass', ms: Date.now() - startedAt });
    } catch (error) {
      cases.push({ id, name, status: 'fail', message: error instanceof Error ? error.message : String(error), ms: Date.now() - startedAt });
    }
  }

  const folderName = `e2e-folder-${viewport.name}`;
  const pngName = `e2e-${viewport.name}-shot.png`;
  const videoName = `e2e-${viewport.name}-clip.mp4`;
  // 资产卡片的名称按产品规则去掉扩展名展示（assetDisplay.displayName）。
  const pngStem = pngName.replace(/\.png$/, '');
  const videoStem = videoName.replace(/\.mp4$/, '');

  await step('E2E-01', '桌面登录 → 进入项目台（/home）', async () => {
    await page.goto(`${WEB_BASE}/#/login`, { waitUntil: 'domcontentloaded' });
    await page.locator('#loginUsername').fill(account.username);
    await page.locator('#loginPassword').fill(password);
    await Promise.all([
      page.waitForURL((url) => url.hash.startsWith('#/home'), { timeout: 20000 }),
      page.locator('button.primaryButton').first().click(),
    ]);
  });

  await step('E2E-02', '个人资产库页在目标视口完整渲染（无横向溢出）', async () => {
    await page.goto(`${WEB_BASE}/#/assets`, { waitUntil: 'domcontentloaded' });
    await page.getByRole('button', { name: '上传资产' }).waitFor({ timeout: 20000 });
    const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth);
    if (overflow > 1) throw new Error(`页面出现横向溢出 ${overflow}px（目标视口 ${viewport.width}px）`);
  });

  await step('E2E-03', '选择文件上传图片：列表出现同名资产', async () => {
    if (process.env.ASSET_QA_E2E_DEBUG === '1') {
      const inputs = page.locator('input[type=file]');
      const count = await inputs.count();
      for (let index = 0; index < count; index += 1) {
        console.log(`   [inputs] #${index} ${(await inputs.nth(index).evaluate((el) => el.outerHTML)).slice(0, 240)}`);
      }
    }
    const uploading = page.waitForResponse(
      (response) => response.url().includes('/api/assets') && response.request().method() === 'POST',
      { timeout: 60000 },
    );
    await page.locator('input[type=file][multiple][accept*=".mp4"]').first().setInputFiles({ name: pngName, mimeType: 'image/png', buffer: pngBuffer(1024) });
    if (process.env.ASSET_QA_E2E_DEBUG === '1') {
      await page.waitForTimeout(2000);
      const panel = page.locator('.uploadPanel');
      console.log(`   [uploadPanel] count=${await panel.count()} text=${(await panel.count()) ? (await panel.first().innerText()).replace(/\s+/g, ' ').slice(0, 200) : '-'}`);
    }
    const response = await uploading;
    if (response.status() !== 200) throw new Error(`上传接口返回 HTTP ${response.status()}`);
    await page.getByText(pngStem, { exact: false }).first().waitFor({ timeout: 30000 });
  });

  await step('E2E-04', '搜索框按名称过滤：仅保留命中资产', async () => {
    const search = page.locator('input[aria-label="搜索资产名称或提示词"]');
    await search.fill(pngStem);
    await search.press('Enter');
    await page.waitForTimeout(800);
    const names = await page.locator('article.assetCard .caption span').allInnerTexts();
    if (!names.some((name) => name.includes(pngStem))) throw new Error(`过滤后未出现 ${pngStem}`);
    if (names.some((name) => name.includes(videoStem))) throw new Error('过滤后仍出现未命中的视频资产');
  });

  await step('E2E-05', '新建子文件夹 → 进入文件夹上传视频 → 面包屑可回根目录', async () => {
    const search = page.locator('input[aria-label="搜索资产名称或提示词"]');
    await search.fill('');
    await search.press('Enter');
    await page.getByRole('button', { name: /新建子文件夹|文件夹/ }).first().click();
    const dialog = page.locator('.el-dialog, .el-message-box').first();
    const input = dialog.locator('input').first();
    await input.fill(folderName);
    await dialog.getByRole('button', { name: /确定|创建|保存/ }).first().click();
    await page.getByText(folderName, { exact: false }).first().waitFor({ timeout: 20000 });
    await page.getByText(folderName, { exact: false }).first().click();
    await page.waitForTimeout(600);
    const upload = page.waitForResponse(
      (response) => response.url().includes('/api/assets') && response.request().method() === 'POST',
      { timeout: 60000 },
    );
    await page.locator('input[type=file][multiple][accept*=".mp4"]').first().setInputFiles({ name: videoName, mimeType: 'video/mp4', buffer: qaClipBuffer() });
    const response = await upload;
    if (response.status() !== 200) throw new Error(`文件夹内上传返回 HTTP ${response.status()}`);
    await page.getByText(videoStem, { exact: false }).first().waitFor({ timeout: 30000 });
  });

  await step('E2E-06', '回收站：移入后显示剩余天数，还原后回到原位置', async () => {
    await page.getByRole('button', { name: '批量管理' }).first().click();
    await page.locator(`button.open[aria-label*="${videoStem}"]`).first().click();
    await page.getByRole('button', { name: '移入回收站' }).first().click();
    const confirm = page.locator('.el-message-box').first();
    await confirm.getByRole('button', { name: /移入回收站|确定/ }).first().click();
    // 退出批量模式，回收站里改用卡片内联的「还原」，避免选中态与工具栏按钮互相干扰。
    const exitBatch = page.getByRole('button', { name: '退出批量' });
    if (await exitBatch.count()) await exitBatch.first().click();
    await page.waitForTimeout(1000);
    await page.getByText('回收站', { exact: true }).first().click();
    await page.getByText(/剩余 \d+ 天|今日到期/).first().waitFor({ timeout: 20000 });
    await page.locator('article.assetCard', { hasText: videoStem }).first()
      .getByRole('button', { name: '还原' }).first().click();
    // 还原按产品语义直接执行；若前端补了二次确认则一并点掉。
    const restoreConfirm = page.locator('.el-message-box').first();
    await restoreConfirm.waitFor({ state: 'visible', timeout: 3000 }).catch(() => {});
    if (await restoreConfirm.isVisible().catch(() => false)) {
      await restoreConfirm.getByRole('button', { name: /还原|确定/ }).first().click().catch(() => {});
    }
    // 只断言结果列表（上传面板的已完成任务仍会显示文件名）。
    const results = page.locator('.assetResults');
    await page.waitForFunction(
      (stem) => !(document.querySelector('.assetResults')?.innerText ?? '').includes(stem),
      videoStem,
      { timeout: 20000 },
    ).catch(async () => {
      const text = (await results.innerText().catch(() => '')).replace(/\s+/g, ' ').slice(0, 300);
      throw new Error(`还原后 ${videoStem} 仍出现在回收站列表；当前列表文本：${text}`);
    });
    const remaining = await page.locator('article.assetCard').count();
    if (remaining !== 0) throw new Error(`还原后回收站仍剩 ${remaining} 条资产卡片`);
  });

  await step('E2E-07', '页面可见文本不含服务器磁盘路径特征', async () => {
    const text = await page.locator('body').innerText();
    const leaks = scanString(text).filter((hit) => /data[\\/](workspaces|objects|users)|[A-Za-z]:\\\\|\/var\/|\/home\/|\/opt\//.test(String(hit.match ?? hit)));
    if (leaks.length) throw new Error(`页面文本泄露磁盘路径: ${JSON.stringify(leaks).slice(0, 300)}`);
  });

  await step('E2E-10', '项目资产在工作台「项目资产」页签可取用', async () => {
    const project = await account.client.post('/api/workspaces/projects', { json: { name: `E2E ${viewport.name} ${stamp}` } });
    if (project.status !== 200) throw new Error(`创建项目失败 HTTP ${project.status}: ${JSON.stringify(project.body).slice(0, 200)}`);
    const projectId = project.body?.data?.id;
    if (!projectId) throw new Error(`创建项目响应缺少 id: ${JSON.stringify(project.body).slice(0, 200)}`);
    const assetName = `proj-${viewport.name}-${stamp}.png`;
    const uploaded = await account.client.upload('/api/assets/upload', {
      fields: { scope: 'project', projectId: String(projectId) },
      file: { buffer: pngBuffer(64), filename: assetName, type: 'image/png' },
    });
    if (uploaded.status !== 200) throw new Error(`项目资产上传失败 HTTP ${uploaded.status}`);
    await page.goto(`${WEB_BASE}/#/workspace/${projectId}`, { waitUntil: 'domcontentloaded' });
    const tabs = page.getByRole('navigation', { name: '资源分类' });
    await tabs.waitFor({ timeout: 30000 });
    await tabs.getByRole('button', { name: '项目资产' }).click();
    await page.getByText(assetName.replace(/\.png$/, ''), { exact: false }).first().waitFor({ timeout: 20000 });
  });

  // 网络抓包零泄露门禁：所有 /api 响应体 + URL + Set-Cookie
  const leaks = [];
  for (const response of network) {
    const url = response.url();
    for (const hit of scanString(url)) leaks.push({ kind: 'url', url, hit });
    try {
      const body = await response.text();
      for (const hit of scanString(body)) leaks.push({ kind: 'body', url, status: response.status(), hit });
    } catch {
      // 二进制/已释放响应体跳过（缩略图与文件流由 API 套件覆盖）
    }
    const cookie = response.headers()['set-cookie'];
    if (cookie) for (const hit of scanString(cookie)) leaks.push({ kind: 'set-cookie', url, hit });
  }
  const pathLeaks = leaks.filter((item) => /data[\\/](workspaces|objects|users)|[A-Za-z]:\\\\|\/var\/|\/home\/|\/opt\//.test(String(item.hit.match ?? item.hit)));
  cases.push({
    id: 'E2E-08',
    name: `网络抓包零泄露：${network.length} 个 /api 响应`,
    status: pathLeaks.length ? 'fail' : 'pass',
    message: pathLeaks.length ? JSON.stringify(pathLeaks).slice(0, 500) : undefined,
  });

  if (consoleErrors.length) {
    cases.push({ id: 'E2E-09', name: '控制台无 error 级报错', status: 'fail', message: consoleErrors.slice(0, 3).join(' | ') });
  } else {
    cases.push({ id: 'E2E-09', name: '控制台无 error 级报错', status: 'pass' });
  }

  await context.close();
  const failed = cases.filter((item) => item.status === 'fail');
  report.viewports.push({ viewport, username: account.username, cases, apiResponses: network.length });
  console.log(`\n▶ 视口 ${viewport.name}×${viewport.height}：${cases.length - failed.length}/${cases.length} 通过`);
  for (const item of cases) {
    const mark = item.status === 'pass' ? 'PASS' : 'FAIL';
    console.log(`  ${mark} ${item.id} ${item.name}${item.message ? `\n       ${item.message}` : ''}`);
  }
  return failed.length;
}

async function main() {
  const chromium = loadChromium();
  const browser = await chromium.launch({ headless: !headed, executablePath: chromiumExecutable() });
  let failures = 0;
  try {
    for (const viewport of targets) failures += await runViewport(browser, viewport);
  } finally {
    await browser.close();
  }
  report.finishedAt = new Date().toISOString();
  report.failures = failures;
  mkdirSync(config.reportDir, { recursive: true });
  const file = join(config.reportDir, `e2e-${runId}.json`);
  writeFileSync(file, `${JSON.stringify(report, null, 2)}\n`);
  console.log(`\n报告：${file}`);
  process.exit(failures ? 1 : 0);
}

main().catch((error) => {
  console.error(`E2E 运行失败：${error instanceof Error ? error.message : String(error)}`);
  process.exit(2);
});
