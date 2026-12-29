import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { placeFixtures, uploadFixture } from "./placement";
import { editableCanvas, saveNodeText, unboundTextNodes } from "./canvasFixture";

const button = (page: Page, name: string) => page.getByRole("button", { name, exact: true });

async function project(page: Page, username: string) {
  await configuredMember(page, username);
  const response = await page.request.post("/api/workspaces/projects", { data: { name: "分镜" } });
  await expect(response).toBeOK();
  const projectId = (await response.json()).data.id;
  return {
    projectId,
    open: () => page.goto("/#/workspace?projectId=" + projectId),
    async put(path: string, data: string | Buffer) {
      const saved = await page.request.put("/api/workspaces/files/write", {
        params: { projectId, path, exclusive: true }, headers: { "Content-Type": "application/octet-stream" }, data: Buffer.from(data),
      });
      await expect(saved).toBeOK();
      const { id: fileId, revision } = (await saved.json()).data;
      return { projectId, path, fileId, revision };
    },
    async read(path: string) {
      const file = await page.request.get("/api/workspaces/files/read", { params: { projectId, path } });
      await expect(file).toBeOK();
      return file.json();
    },
  };
}

async function drag(page: Page, x: number, y: number, dx: number, dy: number) {
  await page.mouse.move(x, y);
  await page.mouse.down();
  await page.mouse.move(x + dx, y + dy, { steps: 8 });
  await page.mouse.up();
}

function card(id: string, type: "textNode" | "imageNode" | "videoNode" | "audioNode",
  label: string, x: number, y: number, source?: { id: string; label: string }) {
  const prompt = source ? "@" + source.label : "";
  return {
    id, type, position: { x, y }, width: 304, height: 178,
    data: { label, prompt, parameters: {}, mentions: source ? [{sourceId:source.id, start:0, end:prompt.length}] : [] },
  };
}

test("全屏画布拒绝旧分组与父组字段，移动后重开保留连线与文件引用", async ({ page }) => {
  const files = await project(page, "canvas_existing_73");
  const path = "第一集/开场.json";
  const [source] = await placeFixtures(page, files.projectId, path,
    [await uploadFixture(page, files.projectId, "车站参考.png")], true);
  const { doc: scene, writeStatus, write } = await editableCanvas(page, files.projectId, path);
  expect(scene.nodes[0].id).toBe(source);
  scene.viewport = { x: 0, y: 0, zoom: 1 };
  scene.nodes[0].position = {x: 600, y: 460};
  const story = card("story","textNode","开场",140,160);
  const image = card("scene","imageNode","车站",600,160,{ id: "story", label: "开场" });
  Object.assign(image.data, { providerId: "local", modelId: "studio", prompt: "@开场 夜景" });
  scene.nodes.push(story,image);
  scene.edges.push({id:"ref",source:story.id,target:image.id});
  for (const obsolete of [{...story,type:"canvasGroup"},{...story,parentNode:"group"}]) {
    expect(await writeStatus({...scene,nodes:[scene.nodes[0],obsolete,image]})).toBe(400);
  }
  await saveNodeText(page, await write(scene), "story", "夜班列车进站");
  scene.nodes[1].data.textPath = "assets/story/content.md";
  await files.open();
  await expect(page.getByText("夜班列车进站")).toBeVisible();
  await expect.poll(() => page.getByRole("img", {name: "车站参考"}).evaluate((el: HTMLImageElement) => el.naturalWidth)).toBe(1);
  await expect(page.getByLabel("开场 → 车站")).toBeVisible();
  await drag(page, 180, 180, 30, 45);
  await expect(page.getByText("已保存", {exact:true})).toBeVisible();
  scene.nodes[1].position = { x: 170, y: 205 };
  await expect.poll(() => files.read(path)).toEqual(scene);
  await page.reload();
  await expect(page.getByText("夜班列车进站")).toBeVisible();
  await expect(page.getByLabel("开场 → 车站")).toBeVisible();
  const box = await page.getByRole("group", {name: "开场", exact: true}).boundingBox();
  expect(box?.x).toBeCloseTo(170, 0);
  expect(box?.y).toBeCloseTo(205, 0);
});

test("选择工具框选、整组移动一次撤销，菜单键盘不影响画布", async ({ page }) => {
  const files = await project(page, "canvas_gestures");
  const path = "手势.json";
  const nodes = [
    card("a", "imageNode", "甲", 180, 150),
    card("b", "videoNode", "乙", 650, 150),
  ];
  await files.put(path, JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } }));
  await files.open();
  const first = page.getByRole("group", { name: "甲", exact: true });
  const second = page.getByRole("group", { name: "乙", exact: true });
  await expect(second).toBeVisible();
  await button(page, "小地图").click();
  await expect(page.getByRole("img", { name: "小地图" }).locator("rect")).toHaveCount(2);
  await drag(page, 112, 94, 1020, 428);
  await expect(first.locator("[data-selected]")).toBeVisible();
  await expect(second.locator("[data-selected]")).toBeVisible();
  await drag(page, 740, 230, 60, 32);
  await expect.poll(async () => (await first.boundingBox())?.x).toBe(240);
  await expect.poll(async () => (await second.boundingBox())?.x).toBe(710);
  await page.keyboard.press("Control+z");
  await expect.poll(async () => (await first.boundingBox())?.x).toBe(180);
  await expect.poll(async () => (await second.boundingBox())?.x).toBe(650);
  await page.mouse.click(1270, 540, { button: "right" });
  await expect(page.getByRole("menu", { name: "添加节点" })).toBeVisible();
  await page.keyboard.press("Delete");
  await page.keyboard.press("Escape");
  await expect(first).toBeVisible();
  await expect(second).toBeVisible();
});

test("全屏画布管理标题隔离删除，撤销和标题删除后能重新单选提及", async ({ page }) => {
  const files = await project(page, "canvas_focus_cleanup");
  const nodes = [
    card("a", "imageNode", "甲", 180, 150),
    card("b", "textNode", "乙", 740, 180),
  ];
  await files.put("选择.json", JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } }));
  await files.open();
  const first = page.getByRole("heading", { name: "甲", exact: true });
  const second = page.getByRole("heading", { name: "乙", exact: true });
  const prompt = page.getByRole("textbox", { name: "创作提示词", exact: true });
  await first.click();
  await expect(prompt).toBeVisible();
  await button(page, "画布管理").click();
  await page.getByRole("heading", { name: "画布管理", exact: true }).click();
  await page.keyboard.press("Delete");
  await button(page, "关闭画布管理").click();
  await expect(first).toBeVisible();
  await button(page, "添加文本节点").click();
  await expect(page.getByRole("heading", { name: "文本", exact: true })).toBeVisible();
  await page.keyboard.press("Control+z");
  await first.click();
  await expect(prompt).toBeVisible();
  await second.hover();
  await button(page, "复制 乙").click();
  await expect(page.getByRole("heading", { name: "乙 1", exact: true })).toBeVisible();
  await page.keyboard.press("Control+z");
  await first.click();
  await expect(prompt).toBeVisible();
  await prompt.fill("开场");
  await prompt.press("End");
  await prompt.pressSequentially("@");
  await expect(button(page, "文本 · 乙")).toBeVisible();
  await prompt.press("Escape");
  await prompt.press("Home");
  await prompt.press("Enter");
  await expect(prompt).toHaveValue("\n开场@");
  await expect(page.getByLabel("乙 → 甲")).toHaveCount(0);
  await second.click();
  await button(page, "删除 乙").click();
  await first.click();
  await expect(prompt).toBeVisible();
});

test("全屏画布选中容差、直接连线、键盘提及和边缘悬浮栏", async ({ page }) => {
  const files = await project(page, "canvas_node_targets");
  const path = "输入.json";
  const nodes = [
    card("a", "imageNode", "甲", 180, 150),
    card("b", "videoNode", "乙", 780, 165),
    card("c", "textNode", "丙", 950, 580),
    card("d", "audioNode", "丁", 180, 735),
  ];
  await files.put(path, JSON.stringify({ toonflowCanvas: true, nodes, edges: [], viewport: { x: 0, y: 0, zoom: 1 } }));
  await files.open();
  const first = page.getByRole("group", { name: "甲", exact: true });
  await expect(first).toBeVisible();
  await drag(page, 265, 220, 4, 4);
  await expect(page.getByRole("textbox", { name: "创作提示词" })).toBeVisible();
  expect((await first.boundingBox())!.x).toBe(180);
  const from = (await page.getByLabel("甲输出", { exact: true }).boundingBox())!;
  await drag(page, from.x + 6, from.y + 6, 920 - from.x, 220 - from.y);
  await expect(page.getByLabel("甲 → 乙")).toBeVisible();
  await page.mouse.click(870, 204);
  const prompt = page.getByRole("textbox", { name: "创作提示词", exact: true });
  await prompt.press("End");
  await prompt.pressSequentially("@");
  await expect(button(page, "文本 · 丙")).toBeVisible();
  await prompt.press("ArrowDown");
  await prompt.press("Enter");
  await expect(page.getByLabel("丙 → 乙")).toBeVisible();
  await page.mouse.click(253, 778);
  await expect(page.getByRole("textbox", { name: "创作提示词", exact: true })).toBeVisible();
  await button(page, "更多设置").click();
  await expect(page.getByText("模型输入预览")).toBeInViewport({ratio:1});
});

test("全屏画布深浅主题下菜单、画布边界、平移和缩放可达", async ({ page }) => {
  test.setTimeout(90000);
  const files = await project(page, "canvas_layout_73");
  await files.open();
  const stage = page.getByLabel("画布", {exact:true});
  await expect(stage).toBeVisible();
  await button(page, "添加文本节点").click();
  const node = page.getByRole("group", {name:"文本", exact:true});
  await expect(node).toBeVisible();
  const start = (await node.boundingBox())!;
  await page.keyboard.down("Space");
  await drag(page, 300, 300, 50, 80);
  await page.keyboard.up("Space");
  await expect.poll(async () => (await node.boundingBox())!.x).toBeGreaterThan(start.x + 40);
  await expect.poll(async () => (await node.boundingBox())!.y).toBeGreaterThan(start.y + 70);
  for (const theme of ["dark", "light"]) {
    if (theme === "light") {
      await button(page, "设置").click();
      await page.getByText("浅色", {exact:true}).click();
      await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
      await page.keyboard.press("Escape");
    }
    await expect(stage).toHaveCSS("background-color", theme === "light" ? "rgb(246, 246, 246)" : "rgb(13, 13, 13)");
    await expect(node.getByRole("button", {name:"编辑正文",exact:true})).toHaveCSS("color", await node.getByRole("heading").evaluate(el => getComputedStyle(el).color));
    const brightness = await button(page, "添加文本节点").evaluate(el => {
      const ctx = document.createElement("canvas").getContext("2d")!;
      ctx.fillStyle = getComputedStyle(el).color;
      ctx.fillRect(0, 0, 1, 1);
      return ctx.getImageData(0, 0, 1, 1).data[0];
    });
    if (theme === "dark") expect(brightness).toBeGreaterThan(220);
    else expect(brightness).toBeLessThan(50);
    for (const [width, height] of [[1280,720],[1600,960],[2560,1440]]) {
      await page.setViewportSize({width, height});
      await expect.poll(() => stage.boundingBox()).toEqual({x:0, y:0, width, height});
      for (const action of ["添加文本节点", "添加图片节点", "添加视频节点", "添加音频节点", "切换画布", "设置", "适应画布"]) {
        await expect(button(page, action)).toBeInViewport({ ratio: 1 });
      }
      await expect(page.getByRole("button", {name:/添加(主体|剪辑器|.*生成)节点/})).toHaveCount(0);
      await button(page, "适应画布").click();
      await expect(node).toBeInViewport({ratio:1});
      const fit = (await node.boundingBox())!;
      await button(page, "缩小").click();
      await expect.poll(async () => (await node.boundingBox())!.width).toBeLessThan(fit.width);
      await button(page, "放大").click();
      await expect.poll(async () => (await node.boundingBox())!.width).toBeCloseTo(fit.width, 0);
      await page.mouse.click(width - 12, height - 64, {button: "right"});
      await expect(page.getByRole("menuitem")).toHaveText(["文本","图片","视频","音频"]);
      await expect(page.getByRole("menuitem", {name:"音频"})).toBeInViewport({ratio:1});
      await page.screenshot({path: ".tmp/react/canvas-" + theme + "-" + width + ".png", animations:"disabled"});
      await page.keyboard.press("Escape");
      await expect(page.getByRole("menu")).toHaveCount(0);
    }
  }
  await page.mouse.dblclick(220, 220);
  await page.getByRole("menuitem", {name:"图片"}).click();
  await expect(page.getByRole("group", {name:"图片", exact:true})).toBeVisible();
  await expect(page.getByText("已保存", {exact:true})).toBeVisible();
  await page.reload();
  await expect(node).toBeVisible();
  await expect.poll(async () => (await node.boundingBox())!.width).toBeCloseTo(start.width, 0);
});

const item = (page: Page, name: string) => page.getByRole("menuitem", {name, exact:true});

test("全屏画布连续编辑、连线后立即切换，重开项目恢复最后的画布", async ({ page }) => {
  const files = await project(page, "canvas_switch_73");
  await files.open();
  await button(page, "切换画布").click();
  await item(page, "新建画布").click();
  await page.getByRole("textbox", {name:"画布名称"}).fill("夜景");
  await button(page, "创建画布").click();
  await expect(button(page,"切换画布")).toContainText("夜景");
  await button(page,"添加图片节点").click();
  await page.mouse.dblclick(330, 460);
  await item(page, "文本").click();
  const source = (await page.getByLabel("文本输出", {exact:true}).boundingBox())!;
  const target = (await page.getByLabel("图片输入", {exact:true}).boundingBox())!;
  await drag(page, source.x+6, source.y+6, target.x-source.x, target.y-source.y);
  await expect(page.getByLabel("文本 → 图片")).toBeVisible();
  await button(page,"切换画布").click();
  await item(page, "画布1").click();
  await expect(button(page,"切换画布")).toContainText("画布1");
  await expect(page.getByLabel("文本 → 图片")).toHaveCount(0);
  expect((await files.read("夜景.json")).edges).toHaveLength(1);
  await button(page,"添加视频节点").click();
  await button(page,"切换画布").click();
  await item(page,"夜景").click();
  await expect(page.getByLabel("文本 → 图片")).toBeVisible();
  expect((await files.read("画布1.json")).nodes).toMatchObject([{type:"videoNode"}]);
  await page.reload();
  await expect(button(page,"切换画布")).toContainText("夜景");
  await expect(page.getByLabel("文本 → 图片")).toBeVisible();
});

test("全屏画布版本冲突保留草稿，明确放弃后才读取同事的新版本", async ({ page }) => {
  const files = await project(page, "canvas_conflict_73");
  await files.open();
  await expect(button(page, "添加文本节点")).toBeVisible();
  const other = await page.context().newPage();
  try {
    await other.goto(page.url());
    await button(other, "添加音频节点").click();
    await expect(other.getByText("已保存", { exact: true })).toBeVisible();
    await button(page, "添加文本节点").click();
    await expect(page.getByRole("alert")).toContainText("版本冲突");
    await button(page, "返回首页").click();
    await expect(page.getByRole("group", {name:"文本", exact:true})).toBeVisible();
    await button(page, "载入最新版本").click();
    await button(page, "取消").click();
    await expect(page.getByRole("group", {name:"文本", exact:true})).toBeVisible();
    await button(page, "载入最新版本").click();
    await button(page, "放弃本页修改").click();
    await expect(page.getByRole("group", {name:"音频", exact:true})).toBeVisible();
    await expect(page.getByRole("group", {name:"文本", exact:true})).toHaveCount(0);
    expect((await files.read("画布1.json")).nodes).toMatchObject([{type:"audioNode"}]);
  } finally {
    await other.close();
  }
});

async function groupedCanvas(page: Page, account: string) {
  const files = await project(page, account);
  const path = "夜景.json";
  const labels = ["开场","列车","街道","散场"];
  const ids = ["a","b","c","d"];
  const scene = {
    toonflowCanvas: true, viewport: { x: 0, y: 0, zoom: 1 },
    nodes: ids.map((id,i) => {
      const node = card(id, "textNode", labels[i], [132, 500, 3832, 4200][i], i%2 ? 240 : 175,
        i ? {id: ids[i-1], label: labels[i-1]} : undefined);
      return {...node, data: {...node.data, textPath: "assets/" + id + "/content.md"}};
    }),
    edges: ids.slice(1).map((target,i) => ({id: ids[i]+target, source: ids[i], target})),
  };
  const nodes = unboundTextNodes(scene.nodes);
  let canvas = await files.put(path, JSON.stringify({ ...scene, nodes }));
  for (const node of nodes) {
    if (node.type !== "textNode") continue;
    canvas = (await saveNodeText(page, canvas, node.id, "剧本 " + node.data.label)).canvas;
  }
  expect(await files.read(path)).toEqual(scene);
  await files.open();
  await expect(page.getByLabel("开场 → 列车")).toBeVisible();
  return { scene, read: () => files.read(path) };
}

test("画布管理按名称和引用定位已有节点，不增加副本", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 720 });
  const { scene, read } = await groupedCanvas(page, "manager_lookup_74");
  const panel = page.getByRole("complementary", {name:"画布管理"});
  await expect(panel).toHaveCount(0);
  await button(page, "画布管理").click();
  const resize = panel.getByRole("separator");
  const width = (await panel.boundingBox())!.width;
  await resize.press("ArrowRight");
  await expect.poll(async () => (await panel.boundingBox())!.width).toBeGreaterThan(width);
  const search = panel.getByRole("textbox", {name:"搜索节点或编组"});
  await search.fill("街道");
  await expect(button(page, "定位 开场")).toHaveCount(0);
  const node = (name: string) => page.getByRole("group", {name, exact:true});
  await button(page, "定位 街道").click();
  await expect(node("街道")).toBeInViewport({ratio:1});
  await expect(button(page, "引用 列车")).toBeVisible();
  await expect(button(page, "被引用 散场")).toBeVisible();
  await button(page, "引用 列车").click();
  await expect(button(page, "引用 开场")).toBeVisible();
  await expect(node("列车")).toBeInViewport({ratio:1});
  await search.fill("散场");
  await button(page, "定位 散场").click();
  await expect(node("散场")).toBeInViewport({ratio:1});
  await expect(page.getByText("已保存", {exact:true})).toBeVisible();
  await expect.poll(read).toMatchObject({nodes:scene.nodes,edges:scene.edges});
  await button(page, "打开助手").click();
  await expect(page.getByText("正在加载助手…")).toHaveCount(0);
  for (const theme of ["dark", "light"]) {
    if (theme === "light") {
      await button(page, "设置").click();
      await page.getByText("浅色", {exact:true}).click();
      await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
      await button(page, "关闭设置").click();
    }
    for (const width of [1280, 1600, 2560]) {
      await page.setViewportSize({width, height:720});
      await expect.poll(async () => (await page.getByLabel("画布", {exact:true}).boundingBox())!.width).toBe(width - (await page.getByRole("complementary", { name: "AI 对话" }).boundingBox())!.width - (await panel.boundingBox())!.width);
      await button(page, "定位 散场").click();
      const card = node("散场");
      await expect.poll(async () => (await card.boundingBox())!.x).toBeGreaterThan((await button(page, "添加文本节点").boundingBox())!.x + 48);
      await expect.poll(async () => {
        const box = (await card.boundingBox())!;
        return box.x + box.width;
      }).toBeLessThan((await page.getByRole("complementary", { name: "AI 对话" }).boundingBox())!.x);
      await page.screenshot({path: ".tmp/react/manager-" + theme + "-" + width + ".png", animations:"disabled"});
    }
  }
  await button(page, "关闭画布管理").click();
  await expect(panel).toHaveCount(0);
});

test("画布管理深浅主题只高亮选中或拖动节点的直接连线，关闭后重开仍关闭", async ({ page }) => {
  test.setTimeout(90000);
  const { read, scene } = await groupedCanvas(page, "manager_lines_74");
  const stroke = (name: string) => page.getByLabel(name).locator("path").first();
  const lines = [stroke("开场 → 列车"), stroke("列车 → 街道"), stroke("街道 → 散场")];
  const title = (name: string) => page.getByRole("heading", { name, exact:true });
  for (const dark of [true, false]) {
    if (!dark) {
      await button(page, "设置").click();
      await page.getByText("浅色", {exact:true}).click();
      await expect(page.locator("body")).toHaveCSS("color-scheme", "light");
      await button(page, "关闭设置").click();
    }
    const muted = dark ? "rgb(158, 158, 158)" : "rgb(102, 102, 102)";
    const active = dark ? "rgb(244, 244, 244)" : "rgb(20, 20, 20)";
    await title("列车").click();
    await expect(lines[0]).toHaveCSS("stroke", active);
    await expect(lines[1]).toHaveCSS("stroke", active);
    await expect(lines[2]).toHaveCSS("stroke", muted);
    await page.mouse.click(200, 550);
    for (const line of lines) await expect(line).toHaveCSS("stroke", muted);
    const {x,y} = (await title("开场").boundingBox())!;
    await page.mouse.move(x+3, y+3);
    await page.mouse.down();
    await page.mouse.move(x+25, y+27, {steps:5});
    await expect(lines[0]).toHaveCSS("stroke", active);
    await expect(lines[1]).toHaveCSS("stroke", muted);
    await expect(lines[2]).toHaveCSS("stroke", muted);
    await page.mouse.up();
    await expect(lines[0]).toHaveCSS("stroke", muted);
  }
  await title("列车").click();
  await button(page, "设置").click();
  await button(page, "界面偏好").click();
  await page.getByText("高亮直接连线", {exact:true}).click();
  await expect(page.getByRole("switch", {name:"高亮直接连线"})).not.toBeChecked();
  await button(page, "关闭设置").click();
  for (const line of lines) await expect(line).toHaveCSS("stroke", "rgb(102, 102, 102)");
  await expect(page.getByText("已保存", {exact:true})).toBeVisible();
  await page.reload();
  await title("列车").click();
  for (const line of lines) await expect(line).toHaveCSS("stroke", "rgb(102, 102, 102)");
  expect((await read()).edges).toEqual(scene.edges);
});

test("画布管理自动布局保留节点顺序、跨屏引用和正文，支持撤销与重开", async ({ page }) => {
  const { read, scene } = await groupedCanvas(page, "manager_layout_74");
  const layout = button(page, "自动布局");
  await expect(layout).toBeEnabled();
  await layout.click();
  const node = (name: string) => page.getByRole("group", {name, exact:true});
  async function checkLayout() {
    let last = 0;
    for (const text of ["开场", "列车", "街道", "散场"]) {
      await expect(node(text)).toBeInViewport({ratio:0.9999});
      const child = (await node(text).boundingBox())!;
      expect(child.x).toBeGreaterThan(last);
      await expect(node(text)).toContainText("剧本 " + text);
      last = child.x + child.width;
    }
  }
  await checkLayout();
  await button(page, "撤销").click();
  await expect(node("散场")).not.toBeInViewport();
  await expect.poll(read).toMatchObject({ nodes:scene.nodes, edges:scene.edges });
  await layout.click();
  await expect(page.getByText("已保存", {exact:true})).toBeVisible();
  const result = await read();
  expect(result.nodes).toHaveLength(scene.nodes.length);
  expect(result.nodes).toMatchObject(scene.nodes.map(({position, ...node}) => node));
  expect(result.edges).toEqual(scene.edges);
  await page.reload();
  await checkLayout();
});

test("画布只提供四种节点，待产出连线等待输入、非法连接拦截与重开保留", async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 720 });
  const files = await project(page, "canvas_pending_editor_116");
  let submissions = 0;
  page.on("request", req => { if (req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks")) submissions++; });
  await files.open();
  // 等画布可操作后在三个独立的空白位置添加节点，避免双击到默认居中的图片节点。
  const canvas = page.getByRole("application", { name: "画布" });
  for (const [x, y, name] of [[280, 240, "图片"], [620, 335, "视频"], [1000, 250, "音频"]] as const) {
    await canvas.dblclick({ position: { x, y } });
    await expect(page.getByRole("menuitem")).toHaveText(["文本","图片","视频","音频"]);
    await item(page, name).click();
    await page.getByLabel("创作提示词").press("Escape");
  }

  const imgOut = (await page.getByLabel("图片输出", { exact: true }).boundingBox())!;
  const vidIn = (await page.getByLabel("视频输入", { exact: true }).boundingBox())!;
  const vidOut = (await page.getByLabel("视频输出", { exact: true }).boundingBox())!;
  const audioOut = (await page.getByLabel("音频输出", { exact: true }).boundingBox())!;

  const imgIn = (await page.getByLabel("图片输入", { exact:true }).boundingBox())!;
  await drag(page, vidOut.x + 6, vidOut.y + 6, imgIn.x - vidOut.x, imgIn.y - vidOut.y);
  await expect(page.getByLabel("视频 → 图片")).toHaveCount(0);
  await drag(page, imgOut.x + 6, imgOut.y + 6, vidIn.x - imgOut.x, vidIn.y - imgOut.y);
  await expect(page.getByLabel("图片 → 视频")).toBeVisible();
  await drag(page, audioOut.x + 6, audioOut.y + 6, vidIn.x - audioOut.x, vidIn.y - audioOut.y);
  await expect(page.getByLabel("音频 → 视频")).toBeVisible();
  await expect(page.getByText("等待输入").first()).toBeVisible();
  await expect(button(page, "打开剪辑器")).toHaveCount(0);
  await expect(button(page, "拼接视频")).toHaveCount(0);
  await expect(page.getByText("已保存", { exact: true })).toBeVisible();

  await page.reload();
  await expect(page.getByLabel("图片 → 视频")).toBeVisible();
  await expect(page.getByLabel("音频 → 视频")).toBeVisible();
  await expect(page.getByText("等待输入").first()).toBeVisible();
  expect(submissions).toBe(0);
});
