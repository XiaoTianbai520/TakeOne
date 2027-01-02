import { Button, Input, TextArea } from "@heroui/react";
import { ArrowDown, ArrowUp } from "lucide-react";
import { useContext, useState } from "react";
import { useStore } from "zustand";
import { z } from "zod";
import { EditorContext } from "../canvas/editor";
import { useTextModels } from "./modelPicker";
import type { Assistant } from "./runtime";

const shot = z.object({ description: z.string().max(2000), duration: z.number().int().min(1).max(600) });
const schema = z.object({
  id: z.string(), path: z.string(), fileId: z.string(), revision: z.string(), shots: z.array(shot).min(1).max(64),
});
type Board = z.infer<typeof schema>;
type Props = { assistant: Assistant; file: string };

export function StoryboardCard({ result, ...props }: Props & { result: string }) {
  let board: Board;
  try { board = schema.parse(JSON.parse(result)); }
  catch { return <p role="alert">未收到完整分镜，请让助手重新拆分。</p>; }
  return <Review key={board.id} {...props} board={board} />;
}

const rows = z.array(z.object({ description: z.string().max(2000), duration: z.string(), key: z.number() }));
function Review({ assistant, file, board }: Props & { board: Board }) {
  const editor = useContext(EditorContext);
  const thread = useStore(assistant.store, state => state.threads[file]);
  const models = useTextModels();
  const model = thread?.modelId ? models.find(m => m.modelId === thread.modelId && m.providerId === thread.providerId) : models[0];
  const key = ["takeOne.review", assistant.userId, assistant.projectId, file, board.fileId, board.id].join(".");
  const [items, setItems] = useState(() => {
    try {
      const saved = rows.safeParse(JSON.parse(sessionStorage.getItem(key) || "null"));
      if (saved.success && saved.data.length === board.shots.length) return saved.data;
    } catch { /* 浏览器禁用存储时仍可编辑。 */ }
    return board.shots.map(({ description, duration }, index) => ({ description, duration: String(duration), key:index }));
  });
  const [warning, setWarning] = useState("");
  const busy = thread?.running || thread?.preparing;
  const same = editor?.fileId === board.fileId && editor.path === board.path;
  const changed = same && editor.revision() !== board.revision;
  const shots = items.map(({ description, duration }) => ({ description: description.trim(), duration: Number(duration) }));
  const valid = shots.every(item => item.description && shot.safeParse(item).success);
  function update(next: typeof items) {
    setItems(next);
    try { sessionStorage.setItem(key, JSON.stringify(next)); }
    catch { setWarning("浏览器无法暂存修改，请在刷新前确认。"); }
  }
  function move(from: number, to: number) {
    const next = items.slice();
    next.splice(to, 0, ...next.splice(from, 1));
    update(next);
  }
  return <section aria-label="分镜清单" className="grid min-w-0 gap-3 rounded-xl border border-border bg-surface p-3">
    <div className="flex items-center justify-between gap-2">
      <strong>分镜清单</strong>
      <span className="text-xs text-muted">{items.length} 镜{valid && " · " + shots.reduce((sum, s) => sum + s.duration, 0) + " 秒"}</span>
    </div>
    {items.map((item, index) => {
      const title = "镜头 " + (index + 1);
      return <div key={item.key} className="grid min-w-0 gap-1.5">
        <div className="flex flex-wrap items-center gap-1 text-xs">
          <span className="mr-auto font-medium">{title}</span>
          <Input aria-label={title + " 时长"} type="number" min={1} max={600} step={1} value={item.duration}
            className="h-8 w-16 text-sm" disabled={busy || changed}
            onChange={e => update(items.with(index, { ...item, duration:e.target.value }))} />秒
          <Button isIconOnly size="sm" variant="ghost" aria-label={"上移" + title}
            isDisabled={busy || changed || !index} onPress={() => move(index,index-1)}><ArrowUp size={14} /></Button>
          <Button isIconOnly size="sm" variant="ghost" aria-label={"下移" + title}
            isDisabled={busy || changed || index === items.length-1} onPress={() => move(index,index+1)}><ArrowDown size={14} /></Button>
        </div>
        <TextArea fullWidth aria-label={title + " 描述"} value={item.description} rows={2} maxLength={2000}
          disabled={busy || changed} onChange={e => update(items.with(index, { ...item, description:e.target.value }))} />
      </div>;
    })}
    {warning && <p role="alert">{warning}</p>}
    <p className="text-xs text-muted">{!same ? "请返回原画布确认。" : changed ? "画布版本已更新，请查看画布或重新拆分。"
      : !model ? "请先选择文本模型。" : !valid ? "请填写描述和 1 至 600 的整数秒数。" : "仅在当前画布编排节点和参考，不会生成媒体。"}</p>
    <Button size="sm" isDisabled={busy || !same || changed || !valid || !model} onPress={() => {
      if (!model || assistant.store.getState().active !== file) return;
      void assistant.send({ prompt:"确认编排分镜", providerId:model.providerId, modelId:model.modelId,
        thinkingLevel:thread.thinkingLevel, operation:"arrange", confirmedStoryboard:{id:board.id, shots} });
    }}>确认编排</Button>
  </section>;
}
