import { expect, type Page } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

/** 独立创作者安装并启用当前预设，画布只使用真实的实例 ID。 */
export async function installCreatorPresets(page: Page, endpointUrl: string, familyId: string, count: number) {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");
  await expect(await page.request.post("/api/comfyui/authorized-endpoints", {
    data: { endpointUrl, description: "E2E " + familyId },
  })).toBeOK();

  const account = { username: "preset_" + Date.now().toString(36), password: "Preset-E2E!98765" };
  await expect(await page.request.post("/api/auth/register", { data: account })).toBeOK();
  await expect(await page.request.post("/api/auth/login", { data: account })).toBeOK();
  await expect(await page.request.put("/api/settings/save", {
    data: { settings: { providers: [{
      id: "local", label: "测试文本模型", protocol: "openai-completions", apiUrl: "http://127.0.0.1:1/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }],
    }] } },
  })).toBeOK();

  const created = await page.request.post("/api/comfyui/instances", {
    data: { name: "E2E " + familyId, scope: "personal", endpointUrl, authType: "none" },
  });
  await expect(created).toBeOK();
  const instanceId: string = (await created.json()).data.id;
  const installed = await page.request.post(
    `/api/comfyui/instances/${instanceId}/preset-families/${familyId}/install`,
    { data: { autoPublish: true, scope: "personal" } },
  );
  await expect(installed).toBeOK();
  const { data } = await installed.json();
  expect(data.installedCount).toBe(count);
  expect(data.publishedCount).toBe(count);
  for (const item of data.items) {
    await expect(await page.request.put(`/api/comfyui/workflows/${item.workflow.id}/enabled`, {
      data: { enabled: true },
    })).toBeOK();
  }

  await page.goto("/#/home");
  await page.getByRole("button", { name: "设置", exact: true }).click();
  await page.getByRole("button", { name: "ComfyUI", exact: true }).click();
  const card = page.getByRole("article", { name: "E2E " + familyId });
  await expect(card).toContainText(endpointUrl);
  await card.getByRole("button", { name: "管理工作流" }).click();
  for (const { workflow } of data.items) {
    await expect(page.getByRole("article", { name: workflow.name, exact: true })).toContainText(workflow.modelId);
  }
  await page.getByRole("button", { name: "内置预设" }).click();
  for (const { workflow } of data.items) {
    await expect(page.getByRole("heading", { name: workflow.name, exact: true })).toBeVisible();
  }
  return instanceId;
}

export async function openGenerator(page: Page, type: string, label: string, index = 0) {
  await page.getByRole("button", { name: "编辑" + type + "生成", exact: true }).nth(index).click();
  const dialog = page.getByRole("dialog", { name: type + "生成" });
  await expect(dialog.getByRole("button", { name: /生成模型/ })).toContainText(label);
  return dialog;
}
