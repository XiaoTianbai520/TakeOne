import { createServer } from "node:http";
import { expect, test } from "@playwright/test";
import { loginOrBootstrapAdmin } from "../e2eAdmin";
import { dressScene } from "./modelInput";

test("画布工作流校验完整参考、动态绑定、断流重开和定向取消", async ({ page }) => {
  test.setTimeout(100000);
  const prompts: object[] = [];
  const uploaded: Buffer[] = [];
  const cancelled: string[] = [];
  let finish = false;
  const pixel = Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=", "base64");
  const server = createServer(async (req, res) => {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk);
    const raw = Buffer.concat(chunks);
    const send = (data: object) => res.writeHead(200, {"Content-Type":"application/json"}).end(JSON.stringify(data));
    const path = req.url ?? "";
    if (path === "/system_stats") return send({system:{comfyui_version:"0.3.30"},devices:[]});
    if (path === "/object_info") return send({
      LoadImage: {input:{required:{image:[["input.png"]]}}},
      Render: {input:{required:{prompt:["STRING"],steps:["INT"],a:["IMAGE"],b:["IMAGE"],c:["IMAGE"],d:["IMAGE"]}}},
      SaveImage: {input:{required:{images:["IMAGE"]}},output_node:true},
    });
    if (path === "/upload/image") {
      uploaded.push(raw);
      return send({name:"reference" + uploaded.length + ".png"});
    }
    if (path === "/prompt") {
      prompts.push(JSON.parse(raw.toString()).prompt);
      return send({prompt_id:"shot" + prompts.length});
    }
    if (path === "/queue") return send({queue_pending:[], queue_running:[[0,"shot" + prompts.length]]});
    if (path.startsWith("/api/jobs/")) { cancelled.push(path); return send({}); }
    if (path === "/history/shot3") return send({shot3:{status:{completed:false,status_str:"error"}}});
    if (path.startsWith("/history/")) return send(!finish ? {} : {
      shot1:{status:{completed:true,status_str:"success"},outputs:{6:{images:[{filename:"output.png",subfolder:"",type:"output"}]}}},
    });
    if (path.startsWith("/view?")) return res.writeHead(200, {"Content-Type":"image/png"}).end(pixel);
    res.writeHead(404).end();
  });
  await new Promise<void>(resolve => server.listen(0, "127.0.0.1", resolve));
  try {
    const address = server.address();
    if (!address || typeof address === "string") throw new Error("测试实例未就绪");
    const endpointUrl = "http://127.0.0.1:" + address.port;
    await loginOrBootstrapAdmin(page);
    const instance = await page.request.post("/api/comfyui/instances", {data:{
      scope:"public",name:"试拍",endpointUrl,accessPolicy:"all_creators",
    }});
    await expect(instance).toBeOK();
    const id = (await instance.json()).data.id;
    await page.context().clearCookies();
    const {projectId, prompt} = await dressScene(page,"comfy_canvas_86",endpointUrl);
    const images = ["1", "2", "3", "4"];
    const create = await page.request.post("/api/comfyui/instances/" + id + "/workflows",{data:{
      scope:"personal",definition:{
        name:"四图试拍",modelId:"studio86",mediaType:"image",generationMode:"text2image",
        workflowJson:{
          ...Object.fromEntries(images.map(node => [node,{class_type:"LoadImage",inputs:{image:"input.png"}}])),
          5:{class_type:"Render",inputs:{prompt:"",steps:2,a:["1",0],b:["2",0],c:["3",0],d:["4",0]}},
          6:{class_type:"SaveImage",inputs:{images:["5",0]}},
        },
        inputs:{prompt:{enabled:true,required:true}, referenceInputs:{images:{enabled:true,required:true,maxCount:4}},
          customParameters:[{name:"steps",label:"采样步数",type:"integer",required:true,min:1,max:30}]},
        bindings:[
          ...images.map((nodeId,i) => ({nodeId,inputName:"image",kind:"input",source:"ref.images[" + i + "]"})),
          {nodeId:"5",inputName:"prompt",kind:"input",source:"prompt"},
          {nodeId:"5",inputName:"steps",kind:"input",source:"custom.steps"},
        ],outputs:[{nodeId:"6",mediaType:"image",field:"images"}],
      },
    }});
    await expect(create).toBeOK();
    const workflow = "/api/comfyui/workflows/" + (await create.json()).data.id;
    await expect(await page.request.post(workflow + "/publish",{data:{}})).toBeOK();
    await page.reload();
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    await button("编辑图片生成").click();
    await page.getByLabel("生成模型").selectOption(JSON.stringify([id,"studio86"]),{timeout:5000});
    const generate = button("生成图片");
    await expect(generate).toBeDisabled();
    await page.getByLabel("采样步数").fill("18");
    await page.getByText("模型输入预览").click();
    const text = "夏禾（图 1、图 2，短发）穿青衣（图 3、图 4），夏禾（图 1、图 2，短发）回眸";
    await expect(page.getByLabel("模型收到的文字")).toHaveText(text);
    await expect(page.getByRole("img",{name:"图 4 · 青衣 · 辅助图 1"})).toBeVisible();
    expect(uploaded).toHaveLength(0);
    const submitted = page.waitForRequest(req => req.method() === "POST" && req.url().endsWith("/api/ai/media/tasks"));
    await generate.click();
    const body = (await submitted).postDataJSON();
    for (const change of [{other:{steps:21}}, {images:body.images.slice(1)}, {workflowVersionId:"forged"}]) {
      expect((await page.request.post("/api/ai/media/tasks",{data:{...body,...change,idempotencyKey:crypto.randomUUID()}})).status()).toBe(400);
    }
    await expect.poll(() => prompts).toEqual([expect.objectContaining({
      1:expect.objectContaining({inputs:{image:"reference1.png"}}),4:expect.objectContaining({inputs:{image:"reference4.png"}}),
      5:expect.objectContaining({inputs:expect.objectContaining({steps:18,prompt:text})}),
    })]);
    expect(uploaded.map(bytes => bytes.includes(pixel))).toEqual([false,true,true,false]);
    await page.route("**/api/ai/media/tasks/by-key?*",route => route.abort());
    await page.reload();
    await expect(page.getByText(/正在重连/)).toBeVisible({timeout:12000});
    await page.unroute("**/api/ai/media/tasks/by-key?*");
    await expect(page.getByText(/v1.*生成中/)).toBeVisible({timeout:8000});
    await button("编辑图片生成").click();
    await expect(page.getByLabel("采样步数")).toHaveValue("18");
    await page.screenshot({path:".tmp/react/comfy-queue.png",animations:"disabled"});
    finish = true;
    await expect(page.getByRole("img",{name:"当前结果"})).toBeVisible({timeout:10000});
    expect(prompts).toHaveLength(1);
    const history = "/api/asset-library/generation-history";
    const item = (await (await page.request.get(history,{params:{projectId}})).json()).data.items[0];
    const detail = (await (await page.request.get(history + "/" + item.id)).json()).data;
    expect(detail).toMatchObject({originalPrompt:prompt,parameters:{other:{steps:18}},modelLabel:"studio86"});
    expect(detail.references).toHaveLength(2);
    finish = false;
    await generate.click();
    await expect.poll(() => prompts.length).toBe(2);
    await button("取消任务").click();
    await expect(page.getByText("生成已取消",{exact:true})).toBeVisible();
    expect(cancelled).toEqual(["/api/jobs/shot2/cancel"]);
    expect(prompts).toHaveLength(2);
    await button("重试生成").click();
    await expect(page.getByText(/ComfyUI 执行失败/)).toBeVisible({timeout:10000});
    expect(prompts).toHaveLength(3);
    await page.getByLabel("生成模型").selectOption({label:"水彩 · 画室"});
    await expect(generate.or(button("重试生成"))).toBeDisabled();
    await button("移除参数 steps").click();
    await page.getByLabel("分辨率").selectOption({label:"默认"});
    await button("取消调整").click();
    await expect(button("移除参数 steps")).toBeVisible();
    await button("移除参数 steps").click();
    await page.getByLabel("分辨率").selectOption({label:"默认"});
    await button("确认调整").click();
    await expect(button("移除参数 steps")).toHaveCount(0);
    expect(prompts).toHaveLength(3);
  } finally {
    server.closeAllConnections();
    server.close();
  }
});
