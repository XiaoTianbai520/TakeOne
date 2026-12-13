import { createServer } from 'node:http';
import { pngBuffer, mp4Buffer } from '../lib/fixtures.mjs';

/**
 * 本地轻量「声明式媒体供应商」对端：只回固定字节，不接任何外部模型。
 *
 * 服务端 `toonflow.media.allow-private-network=true` 时允许 127.0.0.1 供应商，
 * 配合模板里的 `binaryResponse: true`，引擎会把响应体直接落盘为生成产物，
 * 于是「生成 → 自动入库」整条链路可以在离线环境实测。
 *
 *   GET /health              → {"ok":true}
 *   GET /mock/image.png      → 1KB PNG
 *   GET /mock/video.mp4      → 最小 MP4（ftyp 魔数）
 *   GET /mock/audio.mp3      → 最小 MP3（ID3 魔数）
 */
const port = Number(process.env.MOCK_MEDIA_PORT ?? 4599);

const routes = {
  '/mock/image.png': { body: () => pngBuffer(1024), type: 'image/png' },
  '/mock/video.mp4': { body: () => mp4Buffer(), type: 'video/mp4' },
};

const server = createServer((req, res) => {
  const url = (req.url ?? '/').split('?')[0];
  if (url === '/health') {
    res.writeHead(200, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ ok: true }));
    return;
  }
  const route = routes[url];
  if (!route || (req.method !== 'GET' && req.method !== 'POST')) {
    res.writeHead(404, { 'content-type': 'application/json' });
    res.end(JSON.stringify({ code: 404, message: 'not found' }));
    return;
  }
  const body = route.body();
  res.writeHead(200, { 'content-type': route.type, 'content-length': String(body.length) });
  res.end(body);
});

server.listen(port, '127.0.0.1', () => {
  // eslint 风格：QA 工具直接用 stdout 汇报监听地址，便于编排者确认端口
  console.log(`mock media provider listening on http://127.0.0.1:${port}`);
});
