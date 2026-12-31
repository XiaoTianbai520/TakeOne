import { readCanvasDocument } from "../../apps/web/src/lib/canvasDocument";
import { plan } from "./rehearse.mjs";

// 只从版本库内的合成样本生成计划。服务端回传保存后的完整画布，再用 Web 的真实入口打开。
try {
  if (Bun.argv[2] === "check") {
    const documents = await Bun.stdin.json();
    for (const document of documents) {
      await readCanvasDocument({
        readTextSnapshot: async () => ({text: JSON.stringify(document), revision: "2", fileId: "fixture"}),
        read: async () => { throw new Error(); },
      }, "fixture.json");
    }
  } else {
    const fixture = await Bun.file(import.meta.dir + "/canvas122.json").json();
    process.stdout.write(JSON.stringify(plan(fixture)));
  }
} catch {
  console.error("演练样本转换或前端读取失败");
  process.exitCode = 1;
}
