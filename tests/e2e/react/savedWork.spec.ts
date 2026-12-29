import { readFile } from "node:fs/promises";
import { expect, test } from "../browserTest";
import { configuredMember } from "./account";
import { dressScene, recordingProvider } from "./modelInput";
import { uploadFixture } from "./placement";

test("个人作品随附完整主体，离开项目后可独立分享或另存", async ({ browser, page }) => {
  const provider = await recordingProvider();
  const member = await browser.newPage();
  const button = (name: string) => member.getByRole("button", { name, exact: true });
  const base = "/api/asset-library/";
  const saved = base + "saved";
  const read = async (url: string) => (await (await member.request.get(url)).json()).data;
  try {
    const scene = await dressScene(page, "saved_owner_98", provider.baseUrl);
    const { projectId, path } = scene;
    await page.goto("/#/home");
    const doc = await scene.read();
    Object.assign(doc.nodes.at(-1).data, { model: JSON.stringify(["atelier", "color"]), ratio: "4:3", n: 1 });
    await scene.write(doc);
    const { fileId, revision } = (await (await page.request.get("/api/workspaces/files/read", {
      params: { projectId, path, snapshot: true },
    })).json()).data;
    const input = { projectId, mediaType: "image", providerId: "atelier", modelId: "color", ratio: "4:3", n: 1,
      canvasInput: { path, fileId, revision, nodeId: "shot" } };
    const preview = await page.request.post("/api/ai/media/preview", { data: input });
    await expect(preview).toBeOK();
    await expect(await page.request.post("/api/ai/media/tasks", {
      data: { ...input, ...(await preview.json()).data.fields, idempotencyKey: crypto.randomUUID() },
    })).toBeOK();
    const guest = await configuredMember(member, "saved_guest_98");
    const members = "/api/workspaces/projects/" + projectId + "/members";
    await expect(await page.request.post(members, { data: { username: guest.username } })).toBeOK();
    const privateUpload = await uploadFixture(member, projectId, "幕后.png");
    const history = base + "generation-history";
    await expect.poll(async () => (await read(history)).total).toBe(1);
    const original = (await read(history)).items[0];
    await member.setViewportSize({ width: 1280, height: 720 });
    await member.goto("/#/home");
    await button("素材库").click();
    await button("生成历史").click();
    await member.getByRole("region", { name: "生成历史" }).getByRole("button", { name: /^查看 / }).click();
    await button("保存到素材库").click();
    await member.getByLabel("素材名称", { exact: true }).fill("回眸");
    await button("确认保存").click();
    await expect(member.getByText("已存入「我保存的」")).toBeVisible();
    expect((await read(saved)).total).toBe(1);
    expect((await read(base + "subjects")).total).toBe(0);
    const copy = (await read(saved)).items[0];
    const target = (await (await member.request.post("/api/workspaces/projects", { data: { name: "第二集" } })).json()).data.id;
    await expect(await member.request.post("/api/workspaces/projects/" + target + "/members",
      { data: { username: "saved_owner_98" } })).toBeOK();
    const placement = base + "placements";
    const prepared = await member.request.post(placement + "/prepare", { data: {
      projectId: target, path: "重逢.json", create: true, idempotencyKey: crypto.randomUUID(), sources: [],
      reference: { id: original.id, version: original.version, ordinal: 0 },
    } });
    await expect(prepared).toBeOK();
    await expect(await page.request.delete(members + "/" + guest.id)).toBeOK();
    const token = (await prepared.json()).data.token;
    expect((await member.request.post(placement, { data: { token, confirm: true } })).status()).toBe(404);
    expect((await read(history)).total).toBe(0);
    for (const url of [history + "/" + original.id, base + "my-uploads/" + privateUpload.id,
      base + "assets/" + original.id + "/references/0/0?version=" + original.version]) {
      expect((await member.request.get(url)).status()).toBe(404);
    }
    const reference = { id: copy.id, version: copy.version, ordinal: 0 };
    const part = base + "assets/" + copy.id + "/references/0/2?version=" + copy.version;
    expect((await page.request.get(part)).status()).toBe(404);
    const voice = await (await member.request.get(part)).body();
    expect(voice.toString("ascii", 0, 4)).toBe("OggS");
    await member.reload();
    await button("素材库").click();
    await button("我保存的").click();
    await button("查看 回眸").click();
    await expect(member.getByLabel("提示词原文")).toHaveText(scene.prompt);
    const detail = member.getByRole("dialog", { name: "个人素材详情" });
    await expect(detail).toContainText("水彩");
    await expect(detail).toContainText("4:3");
    const group = member.getByLabel("直接参考");
    await group.getByText("夏禾", { exact: true }).click();
    await expect(group.getByText("专属音色 · 未发送")).toBeVisible();
    await expect(group.getByRole("slider")).toHaveAttribute("aria-disabled", "false");
    await member.screenshot({ path: ".tmp/react/saved-work.png" });
    const [download] = await Promise.all([member.waitForEvent("download"),
      group.getByRole("link", { name: "下载 夏禾 · 专属音色" }).click()]);
    expect(await readFile(await download.path())).toEqual(voice);
    const pick = async () => {
      await button("放入主体").click();
      await button("第二集").click();
      await button("新建画布").click();
      await member.getByLabel("画布名称").fill("重逢");
      await button("下一步").click();
      const plan = member.getByRole("dialog", { name: "确认添加到画布" });
      for (const label of ["saved_owner_98", guest.username, "主图", "辅助图 1", "专属音色"]) {
        await expect(plan).toContainText(label);
      }
    };
    await pick();
    await button("取消").click();
    const params = { projectId: target, path: "重逢.json" };
    const files = "/api/workspaces/files/read";
    expect((await member.request.get(files, { params })).status()).toBe(404);
    expect((await read(base + "subjects")).total).toBe(0);
    await pick();
    await button("确认分享并添加").click();
    await expect(member).toHaveURL(/#\/workspace/);
    const canvas = await (await page.request.get(files, { params })).json();
    expect(canvas.nodes).toHaveLength(1);
    expect(canvas.nodes[0].data).toMatchObject({ label: "夏禾", subject: { category: "角色", description: "短发" } });
    const subject = canvas.nodes[0].data.subject;
    expect(subject.images).toHaveLength(2);
    expect(await (await page.request.get(files, { params: { ...params, path: subject.voice.file.url } })).body()).toEqual(voice);
    expect((await page.request.get(part)).status()).toBe(404);
    expect((await member.request.post(saved + "/from-reference", { data: { name: "拆分", reference } })).status()).toBe(400);
    await button("素材库").click();
    await button("我保存的").click();
    await button("查看 回眸").click();
    await group.getByText("夏禾", { exact: true }).click();
    await button("另存主体").click();
    await button("确认保存").click();
    await expect.poll(async () => (await read(base + "subjects")).total).toBe(1);
    expect((await read(base + "subjects")).items[0].parts).toEqual(["image", "image", "audio"]);
    expect((await read(saved)).total).toBe(1);
    expect(provider.requests).toHaveLength(1);
  } finally {
    provider.close();
    await member.close();
  }
});
