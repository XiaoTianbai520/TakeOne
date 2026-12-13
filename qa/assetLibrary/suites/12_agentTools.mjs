import { execFileSync } from 'node:child_process';
import { existsSync, readdirSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { config } from '../lib/env.mjs';
import { mediaSample } from '../lib/fixtures.mjs';

/**
 * M3「Agent 语义化工具」端到端验收。
 *
 * 关键点：不 Mock 后端、不直连数据库改业务数据——只把「模型」换成
 * `tools/mockLlmServer.mjs`（OpenAI 兼容），让 AgentScope 真实走完
 * 提示词 → tool_call → 工具执行 → 回填 → 结论文本 的完整链路。
 *
 * 前置（缺则整组跳过，不记为后端缺陷）：
 *   ASSET_QA_MOCK_LLM_URL=http://127.0.0.1:4600
 *   ASSET_QA_PG_JDBC_JAR 或 ~/.m2 下的 postgresql 驱动（用于写入模型供应商配置）
 */

const providerId = 'qa_mock_llm';
const modelId = 'qa-mock-llm';
const mockUrl = (process.env.ASSET_QA_MOCK_LLM_URL ?? '').replace(/\/+$/, '');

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

/** 写入一条指向本地 Mock LLM 的用户级供应商配置（仅测试环境，配置本身仍由后端读取与校验）。 */
function seedProvider(userId) {
  const jar = resolvePgJar();
  const tool = join(import.meta.dirname, '..', 'tools', 'seedLanguageProvider.java');
  const models = JSON.stringify([{ id: modelId, contextWindow: 32000, maxOutputTokens: 4096 }]);
  execFileSync(
    'java',
    ['-cp', jar, tool, config.dbUrl, config.dbUser, config.dbPassword, String(userId), providerId, 'QA Mock LLM', `${mockUrl}/v1`, 'qa-local-key', models],
    // 沙箱内 Node 无法通过管道捕获子进程输出（EPERM），结果靠退出码判断。
    { stdio: 'ignore', timeout: 60000 },
  );
}

async function mockLast() {
  const res = await fetch(`${mockUrl}/last`, { signal: AbortSignal.timeout(5000) });
  return await res.json();
}

async function mockReady() {
  if (!mockUrl) return false;
  try {
    const res = await fetch(`${mockUrl}/health`, { signal: AbortSignal.timeout(3000) });
    return res.ok;
  } catch {
    return false;
  }
}

export default {
  id: 'agent',
  title: 'Agent 语义化工具端到端',

  async setup(ctx) {
    ctx.state.llmReady = await mockReady();
    if (!ctx.state.llmReady) return;

    const sample = mediaSample('image');
    const uploaded = await ctx.clients.owner.upload('/api/assets/upload', {
      fields: { scope: 'project', projectId: String(ctx.projectId) },
      file: { ...sample, filename: `qa_agent_role_${ctx.runId}.png` },
    });
    const asset = uploaded.body.data;
    ctx.state.agentAssetId = asset.id;
    ctx.state.agentUserId = asset.createdBy;

    // 标签走独立资源：「角色」是 5 大预设标签之一，直接取预设标签 id（预设标签禁止改删，见 TAG-05/06）。
    const tags = await ctx.clients.owner.get('/api/assets/tags', {
      query: { scope: 'project', projectId: ctx.projectId },
    });
    const roleTag = (tags.body?.data ?? []).find((item) => item.name === '角色');
    if (!roleTag) throw new Error('预设标签「角色」应存在于标签列表');
    ctx.state.agentTagId = roleTag.id;
    const tagged = await ctx.clients.owner.patch(`/api/assets/${asset.id}`, {
      json: { tagIds: [roleTag.id] },
    });
    if (!(tagged.status === 200 && tagged.body?.code === 200)) {
      throw new Error(`资产打标签失败：HTTP ${tagged.status} ${String(tagged.text).slice(0, 200)}`);
    }
    if (!existsSync(resolvePgJar())) return;
    seedProvider(asset.createdBy);
  },

  define(test) {
    /** 统一发起一次 Agent 对话并取回 NDJSON 全文。 */
    async function chat(ctx, prompt, extra = {}) {
      const res = await ctx.clients.owner.call('POST', '/api/agent', {
        json: { projectId: ctx.projectId, prompt, providerId, modelId, ...extra },
        timeoutMs: 180000,
        label: `Agent 对话：${prompt.slice(0, 16)}`,
      });
      if (process.env.ASSET_QA_DUMP_AGENT === '1') {
        const { writeFileSync, mkdirSync } = await import('node:fs');
        const dir = join(import.meta.dirname, '..', 'reports');
        mkdirSync(dir, { recursive: true });
        writeFileSync(join(dir, `agent_dump_${String(prompt.length)}_${Buffer.from(prompt).toString('hex').slice(0, 8)}.txt`), res.text ?? '', 'utf8');
      }
      return res;
    }

    test('AGT-01', '工具 schema 全量下发且为语义化工具（无物理路径类工具）', 'P0', async (ctx, assert) => {
      if (!ctx.state.llmReady) assert.skip('未配置 ASSET_QA_MOCK_LLM_URL，无法驱动 Agent 链路');
      if (!existsSync(resolvePgJar())) assert.skip('未找到 postgresql JDBC 驱动，无法写入模型供应商配置');
      const res = await chat(ctx, '请简单介绍一下你自己');
      assert.status(res, 200, 'Agent 对话应以 200 建立 NDJSON 流');
      const last = await mockLast();
      const names = Array.isArray(last?.toolNames) ? last.toolNames : [];
      for (const tool of ['searchAssets', 'manageAsset', 'listDocuments', 'readDocument', 'createDocument', 'editDocument']) {
        assert.ok(names.includes(tool), `工具应下发 ${tool}，实际：${names.join(',')}`);
      }
      for (const legacy of ['readFile', 'writeFile', 'listDirectory', 'readWorkspaceFile', 'getAssetPath']) {
        assert.ok(!names.includes(legacy), `不应下发物理路径类工具 ${legacy}`);
      }
      assert.ok(res.text.includes('content_block') || res.text.includes('text') || res.text.length > 0, 'NDJSON 应有事件输出');
    });

    test('AGT-02', '仅凭 projectId 按标签检索资产并返回真实结果', 'P0', async (ctx, assert) => {
      if (!ctx.state.llmReady) assert.skip('未配置 ASSET_QA_MOCK_LLM_URL，无法驱动 Agent 链路');
      const res = await chat(ctx, '请检索角色标签的图片资产');
      assert.status(res, 200, 'Agent 检索对话应 200');
      assert.ok(res.text.includes('searchAssets'), 'NDJSON 中应出现 searchAssets 工具调用事件');
      const name = `qa_agent_role_${ctx.runId}`;
      assert.ok(res.text.includes(name), '工具结果应命中带「角色」标签的资产');
      assert.ok(res.text.includes(ctx.state.agentAssetId), '工具结果应含 assetId');
      const last = await mockLast();
      const serialized = JSON.stringify(last);
      assert.ok(!/data[\\/]+objects/i.test(serialized), '模型入参不应出现对象存储物理路径');
      assert.ok(!/[A-Za-z]:\\\\/.test(serialized), '模型入参不应出现 Windows 绝对路径');
    });

    test('AGT-03', 'Agent 新建文档写库成功（createDocument）', 'P0', async (ctx, assert) => {
      if (!ctx.state.llmReady) assert.skip('未配置 ASSET_QA_MOCK_LLM_URL，无法驱动 Agent 链路');
      const title = `QA Agent 剧本 ${ctx.runId}`;
      const res = await chat(ctx, `请新建文档，标题「${title}」`);
      assert.status(res, 200, 'Agent 建文档对话应 200');
      assert.ok(res.text.includes('createDocument'), 'NDJSON 中应出现 createDocument 工具调用');
      const list = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`);
      const docs = list.body?.data ?? [];
      const hit = docs.find((doc) => doc.title === title);
      assert.ok(hit, `文档应已落库：${JSON.stringify(docs.map((doc) => doc.title))}`);
      ctx.state.agentDocId = hit.id;
    });

    test('AGT-04', 'Agent 基于 revision 乐观锁编辑文档（readDocument → editDocument）', 'P0', async (ctx, assert) => {
      if (!ctx.state.llmReady) assert.skip('未配置 ASSET_QA_MOCK_LLM_URL，无法驱动 Agent 链路');
      const docId = ctx.state.agentDocId;
      assert.ok(docId, '前置 AGT-03 未产出文档');
      const before = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents/${docId}`);
      const beforeRevision = before.body?.data?.revision;
      const res = await chat(ctx, `请编辑文档 ${docId}，把「夜雨。」改成「暴雨。」`);
      assert.status(res, 200, 'Agent 编辑对话应 200');
      assert.ok(res.text.includes('readDocument'), '应先读取文档以取得 revision');
      assert.ok(res.text.includes('editDocument'), '应发起 editDocument 工具调用');
      const after = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents/${docId}`);
      const content = String(after.body?.data?.content ?? '');
      assert.ok(content.includes('暴雨。'), '文档正文应被 Agent 修改');
      assert.ok(!content.includes('夜雨。'), '原文片段应已被替换');
      assert.ok(after.body?.data?.revision && after.body.data.revision !== beforeRevision, 'revision 应随编辑变化');
    });

    test('AGT-05', 'readOnly:true 时查询类工具可用、写类工具被拦截且零副作用', 'P0', async (ctx, assert) => {
      if (!ctx.state.llmReady) assert.skip('未配置 ASSET_QA_MOCK_LLM_URL，无法驱动 Agent 链路');
      const title = `QA 只读拦截 ${ctx.runId}`;
      const blocked = await chat(ctx, `请新建文档，标题「${title}」`, { readOnly: true });
      assert.status(blocked, 200, '只读模式对话仍应以 200 建立流');
      assert.ok(blocked.text.includes('createDocument'), '只读模式仍应尝试调用 createDocument 以验证拦截');
      const last = await mockLast();
      assert.ok(JSON.stringify(last).includes('只读'), `工具错误应透传「只读」提示：${JSON.stringify(last).slice(0, 400)}`);
      const list = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`);
      const docs = list.body?.data ?? [];
      assert.ok(!docs.some((doc) => doc.title === title), '只读模式下不应真的创建文档');

      const search = await chat(ctx, '请检索角色标签的图片资产', { readOnly: true });
      assert.status(search, 200, '只读模式检索对话应 200');
      assert.ok(search.text.includes('searchAssets'), '只读模式应允许 searchAssets');
      assert.ok(search.text.includes(ctx.state.agentAssetId), '只读模式检索应返回真实资产');
      assert.ok(!search.text.includes('只读模式下仅允许查询'), '查询类工具不应被误拦截');
    });
  },
};
