import type { NodeMediaValue } from "../../../web/src/nodes/nodeCore/values";
import type { MediaModel } from "../mediaModels";
import type { CanvasDocument, CanvasNode } from "./files";
import { mapMentions, promptOf } from "./mentions";
import { label } from "./node";
import { referenceOf } from "./subject";

type Image = { sourceId: string; name: string; file: NodeMediaValue; role: string };

// 生成按钮和实时预览消费同一个结果。正文不做正则替换，引用顺序也与连线创建顺序无关。
export function referenceInput(doc: CanvasDocument, node: CanvasNode, model?: MediaModel) {
  const input = promptOf(node);
  const incoming = new Set(doc.edges.filter(edge => edge.target === node.id).map(edge => edge.source));
  const images: Image[] = [];
  const positions = new Map<string, number>();
  const nodes = new Map(doc.nodes.map(item => [item.id, item]));
  let problem = "";
  const parsed = mapMentions(input, ({sourceId}, text) => {
    const source = nodes.get(sourceId);
    if (!source || text !== "@" + label(source) || (!incoming.delete(sourceId) && !positions.has(sourceId))) {
      problem ||= "画布引用已失效，请重新选择参考";
      return text;
    }
    const name = label(source);
    const image = referenceOf(source);
    if (image?.kind !== "image" || model?.type !== "image") {
      problem ||= "当前模型尚未适配参考「" + name + "」";
      return text;
    }
    if (!positions.has(sourceId)) {
      images.push({ sourceId, name, file: image.preview, role: "参考图" });
      positions.set(sourceId, images.length);
    }
    return name + "（图 " + positions.get(sourceId) + "）";
  });
  if (incoming.size) problem ||= "存在未绑定的连线，请重新选择参考";
  let mode = "text";
  if (images.length) {
    if (images.length === 1 && model?.mode.includes("singleImage")) mode = "singleImage";
    else if (model?.mode.includes("multiReference")) mode = "multiReference";
    else problem ||= model?.mode.includes("singleImage")
      ? "当前模型最多使用 1 张参考图，无法使用「" + images[1].name + "」"
      : "当前模型不支持参考图「" + images[0].name + "」";
  }
  const fields = { prompt: parsed.prompt, mode, ...(images.length ? {images: images.map(image => ({ path: image.file.url }))} : {}) };
  return { fields, images, problem };
}
