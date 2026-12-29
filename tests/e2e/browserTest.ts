import { test as base, type APIRequestContext, type APIResponse, type Browser, type BrowserContext, type Request, type Response } from "@playwright/test";
import { beginRequest, errorCodes, type ApiEvent } from "./apiTrace.ts";
export { expect, type APIResponse, type Page } from "@playwright/test";

// 页面、协作者和主动 API 调用共享同一测试的有限事件窗口。
export function networkTrace(browser: Browser) {
  const events: ApiEvent[] = [];
  const requests = new WeakMap<Request, ApiEvent>();
  const pending: Promise<void>[] = [];
  const restore = new Map<APIRequestContext, APIRequestContext["fetch"]>();

  function begin(url: string, method: string) {
    const event = beginRequest(url, method);
    if (!event) return;
    events.push(event);
    if (events.length > 200) events.shift();
    return event;
  }

  function end(event?: ApiEvent, response?: Response | APIResponse) {
    if (!event) return;
    event.status = response?.status() ?? "failed";
    event.durationMs = Date.now() - event.start;
    if (!response || response.status() < 400 || !response.headers()["content-type"]?.startsWith("application/json")) return;
    pending.push(response.json().then(body => {
      Object.assign(event, errorCodes(body?.code, body?.data?.code));
    }).catch(() => { /* 断网或页面关闭时保留已知状态。 */ }));
  }

  // APIRequestContext 不派发页面事件。只包装当前实例的公开 fetch，get/post 等入口复用它。
  function observeApi(api: APIRequestContext) {
    if (restore.has(api)) return;
    const fetch = api.fetch.bind(api);
    restore.set(api, api.fetch);
    api.fetch = async <T>(input: string | Request, options?: Parameters<APIRequestContext["fetch"]>[1]) => {
      const event = typeof input === "string" ? begin(input, options?.method ?? "GET")
        : begin(input.url(), options?.method ?? input.method());
      try {
        const response = await fetch<T>(input, options);
        end(event, response);
        return response;
      } catch (error) {
        end(event);
        throw error;
      }
    };
  }

  const observe = (context: BrowserContext) => {
    if (context.request) observeApi(context.request);
    context.on("request", request => {
      const event = begin(request.url(), request.method());
      if (event) requests.set(request, event);
    });
    context.on("requestfailed", request => end(requests.get(request)));
    context.on("response", response => end(requests.get(response.request()), response));
  };
  browser.on("context", observe);
  return {
    observeApi,
    async finish() {
      browser.off("context", observe);
      for (const [api, fetch] of restore) api.fetch = fetch;
      restore.clear();
      await Promise.race([Promise.all(pending), new Promise(resolve => setTimeout(resolve, 500))]);
      return events;
    },
  };
}

export const test = base.extend<{ diagnostics: ReturnType<typeof networkTrace> }>({
  request: async ({ request, diagnostics }, use) => {
    diagnostics.observeApi(request);
    await use(request);
  },
  diagnostics: [async ({ browser }, use, info) => {
    const trace = networkTrace(browser);
    await use(trace);
    const requests = await trace.finish();
    if (info.status !== info.expectedStatus) {
      info.attachments.push({ name: "api-status", contentType: "application/json", body: Buffer.from(JSON.stringify(requests)) });
    }
  }, { auto: true }],
});
