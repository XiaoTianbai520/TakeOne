import { build } from "vite";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const here = fileURLToPath(new URL(".", import.meta.url));
const root = resolve(here, "..");
const out = resolve(root, "../../docs/design");

// 只在离线构建中替换文件、会话和媒体地址。源组件变更时中止，避免悄悄退回真实接口。
const overrides = new Map([
  ["/src/nodes/catalog.ts", [[/Node: "(图片|视频|音频)生成"/g, 'Node: "$1"']]],
  [
    "/src/canvas/node.tsx",
    [
      [
        'imageNode: { icon: Image, output: "image", inputs: ["image"]',
        'imageNode: { icon: Image, output: "image", inputs: ["text","image"]',
      ],
      [
        'videoNode: { icon: Video, output: "video", inputs: []',
        'videoNode: { icon: Video, output: "video", inputs: ["text","image","audio","video"]',
      ],
      [
        'audioNode: { icon: AudioLines, output: "audio", inputs: []',
        'audioNode: { icon: AudioLines, output: "audio", inputs: ["text","image","audio"]',
      ],
    ],
  ],
  ["/src/canvas/promptToolbar.tsx", [[/node\.top - 48/g, "node.top - 94"]]],
  ["/src/canvas/tools.tsx", [[', "subjectNode", "videoEditorNode"', ""]]],
  [
    "/src/canvas/stage.tsx",
    [
      [
        "const nodeTypes = { card: NodeCard };",
        'import { CandidateCard, CanvasActions } from "/prototype/nodes"; const nodeTypes = { card: CandidateCard };',
      ],
      ["const [hand, setHand]", "const [drop, setDrop] = useState(); const [hand, setHand]"],
      [
        "if (!dropId) return;",
        'if (!dropId) { if(start.handleType==="source" && event.target instanceof Element && event.target.closest(".react-flow__pane")) setDrop({id:start.nodeId,x:event.clientX,y:event.clientY}); return; }',
      ],
      ["<CanvasTools empty=", "<CanvasActions drop={drop} close={()=>setDrop(undefined)}/><CanvasTools empty="],
      ['node.id === connection.target && node.type?.endsWith("GenerationNode")', "node.id === connection.target"],
      [
        "const [selected, select] = useState(new Set<string>());",
        'const [selected, select] = useState(new Set(new URLSearchParams(location.search).get("scene")==="splice"?["v","shot5","shot4"]:[]));',
      ],
    ],
  ],
  ["/src/library/history.tsx", [["剪辑器合成", "视频拼接"]]],
  [
    "/src/library/dialog.tsx",
    [
      [/\{saved && <Button size="sm" variant=\{onlySubjects[^]*?>主体<\/Button>\}/, ""],
      ["，或在画布上保存完整主体", ""],
    ],
  ],
  [
    "/src/library/page.tsx",
    [
      [', ...(saved ? { subject: "主体" } : {})', ""],
      ["资产与主体", "资产"],
    ],
  ],
  ["/src/session.ts", [['new BroadcastChannel("takeOne.session")', "new BroadcastChannel(crypto.randomUUID())"]]],
  [
    "/src/canvas/files.ts",
    [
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
        /export function mediaCoverUrl[^]*?\n\}/,
        'import { cover } from "/prototype/library"; export function mediaCoverUrl(item) { return cover(item.id); }',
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
        /\{isGeneratedSnapshot && \(item as GenerationDetail\)\.canRestore[^]*?下载<\/a>/,
        "{editor && item.projectId===editor.files.projectId && <Button onPress={()=>{restoreDemo(editor,item);closeDetail();closeLibrary?.()}}>添加到画布</Button>}{item.cuts?<small>模拟成片仅供预览</small>:<a href={raw} download={name}>下载</a>}",
      ],
      [/成片独立于剪辑草稿保存[^<]*/, "成片独立保存。修改或删除原片，不会改变此版本。"],
      [/jumpTargets\.sourceEditorMissing|jumpTargets\.canOpenEditor/g, "false"],
      ['const raw = assetUrl(item.id) + "/raw";', "const raw = demoRaw(item.id);"],
      [
        /^/,
        'import {Sequence} from "/prototype/splice"; import {restoreDemo} from "/prototype/nodes"; import {raw as demoRaw} from "/prototype/library";\n',
      ],
    ],
  ],
  [
    "/src/library/subjects.tsx",
    [
      [/return url \+ "\/" \+ item.id \+ "\/parts\/".*;/, "return demoCover(item.id);"],
      [/^/, 'import {cover as demoCover} from "/prototype/library";\n'],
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
