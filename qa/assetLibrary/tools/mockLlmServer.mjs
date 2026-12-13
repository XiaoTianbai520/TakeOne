#!/usr/bin/env node
/**
 * QA 专用「OpenAI 兼容」Mock LLM（仅本地测试用，不参与业务代码）。
 *
 * 目的：让 /api/agent 的 AgentScope 调用链在无外网、无真实模型密钥的条件下跑通，
 * 并可按提示词剧本返回指定 tool_call，从而端到端验证 Agent 语义化工具。
 *
 * 支持：
 *   GET  /health                 -> {"ok":true}
 *   GET  /last                   -> 最近一次收到的请求体（用于断言工具 schema 已下发）
 *   POST /v1/chat/completions    -> 流式（SSE）或非流式补全
 *   POST /chat/completions       -> 同上（baseUrl 不带 /v1 时）
 *
 * 剧本（按最后一条用户消息判定）：
 *   - 含「检索」/「搜索」：首轮返回 searchAssets 工具调用，工具结果回传后返回结论文本
 *   - 含「新建文档」：返回 createDocument 工具调用
 *   - 含「编辑文档 <docId>」：先 readDocument 取 revision，再 editDocument 精确替换
 *   - 其它：直接返回固定文本
 */
import http from 'node:http';

const port = Number(process.env.ASSET_QA_MOCK_LLM_PORT || 4600);
const host = process.env.ASSET_QA_MOCK_LLM_HOST || '127.0.0.1';
const logPrefix = '[mock-llm]';
let lastRequest = null;
let callSeq = 0;

function log(message) {
  process.stdout.write(`${logPrefix} ${message}\n`);
}

function textOf(content) {
  if (typeof content === 'string') return content;
  if (Array.isArray(content)) {
    return content
      .map((part) => (part && typeof part === 'object' ? String(part.text || '') : String(part || '')))
      .join('');
  }
  return '';
}

function pickPrompt(messages) {
  const texts = (Array.isArray(messages) ? messages : [])
    .filter((message) => message && message.role === 'user')
    .map((message) => textOf(message.content));
  return texts.length ? texts[texts.length - 1] : '';
}

function toolOutputs(messages) {
  return (Array.isArray(messages) ? messages : [])
    .filter((message) => message && message.role === 'tool')
    .map((message) => textOf(message.content));
}

function parseJson(text) {
  try {
    return JSON.parse(text);
  } catch {
    return null;
  }
}

function docIdFrom(prompt) {
  const match = /([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{32})/i.exec(prompt);
  return match ? match[0] : null;
}

function planCompletion(messages) {
  const prompt = pickPrompt(messages);
  const outputs = toolOutputs(messages);
  const toolsSeen = [];
  for (const message of Array.isArray(messages) ? messages : []) {
    for (const call of Array.isArray(message && message.tool_calls) ? message.tool_calls : []) {
      const name = call && call.function ? String(call.function.name || '') : '';
      if (name) toolsSeen.push(name);
    }
  }

  if (!prompt) {
    return { content: 'QA mock ready' };
  }

  if (prompt.includes('检索') || prompt.includes('搜索')) {
    if (!toolsSeen.includes('searchAssets')) {
      return {
        toolCall: { name: 'searchAssets', arguments: { scope: 'project', mediaType: 'image', tagNames: ['角色'], limit: 10 } },
      };
    }
    const summary = outputs.length ? outputs[outputs.length - 1].slice(0, 400) : '';
    return { content: `检索完成，资产摘要如下：${summary}` };
  }

  if (prompt.includes('新建文档')) {
    if (!toolsSeen.includes('createDocument')) {
      const titled = /标题[「『\"']([^」』\"']+)[」』\"']/.exec(prompt);
      const title = titled ? titled[1] : 'QA Agent 剧本';
      return {
        toolCall: {
          name: 'createDocument',
          arguments: { title, content: '# 场景一\n夜雨。\n\n# 场景二\n清晨。', docType: 'markdown' },
        },
      };
    }
    return { content: '文档已创建。' };
  }

  if (prompt.includes('编辑文档')) {
    const docId = docIdFrom(prompt);
    if (!docId) {
      return { content: '缺少 docId。' };
    }
    if (!toolsSeen.includes('readDocument')) {
      return { toolCall: { name: 'readDocument', arguments: { docId } } };
    }
    if (!toolsSeen.includes('editDocument')) {
      const payload = parseJson(outputs[outputs.length - 1] || '') || {};
      const revision = typeof payload.revision === 'string' ? payload.revision : undefined;
      return {
        toolCall: {
          name: 'editDocument',
          arguments: { docId, oldText: '夜雨。', newText: '暴雨。', ...(revision ? { expectedRevision: revision } : {}) },
        },
      };
    }
    return { content: '文档已编辑。' };
  }

  return { content: `QA mock 已接收：${prompt.slice(0, 80)}` };
}

function sseChunk(res, payload) {
  res.write(`data: ${JSON.stringify(payload)}\n\n`);
}

function baseChunk() {
  return {
    id: `chatcmpl-qa-${++callSeq}`,
    object: 'chat.completion.chunk',
    created: Math.floor(Date.now() / 1000),
    model: 'qa-mock-llm',
  };
}

function streamCompletion(res, plan) {
  const head = baseChunk();
  if (plan.toolCall) {
    const id = `call_qa_${callSeq}`;
    sseChunk(res, {
      ...head,
      choices: [
        {
          index: 0,
          delta: {
            role: 'assistant',
            content: '',
            tool_calls: [
              {
                index: 0,
                id,
                type: 'function',
                function: { name: plan.toolCall.name, arguments: JSON.stringify(plan.toolCall.arguments || {}) },
              },
            ],
          },
          finish_reason: null,
        },
      ],
    });
    sseChunk(res, { ...baseChunk(), choices: [{ index: 0, delta: {}, finish_reason: 'tool_calls' }] });
  } else {
    const content = String(plan.content || '');
    const step = Math.max(1, Math.ceil(content.length / 3));
    for (let offset = 0; offset < content.length; offset += step) {
      sseChunk(res, {
        ...baseChunk(),
        choices: [{ index: 0, delta: { role: 'assistant', content: content.slice(offset, offset + step) }, finish_reason: null }],
      });
    }
    sseChunk(res, { ...baseChunk(), choices: [{ index: 0, delta: {}, finish_reason: 'stop' }] });
  }
  sseChunk(res, {
    ...baseChunk(),
    choices: [],
    usage: { prompt_tokens: 32, completion_tokens: 8, total_tokens: 40 },
  });
  res.write('data: [DONE]\n\n');
  res.end();
}

function jsonCompletion(res, plan) {
  const message = plan.toolCall
    ? {
        role: 'assistant',
        content: null,
        tool_calls: [
          {
            id: `call_qa_${callSeq}`,
            type: 'function',
            function: { name: plan.toolCall.name, arguments: JSON.stringify(plan.toolCall.arguments || {}) },
          },
        ],
      }
    : { role: 'assistant', content: String(plan.content || '') };
  res.writeHead(200, { 'content-type': 'application/json; charset=utf-8' });
  res.end(
    JSON.stringify({
      id: `chatcmpl-qa-${callSeq}`,
      object: 'chat.completion',
      created: Math.floor(Date.now() / 1000),
      model: 'qa-mock-llm',
      choices: [{ index: 0, message, finish_reason: plan.toolCall ? 'tool_calls' : 'stop' }],
      usage: { prompt_tokens: 32, completion_tokens: 8, total_tokens: 40 },
    }),
  );
}

const server = http.createServer((req, res) => {
  if (req.method === 'GET' && req.url === '/health') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true, port }));
    return;
  }
  if (req.method === 'GET' && req.url === '/last') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify(lastRequest || null));
    return;
  }
  if (req.method !== 'POST' || !String(req.url || '').includes('/chat/completions')) {
    res.writeHead(404, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ error: { message: 'not found' } }));
    return;
  }

  const chunks = [];
  req.on('data', (chunk) => chunks.push(chunk));
  req.on('end', () => {
    let body = {};
    try {
      body = JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}');
    } catch {
      res.writeHead(400, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ error: { message: 'invalid json' } }));
      return;
    }
    lastRequest = {
      url: req.url,
      stream: body.stream === true,
      model: body.model,
      toolNames: Array.isArray(body.tools)
        ? body.tools.map((item) => (item && item.function ? item.function.name : '')).filter(Boolean)
        : [],
      messages: Array.isArray(body.messages)
        ? body.messages.map((message) => ({ role: message.role, content: textOf(message.content).slice(0, 200) }))
        : [],
    };
    const plan = planCompletion(body.messages);
    log(`${req.url} stream=${body.stream === true} tools=${lastRequest.toolNames.length} -> ${plan.toolCall ? plan.toolCall.name : 'content'}`);

    if (body.stream === true) {
      res.writeHead(200, { 'content-type': 'text/event-stream; charset=utf-8', 'cache-control': 'no-cache', connection: 'keep-alive' });
      streamCompletion(res, plan);
      return;
    }
    jsonCompletion(res, plan);
  });
});

server.listen(port, host, () => log(`listening http://${host}:${port}`));
