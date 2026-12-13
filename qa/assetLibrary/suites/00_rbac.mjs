import { mediaSample } from '../lib/fixtures.mjs';
import { users } from '../lib/env.mjs';

/**
 * RBAC-*：安全与权限矩阵（红线）。
 * 覆盖：未登录 401 全接口、跨用户 403、非项目成员 403、项目回收站彻底删除角色门禁。
 */

function endpointTable(ctx) {
  const projectId = ctx.projectId;
  const assetId = ctx.state.otherAssetId ?? '00000000-0000-0000-0000-000000000000';
  const folderId = ctx.state.otherFolderId ?? '00000000-0000-0000-0000-000000000000';
  const tagId = ctx.state.otherTagId ?? '00000000-0000-0000-0000-000000000000';
  const canvasId = ctx.state.canvasId ?? '00000000-0000-0000-0000-000000000000';
  const docId = ctx.state.docId ?? '00000000-0000-0000-0000-000000000000';
  return [
    { method: 'GET', path: '/api/assets', query: { scope: 'personal' } },
    { method: 'POST', path: '/api/assets/upload', form: true },
    { method: 'GET', path: `/api/assets/${assetId}` },
    { method: 'PATCH', path: `/api/assets/${assetId}` },
    { method: 'GET', path: `/api/assets/${assetId}/content` },
    { method: 'GET', path: `/api/assets/${assetId}/thumbnail` },
    { method: 'POST', path: `/api/assets/${assetId}/transfer` },
    { method: 'POST', path: '/api/assets/batch' },
    { method: 'POST', path: '/api/assets/checkRefs' },
    { method: 'DELETE', path: `/api/assets/${assetId}` },
    { method: 'GET', path: '/api/assets/trash', query: { scope: 'personal' } },
    { method: 'POST', path: '/api/assets/trash/restore' },
    { method: 'DELETE', path: '/api/assets/trash' },
    { method: 'GET', path: '/api/assets/folders', query: { scope: 'personal' } },
    { method: 'POST', path: '/api/assets/folders' },
    { method: 'PATCH', path: `/api/assets/folders/${folderId}` },
    { method: 'DELETE', path: `/api/assets/folders/${folderId}`, query: { mode: 'dissolve' } },
    { method: 'GET', path: '/api/assets/tags', query: { scope: 'personal' } },
    { method: 'POST', path: '/api/assets/tags' },
    { method: 'PATCH', path: `/api/assets/tags/${tagId}` },
    { method: 'DELETE', path: `/api/assets/tags/${tagId}` },
    { method: 'GET', path: `/api/projects/${projectId}/canvases` },
    { method: 'POST', path: `/api/projects/${projectId}/canvases` },
    { method: 'GET', path: `/api/projects/${projectId}/canvases/${canvasId}` },
    { method: 'PUT', path: `/api/projects/${projectId}/canvases/${canvasId}` },
    { method: 'PATCH', path: `/api/projects/${projectId}/canvases/${canvasId}` },
    { method: 'POST', path: `/api/projects/${projectId}/canvases/${canvasId}/duplicate` },
    { method: 'DELETE', path: `/api/projects/${projectId}/canvases/${canvasId}` },
    { method: 'GET', path: `/api/projects/${projectId}/documents` },
    { method: 'POST', path: `/api/projects/${projectId}/documents` },
    { method: 'GET', path: `/api/projects/${projectId}/documents/${docId}` },
    { method: 'PUT', path: `/api/projects/${projectId}/documents/${docId}` },
    { method: 'PATCH', path: `/api/projects/${projectId}/documents/${docId}` },
    { method: 'DELETE', path: `/api/projects/${projectId}/documents/${docId}` },
  ];
}

export default {
  id: 'rbac',
  title: '安全与权限矩阵',

  async setup(ctx) {
    const { other, owner } = ctx.clients;

    const asset = await other.upload('/api/assets/upload', {
      fields: { scope: 'personal', name: `qa_other_asset_${ctx.runId}` },
      file: { ...mediaSample('image') },
      label: 'other 上传个人资产',
    });
    ctx.state.otherAssetId = asset.body?.data?.id;

    const folder = await other.post('/api/assets/folders', {
      json: { scope: 'personal', name: `qa_other_folder_${ctx.runId}` },
      label: 'other 建文件夹',
    });
    ctx.state.otherFolderId = folder.body?.data?.id;

    const tag = await other.post('/api/assets/tags', {
      json: { scope: 'personal', name: `qa_other_tag_${ctx.runId}`, color: '#123456' },
      label: 'other 建标签',
    });
    ctx.state.otherTagId = tag.body?.data?.id;

    const canvases = await owner.get(`/api/projects/${ctx.projectId}/canvases`, { label: 'owner 列出画布' });
    ctx.state.canvasId = canvases.body?.data?.[0]?.id;

    const docs = await owner.post(`/api/projects/${ctx.projectId}/documents`, {
      json: { title: `qa_rbac_doc_${ctx.runId}`, docType: 'markdown', content: '# rbac' },
      label: 'owner 建文档',
    });
    ctx.state.docId = docs.body?.data?.id;
  },

  define(test) {
    // ---- 未登录 ----
    test('RBAC-01', '未登录访问全部 M1 接口均返回 401 UNAUTHENTICATED', 'P0', async (ctx, assert) => {
      const anon = ctx.clients.anon;
      anon.clearSession();
      const endpoints = endpointTable(ctx);
      assert.ok(endpoints.length >= 33, `接口矩阵条目过少：${endpoints.length}`);
      const failures = [];
      for (const item of endpoints) {
        let res;
        if (item.form) {
          res = await anon.upload(item.path, {
            fields: { scope: 'personal' },
            file: { ...mediaSample('image') },
            query: item.query,
            label: `401 ${item.method} ${item.path}`,
          });
        } else {
          res = await anon.call(item.method, item.path, {
            query: item.query,
            json: item.method === 'GET' || item.method === 'DELETE' ? undefined : {},
            label: `401 ${item.method} ${item.path}`,
          });
        }
        if (res.status !== 401 || res.body?.data?.code !== 'UNAUTHENTICATED') {
          failures.push(`${item.method} ${item.path} -> ${res.status} ${res.text?.slice(0, 120)}`);
        }
      }
      assert.eq(failures.length, 0, `未登录接口未返回 401：\n    ${failures.join('\n    ')}`);
    });

    test('RBAC-02', '伪造会话 Cookie 返回 401 且不下发业务数据', 'P0', async (ctx, assert) => {
      const anon = ctx.clients.anon;
      anon.clearSession();
      anon.cookie = 'takeOneSession=forged-session-token-value';
      const res = await anon.get('/api/assets', { query: { scope: 'personal' }, label: '伪造 cookie' });
      anon.clearSession();
      assert.status(res, 401, '伪造会话');
      assert.code(res, 'UNAUTHENTICATED', '伪造会话');
      assert.eq(res.body?.data?.code, 'UNAUTHENTICATED', '错误体不应包含数据');
    });

    // ---- 跨用户个人资产库 ----
    test('RBAC-03', '跨用户访问他人个人资产：详情/内容/缩略图/改名/删除全部 403', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const assetId = ctx.state.otherAssetId;
      assert.ok(assetId, 'other 资产夹具缺失');

      const probes = [
        ['GET', `/api/assets/${assetId}`],
        ['PATCH', `/api/assets/${assetId}`, { name: 'hijack' }],
        ['DELETE', `/api/assets/${assetId}`],
        ['POST', `/api/assets/${assetId}/transfer`, { targetScope: 'project', targetProjectId: ctx.projectId }],
      ];
      for (const [method, path, json] of probes) {
        const res = await owner.call(method, path, { json, label: `越权 ${method} ${path}` });
        assert.status(res, 403, `越权 ${method} ${path}`);
        assert.code(res, 'FORBIDDEN_ROLE', `越权 ${method} ${path}`);
      }

      const content = await owner.raw(`/api/assets/${assetId}/content`);
      assert.status(content, 403, '越权读取内容');
      assert.ok(content.buffer.length < 4096, `越权读取不应返回文件字节，实际 ${content.buffer.length} 字节`);
    });

    test('RBAC-04', '跨用户访问他人文件夹与标签返回 403', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const folderPatch = await owner.patch(`/api/assets/folders/${ctx.state.otherFolderId}`, {
        json: { name: 'hijack' },
        label: '越权改他人文件夹',
      });
      assert.status(folderPatch, 403, '越权改他人文件夹');
      const folderDelete = await owner.delete(`/api/assets/folders/${ctx.state.otherFolderId}`, {
        query: { mode: 'dissolve' },
        label: '越权删他人文件夹',
      });
      assert.status(folderDelete, 403, '越权删他人文件夹');
      const tagPatch = await owner.patch(`/api/assets/tags/${ctx.state.otherTagId}`, {
        json: { name: 'hijack' },
        label: '越权改他人标签',
      });
      assert.status(tagPatch, 403, '越权改他人标签');
      const tagDelete = await owner.delete(`/api/assets/tags/${ctx.state.otherTagId}`, { label: '越权删他人标签' });
      assert.status(tagDelete, 403, '越权删他人标签');
    });

    test('RBAC-05', '跨用户上传到他人文件夹/引用他人标签被拒绝', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const res = await owner.upload('/api/assets/upload', {
        fields: { scope: 'personal', folderId: ctx.state.otherFolderId, tagIds: ctx.state.otherTagId },
        file: { ...mediaSample('image') },
        label: '越权使用他人文件夹/标签',
      });
      assert.ok([400, 403, 404].includes(res.status), `期望 400/403/404，实际 ${res.status} ${res.text?.slice(0, 200)}`);
    });

    // ---- 非项目成员 ----
    test('RBAC-06', '非项目成员访问项目画布/文档/资产/文件夹/标签全部 403', 'P0', async (ctx, assert) => {
      const { stranger } = ctx.clients;
      const pid = ctx.projectId;
      const probes = [
        ['GET', `/api/projects/${pid}/canvases`, undefined],
        ['GET', `/api/projects/${pid}/documents`, undefined],
        ['GET', '/api/assets', { scope: 'project', projectId: pid }],
        ['GET', '/api/assets/folders', { scope: 'project', projectId: pid }],
        ['GET', '/api/assets/tags', { scope: 'project', projectId: pid }],
        ['GET', '/api/assets/trash', { scope: 'project', projectId: pid }],
        ['POST', '/api/assets/checkRefs', { projectId: pid, assetIds: ['00000000-0000-0000-0000-000000000000'] }],
      ];
      for (const [method, path, queryOrBody] of probes) {
        const isQuery = method === 'GET';
        const res = await stranger.call(method, path, {
          query: isQuery ? queryOrBody : undefined,
          json: isQuery ? undefined : queryOrBody,
          label: `非成员 ${method} ${path}`,
        });
        assert.status(res, 403, `非成员 ${method} ${path}`);
        assert.code(res, 'FORBIDDEN_ROLE', `非成员 ${method} ${path}`);
      }
    });

    test('RBAC-07', '非成员向项目上传资产 / 建文件夹 / 建标签 全部 403', 'P0', async (ctx, assert) => {
      const { stranger } = ctx.clients;
      const pid = ctx.projectId;
      const upload = await stranger.upload('/api/assets/upload', {
        fields: { scope: 'project', projectId: pid },
        file: { ...mediaSample('image') },
        label: '非成员上传项目资产',
      });
      assert.status(upload, 403, '非成员上传项目资产');
      const folder = await stranger.post('/api/assets/folders', {
        json: { scope: 'project', projectId: pid, name: `qa_stranger_${ctx.runId}` },
        label: '非成员建项目文件夹',
      });
      assert.status(folder, 403, '非成员建项目文件夹');
      const tag = await stranger.post('/api/assets/tags', {
        json: { scope: 'project', projectId: pid, name: `qa_stranger_tag_${ctx.runId}` },
        label: '非成员建项目标签',
      });
      assert.status(tag, 403, '非成员建项目标签');
      const canvas = await stranger.post(`/api/projects/${pid}/canvases`, {
        json: { name: 'hijack' },
        label: '非成员建画布',
      });
      assert.status(canvas, 403, '非成员建画布');
    });

    // ---- 项目回收站彻底删除的角色门禁 ----
    test('RBAC-08', '项目回收站彻底删除：editor 403，owner/manager 允许', 'P0', async (ctx, assert) => {
      const { owner, manager, editor } = ctx.clients;
      const pid = ctx.projectId;

      const makeTrashedAsset = async (who, label) => {
        const up = await who.upload('/api/assets/upload', {
          fields: { scope: 'project', projectId: pid, name: `qa_${label}_${ctx.runId}` },
          file: { ...mediaSample('image') },
          label: `${label} 上传项目资产`,
        });
        assert.status(up, 200, `${label} 上传项目资产`);
        const id = up.body.data.id;
        const del = await who.delete(`/api/assets/${id}`, { label: `${label} 软删除` });
        assert.status(del, 200, `${label} 软删除`);
        return id;
      };

      const editorAsset = await makeTrashedAsset(editor, 'editor');
      const editorPurge = await editor.delete('/api/assets/trash', {
        json: { scope: 'project', projectId: pid, assetIds: [editorAsset] },
        label: 'editor 彻底删除',
      });
      assert.status(editorPurge, 403, 'editor 彻底删除项目回收站');
      assert.code(editorPurge, 'FORBIDDEN_ROLE', 'editor 彻底删除项目回收站');

      const strangerPurge = await ctx.clients.stranger.delete('/api/assets/trash', {
        json: { scope: 'project', projectId: pid, assetIds: [editorAsset] },
        label: 'stranger 彻底删除',
      });
      assert.status(strangerPurge, 403, 'stranger 彻底删除项目回收站');

      const ownerPurge = await owner.delete('/api/assets/trash', {
        json: { scope: 'project', projectId: pid, assetIds: [editorAsset] },
        label: 'owner 彻底删除',
      });
      assert.status(ownerPurge, 200, 'owner 彻底删除项目回收站');
      assert.eq(ownerPurge.body.data.deletedCount, 1, 'owner 彻底删除计数');

      const managerAsset = await makeTrashedAsset(manager, 'manager');
      const managerPurge = await manager.delete('/api/assets/trash', {
        json: { scope: 'project', projectId: pid, assetIds: [managerAsset] },
        label: 'manager 彻底删除',
      });
      assert.status(managerPurge, 200, 'manager 彻底删除项目回收站');
      assert.eq(managerPurge.body.data.deletedCount, 1, 'manager 彻底删除计数');
    });

    test('RBAC-09', 'editor 可创作但不可改项目归属（回收站/成员管理红线）', 'P1', async (ctx, assert) => {
      const { editor } = ctx.clients;
      const up = await editor.upload('/api/assets/upload', {
        fields: { scope: 'project', projectId: ctx.projectId, name: `qa_editor_ok_${ctx.runId}` },
        file: { ...mediaSample('image') },
        label: 'editor 上传项目资产（应允许）',
      });
      assert.status(up, 200, 'editor 上传项目资产');
      const addMember = await editor.post(`/api/workspaces/projects/${ctx.projectId}/members`, {
        json: { username: users.stranger, role: 'editor' },
        label: 'editor 拉人',
      });
      assert.status(addMember, 403, 'editor 拉人');
    });
  },
};
