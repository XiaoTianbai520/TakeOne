import { execFileSync } from "node:child_process";
import { mkdirSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { expect, type Page } from "../browserTest";
import { placeFixtures, uploadFixture } from "./placement";

export const path = "分镜.json";
export const jobs = "/api/compositions";
export const history = "/api/asset-library/generation-history";
export type Canvas = { page: Page; projectId: number };
export type Shot = {
  id:string; type:string; position:{x:number; y:number}; width:number;
  data:{ label:string; prompt:string; origin?:string; exportJobId?:string; outputs:{
    video:{ value:{url:string; resultId:string; version:number; durationMs:number} };
  } };
};
type Snapshot = {fileId:string; revision:string; text:string};

export async function read({ page,projectId }: Canvas): Promise<Snapshot> {
  const response = await page.request.get("/api/workspaces/files/read", { params: { projectId,path,snapshot:true } });
  await expect(response).toBeOK();
  return (await response.json()).data;
}

export async function write({page,projectId}: Canvas, snapshot:Snapshot, doc:object) {
  const response = await page.request.put("/api/workspaces/files/write", {
    params:{projectId,path,expectedFileId:snapshot.fileId,expectedRevision:snapshot.revision},
    headers:{"Content-Type":"application/octet-stream"}, data:Buffer.from(JSON.stringify(doc)),
  });
  await expect(response).toBeOK();
}

export function withMovie<T>(run:(file:string)=>T) {
  const file = join(tmpdir(),crypto.randomUUID()+".mp4");
  try { return run(file); } finally { rmSync(file,{force:true}); }
}

// 红片头两秒为黄色，只有裁剪生效后红色才会直接接在绿段之后。
const samples = [
  ["红","red","320x180","24","440"], ["绿","lime","180x320","30",""], ["蓝","blue","240x240","25","880"],
];
// 48 kHz 的 280 个完整 AAC 输入块。为编码器预留延迟，避免分片 MP4 被探测为 6.037 秒。
function video([,color,size,rate,tone]:string[]) {
  return execFileSync("ffmpeg",["-v","error","-f","lavfi","-i","color=c="+color+":size="+size+":rate="+rate,
      ...(tone ? ["-f","lavfi","-i","sine=frequency="+tone+":sample_rate=48000","-af","atrim=end_sample="+280*1024,"-c:a","aac"] : []),
      ...(color === "red" ? ["-vf","drawbox=color=yellow:t=fill:enable='lt(t,2)'"] : []),
      "-t","6","-c:v","libx264","-pix_fmt","yuv420p","-bf","0","-movflags","+frag_keyframe+delay_moov","-f","mp4","pipe:1"]);
}

export async function prepare(page:Page, archiveSources = false) {
  const created = await page.request.post("/api/workspaces/projects",{data:{name:"视频拼接"}});
  await expect(created).toBeOK();
  const projectId:number = (await created.json()).data.id;
  const canvas = { page,projectId };
  const uploads = [];
  for (const sample of samples) {
    const bytes = video(sample);
    if (archiveSources && process.env.PAIRED_WITNESS) {
      mkdirSync(process.env.PAIRED_WITNESS, { recursive: true });
      writeFileSync(join(process.env.PAIRED_WITNESS, "source-" + (sample[1]==="lime"?"green":sample[1]) + ".mp4"), bytes);
    }
    uploads.push(await uploadFixture(page,projectId,sample[0]+".mp4",bytes,"video/mp4"));
  }
  const ids = await placeFixtures(page,projectId,path,uploads,true);
  const snap = await read(canvas);
  const doc = JSON.parse(snap.text);
  doc.viewport = { x:0, y:0, zoom:1 };
  const nodes:Shot[] = ids.map((id,i)=>{
    const node = doc.nodes.find((n:Shot)=>n.id === id);
    node.width = 280;
    node.position = { x:110+334*i, y:135 };
    node.data.label = samples[i][0];
    return node;
  });
  await write(canvas,snap,doc);
  await page.goto("/#/workspace?projectId="+projectId);
  await expect(page.getByRole("button",{name:"切换画布"})).toContainText("分镜");
  const {fileId,revision} = await read(canvas);
  const clips = [nodes[1],nodes[0],nodes[2]].map((node,i)=>{
    const {resultId,version,durationMs} = node.data.outputs.video.value;
    expect(durationMs).toBe(6000);
    return {nodeId:node.id,resultId,version,startMs:i===1 ? 2000 : 0,endMs:6000};
  });
  return {...canvas,nodes,payload:{projectId,canvasPath:path,canvasFileId:fileId,canvasRevision:revision,
    clips,keepOriginalAudio:true,aspectRatio:"first"}};
}

export const dialog = (page:Page) => page.getByRole("dialog",{name:"拼接视频",exact:true});
export async function edit(page: Page) {
  const modal = dialog(page);
  await page.keyboard.down("Control");
  try {
    for(const name of ["蓝","红","绿"]) {
      const card = page.getByRole("article").filter({has:page.getByRole("heading",{name,exact:true})});
      const video = card.locator("video");
      await expect(video).toBeInViewport();
      const rect = await video.boundingBox();
      await page.mouse.click(rect!.x+rect!.width/2,rect!.y+rect!.height/2);
      await expect(video).toHaveJSProperty("paused",true);
    }
  } finally { await page.keyboard.up("Control"); }
  await page.getByRole("button",{name:"拼接视频",exact:true}).click();
  const shot = (name:string)=>modal.getByRole("button",{name,exact:true});
  await expect(modal.getByRole("button",{name:/^[红绿蓝]$/})).toHaveText(["红","绿","蓝"]);
  await shot("绿").dragTo(shot("红"));
  await shot("红").click();
  await modal.getByRole("spinbutton",{name:/起点/}).fill("2");
  await expect(modal).toContainText("00:00 / 00:16");
  return modal;
}

export async function query({page}:Canvas,id:string) {
  const response = await page.request.get(jobs+"/"+id);
  await expect(response).toBeOK();
  return (await response.json()).data;
}
export async function completed(canvas:Canvas,id:string) {
  await expect.poll(async () => (await query(canvas,id)).status,{timeout:120_000}).not.toMatch(/queued|running/);
  const job = await query(canvas,id);
  expect(job.status,job.errorMessage).toBe("succeeded");
  return job;
}
