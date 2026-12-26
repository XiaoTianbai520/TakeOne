import { chooseOption } from "./react/selection";
import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "./e2eAdmin";

const authToken = "e2e-bind-secret-998877";

function buildMinimalMp4(): Buffer {
  const ftyp = Buffer.alloc(20);
  ftyp.writeUInt32BE(20, 0);
  ftyp.write("ftypisom", 4, "ascii");
  ftyp.writeUInt32BE(512, 12);
  ftyp.write("isom", 16, "ascii");

  const mvhd = Buffer.alloc(32);
  mvhd.writeUInt32BE(32, 0);
  mvhd.write("mvhd", 4, "ascii");
  mvhd.writeUInt32BE(1000, 20);
  mvhd.writeUInt32BE(5000, 24);

  const moov = Buffer.alloc(8 + mvhd.length);
  moov.writeUInt32BE(moov.length, 0);
  moov.write("moov", 4, "ascii");
  mvhd.copy(moov, 8);
  return Buffer.concat([ftyp, moov]);
}

const validMp4 = buildMinimalMp4();
const validFlac = Buffer.from([
  0x66, 0x4c, 0x61, 0x43, 0x00, 0x00, 0x00, 0x22,
  0x10, 0x00, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00,
  0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
]);

const objectInfoJson = JSON.stringify({
  MiniMaxH3ImageToVideo: {
    input: {
      required: {
        prompt: ["STRING", {}],
        width: ["INT", {}],
        height: ["INT", {}],
        length: ["INT", {}],
      },
    },
    output_node: false,
  },
  BasicScheduler: {
    input: { required: { steps: ["INT", {}] } },
    output_node: false,
  },
  SaveVideo: {
    input: { required: { video: ["VIDEO"], filename_prefix: ["STRING", {}] } },
    output_node: true,
  },
  LoadAudio: {
    input: { required: { audio: ["STRING", {}] } },
    output_node: false,
  },
  BreezeTTS2VoiceClone: {
    input: { required: { text: ["STRING", {}], reference_audio: ["AUDIO"], max_new_tokens: ["INT", {}] } },
    output_node: false,
  },
  SaveAudioAdvanced: {
    input: { required: { audio: ["AUDIO"], format: [["flac", "mp3", "opus"]] } },
    output_node: true,
  },
});

let comfyUrl = "";
let promptSeq = 0;
const submittedPrompts: Array<{ prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }> }> = [];

const mockComfy = createServer((request, response) => {
  if (request.headers.authorization !== `Bearer ${authToken}`) {
    response.writeHead(401).end();
    return;
  }
  const url = request.url || "";
  if (url === "/system_stats") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({ system: { comfyui_version: "0.3.30" }, devices: [{ name: "cuda:0" }] }));
    return;
  }
  if (url === "/object_info") {
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(objectInfoJson);
    return;
  }
  if (url === "/prompt" && request.method === "POST") {
    const chunks: Buffer[] = [];
    request.on("data", (chunk) => chunks.push(Buffer.from(chunk)));
    request.on("end", () => {
      const body = JSON.parse(Buffer.concat(chunks).toString("utf8")) as {
        prompt?: Record<string, { class_type?: string; inputs?: Record<string, unknown> }>;
      };
      submittedPrompts.push(body);
      const promptId = `e2e-bind-${++promptSeq}`;
      response.writeHead(200, { "Content-Type": "application/json" });
      response.end(JSON.stringify({ prompt_id: promptId }));
    });
    return;
  }
  if (url.startsWith("/history/")) {
    const promptId = url.slice("/history/".length);
    response.writeHead(200, { "Content-Type": "application/json" });
    response.end(JSON.stringify({
      [promptId]: {
        status: { completed: true, status_str: "success" },
        outputs: {
          "14": { videos: [{ filename: `${promptId}.mp4`, subfolder: "", type: "output" }] },
          "9": { audio: [{ filename: `${promptId}.flac`, subfolder: "", type: "output" }] },
        },
      },
    }));
    return;
  }
  if (url.startsWith("/view?")) {
    const isFlac = url.includes(".flac");
    response.writeHead(200, { "Content-Type": isFlac ? "audio/flac" : "video/mp4" });
    response.end(isFlac ? validFlac : validMp4);
    return;
  }
  response.writeHead(404).end();
});

test.beforeAll(async () => {
  await new Promise<void>((resolve) => mockComfy.listen(0, "127.0.0.1", resolve));
  const address = mockComfy.address();
  if (!address || typeof address === "string") throw new Error("模拟 ComfyUI 启动失败");
  comfyUrl = `http://127.0.0.1:${address.port}`;
});

test.afterAll(() => {
  mockComfy.close();
});

test("ComfyUI 动态绑定与多参考工作流：界面配置派生绑定并在画布视频/音频节点验证生效与预校验", async ({ page }) => {
  const admin = await loginOrBootstrapAdmin(page);
  expect(admin.role).toBe("admin");

  const instRes = await page.request.post("/api/comfyui/instances", {
    data: {
      name: "E2E 动态绑定实例",
      scope: "public",
      endpointUrl: comfyUrl,
      authType: "bearer",
      auth: { token: authToken },
      accessPolicy: "all_creators",
    },
  });
  await expect(instRes).toBeOK();
  const instJson = await instRes.json() as { data: { id: string } };
  const instanceId = instJson.data.id;

  // 通过 API 注册并发布一个需要必填参考音频的自定义音频工作流，用于验证画布音频节点预校验与动态参数展示
  const audioDraftRes = await page.request.post(`/api/comfyui/instances/${instanceId}/workflows`, {
    data: {
      scope: "public",
      definition: {
        name: "E2E 条件声音克隆",
        modelId: "e2eVoiceClone",
        mediaType: "audio",
        generationMode: "voice_clone",
        workflowJson: {
          "2": { class_type: "LoadAudio", inputs: { audio: "" } },
          "4": { class_type: "BreezeTTS2VoiceClone", inputs: { text: "", reference_audio: ["2", 0], max_new_tokens: 400 } },
          "9": { class_type: "SaveAudioAdvanced", inputs: { audio: ["4", 0], format: "flac" } },
        },
        inputs: {
          prompt: { enabled: true, required: true },
          supportedFormats: ["wav", "mp3"],
          customParameters: [
            { name: "cfgScale", label: "克隆强度", type: "number", default: 1.5, min: 0.5, max: 5.0, step: 0.5 },
          ],
          referenceInputs: {
            audios: { enabled: true, required: true, minCount: 1, maxCount: 1, acceptsTranscript: true },
          },
        },
        bindings: [
          { nodeId: "2", inputName: "audio", kind: "input", source: "ref.audios[0]" },
          { nodeId: "4", inputName: "text", kind: "input", source: "prompt" },
          {
            nodeId: "4",
            inputName: "max_new_tokens",
            kind: "derived",
            operator: "textFrameBudget",
            params: { source: "prompt", multiplier: 3, min: 400, max: 3000 },
          },
        ],
        outputs: [{ nodeId: "9", mediaType: "audio", field: "audio" }],
      },
    },
  });
  await expect(audioDraftRes).toBeOK();
  const audioWfId = ((await audioDraftRes.json()) as { data: { id: string } }).data.id;
  await expect(await page.request.post(`/api/comfyui/workflows/${audioWfId}/publish`, { data: {} })).toBeOK();

  await page.goto("/#/home");
  const button = (name: string) => page.getByRole("button", { name, exact: true });
  await button("设置").click();
  await button("ComfyUI").click();
  await page.getByRole("article", { name: "E2E 动态绑定实例" }).getByRole("button", { name: "管理工作流" }).click();
  await button("导入 ComfyUI API JSON").click();
  await page.getByLabel("工作流名称").fill("E2E 动态帧率视频");
  await page.getByLabel("媒体模型 ID").fill("e2eDynamicVideo");
  await chooseOption(page, "媒体类型", "视频");
  const videoGraph = JSON.stringify({
    "5": { class_type: "MiniMaxH3ImageToVideo", inputs: { prompt: "", width: 608, height: 352, length: 124 } },
    "7": { class_type: "BasicScheduler", inputs: { steps: 20 } },
    "14": { class_type: "SaveVideo", inputs: { video: ["5", 0], filename_prefix: "e2eVid" } },
  }, null, 2);
  await page.getByLabel("ComfyUI API JSON", { exact: true }).fill(videoGraph);
  await page.getByText("通用参数 · 提示词、尺寸、时长与音色").click();
  await page.getByLabel("通用参数 JSON").fill(JSON.stringify({
    prompt: { enabled: true, required: true }, supportedDurations: [5, 8],
  }));
  await button("添加参数").click();
  await page.getByLabel("参数名", { exact: true }).fill("profile");
  await page.getByLabel("显示名称", { exact: true }).fill("加速档位");
  await chooseOption(page, "参数类型", "下拉");
  await page.getByLabel("默认值", { exact: true }).fill("turbo4");
  await page.getByLabel("下拉选项 JSON 数组").fill(JSON.stringify(["official", "turbo4"]));
  for (const [index, node, input, config] of [
    [1, "#5 MiniMaxH3ImageToVideo", "prompt", null],
    [2, "#5 MiniMaxH3ImageToVideo", "length", { operator: "durationToFrames", params: { source: "duration", mode: "grid", fps: 24, step: 17, offset: 5 } }],
    [3, "#7 BasicScheduler", "steps", { operator: "mapLookup", params: { source: "custom.profile", map: { official: 20, turbo4: 4 }, fallback: 20 } }],
  ] as const) {
    await button("添加绑定").click();
    await chooseOption(page, "目标节点 " + index, node);
    await chooseOption(page, "节点输入 " + index, input);
    if (config) {
      await chooseOption(page, "绑定方式 " + index, "派生计算");
      await page.getByLabel("绑定配置 " + index).fill(JSON.stringify(config));
    } else await page.getByLabel("输入来源 1").fill("prompt");
  }
  await button("保存并验证").click();
  await expect(page.getByText("验证通过", { exact: true })).toBeVisible();
  await button("发布版本").click();
  await expect(page.getByRole("article", {name: "E2E 动态帧率视频"})).toContainText("已发布 v1");
  const created = await page.request.post("/api/workspaces/projects", { data: { name: "动态绑定画布项目" } });
  await expect(created).toBeOK();
  await page.goto("/#/workspace?projectId=" + (await created.json()).data.id);
  await button("添加视频生成节点").click();
  await button("编辑视频生成").click();
  await chooseOption(page, "生成模型", /E2E 动态帧率视频/);
  await expect(page.getByRole("button", { name: /加速档位/ })).toContainText("turbo4");
  await chooseOption(page, "时长", "8 秒");
  await page.getByLabel("原始提示词").fill("赛博雨夜镜头推进");
  const beforeCount = submittedPrompts.length;
  await page.getByRole("button", { name: "生成视频", exact: true }).click();

  // 核实 ComfyUI 收到 8s -> 192 帧与 profile=turbo4 -> steps=4
  await expect.poll(() => submittedPrompts.length, { timeout: 20000 }).toBeGreaterThan(beforeCount);
  const submitted = submittedPrompts[submittedPrompts.length - 1];
  expect(submitted?.prompt?.["5"]?.inputs?.prompt).toBe("赛博雨夜镜头推进");
  expect(submitted?.prompt?.["5"]?.inputs?.length).toBe(192);
  expect(submitted?.prompt?.["7"]?.inputs?.steps).toBe(4);

  await button("关闭编辑").click();
  await button("添加音频生成节点").click();
  await button("编辑音频生成").click();
  await chooseOption(page, "生成模型", /E2E 条件声音克隆/);
  await expect(page.getByLabel("参考转写")).toBeVisible();
  await expect(page.getByLabel("克隆强度")).toBeVisible();
  await page.getByLabel("原始提示词").fill("缺少参考原声。");
  await expect(page.getByRole("alert")).toContainText(/参考音频|音频参考/);
  await expect(button("生成音频")).toBeDisabled();
  expect(submittedPrompts).toHaveLength(beforeCount + 1);
});
