import { expect, test } from "../browserTest";
import { configuredMember } from "./account";

test("媒体模型配置校验、能力说明和重开", async ({ page }) => {
  await configuredMember(page, "media_settings");
  await page.setViewportSize({ width: 1280, height: 720 });
  await page.goto("/#/home");
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  const open = async () => {
    await button("设置").click();
    await button("媒体模型").click();
  };
  await open();
  await button("声明式 JSON").click();
  const source = page.getByLabel("供应商模板");
  await source.fill("invalid");
  await button("校验模板").click();
  await expect(page.getByRole("alert")).toContainText("JSON");
  await source.fill(JSON.stringify({
    id: "film", label: "短片服务", baseUrl: "https://93.184.216.34",
    auth: { type: "bearer" }, balance: { path: "/balance" },
    endpoints: { video: { path: "/video", body: { prompt: "{{prompt}}" }, binaryResponse: true } },
    models: [{ id: "m", label: "短片模型", type: "video", mode: ["text", "singleImage"] }],
  }));
  await button("校验模板").click();
  await button("添加供应商").click();
  const summary = button("配置 短片服务");
  await expect(summary).toBeFocused();
  await expect(page.getByText("文生视频", { exact: true })).toBeVisible();
  await expect(page.getByText("部分输入模式尚未适配")).toBeVisible();
  await expect(page.getByText("单图首帧")).toHaveCount(0);
  const key = page.getByLabel("API Key", { exact: true });
  await expect(key).toHaveAttribute("type", "password");
  await key.fill("private-fixture");
  await page.getByLabel("模型名称 m").fill("新短片");
  await summary.click();
  await expect(key).not.toBeVisible();
  await summary.click();
  await expect(page.getByLabel("模型名称 m")).toHaveValue("新短片");
  await expect(key).toHaveValue("private-fixture");
  // 模拟保存较慢，收起后不应被迟到的响应重新展开。
  let release!: () => void;
  const hold = new Promise<void>(resolve => { release = resolve; });
  await page.route("**/api/providers/media/save", async route => {
    await hold;
    await route.continue();
  }, { times: 1 });
  try {
    await button("保存配置").click();
    await expect(button("保存配置")).toBeDisabled();
    await summary.click();
  } finally {
    release();
  }
  await expect(page.getByRole("status").filter({ hasText: "短片服务 · 已保存" })).toHaveCount(1);
  await expect(summary).toHaveAttribute("aria-expanded", "false");
  await summary.click();
  await expect(page.getByText("已保存")).toBeVisible();
  await page.reload();
  await open();
  await expect(summary).toHaveAttribute("aria-expanded", "false");
  await expect(key).not.toBeVisible();
  await summary.click();
  await expect(summary).toHaveAttribute("aria-expanded", "true");
  await button("添加供应商").click();
  await button("取消").click();
  await expect(button("添加供应商")).toBeFocused();
  await summary.click();
  await expect(page.getByLabel("模型名称 m")).toHaveValue("新短片");
  await expect(key).toHaveValue("private-fixture");
  await expect(button("查询余额")).toBeVisible();
  await page.screenshot({ path: ".tmp/react/media.png", animations: "disabled" });
  await button("删除供应商").click();
  await button("取消").click();
  await expect(key).toHaveValue("private-fixture");
  await button("恢复模板模型").click();
  await button("确认").click();
  await expect(page.getByLabel("模型名称 m")).toHaveValue("短片模型");
  await button("外观").click();
  await page.getByText("浅色", { exact: true }).click();
  await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
  await button("媒体模型").click();
  await summary.click();
  await expect(key).toHaveValue("private-fixture");
  await page.screenshot({ path: ".tmp/react/media-light.png", animations: "disabled" });
  await button("删除供应商").click();
  await button("确认").click();
  await expect(button("声明式 JSON")).toBeVisible();
});
