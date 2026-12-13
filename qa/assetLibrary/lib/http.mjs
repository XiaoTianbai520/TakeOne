import { scanResponse } from './leak.mjs';

const COOKIE_NAME = 'takeOneSession';

/** 把 Headers 摊平成普通对象（重复头保留最后值）。 */
function headersToObject(headers) {
  const out = {};
  for (const [key, value] of headers.entries()) out[key] = value;
  return out;
}

function buildQuery(query) {
  if (!query) return '';
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(query)) {
    if (value === undefined || value === null) continue;
    search.append(key, String(value));
  }
  const text = search.toString();
  return text ? `?${text}` : '';
}

/**
 * 单个测试身份的 HTTP 客户端：自带会话 Cookie、统一超时、自动路径零泄露扫描。
 * 任何 4xx/5xx 的响应体也会被扫描（红线要求覆盖错误信息）。
 */
export class ApiClient {
  constructor({ baseUrl, label, leaks, timeoutMs }) {
    this.baseUrl = baseUrl;
    this.label = label;
    this.leaks = leaks;
    this.timeoutMs = timeoutMs;
    this.cookie = null;
  }

  get authed() {
    return Boolean(this.cookie);
  }

  clearSession() {
    this.cookie = null;
  }

  captureCookie(response) {
    const raw = typeof response.headers.getSetCookie === 'function'
      ? response.headers.getSetCookie()
      : [response.headers.get('set-cookie')].filter(Boolean);
    for (const line of raw) {
      if (!line) continue;
      const pair = line.split(';')[0];
      const index = pair.indexOf('=');
      if (index <= 0) continue;
      const name = pair.slice(0, index).trim();
      if (name !== COOKIE_NAME) continue;
      const value = pair.slice(index + 1).trim();
      this.cookie = value ? `${name}=${value}` : null;
    }
  }

  async call(method, path, options = {}) {
    const { query, json, form, headers = {}, timeoutMs = this.timeoutMs, label, allowLeak = false } = options;
    const url = `${this.baseUrl}${path}${buildQuery(query)}`;
    const finalHeaders = { accept: 'application/json, text/plain, */*', ...headers };
    let body;

    if (form) {
      body = form;
    } else if (json !== undefined) {
      finalHeaders['content-type'] = 'application/json';
      body = JSON.stringify(json);
    }
    if (this.cookie) finalHeaders.cookie = this.cookie;

    let response;
    try {
      response = await fetch(url, {
        method,
        headers: finalHeaders,
        body,
        redirect: 'manual',
        signal: AbortSignal.timeout(timeoutMs),
      });
    } catch (error) {
      const reason = error?.name === 'TimeoutError' || error?.name === 'AbortError'
        ? `请求超时(${timeoutMs}ms)`
        : `请求失败: ${error?.message ?? error}`;
      throw new Error(`[${this.label}] ${method} ${path} -> ${reason}`);
    }

    this.captureCookie(response);

    const buffer = Buffer.from(await response.arrayBuffer());
    const text = buffer.toString('utf8');
    const contentType = response.headers.get('content-type') ?? '';
    let parsed = null;
    if (contentType.includes('json') && text) {
      try {
        parsed = JSON.parse(text);
      } catch {
        parsed = null;
      }
    }

    const result = {
      status: response.status,
      headers: headersToObject(response.headers),
      body: parsed,
      text,
      buffer,
      method,
      path,
      label: label ?? `${method} ${path}`,
    };
    // 旧 workspace 契约（ProjectView.path/directory）按 1.2 节显式豁免，其余一律扫描。
    // 二进制流（ZIP/图片/视频）只扫响应头：字节流里随机命中 "C:\" 之类纯属噪声。
    if (!allowLeak) {
      const isBinary = contentType !== '' && !/json|text|xml|csv|javascript/i.test(contentType);
      const hits = scanResponse({
        label: result.label,
        status: result.status,
        headers: result.headers,
        body: parsed ?? (isBinary ? null : text),
        text: isBinary ? '' : text,
      });
      if (hits.length) this.leaks.push(...hits);
    }
    return result;
  }

  get(path, options) {
    return this.call('GET', path, options);
  }

  post(path, options) {
    return this.call('POST', path, options);
  }

  patch(path, options) {
    return this.call('PATCH', path, options);
  }

  put(path, options) {
    return this.call('PUT', path, options);
  }

  delete(path, options) {
    return this.call('DELETE', path, options);
  }

  /** multipart 上传：fields 为普通字段，file 为 {buffer, filename, type}。 */
  upload(path, { fields = {}, file, query, label } = {}) {
    const form = new FormData();
    for (const [key, value] of Object.entries(fields)) {
      if (value === undefined || value === null) continue;
      form.append(key, String(value));
    }
    if (file) {
      const blob = new Blob([file.buffer], { type: file.type ?? 'application/octet-stream' });
      form.append('file', blob, file.filename);
    }
    return this.call('POST', path, { form, query, label });
  }

  /** 取二进制（Range 断点续传 / ETag 用例），不解析 JSON。 */
  raw(path, { range, ifNoneMatch, timeoutMs } = {}) {
    const headers = {};
    if (range) headers.range = range;
    if (ifNoneMatch) headers['if-none-match'] = ifNoneMatch;
    return this.call('GET', path, { headers, timeoutMs });
  }
}

export function createVisitor({ baseUrl, leaks, timeoutMs }) {
  return new ApiClient({ baseUrl, label: 'anonymous', leaks, timeoutMs });
}
