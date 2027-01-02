import { createServer } from "node:http";
import { expect, test, type APIResponse, type Page } from "../browserTest";
import { loginOrBootstrapAdmin } from "../e2eAdmin";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";
import { editableCanvas, saveNodeText } from "./canvasFixture";

const projects = "/api/workspaces/projects";
const files = "/api/workspaces/files/";
const image = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "base64");
const script = "assets/story/content.md";
const canvas = "第一集/开场.json";
async function result(request: Promise<APIResponse>) {
  const response = await request;
  await expect(response).toBeOK();
  return (await response.json()).data;
}

async function prepareWorkflow(owner: Page, admin: Page, userId: number, endpointUrl: string) {
  await loginOrBootstrapAdmin(admin);
  const instance = await result(admin.request.post("/api/comfyui/instances", { data: {
    scope: "public", name: "专用算力", endpointUrl, accessPolicy: "selected_creators", grantedUserIds: [userId],
  } }));
  const workflow = await result(owner.request.post("/api/comfyui/instances/" + instance.id + "/workflows", { data: {
    scope: "personal", definition: {
      name: "车站背景", modelId: "station108", mediaType: "image", generationMode: "text2image",
      workflowJson: {
        1: { class_type: "Render", inputs: { prompt: "" } },
        2: { class_type: "SaveImage", inputs: { images: ["1", 0] } },
      },
      inputs: { prompt: { enabled: true, required: true }, customParameters: [] },
      bindings: [{ nodeId: "1", inputName: "prompt", kind: "input", source: "prompt" }],
      outputs: [{ nodeId: "2", mediaType: "image", field: "images" }],
    },
  } }));
  const url = "/api/comfyui/workflows/" + workflow.id;
  await expect(await owner.request.post(url + "/publish", { data: {} })).toBeOK();
  return url + "/versions";
}

async function prepareProject(owner: Page, username: string, endpoint: string) {
  const api = owner.request;
  const settings = {
    ui: { theme: "light", primaryColor: "#339966" },
    providers: [{ id: "local", label: "私人服务", protocol: "openai-completions", apiUrl: endpoint + "/v1",
      apiKey: "local-only", enabled: true, models: [{ id: "studio", label: "测试助手" }] }],
  };
  await expect(await api.put("/api/settings/save", { data: { settings } })).toBeOK();
  const projectId: number = (await result(api.post(projects, { data: { name: "夜班列车" } }))).id;
  const members = projects + "/" + projectId + "/members";
  await expect(await api.post(members, { data: { username } })).toBeOK();
  const personal = { scope: "personal", name: "personal-108" };
  const shared = { scope: "project", name: "shared-108", projectId };
  for (const { name, ...target } of [personal, shared]) {
    const source = "---\nname: " + name + "\ndescription: 镜头拆解\n---\n\n" + name + " 先看场景。\n";
    await expect(await api.post("/api/skills/install", { data: {
      ...target, fileName: "SKILL.md", base64: Buffer.from(source).toString("base64"),
    } })).toBeOK();
  }
  const put = (path: string, data: Buffer) => api.put(files + "write", {
    params: { projectId, path, exclusive: true }, headers: { "Content-Type": "application/octet-stream" }, data,
  });
  expect((await put(script, Buffer.from("列车进站。"))).status()).toBe(415);
  const story = { id: "story", type: "textNode", width:304, height:172, position: { x:120, y:160 },
    data:{ label:"开场", prompt:"", mentions:[], parameters:{} } };
  const station = { id:"station", type:"imageNode", width:304, height:178, position:{ x:650, y:160 },
    data:{ label:"车站", prompt:"", mentions:[], parameters:{} } };
  const viewport = {x:0, y:0, zoom:1};
  const forged = { ...station, data: { ...station.data, outputs: {
    image: { dataType:"IMAGE", value:{ url:"assets/station/result.png", mimeType:"image/png" } },
  } } };
  const rejected = await put(canvas, Buffer.from(JSON.stringify({ toonflowCanvas:true, viewport, nodes:[story, forged], edges:[] })));
  expect(rejected.status()).toBe(400);
  expect((await rejected.json()).data.code).toBe("INVALID_CANVAS");
  const [id] = await placeFixtures(owner, projectId, canvas,
    [await uploadFixture(owner, projectId, "车站原画.png", image)], true);
  const {doc, write} = await editableCanvas(owner, projectId, canvas);
  const original = doc.nodes[0];
  expect(original.id).toBe(id);
  original.position = {x:120,y:470};
  const art = original.data.outputs.image.value.url;
  const scene = { toonflowCanvas:true, viewport, nodes:[story, {...station, data:{...station.data,
    prompt:"@开场 @车站原画", mentions:[{sourceId:"story",start:0,end:3},{sourceId:id,start:4,end:9}] } },original],
    edges:[{id:"link",source:"story",target:"station"},{id:"ref",source:id,target:"station"}] };
  const source = await saveNodeText(owner, await write(scene), "story", "列车进站。");
  Object.assign(story.data, {textPath: script});
  const { file } = await result(api.post("/api/agent/create", { data: { projectId } }));
  const chat = { projectId, sessionFile: file };
  await expect(await api.post("/api/agent", { data: {
    ...chat, providerId: "local", modelId: "studio", prompt: "私人分镜意见",
  } })).toBeOK();
  return { projectId, members, personal, shared, chat, settings, source, art, scene };
}

test("现行项目切换演练，双人编辑重开只改变指定正文和布局，离组撤销共享读取", async ({ page, browser }) => {
  test.setTimeout(90000);
  const editor = await browser.newPage();
  const admin = await browser.newPage();
  const calls: string[] = [];
  const server = createServer((req, res) => {
    const send = (data: object) => res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify(data));
    if (req.url === "/system_stats") return send({ system: { comfyui_version: "0.3.30" }, devices: [] });
    if (req.url === "/object_info") return send({
      Render: { input: { required: { prompt: ["STRING"] } } },
      SaveImage: { input: { required: { images: ["IMAGE"] } }, output_node: true },
    });
    calls.push(req.url ?? "");
    if (req.url !== "/v1/chat/completions") return res.writeHead(404).end();
    res.writeHead(200, { "Content-Type": "text/event-stream" });
    for (const choice of [
      { delta: { role: "assistant", content: "建议远景" }, finish_reason: null },
      { delta: {}, finish_reason: "stop" },
    ]) res.write("data: " + JSON.stringify({
      id: "chatcmpl-108", object: "chat.completion.chunk", created: Math.floor(Date.now() / 1000),
      model: "studio", choices: [{ index: 0, ...choice }],
    }) + "\n\n");
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const address = server.address();
    if (!address || typeof address === "string") throw new Error("受控服务未启动");
    const endpoint = "http://127.0.0.1:" + address.port;
    const owner = await configuredMember(page, "cutover_owner108");
    const peer = await configuredMember(editor, "cutover_editor108");
    const versions = await prepareWorkflow(page, admin, owner.id, endpoint);
    await expect(await admin.request.patch("/api/admin/users/" + owner.id, { data: { role: "admin" } })).toBeOK();
    const { projectId, members, personal, shared, chat, settings, source, art, scene } = await prepareProject(page, peer.username, endpoint);
    const get = (url: string, params = {}) => result(page.request.get(url, { params }));
    const file = (actor: Page, path: string) => actor.request.get(files + "read", { params: { projectId, path } });
    const snapshot = async () => ({
      owner: await get("/api/auth/me"), editor: await result(editor.request.get("/api/auth/me")),
      members: await get(members), settings: await get("/api/settings/get"),
      peerSettings: await result(editor.request.get("/api/settings/get")),
      entries: (await get(files + "list", { projectId, recursive: true })).entries
        .map((entry: { path: string }) => entry.path).sort(),
      personal: await get("/api/skills/read", personal), shared: await get("/api/skills/read", shared),
      conversation: await get("/api/agent/get", chat), versions: await get(versions),
      models: await get("/api/ai/media/models"), art: await get(files + "stat", { projectId, path: art }),
      history: await get("/api/asset-library/generation-history", { projectId }),
    });
    const before = await snapshot();
    expect(before.owner.id).toBe(owner.id);
    expect(before.editor.id).toBe(peer.id);
    expect(before.members).toEqual(expect.arrayContaining([
      expect.objectContaining({ userId: owner.id, role: "owner" }),
      expect.objectContaining({ userId: peer.id, role: "editor" }),
    ]));
    expect(before.settings).toMatchObject(settings);
    expect(before.peerSettings.providers).not.toEqual(settings.providers);
    expect(before.entries).toEqual(["第一集", canvas]);
    expect(await (await file(page, canvas)).json()).toEqual(scene);
    expect(await (await file(page, art)).body()).toEqual(image);
    expect(await result(page.request.post("/api/workspaces/text/read", { data: source }))).toMatchObject({
      source, text: "列车进站。",
    });
    expect(before.personal.content).toContain(personal.name);
    expect(before.shared.content).toContain(shared.name);
    expect(before.conversation.messages).toHaveLength(2);
    expect(before.versions).toMatchObject([{ versionNumber: 1 }]);
    expect(before.models).toContainEqual(expect.objectContaining({ modelId: "station108", workflowVersionId: before.versions[0].id }));
    expect(before.history.total).toBe(0);
    const stat = (path: string) => get(files + "stat", { projectId, path });
    const original = [await stat(script), await stat(canvas)];
    expect(original[0]).toMatchObject({ id: source.fileId, revision: source.revision });
    expect(original[1]).toMatchObject({ id: source.canvas.fileId, revision: source.canvas.revision });
    const workspace = "/#/workspace?projectId=" + projectId;
    await editor.goto(workspace);
    await editor.getByRole("button", { name: "编辑正文" }).click();
    const body = editor.getByRole("textbox", { name: "编辑文本内容" });
    await body.press("Control+End");
    await expect(body).toHaveText("列车进站。");
    const editedText = "列车进站。雨停了。";
    const saved = editor.waitForResponse(r => r.request().method() === "POST" && r.url().endsWith("/api/workspaces/text/save")
      && r.request().postDataJSON().nodeId === source.nodeId);
    await editor.keyboard.insertText("雨停了。");
    await expect(body).toHaveText(editedText);
    await editor.getByRole("button", { name: "关闭编辑器" }).click();
    await expect(editor.getByRole("dialog", { name: "编辑正文" })).toHaveCount(0);
    const receipt = await saved;
    expect(receipt.status()).toBe(200);
    expect(receipt.request().postDataJSON()).toMatchObject({
      canvas: source.canvas, nodeId: source.nodeId, fileId: source.fileId, revision: source.revision, text: editedText,
    });
    const updated = (await receipt.json()).data;
    expect(updated).toMatchObject({
      kind: source.kind, canvas: { projectId, path: canvas, fileId: source.canvas.fileId },
      nodeId: source.nodeId, fileId: source.fileId, revision: expect.stringMatching(/^\d+$/),
    });
    expect(updated.revision).not.toBe(source.revision);
    expect(await result(page.request.post("/api/workspaces/text/read", { data: updated }))).toMatchObject({
      source: updated, text: editedText,
    });
    await expect(editor.getByText(editedText)).toBeVisible();
    const title = editor.getByRole("heading", { name: "开场", exact: true });
    await title.hover();
    const box = (await title.boundingBox())!;
    await editor.mouse.move(box.x + 3, box.y + 3);
    await editor.mouse.down();
    await editor.mouse.move(box.x + 43, box.y + 23, { steps: 8 });
    await editor.mouse.up();
    const expected = structuredClone(scene);
    expected.nodes[0].position = { x: 160, y: 180 };
    await expect.poll(async () => (await file(page, canvas)).json()).toEqual(expected);
    await editor.reload();
    await page.goto(workspace);
    for (const actor of [page, editor]) {
      await expect(actor.getByText(editedText)).toBeVisible();
      await expect(actor.getByLabel("开场 → 车站")).toBeVisible();
      await expect(actor.getByLabel("车站原画 → 车站")).toBeVisible();
      await expect.poll(() => actor.getByRole("img", { name: "车站原画", exact: true }).evaluate((el: HTMLImageElement) => el.naturalWidth)).toBe(1);
      expect(await (await file(actor, script)).text()).toBe(editedText);
      expect(await (await file(actor, art)).body()).toEqual(image);
      expect(await (await file(actor, canvas)).json()).toEqual(expected);
    }
    for (const [i, path] of [script, canvas].entries()) {
      const after = await stat(path);
      expect(original[i].id).toBeTruthy();
      expect(after.id).toBe(original[i].id);
      expect(after.revision).not.toBe(original[i].revision);
    }
    expect(await snapshot()).toEqual(before);
    expect((await editor.request.get("/api/skills/read", { params: shared })).status()).toBe(403);
    expect((await editor.request.get("/api/skills/get")).status()).toBe(403);
    const peerSkills = await result(editor.request.get("/api/agent/skills", { params: { projectId } }));
    expect(peerSkills.length).toBeGreaterThan(0);
    for (const skill of peerSkills) expect(skill.scope).toBe("builtin");
    expect((await editor.request.get("/api/agent/get", { params: chat })).status()).toBe(404);
    expect((await editor.request.get(versions)).status()).toBe(403);
    expect((await file(admin, art)).status()).toBe(403);
    await expect(await page.request.delete(members + "/" + peer.id)).toBeOK();
    expect((await editor.request.get("/api/agent/skills", { params: { projectId } })).status()).toBe(403);
    for (const path of [canvas, art, script]) expect((await file(editor, path)).status()).toBe(403);
    expect((await editor.request.get("/api/skills/read", { params: shared })).status()).toBe(403);
    expect((await editor.request.post("/api/workspaces/text/read", { data: source })).status()).toBe(403);
    expect(await (await file(page, art)).body()).toEqual(image);
    expect(calls).toEqual(["/v1/chat/completions"]);
  } finally {
    server.closeAllConnections();
    server.close();
    await editor.close();
    await admin.close();
  }
});
