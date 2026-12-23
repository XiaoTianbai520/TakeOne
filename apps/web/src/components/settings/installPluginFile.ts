import axios from "axios";
import { workspaceHeaders } from "@/lib/http";
import type { SkillTargetParams } from "./panels/pluginMarket/skillApi";

/**
 * 安装本地技能包。target 声明技能归属：个人技能默认不带 projectId；
 * 项目技能由调用方传入 skillParams("project", projectId)，未传时按个人技能处理。
 */
export async function installPluginFile(type: "skill", file: File, force = false, target?: SkillTargetParams) {
  if (!file.size || file.size > 20 * 1024 * 1024) throw new Error("请选择非空且不超过 20 MB 的技能文件");
  if (!/\.(zip|md)$/i.test(file.name) || /\.agent\.zip$/i.test(file.name)) throw new Error("请选择 .zip 或 .md 技能文件");
  const payload = { fileName: file.name, base64: await new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve((reader.result as string).split(",", 2)[1]!);
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  }) };
  const { data } = await axios.post("/api/skills/install", { ...payload, force, ...(target ?? {}) }, { headers: { ...workspaceHeaders } });
  if (data.code !== 200) throw new Error(data.message || "安装技能失败");
  const name = data.data?.name;
  if (typeof name !== "string" || !name.trim()) throw new Error("安装接口未返回有效的技能名称");
  window.dispatchEvent(new CustomEvent("toonflow:plugin-installed", { detail: { type, name } }));
  return name;
}
