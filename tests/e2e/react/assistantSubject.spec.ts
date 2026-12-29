import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { editableCanvas, saveNodeText } from "./canvasFixture";
import { switchApprovalMode } from "./modelInput";
import { placeFixtures, uploadFixture } from "./placement";

type Action = { name: string; args: object };
const path = "夏日.json";
const scriptPath = "assets/scenario/content.md";
const story = "夏禾身着蓝裙，向列车挥手。";

async function scene(page: Page, account: string) {
  await configuredMember(page, account);
  const projectId = (await (await page.request.post("/api/workspaces/projects", {data:{name:"夏日"}})).json()).data.id;
  const [sourceId] = await placeFixtures(page, projectId, path, [await uploadFixture(page, projectId, "侧面.png")], true);
  const read = async () => (await page.request.get("/api/workspaces/files/read", {params:{projectId,path}})).json();
  const { doc, write } = await editableCanvas(page, projectId, path);
  doc.nodes.push({ id: "scenario", type: "textNode", position: { x: 90, y: 420 }, width:304,height:172,data: { label: "夏日",prompt:"",mentions:[],parameters:{} } });
  const source = await saveNodeText(page, await write(doc), "scenario", story);
  const body = await page.request.post("/api/workspaces/text/read", { data: source });
  expect(body.status()).toBe(200);
  expect((await body.json()).data).toMatchObject({ source, text: story });
  expect((await read()).nodes.at(-1).data.textPath).toBe(scriptPath);
  const results: string[] = [];
  const actions: (() => Action | Promise<Action>)[] = [
    () => ({name:"getCanvasNodes",args:{nodeIds:["scenario"],fields:["data"],dataKeys:["textPath"]}}),
    () => ({name:"read",args:{path:scriptPath}}),
  ];
  let sequence = 0;
  const sent: string[] = [];
  const delays = new Map<string, Promise<void>>();
  const errors = new Set<string>();
  const model = createServer(async (req,res) => {
    let body = "";
    req.setEncoding("utf8");
    for await (const chunk of req) body += chunk;
    if (req.url === "/audio" || req.url === "/image" || req.url === "/video") {
      sent.push(req.url);
      await delays.get(req.url);
      res.writeHead(errors.has(req.url) ? 400 : 200,{"Content-Type":"application/json"});
      const result = req.url === "/video" ? readFileSync("tests/e2e/react/fixtures/blue.mp4").toString("base64")
        : req.url === "/audio" ? readFileSync("tests/e2e/react/fixtures/pulse.mp3").toString("base64")
        : "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=";
      res.end(JSON.stringify(errors.has(req.url) ? {error:"暂时失败"} : {result}));
      return;
    }
    const last = JSON.parse(body).messages.at(-1);
    if (last.role === "tool") results.push(JSON.stringify(last.content).replaceAll("\\", ""));
    const action = await actions[sequence++]?.();
    const delta = action ? {tool_calls:[{index:0,id:"call_"+sequence,type:"function",
      function:{name:action.name,arguments:JSON.stringify(action.args)}}]} : {content:"本轮结束"};
    res.writeHead(200, {"Content-Type":"text/event-stream"});
    for (const choice of [{delta:{role:"assistant",...delta},finish_reason:null},
      {delta:{},finish_reason:action?"tool_calls":"stop"}]) {
      res.write("data: "+JSON.stringify({id:"chatcmpl-assembly",object:"chat.completion.chunk",
        created:Math.floor(Date.now()/1000),model:"studio",choices:[{index:0,...choice}]})+"\n\n");
    }
    res.end("data: [DONE]\n\n");
  });
  await new Promise<void>(resolve => model.listen(0, "127.0.0.1", resolve));
  const address = model.address();
  if (!address || typeof address === "string") throw new Error("测试模型启动失败");
  const baseUrl = "http://127.0.0.1:" + address.port;
  const button = (name: string) => page.getByRole("button",{name,exact:true});
  const configure = async () => {
    await expect(await page.request.put("/api/settings/save", {data:{settings:{providers:[{
      id:"local",label:"测试模型",protocol:"openai-completions",apiUrl:baseUrl+"/v1",
      apiKey:"local-only",enabled:true,models:[{id:"studio",label:"测试助手"}],
    }]}}})).toBeOK();
    await generate();
  };
  const start = async (promptText = "请只编排夏日剧本的两张图片") => {
    await configure();
    await page.goto("/#/workspace?projectId="+projectId);
    await button("打开助手").click();
    await page.getByRole("textbox",{name:"消息",exact:true}).fill(promptText);
    await button("发送消息").click();
  };
  const generate = async () => {
    const source = JSON.stringify({
      id:"studio",label:"试拍",baseUrl,
      endpoints:{audio:{path:"/audio",b64Path:"result",body:{text:"{{prompt}}"}},
        video:{path:"/video",b64Path:"result",inputFormat:"mediaContent",body:{content:"{{mediaContent}}"}},
        image:{path:"/image",b64Path:"result",body:{prompt:"{{prompt}}"}}},
      models:[{id:"clip",label:"镜头",type:"video",mode:[["imageReference:2"]]},{id:"speech",label:"试音",type:"audio"},{id:"photo",label:"定妆",type:"image"}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
  };
  return {sent,delays,errors,read,start,actions,results,sourceId,button,projectId,
    close:()=>{model.closeAllConnections();model.close();}};
}

for (const mode of ["需审批","自主模式"] as const) {
  test("助手按剧本编排后编辑并按"+mode+"并行生成，每节点仅一份结果",async ({page})=>{
    test.setTimeout(90000);
    const run = await scene(page,mode==="需审批"?"plan_review126":"plan_auto126");
    let release!:()=>void;
    run.delays.set("/image",new Promise<void>(resolve=>{release=resolve;}));
    try {
      const shots = ["01","02"].map(shotNumber=>({shotNumber,image:{
        providerId:"studio",modelId:"photo",prompt:"海面 "+shotNumber,parameters:{},
      }}));
      run.actions.push(()=>({name:"arrangeStoryboard",args:{shots}}));
      const ack = page.waitForRequest(req=>req.url().endsWith("/api/agent/canvasResult") && typeof req.postDataJSON().result==="string");
      await run.start();
      await expect(run.button("停止执行")).toBeHidden({timeout:30000});
      const receipt = (await ack).postDataJSON();
      expect(receipt).toMatchObject({projectId:run.projectId,callId:expect.any(String),result:expect.stringMatching(/^\d+$/)});
      const doc = await run.read();
      const images = doc.nodes.slice(-2);
      expect(images).toMatchObject(shots.map(shot=>({type:"imageNode",data:shot.image})));
      expect(run.sent).toEqual([]);
      await expect(page.getByRole("region",{name:"生成确认"})).toHaveCount(0);
      await run.button("收起助手").click();
      await run.button("适应画布").click();
      await page.getByRole("heading",{name:images[1].data.label,exact:true}).click();
      const prompt = page.getByRole("textbox",{name:"创作提示词"});
      await prompt.fill("海面 02 月夜");
      await prompt.press("Escape");
      await expect.poll(async()=> (await run.read()).nodes.at(-1).data.prompt).toBe("海面 02 月夜");
      await run.button("打开助手").click();
      await switchApprovalMode(page,mode);
      // 第一轮最终回复已消费一个序号，第二轮单独请求执行已检查的节点。
      run.actions[4]=()=>({name:"generateStoryboard",args:{nodeIds:images.map((n:{id:string})=>n.id)}});
      await page.getByRole("textbox",{name:"消息",exact:true}).fill("请生成这两个镜头的图片");
      await run.button("发送消息").click();
      const card = page.getByRole("region",{name:"生成确认"});
      if(mode==="需审批"){
        await expect(card).toContainText("海面 02 月夜");
        await expect(card.getByText("图片 · 请求 1 张",{exact:true})).toHaveCount(2);
        expect(run.sent).toEqual([]);
        await run.button("确认生成").click();
      }
      await expect.poll(()=>run.sent,{timeout:30000}).toEqual(["/image","/image"]);
      expect((await run.read()).nodes.slice(-2).map((node:{data:{generation:{key:string}}})=>node.data.generation.key))
        .toEqual([expect.any(String),expect.any(String)]);
      release();
      await expect(run.button("停止执行")).toBeHidden({timeout:30000});
      const result = await run.read();
      expect(result.nodes.slice(0,-2)).toEqual(doc.nodes.slice(0,-2));
      for(const node of result.nodes.slice(-2)) {
        expect(node.data.outputs.image.value.resultId).toBeTruthy();
        expect(node.data.generation).toBeUndefined();
      }
      expect(run.sent).toHaveLength(2);
    } finally {release();run.close();}
  });
}
