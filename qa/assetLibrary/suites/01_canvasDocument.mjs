/**
 * CAN-* / DOC-*：画布与文档 CRUD、SHA-256 revision 乐观锁（409 ESTALE）、
 * 最后 1 张画布禁止删除（400 LAST_CANVAS_FORBIDDEN）、文档全文检索。
 */
const REVISION_RE = /^[0-9a-f]{64}$/;

export default {
  id: 'canvas',
  title: '画布与文档',

  define(test) {
    test('CAN-01', '新建项目自带默认画布「画布 1」且列表字段完整', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases`);
      const list = assert.data(res, '画布列表');
      assert.ok(Array.isArray(list), `画布列表应为数组，实际 ${JSON.stringify(list)}`);
      assert.gte(list.length, 1, `新建项目应自带 1 张默认画布（Spec v1.1.0 §4.1），实际 ${JSON.stringify(list)}`);
      assert.eq(list[0].name, '画布 1', '默认画布名称应为「画布 1」');
      const first = list[0];
      assert.match(first.revision, REVISION_RE, '画布 revision 应为 64 位小写 hex');
      assert.eq(typeof first.name, 'string', '画布应带 name');
      assert.eq(first.projectId, ctx.projectId, '默认画布应归属当前项目');
      ctx.state.defaultCanvasId = first.id;
    });

    test('CAN-02', '创建画布并读取详情', 'P0', async (ctx, assert) => {
      const created = await ctx.clients.owner.post(`/api/projects/${ctx.projectId}/canvases`, {
        json: { name: `qa_canvas_${ctx.runId}`, initialContent: { nodes: [], edges: [] } },
      });
      const canvas = assert.data(created, '创建画布');
      ctx.state.canvasId = canvas.id;
      assert.match(canvas.revision, REVISION_RE, '新画布 revision');
      assert.eq(canvas.name, `qa_canvas_${ctx.runId}`, '画布名称');
      assert.eq(canvas.projectId, ctx.projectId, '画布归属项目');

      const detail = await ctx.clients.editor.get(`/api/projects/${ctx.projectId}/canvases/${canvas.id}`);
      const body = assert.data(detail, '读取画布详情');
      assert.eq(body.revision, canvas.revision, '详情 revision 应与创建时一致');
      assert.ok(body.content && typeof body.content === 'object', '详情应返回 content 对象');
    });

    test('CAN-03', '保存画布成功并刷新 revision', 'P0', async (ctx, assert) => {
      const before = assert.data(
        await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`),
        '读取画布',
      );
      const saved = assert.data(
        await ctx.clients.owner.put(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`, {
          json: { content: { nodes: [{ id: 'n1', type: 'textNode' }], edges: [] }, expectedRevision: before.revision },
        }),
        '保存画布',
      );
      assert.match(saved.revision, REVISION_RE, '保存后 revision');
      assert.ne(saved.revision, before.revision, '保存后 revision 必须变化');
      ctx.state.canvasRevision = saved.revision;

      const reread = assert.data(
        await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`),
        '重新读取画布',
      );
      assert.eq(reread.content.nodes.length, 1, '保存后内容应生效');
    });

    test('CAN-04', '过期 revision 保存返回 409 ESTALE', 'P0', async (ctx, assert) => {
      const stale = await ctx.clients.owner.put(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`, {
        json: { content: { nodes: [] }, expectedRevision: 'a'.repeat(64) },
      });
      assert.status(stale, 409, '过期 revision 保存');
      assert.code(stale, 'ESTALE', '过期 revision 保存');
    });

    test('CAN-05', '并发双击保存：第二次同 revision 请求返回 409 ESTALE', 'P0', async (ctx, assert) => {
      const current = assert.data(
        await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`),
        '读取画布',
      );
      const [first, second] = await Promise.all([
        ctx.clients.owner.put(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`, {
          json: { content: { nodes: [{ id: 'a' }] }, expectedRevision: current.revision },
        }),
        ctx.clients.owner.put(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`, {
          json: { content: { nodes: [{ id: 'b' }] }, expectedRevision: current.revision },
        }),
      ]);
      const statuses = [first.status, second.status].sort();
      assert.ok(
        statuses[0] === 200 && statuses[1] === 409,
        `同一 revision 的两次保存应一成一败，实际 ${statuses.join('/')} ${second.text?.slice(0, 200)}`,
      );
    });

    test('CAN-06', '缺少 expectedRevision 返回 400', 'P1', async (ctx, assert) => {
      const res = await ctx.clients.owner.put(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`, {
        json: { content: { nodes: [] } },
      });
      assert.status(res, 400, '缺少 expectedRevision');
    });

    test('CAN-07', '重命名画布 / 重名返回 409 EEXIST', 'P1', async (ctx, assert) => {
      const renamed = await ctx.clients.owner.patch(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`, {
        json: { name: `qa_canvas_renamed_${ctx.runId}` },
      });
      assert.status(renamed, 200, '重命名画布');
      const dup = await ctx.clients.owner.post(`/api/projects/${ctx.projectId}/canvases`, {
        json: { name: `qa_canvas_renamed_${ctx.runId}` },
      });
      assert.status(dup, 409, '创建同名画布');
      assert.code(dup, 'EEXIST', '创建同名画布');
    });

    test('CAN-08', '复制画布生成副本且内容一致', 'P1', async (ctx, assert) => {
      const copy = await ctx.clients.owner.post(
        `/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}/duplicate`,
      );
      const duplicated = assert.data(copy, '复制画布');
      assert.ne(duplicated.id, ctx.state.canvasId, '副本 id 必须不同');
      assert.match(duplicated.name, /副本/, `副本命名应带「副本」标识，实际 ${duplicated.name}`);
      const original = assert.data(
        await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${ctx.state.canvasId}`),
        '读取原画布',
      );
      const clone = assert.data(
        await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/canvases/${duplicated.id}`),
        '读取副本',
      );
      assert.eq(JSON.stringify(clone.content), JSON.stringify(original.content), '副本内容应与原画布一致');
      ctx.state.copyCanvasId = duplicated.id;
    });

    test('CAN-09', '最后 1 张画布禁止删除：400 LAST_CANVAS_FORBIDDEN', 'P0', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const pid = ctx.projectId;
      // 清理到只剩 1 张
      let list = assert.data(await owner.get(`/api/projects/${pid}/canvases`), '列出画布');
      while (list.length > 1) {
        const victim = list[list.length - 1];
        const res = await owner.delete(`/api/projects/${pid}/canvases/${victim.id}`);
        assert.status(res, 200, `删除多余画布 ${victim.name}`);
        list = assert.data(await owner.get(`/api/projects/${pid}/canvases`), '列出画布');
      }
      assert.eq(list.length, 1, '清理后应只剩 1 张画布');

      const forbidden = await owner.delete(`/api/projects/${pid}/canvases/${list[0].id}`);
      assert.status(forbidden, 400, '删除最后一张画布');
      assert.code(forbidden, 'LAST_CANVAS_FORBIDDEN', '删除最后一张画布');

      const still = assert.data(await owner.get(`/api/projects/${pid}/canvases`), '删除失败后列出画布');
      assert.eq(still.length, 1, '删除被拒后画布数量不应变化');
    });

    test('CAN-10', '删除非最后一张画布成功；不存在的画布 404 ENOENT', 'P1', async (ctx, assert) => {
      const { owner } = ctx.clients;
      const pid = ctx.projectId;
      const created = assert.data(await owner.post(`/api/projects/${pid}/canvases`, { json: {} }), '创建画布');
      const removed = await owner.delete(`/api/projects/${pid}/canvases/${created.id}`);
      assert.status(removed, 200, '删除刚创建的画布');
      const missing = await owner.delete(`/api/projects/${pid}/canvases/${created.id}`);
      assert.status(missing, 404, '重复删除画布');
      const missingGet = await owner.get(`/api/projects/${pid}/canvases/${created.id}`);
      assert.status(missingGet, 404, '读取已删除画布');
      assert.code(missingGet, 'ENOENT', '读取已删除画布');
    });

    test('DOC-01', '创建文档并读取详情', 'P0', async (ctx, assert) => {
      const created = await ctx.clients.owner.post(`/api/projects/${ctx.projectId}/documents`, {
        json: { title: `qa_doc_${ctx.runId}`, docType: 'markdown', content: '# 第一章\n资产库验收' },
      });
      const doc = assert.data(created, '创建文档');
      ctx.state.docId = doc.id;
      ctx.state.docRevision = doc.revision;
      assert.match(doc.revision, REVISION_RE, '文档 revision 格式');
      const detail = assert.data(
        await ctx.clients.editor.get(`/api/projects/${ctx.projectId}/documents/${doc.id}`),
        '读取文档',
      );
      assert.match(detail.content, /资产库验收/, '文档内容应原样返回');
    });

    test('DOC-02', '文档全文检索命中标题', 'P0', async (ctx, assert) => {
      const res = await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`, {
        query: { query: ctx.runId },
      });
      const list = assert.data(res, '文档检索');
      const ids = list.map((item) => item.id);
      assert.includes(ids, ctx.state.docId, '检索结果应包含刚创建的文档');
      const miss = assert.data(
        await ctx.clients.owner.get(`/api/projects/${ctx.projectId}/documents`, {
          query: { query: `不存在关键词_${ctx.runId}` },
        }),
        '无命中检索',
      );
      assert.excludes(miss.map((item) => item.id), ctx.state.docId, '无关关键词不应命中');
    });

    test('DOC-03', '保存文档 / 过期 revision 409 ESTALE', 'P0', async (ctx, assert) => {
      const saved = assert.data(
        await ctx.clients.owner.put(`/api/projects/${ctx.projectId}/documents/${ctx.state.docId}`, {
          json: { content: '# 修改后', expectedRevision: ctx.state.docRevision },
        }),
        '保存文档',
      );
      assert.ne(saved.revision, ctx.state.docRevision, '保存后 revision 应变化');
      const stale = await ctx.clients.owner.put(`/api/projects/${ctx.projectId}/documents/${ctx.state.docId}`, {
        json: { content: '# 旧客户端', expectedRevision: ctx.state.docRevision },
      });
      assert.status(stale, 409, '过期 revision 保存文档');
      assert.code(stale, 'ESTALE', '过期 revision 保存文档');
    });

    test('DOC-04', '文档重名 409 EEXIST / 重命名成功 / 删除后 404', 'P1', async (ctx, assert) => {
      const pid = ctx.projectId;
      const dup = await ctx.clients.owner.post(`/api/projects/${pid}/documents`, {
        json: { title: `qa_doc_${ctx.runId}`, docType: 'text', content: 'dup' },
      });
      assert.status(dup, 409, '创建同名文档');
      assert.code(dup, 'EEXIST', '创建同名文档');

      const renamed = await ctx.clients.owner.patch(`/api/projects/${pid}/documents/${ctx.state.docId}`, {
        json: { title: `qa_doc_renamed_${ctx.runId}` },
      });
      assert.status(renamed, 200, '重命名文档');

      const removed = await ctx.clients.owner.delete(`/api/projects/${pid}/documents/${ctx.state.docId}`);
      assert.status(removed, 200, '删除文档');
      const after = await ctx.clients.owner.get(`/api/projects/${pid}/documents/${ctx.state.docId}`);
      assert.status(after, 404, '读取已删除文档');
    });

    test('DOC-05', '空标题 / 非法 docType 返回 400', 'P2', async (ctx, assert) => {
      const empty = await ctx.clients.owner.post(`/api/projects/${ctx.projectId}/documents`, {
        json: { title: '   ', docType: 'markdown', content: 'x' },
      });
      assert.status(empty, 400, '空标题');
      const badType = await ctx.clients.owner.post(`/api/projects/${ctx.projectId}/documents`, {
        json: { title: `qa_bad_${ctx.runId}`, docType: 'pdf', content: 'x' },
      });
      assert.status(badType, 400, '非法 docType');
    });
  },
};
