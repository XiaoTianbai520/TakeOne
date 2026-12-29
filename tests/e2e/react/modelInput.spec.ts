import { chooseOption } from "./selection";
import { expect, test } from "../browserTest";
import { dressScene, recordingProvider } from "./modelInput";

test("模型输入逐项对应真实请求，保留四个来源和重复提及", async ({page}) => {
  const provider = await recordingProvider();
  try {
    await dressScene(page, "subject_input_93", provider.baseUrl);
    await page.getByRole("heading",{name:"造型",exact:true}).click();
    await chooseOption(page, "模型", "水彩");
    const preview = page.getByLabel("模型收到的文字");
    await expect(preview).toBeHidden();
    await page.getByRole("button",{name:"更多设置"}).click();
    await page.getByText("模型输入预览").click();
    const text = "插画 图1穿图2，图1回眸图3图4";
    await expect(preview).toHaveText(text + " · 1:1", {timeout:6000});
    await chooseOption(page, "画面比例", "4:3");
    await expect(preview).toHaveText(text + " · 4:3");
    const images = [];
    for (const name of ["图 1 · 夏禾 · 参考图", "图 2 · 青衣 · 参考图", "图 3 · 站台 · 参考图", "图 4 · 雨伞 · 参考图"]) {
      const image = page.getByRole("img", {name});
      await expect(image).toBeVisible();
      images.push(await image.evaluate(async (img:HTMLImageElement) => {
        const bytes = await (await fetch(img.src)).arrayBuffer();
        return "data:image/png;base64," + btoa(String.fromCharCode(...new Uint8Array(bytes)));
      }));
    }
    expect(images[0]).not.toBe(images[1]);
    expect(images).toEqual([images[0],images[1],images[1],images[0]]);
    expect(provider.requests).toHaveLength(0);
    await page.screenshot({path:".tmp/react/model-input.png",animations:"disabled"});
    await page.getByRole("button",{name:"生成",exact:true}).click();
    await expect.poll(() => provider.requests).toEqual([{prompt:text + " · 4:3",images,ratio:"4:3",n:1}]);
  } finally { provider.close(); }
});

test("模型输入超过三张上限时保留四图、说明来源且无法少传", async ({page}) => {
  const provider = await recordingProvider();
  try {
    const { read, prompt } = await dressScene(page,"subject_limit_93",provider.baseUrl);
    await page.getByRole("heading",{name:"造型",exact:true}).click();
    const response = page.waitForResponse(r => r.url().endsWith("/api/ai/media/preview"));
    await chooseOption(page, "模型", "速写");
    const preview = await response;
    const { message, data } = await preview.json();
    expect(preview.status()).toBe(400);
    expect(data.code).toBe("MODEL_INPUT_INVALID");
    expect(message).toMatch(/3/);
    await expect(page.getByRole("alert")).toContainText(message);
    await expect(page.getByRole("button",{name:"生成",exact:true})).toBeDisabled();
    await expect(page.getByLabel("创作提示词")).toHaveValue(prompt);
    expect((await read()).nodes.at(-1).data.mentions).toHaveLength(5);
    expect((await read()).edges).toHaveLength(4);
    expect(provider.requests).toHaveLength(0);
  } finally {provider.close();}
});

test("分镜编排三组待输入镜头，局部改第二镜不影响其他镜头与正文且零提交", async ({ page }) => {
  const provider = await recordingProvider();
  try {
    const { projectId, write, read } = await dressScene(page, "storyboard_three_116", provider.baseUrl);
    const scene = {
      toonflowCanvas: true,
      viewport: { x: 0, y: 0, zoom: 0.7 },
      nodes: [
        { id: "script", type: "textNode", width:304,height:172,position: { x: 40, y: 120 }, data: { label: "分镜脚本",prompt:"",mentions:[],parameters:{} } },
        ...[1, 2, 3].flatMap(n => [
          {
            id: `img-${n}`,
            type: "imageNode", width:304,height:178,
            position: { x: 380, y: (n - 1) * 280 },
            data: { label: `镜头 0${n} 图片`, prompt: `海面 0${n}`, mentions: [], parameters:{} },
          },
          {
            id: `vid-${n}`,
            type: "videoNode",width:358,height:178,
            position: { x: 740, y: (n - 1) * 280 },
            data: {
              label: `镜头 0${n} 视频`,
              parameters:{},
              prompt: `@镜头 0${n} 图片 推镜 0${n}`,
              mentions:[{sourceId:`img-${n}`,start:0,end:9}],
            },
          },
        ]),
      ],
      edges: [1, 2, 3].flatMap(n => [
        { id: `e-iv-${n}`, source: `img-${n}`, target: `vid-${n}` },
      ]),
    };
    await write(scene);
    await page.setViewportSize({ width: 1440, height: 900 });
    await page.goto("/#/workspace?projectId=" + projectId);

    for (const n of [1, 2, 3]) {
      await expect(page.getByRole("heading", { name: `镜头 0${n} 图片`, exact: true })).toBeVisible();
      await expect(page.getByRole("heading", { name: `镜头 0${n} 视频`, exact: true })).toBeVisible();
    }
    await expect(page.getByText("生成中")).toHaveCount(0);
    await expect(page.getByText("等待输入").first()).toBeVisible();

    await page.getByRole("heading", { name: "镜头 02 视频", exact: true }).click();
    const panel = page.getByRole("region", { name: "镜头 02 视频 视频提示词面板" });
    await expect(panel).toBeVisible();
    await expect(panel.getByRole("button", { name: "生成", exact:true })).toBeDisabled();
    await panel.getByRole("textbox", { name: "创作提示词" }).press("Control+End");
    await page.keyboard.insertText(" 改为航拍俯冲 02");
    await expect(page.getByText("已保存", { exact: true })).toBeVisible();

    await page.reload();
    const saved = await read();
    expect(saved.nodes.find((n: { id: string }) => n.id === "vid-1").data.prompt).toBe("@镜头 01 图片 推镜 01");
    expect(saved.nodes.find((n: { id: string }) => n.id === "vid-2").data.prompt).toBe("@镜头 02 图片 推镜 02 改为航拍俯冲 02");
    expect(saved.nodes.find((n: { id: string }) => n.id === "vid-3").data.prompt).toBe("@镜头 03 图片 推镜 03");
    expect(saved.nodes.find((n: { id: string }) => n.id === "script").data.label).toBe("分镜脚本");
    expect(provider.requests).toHaveLength(0);
  } finally {
    provider.close();
  }
});
