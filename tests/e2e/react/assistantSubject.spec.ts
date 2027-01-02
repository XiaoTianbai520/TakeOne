import { readFileSync } from "node:fs";
import { createServer } from "node:http";
import { expect, test, type Page } from "../browserTest";
import { configuredMember } from "./account";
import { editableCanvas, saveNodeText } from "./canvasFixture";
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
    () => ({name:"draftScript",args:{nodeId:"scenario"}}),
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
    sequence++;
    const action = await actions.shift()?.();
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

for (const stale of [false,true])
  test("分镜确认绑定原画布版本 " + (stale?"冲突保留人工修改":"按需编排音频"),async ({page})=>{
  const run = await scene(page,stale?"board_stale":"board_voice");
  try {
    await run.start("拆分夏日剧本");
    await expect(run.button("确认剧本")).toBeEnabled({timeout:30000});
    run.actions.push(() => ({name:"draftStoryboard",args:{shots:[{description:story,duration:5}]}}));
    await run.button("确认剧本").click();
    const confirm = run.button("确认编排");
    await expect(confirm).toBeEnabled({timeout:30000});
    const original = await run.read();
    if (stale) {
      const {doc,write} = await editableCanvas(page,run.projectId,path);
      doc.nodes[0].position.x += 99;
      await write(doc);
    }
    run.actions.push(()=>({name:"arrangeStoryboard",args:{shots:[{
      audio:{providerId:"studio",modelId:"speech",prompt:story},
    }]}}));
    await confirm.click();
    await expect(run.button("停止执行")).toBeHidden({timeout:30000});
    const after = await run.read();
    expect(run.results.length).toBeGreaterThanOrEqual(3);
    if (stale) {
      expect(after.nodes).toHaveLength(original.nodes.length);
      expect(after.nodes[0].position.x).toEqual(original.nodes[0].position.x+99);
    } else {
      expect(after.nodes.at(-1)).toMatchObject({type:"audioNode",data:{prompt:story}});
    }
    expect(run.sent).toEqual([]);
  } finally {run.close();}
});
