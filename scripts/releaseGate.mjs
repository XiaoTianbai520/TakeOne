import { execFileSync } from "node:child_process";

const repo = "XiaoTianbai520/TakeOne";

async function github(path) {
  const response = await fetch(`https://api.github.com/repos/${repo}/${path}`, {
    headers: { Accept: "application/vnd.github+json", "User-Agent": "TakeOne-release-gate" },
    signal: AbortSignal.timeout(15000),
  });
  if (!response.ok) throw new Error(`GitHub 查询失败 HTTP ${response.status}`);
  return response.json();
}

export async function checkMain(sha, read = github) {
  if (!/^[0-9a-f]{40}$/.test(sha)) throw new Error("需要完整的目标提交 SHA");
  const { workflow_runs: runs } = await read(
    `actions/workflows/ci.yml/runs?branch=main&event=push&head_sha=${sha}&per_page=1`,
  );
  const run = runs[0];
  if (!run || run.head_sha !== sha || run.head_branch !== "main" || run.event !== "push" ||
      run.status !== "completed" || run.conclusion !== "success") {
    throw new Error("目标提交缺少成功的 main 推送检查");
  }
  const { jobs } = await read(`actions/runs/${run.id}/attempts/${run.run_attempt}/jobs`);
  const job = jobs.find(item => item.name === "TakeOne / verify");
  if (job?.conclusion !== "success" || !job.steps?.some(step =>
    step.name === "Build and inspect production image" && step.conclusion === "success")) {
    throw new Error("目标提交未通过构建及生产镜像检查");
  }
  if ((await read("git/ref/heads/main")).object.sha !== sha) throw new Error("main 已变更，必须重新验证");
  return run.html_url;
}

export async function waitForMain(sha, read = github, wait = pause, {
  timeoutMs = 20 * 60 * 1000,
  pollMs = 15000,
  now = Date.now,
} = {}) {
  const startedAt = now();
  const runsPath = "actions/workflows/ci.yml/runs?branch=main&event=push&head_sha=" +
    `${sha}&per_page=1`;
  for (;;) {
    const { workflow_runs: runs = [] } = await read(runsPath);
    const run = runs.find(item => item?.head_sha === sha && item.head_branch === "main" &&
      item.event === "push");
    if (run?.status === "completed") return checkMain(sha, read);
    if (now() - startedAt >= timeoutMs) {
      throw new Error(run
        ? `等待 GitHub Actions 完成超时（status=${run.status}）`
        : "等待 GitHub Actions 运行创建超时");
    }
    wait(pollMs);
  }
}

export function checkCheckout(sha) {
  const git = (...args) => execFileSync("git", args, { encoding: "utf8" }).trim();
  if (git("rev-parse", "HEAD") !== sha || git("status", "--porcelain", "--untracked-files=all")) {
    throw new Error("发布目录必须是目标 SHA 的干净检出");
  }
}

function pause(ms) {
  Atomics.wait(new Int32Array(new SharedArrayBuffer(4)), 0, 0, ms);
}

export async function verifyRelease(sha, checkout = checkCheckout, check = waitForMain, run = execFileSync, wait = pause) {
  checkout(sha);
  await check(sha);
  for (let attempt = 1; ; attempt += 1) {
    try {
      run("bun", ["install", "--frozen-lockfile"], { stdio: "inherit" });
      break;
    } catch (error) {
      // 镜像源偶发返回损坏的 tarball（IntegrityCheckFailed），仅重试依赖安装，不跳过校验。
      if (attempt >= 3) throw error;
      console.warn(`依赖安装失败（第 ${attempt} 次），15 秒后重试：${error.message}`);
      wait(15000);
    }
  }
  run("bun", ["run", "verify:all"], { stdio: "inherit" });
  checkout(sha);
  return check(sha);
}

if (import.meta.main) {
  try {
    const sha = process.argv[2];
    const recheck = process.argv[3] === "--recheck";
    if (recheck) checkCheckout(sha);
    const url = recheck ? await checkMain(sha) : await verifyRelease(sha);
    console.log(`发布检查通过 ${sha} ${url}`);
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
