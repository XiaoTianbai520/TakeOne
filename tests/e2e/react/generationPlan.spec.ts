import { expect, test } from "../browserTest";
import { dressScene, recordingProvider } from "./modelInput";

for (const count of [1,3])
  test("助手拒绝旧批量生成入口，保留画布与直接引用 " + count, async ({ page }) => {
  const provider = await recordingProvider();
  try {
    const {projectId,read,prompt,mentions} = await dressScene(page,"no_plan_" + count,provider.baseUrl,true);
    const before = await read();
    for(let i=0;i<count;i++) provider.shots.push({providerId:"atelier",modelId:"color",mediaType:"image",prompt,mentions});
    const button = (name:string) => page.getByRole("button",{name,exact:true});
    await button("打开助手").click();
    await page.getByRole("textbox",{name:"消息",exact:true}).fill("生成全部镜头");
    await button("发送消息").click();
    await expect(button("停止执行")).toBeHidden({timeout:30000});
    await expect(button("开始全部生成")).toHaveCount(0);
    await expect(page.getByLabel("生成进度")).toHaveCount(0);
    expect(provider.requests).toEqual([]);
    expect(await read()).toEqual(before);
    const answer = await page.request.post("/api/agent/answer",{data:{
      projectId,callId:crypto.randomUUID(),sessionFile:"old.jsonl",decision:"approve",
    }});
    expect(answer.status()).toBe(400);
  } finally {provider.close();}
});
