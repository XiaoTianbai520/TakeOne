import { mkdir, writeFile } from 'node:fs/promises';
import { join } from 'node:path';

export class AssertionError extends Error {
  constructor(message, detail) {
    super(message);
    this.name = 'AssertionError';
    this.detail = detail;
  }
}

/**
 * 前置条件不满足（M2 接口尚未落地、或需要服务端以特定配置启动）。
 * 记为 skip 而不是 fail：既不让未就绪的后端把门禁染红，也不假装通过。
 */
export class SkipError extends Error {
  constructor(reason) {
    super(reason);
    this.name = 'SkipError';
  }
}

function describe(value) {
  if (value === undefined) return 'undefined';
  if (value === null) return 'null';
  if (typeof value === 'string') return value.length > 300 ? `${value.slice(0, 300)}…` : value;
  try {
    const text = JSON.stringify(value);
    return text.length > 300 ? `${text.slice(0, 300)}…` : text;
  } catch {
    return String(value);
  }
}

/** 用例断言集合：全部失败都抛 AssertionError，由 runner 汇总。 */
export function createAssert() {
  return {
    ok(condition, label) {
      if (!condition) throw new AssertionError(label);
    },
    eq(actual, expected, label) {
      if (actual !== expected) {
        throw new AssertionError(`${label}: 期望 ${describe(expected)}，实际 ${describe(actual)}`);
      }
    },
    ne(actual, unexpected, label) {
      if (actual === unexpected) throw new AssertionError(`${label}: 不应等于 ${describe(unexpected)}`);
    },
    gte(actual, expected, label) {
      if (!(actual >= expected)) throw new AssertionError(`${label}: 期望 >= ${expected}，实际 ${describe(actual)}`);
    },
    lte(actual, expected, label) {
      if (!(actual <= expected)) throw new AssertionError(`${label}: 期望 <= ${expected}，实际 ${describe(actual)}`);
    },
    match(value, regex, label) {
      if (typeof value !== 'string' || !regex.test(value)) {
        throw new AssertionError(`${label}: ${describe(value)} 不匹配 ${regex}`);
      }
    },
    includes(array, value, label) {
      if (!Array.isArray(array) || !array.includes(value)) {
        throw new AssertionError(`${label}: ${describe(array)} 不包含 ${describe(value)}`);
      }
    },
    excludes(array, value, label) {
      if (Array.isArray(array) && array.includes(value)) {
        throw new AssertionError(`${label}: ${describe(array)} 不应包含 ${describe(value)}`);
      }
    },
    /** HTTP 状态码断言，失败时带出响应体便于定位。 */
    status(res, expected, label) {
      const expectedList = Array.isArray(expected) ? expected : [expected];
      if (!expectedList.includes(res.status)) {
        throw new AssertionError(
          `${label ?? res.label}: 期望 HTTP ${expectedList.join('/')}，实际 ${res.status} 体=${describe(res.text)}`,
        );
      }
    },
    /** 业务错误码断言（data.code）。 */
    code(res, expected, label) {
      const actual = res.body?.data?.code;
      if (actual !== expected) {
        throw new AssertionError(
          `${label ?? res.label}: 期望 data.code=${expected}，实际 ${describe(actual)} 体=${describe(res.text)}`,
        );
      }
    },
    /** 断言响应 2xx 且 envelope.code === 200，返回 data。 */
    data(res, label) {
      if (res.status < 200 || res.status >= 300) {
        throw new AssertionError(`${label ?? res.label}: 期望 2xx，实际 ${res.status} 体=${describe(res.text)}`);
      }
      const body = res.body;
      if (!body || body.code !== 200) {
        throw new AssertionError(`${label ?? res.label}: 期望 envelope code=200，实际 ${describe(res.text)}`);
      }
      return body.data;
    },
    /** 跳过当前用例并记录原因。 */
    skip(reason) {
      throw new SkipError(reason);
    },
  };
}

function nowMs() {
  return Number(process.hrtime.bigint() / 1000000n);
}

/**
 * 顺序执行套件：套件夹具 setup → 用例 → teardown。
 * 单用例失败不影响后续用例（除非 failFast）。
 */
export async function runSuite(suiteDef, ctx, { failFast } = {}) {
  const results = [];
  if (!suiteDef) return results;
  // runner 同时是函数与对象：用例既可写成 test('ID','标题','P0',fn)，也可写成 test.case(...)。
  const runner = (id, title, priority, fn) => {
    if (typeof fn === 'function') suiteDef.__cases.push({ id, title, priority, fn });
    else suiteDef.__cases.push({ id: title, title: priority, priority: 'P1', fn });
  };
  runner.case = runner;
  suiteDef.__cases = [];
  if (typeof suiteDef.define === 'function') suiteDef.define(runner);
  else if (Array.isArray(suiteDef.cases)) suiteDef.__cases.push(...suiteDef.cases);

  const suiteCtx = { ...ctx, state: {} };
  try {
    if (typeof suiteDef.setup === 'function') await suiteDef.setup(suiteCtx);
  } catch (error) {
    results.push({
      suite: suiteDef.id,
      id: `${suiteDef.id}-SETUP`,
      title: '套件夹具准备',
      priority: 'P0',
      status: 'fail',
      ms: 0,
      error: error?.message ?? String(error),
    });
    return results;
  }

  for (const item of suiteDef.__cases) {
    const started = nowMs();
    try {
      await item.fn(suiteCtx, createAssert());
      results.push({
        suite: suiteDef.id,
        id: item.id,
        title: item.title,
        priority: item.priority ?? 'P1',
        status: 'pass',
        ms: nowMs() - started,
      });
    } catch (error) {
      if (error?.name === 'SkipError') {
        results.push({
          suite: suiteDef.id,
          id: item.id,
          title: item.title,
          priority: item.priority ?? 'P1',
          status: 'skip',
          ms: nowMs() - started,
          error: error.message,
        });
        continue;
      }
      results.push({
        suite: suiteDef.id,
        id: item.id,
        title: item.title,
        priority: item.priority ?? 'P1',
        status: 'fail',
        ms: nowMs() - started,
        error: error?.message ?? String(error),
        stack: error?.stack,
      });
      if (failFast) break;
    }
  }

  if (typeof suiteDef.teardown === 'function') {
    try {
      await suiteDef.teardown(suiteCtx);
    } catch (error) {
      results.push({
        suite: suiteDef.id,
        id: `${suiteDef.id}-TEARDOWN`,
        title: '套件夹具清理',
        priority: 'P2',
        status: 'fail',
        ms: 0,
        error: error?.message ?? String(error),
      });
    }
  }
  return results;
}

export async function writeReport(report, reportDir) {
  await mkdir(reportDir, { recursive: true });
  const file = join(reportDir, `${report.runId}.json`);
  await writeFile(file, `${JSON.stringify(report, null, 2)}\n`, 'utf8');
  return file;
}

export function printResults(results) {
  let pass = 0;
  let fail = 0;
  let skip = 0;
  for (const item of results) {
    if (item.status === 'pass') {
      pass += 1;
      console.log(`  \u001b[32mPASS\u001b[0m ${item.id.padEnd(18)} ${item.title} (${item.ms}ms)`);
    } else if (item.status === 'skip') {
      skip += 1;
      console.log(`  \u001b[33mSKIP\u001b[0m ${item.id.padEnd(18)} ${item.title} (${item.ms}ms)`);
      console.log(`       ${item.error}`);
    } else {
      fail += 1;
      console.log(`  \u001b[31mFAIL\u001b[0m ${item.id.padEnd(18)} ${item.title} (${item.ms}ms)`);
      console.log(`       ${item.error}`);
    }
  }
  console.log(`  ${'-'.repeat(72)}`);
  console.log(`  用例合计 ${results.length}：通过 ${pass}，失败 ${fail}，跳过 ${skip}`);
  return { pass, fail, skip };
}
