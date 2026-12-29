import { createServer, type ServerResponse } from "node:http";
import { execFileSync } from "node:child_process";
import { expect, test, type Page } from "../browserTest";
import { waitForCompletedTask } from "../mediaTask";
import { configuredMember } from "./account";
import { editableCanvas } from "./canvasFixture";
import { placeFixtureReceipt, placeFixtures, uploadFixture } from "./placement";
import { chooseOption } from "./selection";

const path = "造型.json";
const history = "/api/asset-library/generation-history";
const tasks = "/api/ai/media/tasks";
const png = (color: string) => execFileSync("ffmpeg", ["-v","error","-f","lavfi","-i","color="+color+":s=48x48","-frames:v","1","-c:v","png","-f","image2pipe","pipe:1"]);

async function project(page: Page, username: string) {
  await configuredMember(page,username);
  const result = await page.request.post("/api/workspaces/projects", { data:{name:"造型"} });
  await expect(result).toBeOK();
  return (await result.json()).data.id as number;
}

test("直接图片拒绝旧主体、候选及伪造结果，定向放入不能复活已删除目标", async ({page}) => {
  const projectId = await project(page,"image_bind_130");
  const source = await uploadFixture(page,projectId);
  const [id] = await placeFixtures(page,projectId,path,[source],true);
  const {doc,write,writeStatus} = await editableCanvas(page,projectId,path);
  const original = doc.nodes[0];
  for (const type of ["subjectNode","imageGenerationNode","videoEditorNode"]) {
    expect(await writeStatus({...doc,nodes:[{...original,type}]})).toBe(400);
  }
  for (const patch of [{subject:{}},{candidates:[]},{selectedCandidateIndex:0},{n:1},{parameters:{batch:1}},{prompt:"字".repeat(100001)}]) {
    expect(await writeStatus({...doc,nodes:[{...original,data:{...original.data,...patch}}]})).toBe(400);
  }
  const forged = structuredClone(doc);
  forged.nodes[0].data.outputs.image.value.resultId = crypto.randomUUID();
  expect(await writeStatus(forged)).toBe(400);
  forged.nodes[0].data.outputs.image.value.url = "assets/canvas-media/" + forged.nodes[0].data.outputs.image.value.resultId;
  expect(await writeStatus(forged)).toBe(409);
  const snap = await write(doc);
  const api = "/api/asset-library/placements";
  const plan = await page.request.post(api+"/prepare", {data:{
    projectId,path,targetNodeId:id,expectedFileId:snap.fileId,expectedRevision:snap.revision,
    sources:[source],idempotencyKey:crypto.randomUUID(),create:false,
  }});
  await expect(plan).toBeOK();
  await write({...doc,nodes:[]});
  const commit = await page.request.post(api,{data:{token:(await plan.json()).data.token,confirm:true}});
  expect(commit.status()).toBe(409);
  expect((await commit.json()).data.code).toBe("FILE_VERSION_CONFLICT");
  expect((await editableCanvas(page,projectId,path)).doc.nodes).toEqual([]);
});

test("基于此图创作保留原图，在途与完成作品冻结提交版本，失败保旧并从历史找回", async ({page}) => {
  test.setTimeout(100_000);
  const calls: {prompt:string;image:string}[] = [];
  let pending: ServerResponse | undefined;
  const [red,green,blue,yellow] = ["red","lime","blue","yellow"].map(png);
  const provider = createServer(async (request,response) => {
    let body = "";
    for await (const part of request) body += part;
    calls.push(JSON.parse(body));
    response.setHeader("Content-Type","application/json");
    if (calls.length===1) pending = response;
    else if (calls.length===2) response.writeHead(422).end("{}");
    else response.end(JSON.stringify({images:[yellow.toString("base64")]}));
  });
  await new Promise<void>(resolve => provider.listen(0,"127.0.0.1",resolve));
  try {
    const address = provider.address();
    if (!address || typeof address === "string") throw new Error("受控模型未启动");
    const projectId = await project(page,"image_derive_130");
    const source = JSON.stringify({id:"studio",label:"片场",baseUrl:"http://127.0.0.1:"+address.port,
      endpoints:{image:{path:"/draw",b64Path:"images",inputFormat:"modelVerseImage",body:{prompt:"{{prompt}}"}}},
      models:[{id:"trace",type:"image",label:"描摹",mode:["singleImage"],imageRatios:["1:1","4:3"]}],
    });
    await expect(await page.request.post("/api/providers/media/add",{data:{source}})).toBeOK();
    const [id] = await placeFixtures(page,projectId,path,[await uploadFixture(page,projectId,"夏禾.png",red)],true);
    const replacement = await uploadFixture(page,projectId,"雨夜.png",green);
    const read = async () => (await editableCanvas(page,projectId,path)).doc;
    const original = (await read()).nodes[0];
    const before = original.data.outputs.image.value;
    const file = async (url:string) => {
      const response = await page.request.get("/api/workspaces/files/read",{params:{projectId,path:url}});
      await expect(response).toBeOK();
      return response.body();
    };
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    const heading = (name:string) => page.getByRole("heading",{name,exact:true});
    await page.goto("/#/workspace?projectId="+projectId);
    await heading("夏禾").click();
    await button("创作图片").click();
    await expect(page.getByLabel("创作提示词")).toHaveValue("@夏禾");
    await chooseOption(page,"模型","描摹");
    await chooseOption(page,"画面比例","4:3");
    await page.getByLabel("创作提示词").press("Escape");
    await expect(page.getByText("已保存",{exact:true})).toBeVisible();
    const draft = await read();
    expect(draft.nodes).toHaveLength(2);
    expect(draft.nodes[0]).toEqual(original);
    expect(await file(before.url)).toEqual(red);
    const target = draft.nodes[1];
    expect(target.data).toMatchObject({prompt:"@夏禾",mentions:[{sourceId:id,start:0,end:3}],parameters:{ratio:"4:3"}});
    expect(draft.edges).toEqual([{id:expect.any(String),source:id,target:target.id}]);
    await page.reload();
    await heading(target.data.label).click();
    await expect(page.getByLabel("创作提示词")).toHaveValue("@夏禾");
    expect(calls).toEqual([]);
    const submit = async (name:string) => {
      const sent = page.waitForResponse(r=>r.request().method()==="POST" && r.url().endsWith(tasks));
      await button(name).click();
      const response = await sent;
      expect(response.status()).toBe(200);
      const payload = response.request().postDataJSON();
      expect(payload).toMatchObject({ratio:"4:3",canvasInput:{nodeId:target.id}});
      return {projectId,idempotencyKey:payload.idempotencyKey};
    };
    const first = await submit("生成");
    await expect.poll(()=>calls.length).toBe(1);
    expect(calls[0]).toMatchObject({prompt:"图1",image:"data:image/png;base64,"+red.toString("base64")});
    await placeFixtureReceipt(page,projectId,path,[replacement],false,id);
    const replaced = await read();
    expect(replaced.nodes[1].data.generation.key).toBe(first.idempotencyKey);
    const after = replaced.nodes[0].data.outputs.image.value;
    expect(after.resultId).not.toBe(before.resultId);
    expect(await file(after.url)).toEqual(green);
    pending!.end(JSON.stringify({images:[blue.toString("base64")]}));
    const success = await waitForCompletedTask(page.request,first);
    const previous = (await read()).nodes[1].data.outputs;
    expect(await file(previous.image.value.url)).toEqual(blue);
    const asset = success.resultAssets[0].assetId;
    const entry = async (assetId:string) => (await (await page.request.get(history+"/"+assetId)).json()).data;
    const old = await entry(asset);
    expect(old.references[0]).toMatchObject({sourceId:id,resultId:before.resultId,version:before.version});
    expect(old.originalPrompt).toBe("@夏禾");
    await page.reload();
    await heading(target.data.label).click();
    const failed = await submit("重新生成");
    const status = async () => (await (await page.request.get(tasks+"/by-key",{params:failed})).json()).data.status;
    await expect.poll(status).toBe("failed");
    expect((await read()).nodes[1].data.outputs).toEqual(previous);
    const retry = await submit("重新生成");
    expect(retry.idempotencyKey).not.toBe(failed.idempotencyKey);
    const done = await waitForCompletedTask(page.request,retry);
    expect(await file(done.resultFiles[0])).toEqual(yellow);
    expect(calls.slice(1)).toEqual(Array(2).fill({prompt:"图1",image:"data:image/png;base64,"+green.toString("base64")}));
    const latest = await entry(done.resultAssets[0].assetId);
    expect(latest.references[0]).toMatchObject({sourceId:id,resultId:after.resultId,version:after.version});
    expect((await entry(asset)).references).toEqual(old.references);
    const [copy] = await placeFixtures(page,projectId,path,[{id:asset,version:old.version}]);
    const restored = await read();
    expect(restored.nodes.at(-1).id).toBe(copy);
    expect(await file(restored.nodes.at(-1).data.outputs.image.value.url)).toEqual(blue);
    expect(restored.nodes[0].data.outputs.image.value).toEqual(after);
    expect(restored.nodes[1].data.outputs.image.value.url).toBe(done.resultFiles[0]);
    expect(restored.edges).toEqual(draft.edges);
    expect((await (await page.request.get(history,{params:{projectId}})).json()).data.total).toBe(2);
  } finally { provider.closeAllConnections(); provider.close(); }
});
