import { existsSync } from "node:fs";
import { chromium, defineConfig } from "@playwright/test";

const port = Number(process.env.E2E_PORT);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("请从仓库根目录运行 bun run test:e2e");

export default defineConfig({
  testDir: ".",
  workers: 1,
  timeout: 45000,
  expect: { timeout: 10000 },
  // 原始失败截图与 error-context 仅供本地排障，不能进入 Jenkins 的 output/** 归档。
  outputDir: "../../.tmp/playwright-local",
  preserveOutput: "failures-only",
  reporter: [["./browserProgress.ts", { outputDir: "output/playwright" }]],
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    viewport: { width: 1600, height: 960 },
    channel: !existsSync(chromium.executablePath()) && process.platform === "win32" ? "msedge" : "chromium",
    screenshot: "only-on-failure",
    trace: "off",
    actionTimeout: 10000,
  },
});
