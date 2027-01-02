import { build } from "vite";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = fileURLToPath(new URL(".", import.meta.url));
const root = resolve(here, "..");
const out = resolve(root, "../../docs/design");

// 只在离线构建中替换文件、会话和媒体地址。源组件变更时中止，避免悄悄退回真实接口。
const overrides = new Map([
  [
    "/src/settings/skills.tsx",
    [
      ['{!builtin && <form', '{!builtin && <p className="text-muted">离线预览不安装技能包。</p>}{false && <form'],
      ['isDisabled={pending} variant="ghost" onPress={() => void run(() => exportSkill', 'isDisabled title="离线预览不导出文件" variant="ghost" onPress={() => void run(() => exportSkill'],
    ],
  ],
  [
    "/src/login.tsx",
    [
      ['<Button type="submit" size="lg" fullWidth className="mt-2 h-11 rounded-xl" isDisabled={pending}>',
       '<p className="preview-credentials">仅展示表单，离线预览不接收密码。</p><Button type="submit" size="lg" fullWidth className="mt-2 h-11 rounded-xl" isDisabled>'],
      ['onPress={() => setVisible(!visible)}', "isDisabled"],
    ],
  ],
  [
    "/src/settings/profile.tsx",
    [
      ['<Button className="justify-self-start" type="submit" isDisabled={pending} variant="secondary">修改密码',
       '<p className="preview-credentials">仅展示表单，离线预览不接收密码。</p><Button className="justify-self-start" type="submit" isDisabled variant="secondary">修改密码'],
    ],
  ],
  [
    "/src/canvas/stage.tsx",
    [
      [
        "const nodeTypes = { card: NodeCard };",
        'import { CandidateCard, CanvasActions } from "/prototype/nodes"; const nodeTypes = { card: CandidateCard };',
      ],
      ["const [hand, setHand]", "const [drop, setDrop] = useState(); const [hand, setHand]"],
      [
        "setMenu({ x: event.clientX, y: event.clientY, source: start.nodeId });",
        "setDrop({id:start.nodeId,x:event.clientX,y:event.clientY});",
      ],
      [/<SelectionActions nodes=.*?\/>/, "<CanvasActions drop={drop} close={()=>setDrop(undefined)}/>"],
      [
        "const [selected, select] = useState(new Set<string>());",
        'const [selected, select] = useState(new Set(new URLSearchParams(location.search).get("scene")==="splice"?["v","shot5","shot4"]:[]));',
      ],
    ],
  ],
  ["/src/session.ts", [['new BroadcastChannel("takeOne.session")', "new BroadcastChannel(crypto.randomUUID())"]]],
  [
    "/src/canvas/files.ts",
    [
      [
        "export { readCanvasDocument, writeCanvasDocument,",
        'export { readDemo as readCanvasDocument, writeDemo as writeCanvasDocument } from "/prototype/canvas"; export {',
      ],
      [
        /export function projectFiles[^]*?(?=export async function createCanvas)/,
        'import {demoFiles as projectFiles} from "/prototype/canvas"; export {projectFiles};\n',
      ],
    ],
  ],
  [
    "/src/projectCover.tsx",
    [
      ['mediaCoverUrl(cover) + "?v=" + cover.version', "covers[Number(cover.id.slice(5))]"],
      ['import { mediaCoverUrl } from "./library/upload";', 'import { covers } from "/prototype/media";'],
    ],
  ],
  [
    "/src/library/upload.ts",
    [
      [
        'const asset = await uploadAsset(api, createXhrPutTransport(), { file, projectId, scope: "project", idempotencyKey, signal });',
        'signal?.throwIfAborted(); const asset = previewUpload(projectId, file, idempotencyKey);',
      ],
      [
        /export function mediaCoverUrl[^]*?\n\}/,
        'import { cover, previewUpload } from "/prototype/library"; export function mediaCoverUrl(item) { return cover(item.id); }',
      ],
    ],
  ],
  [
    "/src/library/detail.tsx",
    [
      [
        "<MediaPlayer src={raw} name={name} output={item.mediaType} expanded />",
        "{item.cuts ? <Sequence cuts={item.cuts} ratio={item.ratio} mute={item.mute}/> : <MediaPlayer src={raw} name={name} output={item.mediaType} expanded />}",
      ],
      [
        /<PlacementButton sources=\{\[item\]\} \/>[^]*?下载<\/a>/,
        '<PlacementButton sources={[item]} />{item.cuts ? <small>模拟成片仅供预览</small> : <a className="flex items-center justify-center gap-2 rounded-full bg-accent p-2 text-sm text-accent-foreground" href={raw} download={name}><Download size={16} />下载</a>}',
      ],
      ['const raw = assetUrl(item.id) + "/raw";', "const raw = demoRaw(item.id);"],
      [
        /^/,
        'import {Sequence} from "/prototype/splice"; import {raw as demoRaw} from "/prototype/library";\n',
      ],
    ],
  ],
  ["/src/media/player.tsx", [[/iconUrl: new URL\(.*\.href,/, 'iconUrl: "",']]],
  [
    "/modelIcons/src/getModelIcon.ts",
    [
      ["icons/*.svg", "icons/{gemini*,deepseek*,claude*,minimax*}.svg"],
      ["?url&no-inline", "?inline"],
    ],
  ],
]);
const result = await build({
  root,
  base: "./",
  envDir: false,
  plugins: [
    {
      name: "takeone-prototype",
      enforce: "pre",
      transform(code, id) {
        const key = [...overrides.keys()].find((suffix) => id.endsWith(suffix));
        if (!key) return;
        for (const [match, replacement] of overrides.get(key)) {
          const updated = code.replace(match, replacement);
          if (updated === code) throw Error("离线适配需更新 " + key);
          code = updated;
        }
        overrides.delete(key);
        return code;
      },
    },
  ],
  build: {
    write: false,
    modulePreload: false,
    cssCodeSplit: false,
    assetsInlineLimit: 10_000_000,
    rollupOptions: { input: join(here, "main.tsx"), output: { codeSplitting: false } },
  },
});
if (overrides.size) throw Error("未加载离线适配 " + [...overrides.keys()].join(", "));
const { output } = Array.isArray(result) ? result[0] : result;
const chunks = output.filter((o) => o.type === "chunk");
const css = output
  .filter((o) => o.fileName.endsWith(".css"))
  .map((o) => o.source)
  .join("\n");
if (!css || chunks.length !== 1) throw new Error("离线打包未能生成单一入口");
const js = chunks[0].code.replace(/<\/script/gi, "<\\/script");
const icons = readFileSync(join(root, "node_modules/plyr/dist/plyr.svg"), "utf8").replace(/^[^]*?<svg/, "<svg");
const page = `<!DOCTYPE html>
<html lang="zh-CN" data-theme="dark"><head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data: blob:; media-src data: blob:; font-src data:; connect-src data: blob:; base-uri 'none'; form-action 'none'">
<title>TakeOne · 交互原型</title>
<style>${css}</style></head>
<body><div hidden>${icons}</div><div id="root"></div><script type="module">${js}</script></body></html>`;
mkdirSync(out, { recursive: true });
writeFileSync(join(out, "TakeOne.html"), page);
console.log("交互原型", join(out, "TakeOne.html"));
