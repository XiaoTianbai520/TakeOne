import { existsSync } from "node:fs";
import { chromium, defineConfig } from "@playwright/test";

const port = Number(process.env.E2E_PORT);
if (!Number.isInteger(port) || port < 1 || port > 65535) throw new Error("请从仓库根目录运行 bun run test:e2e");

export default defineConfig({
  testDir: process.env.E2E_REACT === "true" ? "./react" : ".",
  testIgnore: process.env.E2E_REACT === "true" ? [] : ["**/react/**"],
  workers: 1,
  timeout: 45000,
  expect: { timeout: 10000 },
  outputDir: "../../output/playwright",
  reporter: "list",
  use: {
    baseURL: `http://127.0.0.1:${port}`,
    viewport: { width: 1600, height: 960 },
    channel: !existsSync(chromium.executablePath()) && process.platform === "win32" ? "msedge" : "chromium",
    screenshot: "only-on-failure",
    actionTimeout: 10000,
  },
});
