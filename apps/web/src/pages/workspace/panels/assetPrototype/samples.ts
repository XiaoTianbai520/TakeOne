import sheet from "../../../../../../../docs/design/assetLibraryPrototype.png";
import film from "./summer.webm";
import audio from "./summer.mp3";

export type Material = {
  id: number; name: string; type: string; scope: string; tags: string[]; links: string[]; folder: string;
  star?: boolean; raw?: boolean; file?: File; url?: string; text?: string; pic?: number;
  source?: string; flow?: boolean;
};
export const groups: Record<string, string[]> = {
  角色: ["林小满", "陈宇"], 场景: ["临海教室", "咖啡店", "海岸线"], 道具: ["黄铜怀表", "胶片相机"], 风格: ["夏日晴空"],
};
const names = ["林小满 · 校服造型","临海教室 · 午后","陈宇 · 夕阳侧影","黄铜怀表","教学楼天台","林小满 · 雨中","沿海道路 · 黄昏","旧胶片相机","陈宇 · 雨夜","海岸线电车","未寄出的信","林小满 · 海风","街角咖啡店","樱花校门","红色单车","流星划过海面","第三集 · 窗边独白"];
const links = ["林小满 临海教室","临海教室","陈宇","黄铜怀表","夏日晴空","林小满","林小满 陈宇 海岸线","胶片相机","陈宇","夏日晴空 海岸线","","林小满 夏日晴空","咖啡店","夏日晴空","","海岸线","林小满"];
const tags = ["校服 逆光 特写","教室 午后 海景","白衬衫 侧脸","复古 金属","空镜 蓝天","雨伞 雨夜","日落 远景","复古 摄影","夜景 霓虹","电车 海边","信封","海边 长裙","黄昏 暖色","春日 校园","单车","星空","剧本"];
export function samples(): Material[] {
  const rows = names.map((name, i): Material => ({
    id: i, name, pic: i, type: i === 16 ? "文本" : "图片", scope: "项目", tags: tags[i].split(" "), links: links[i].split(" ").filter(Boolean),
    folder: ["第三集分镜","氛围参考","人物与道具"][i % 3], star: [0,4,6,11].includes(i), raw: [13,14,15].includes(i),
    text: i === 16 ? "那年夏天，风从海面吹来。我在教室的最后一排，等一封一直没有寄出的信。" : undefined,
  }));
  rows.push({ id: rows.length, name: "海岸线 · 四镜试剪", scope: "项目", type: "视频", url: film, folder: "第三集分镜", tags: ["分镜","试剪"], links: ["海岸线"] });
  rows.push({ id: rows.length, name: "夏日 · 四音动机", scope: "项目", type: "音频", url: audio, folder: "氛围参考", tags: ["配乐"], links: ["夏日晴空"] });
  for (const i of [11,3,9,8,12,7,17,18]) rows.push({ ...rows[i], id: rows.length, scope: "个人", folder: "灵感收集" });
  return rows;
}
const atlas = new Image();
atlas.src = sheet;
export async function asFile(m: Material) {
  if (m.file) return m.file;
  if (m.url) {
    const blob = await (await fetch(m.url)).blob();
    return new File([blob], m.name + (m.type === "视频" ? ".webm" : ".mp3"), { type: blob.type });
  }
  if (m.text) return new File([m.text], m.name + ".txt", { type: "text/plain" });
  await atlas.decode();
  const n = m.pic ?? 0;
  const tile = document.createElement("canvas");
  tile.width = tile.height = 310;
  tile.getContext("2d")!.drawImage(atlas, n % 4 * atlas.width / 4 + 2, Math.floor(n / 4) * atlas.height / 4 + 2, 310, 310, 0, 0, 310, 310);
  const blob = await new Promise<Blob>(resolve => tile.toBlob(data => resolve(data!)));
  return new File([blob], m.name + ".png", { type: "image/png" });
}
