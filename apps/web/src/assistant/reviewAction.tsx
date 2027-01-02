import { Button } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useContext, useEffect, useRef, useState } from "react";
import { useStore } from "zustand";
import { z } from "zod";
import { EditorContext, type CanvasEditor } from "../canvas/editor";
import { label } from "../canvas/nodeTypes";
import { useProjectOpener } from "../files/open";
import { errorText, request } from "../session";
import { useTextModels } from "./modelPicker";
import type { Assistant } from "./runtime";

const field = z.string().min(1);
const script = z.object({ id: field, delivery: z.object({
  projectId: z.number(), canvasPath: field, canvasFileId: field, nodeId: field, fileId: field, path: field,
}) });
const batch = z.object({ id: field, path: field, fileId: field, nodeIds: z.array(field).min(1) });
type Props = { assistant: Assistant; file: string };
type Active = Props & { editor: CanvasEditor };

export function ReviewAction({ result, name, ...props }: Props & { result: string; name: string }) {
  const editor = useContext(EditorContext);
  let parsed: unknown;
  try { parsed = JSON.parse(result); } catch { return <p role="alert">{result}</p>; }
  if (name === "draftScript") {
    const data = script.safeParse(parsed);
    if (!data.success) return <p role="alert">请核对剧本是否已保存。</p>;
    const ref = data.data.delivery;
    if (editor && ref.projectId === props.assistant.projectId && ref.canvasFileId === editor.fileId
        && ref.canvasPath === editor.path && ref.path === "assets/" + ref.nodeId + "/content.md") {
      return <Script key={data.data.id} {...props} editor={editor} draft={data.data} />;
    }
  } else {
    const data = batch.safeParse(parsed);
    if (!data.success) return <p>请到画布核对编排结果。</p>;
    if (editor && data.data.fileId === editor.fileId && data.data.path === editor.path) {
      return <Batch key={data.data.id} {...props} editor={editor} board={data.data} />;
    }
  }
  return <p>请回到原画布继续。</p>;
}

function Script({ assistant, file, editor, draft }: Active & { draft: z.infer<typeof script> }) {
  const { openNode, busy } = useProjectOpener();
  const ref = draft.delivery;
  const editing = useStore(editor.store, state => state.scriptId === ref.nodeId);
  const thread = useStore(assistant.store, state => state.threads[file]);
  const models = useTextModels();
  const model = thread?.modelId ? models.find(m => m.modelId === thread.modelId && m.providerId === thread.providerId) : models[0];
  const body = useQuery({
    queryKey: ["scriptReview", assistant.userId, assistant.projectId, ref.fileId, draft.id],
    queryFn: ({ signal }) => editor.files.readTextSnapshot(ref.path, { signal, expectedFileId: ref.fileId }),
    enabled: !editing, staleTime: 0, retry: false,
  });
  const snapshot = body.data;
  return <section aria-label="剧本审核" className="grid gap-2 rounded-xl border border-border bg-surface p-3">
    <strong>剧本草稿</strong>
    {body.error && <p role="alert">{errorText(body.error)}</p>}
    <p className="max-h-64 overflow-auto whitespace-pre-wrap break-words text-sm">{snapshot?.text}</p>
    <p className="text-xs text-muted">{editing ? "请先保存并关闭正文。" : "确认当前正文后拆分分镜，不生成媒体。"}</p>
    <div className="flex flex-wrap gap-2">
      <Button size="sm" variant="secondary" isDisabled={busy || editing || !snapshot}
        onPress={() => void openNode(ref.canvasPath, ref.nodeId, "script")}>编辑剧本</Button>
      <Button size="sm" isDisabled={!model || !snapshot?.text.trim() || body.isFetching || !!body.error || editing
        || thread?.preparing || thread?.running} onPress={() => {
        if (!snapshot || !model || assistant.store.getState().active !== file) return;
        void assistant.send({ prompt:"确认剧本，拆分分镜", operation:"split", providerId:model.providerId,
          modelId:model.modelId, thinkingLevel:thread.thinkingLevel, confirmedScript:{id:draft.id, revision:snapshot.revision} });
      }}>确认剧本</Button>
    </div>
  </section>;
}

type Item = { nodeId: string; status: string; note?: string };
const done = new Set(["completed", "failed", "cancelled", "skipped"]);
const states: Record<string,string> = { waiting:"等待上游", pending:"排队中", queued:"排队中", running:"生成中",
  completed:"已完成", failed:"失败，请手动重试", cancelled:"已取消", skipped:"已跳过" };

function Batch({ assistant, file, editor, board }: Active & { board: z.infer<typeof batch> }) {
  const { projectId, userId } = assistant;
  const nodes = useStore(editor.store, state => state.document.nodes);
  const thread = useStore(assistant.store, state => state.threads[file]);
  const [busy, setBusy] = useState(false);
  const locked = useRef(false);
  const [error, setError] = useState("");
  const url = "/api/ai/media/plans/" + board.id;
  const identity = { projectId, fileId: board.fileId };
  const status = useQuery({
    queryKey:["fixedBatch", userId, projectId, board.fileId, board.id],
    queryFn:({ signal }) => request<Item[]>({ url, params:identity, signal }),
    retry: false,
    refetchInterval: query => query.state.data?.some(item => !done.has(item.status)) ? 2000 : false,
  });
  // 生成由服务端条件写回。只有进度改变时重新读取，编辑中的画布仍走原来的保存冲突保护。
  useEffect(() => {
    if (status.data?.length) void editor.refreshIfSaved();
  }, [editor, status.data]);
  const items = status.data ?? [];
  const pending = items.some(item => !done.has(item.status));
  const targets = board.nodeIds.map(id => nodes.find(n => n.id === id));
  async function submit(action: "start" | "cancel") {
    if (locked.current || assistant.store.getState().active !== file) return;
    locked.current = true;
    setBusy(true);
    setError("");
    try {
      if (action === "start" && !await editor.flush()) throw new Error("请先保存画布并处理冲突");
      await request({ url:url + "/" + action, method:"POST", data:action === "cancel" ? identity :
        { ...identity, path:board.path, sessionFile:file, revision:editor.revision() } });
    } catch (reason) { setError(errorText(reason)); }
    finally {
      const checked = await status.refetch();
      if (action === "start" && checked.data?.length) setError("");
      locked.current = false;
      setBusy(false);
    }
  }
  return <section aria-label="本次生成" className="grid gap-2 rounded-xl border border-border bg-surface p-3">
    <strong>{items.length ? "本次生成" : "编排完成"} · {targets.length} 个节点</strong>
    {!items.length && <p className="text-xs text-muted">请核对节点、参考和模型。开始后按当前输入生成，可能产生费用。</p>}
    <ul className="grid max-h-52 gap-1 overflow-auto text-sm">
      {board.nodeIds.map((id, i) => {
        const item = items.find(row => row.nodeId === id);
        const node = targets[i];
        return <li key={id}>{node ? label(node) : "节点已移除"}{item && " · " + (states[item.status] ?? "处理中")}
          {item?.note && " · " + item.note}</li>;
      })}
    </ul>
    {(error || status.error) && <p role="alert">{error || errorText(status.error)}</p>}
    {status.error && <Button size="sm" onPress={() => void status.refetch()}>重新核对</Button>}
    {!items.length ? <Button size="sm" isDisabled={busy || !status.isSuccess || thread?.running || thread?.preparing
      || targets.some(node => !node)} onPress={() => void submit("start")}>开始全部生成</Button> :
      pending && <Button size="sm" variant="secondary" isDisabled={busy}
        onPress={() => void submit("cancel")}>取消剩余任务</Button>}
  </section>;
}
