import axios from "axios";
import { hashKey, useQuery } from "@tanstack/react-query";
import { useCallback, useEffect, useLayoutEffect, useReducer, useRef, useState } from "react";
import { isTextVersionConflict, readCanvasText, saveCanvasText, type CanvasTextRef, type TextRange } from "@/lib/canvasText";
import { previewKey } from "@/markdown/draft";
import { errorText, queryClient, request, useUser, type AuthUser } from "@/session";
import { useEditor, useCanvas } from "../editor";
import type { CanvasNode } from "../files";
import { applied, idle, proposalProblem, transition, validSelection, type Proposal } from "./state";

type Rejection = { key: string; message: string };

function refused(error: unknown) {
  const status = axios.isAxiosError(error) ? error.response?.status : undefined;
  return status && status >= 400 && status < 500 && status !== 408 && !isTextVersionConflict(error);
}

function useSelection(nodeId: string, active: boolean, owner: number) {
  const { store } = useEditor();
  const selection = useCanvas(s => s.writingSelection?.nodeId === nodeId ? s.writingSelection : undefined);
  const [retained, retain] = useState<CanvasTextRef>();
  const clear = useCallback(() => {
    if (store.getState().writingSelection?.nodeId === nodeId) store.setState({ writingSelection: undefined });
  }, [store, nodeId]);
  // 从未选中的卡片打开编辑器时，视图的选中状态会比选段回执晚一帧。
  useLayoutEffect(() => {
    if (active) return clear;
  }, [active, clear, owner]);
  useLayoutEffect(() => { retain(undefined); }, [store, nodeId, owner]);
  useLayoutEffect(() => {
    if (selection) retain(previous => previous === selection ? previous : undefined);
  }, [selection]);
  const remember = useCallback(() => {
    if (selection && store.getState().writingSelection === selection) retain(selection);
  }, [store, selection]);
  function select(next?: CanvasTextRef) {
    retain(undefined);
    if (next) store.setState({ writingSelection: next });
    else clear();
  }
  return { selected: selection ?? retained, retained, remember, select };
}

export function useWriting(node: CanvasNode, active: boolean, waitForText: (sourceId?: string) => void, clearRange: () => void) {
  const editor = useEditor();
  const { id: owner } = useUser();
  const path = String(node.data?.textPath ?? "");
  const base = [...previewKey(editor.files, path), owner, editor.fileId, editor.path, node.id];
  const bodyKey = [...base, "writing", active];
  const body = useQuery({
    queryKey: bodyKey,
    queryFn: ({ signal }) => readCanvasText<CanvasTextRef>({
      kind: "canvasText", canvas: editor.identity(), nodeId: node.id,
    }, signal),
    enabled: !!path && active,
    gcTime: 0,
    refetchOnWindowFocus: false,
  });
  const [phase, dispatch] = useReducer(transition, idle);
  const awaiting = phase.stage === "awaiting" ? phase.proposal : undefined;
  const observed = useCanvas(s => awaiting && s.document.nodes.find(item => item.id === node.id));
  const revision = useCanvas(() => awaiting && editor.revision());
  useLayoutEffect(() => {
    if (!awaiting || !revision) return;
    const message = proposalProblem(awaiting, revision, hashKey([observed?.data]), body.data?.source);
    if (message) dispatch({ type: "outdated", message });
  }, [awaiting, revision, observed, body.data]);
  const [rejected, rejectInput] = useState<Rejection>();
  const flight = useRef<AbortController>(undefined);
  const { selected, retained, remember, select } = useSelection(node.id, active, owner);
  const matches = selected && body.data && !body.isFetching && validSelection(selected, body.data);
  useLayoutEffect(() => {
    rejectInput(undefined);
    waitForText(undefined);
  }, [editor, node.id, owner, waitForText]);
  useLayoutEffect(() => () => {
    flight.current?.abort();
    flight.current = undefined;
    dispatch({ type: "leave" });
  }, [active, editor, owner, node.id]);
  useEffect(clearRange, [clearRange, active, path, body.data?.source.revision]);

  function current(operation?: AbortSignal) {
    if (operation && (operation.aborted || flight.current?.signal !== operation)) return;
    const state = editor.store.getState();
    if (queryClient.getQueryData<AuthUser>(["session"])?.id !== owner || state.scriptId ||
        state.selected?.size !== 1 || !state.selected.has(node.id)) return;
    return state.document.nodes.find(n => n.id === node.id && n.type === "textNode");
  }

  function resetSelection() {
    select();
    clearRange();
  }

  async function reload(operation: AbortSignal) {
    await editor.refreshIfSaved(document => {
      const latest = document.nodes.find(item => item.id === node.id);
      if (!current(operation) || latest?.type !== "textNode" || latest.data?.textPath !== node.data?.textPath) {
        throw new Error("正文节点已变化，请重新打开画布并核对");
      }
    });
    if (current(operation) && path) await body.refetch();
  }

  async function presentOrSave(operation: AbortSignal, proposal: Proposal, accepted = false) {
    const { source, text } = proposal;
    // 助手可单独更新正文而不改变画布版本。等待正在进行的正文核对，再检查当前缓存。
    if (queryClient.isFetching({ queryKey: bodyKey, exact: true })) await body.refetch({ cancelRefetch: false });
    const latest = current(operation);
    if (!latest) return;
    const cached = queryClient.getQueryState<NonNullable<typeof body.data>>(bodyKey);
    const message = proposalProblem(proposal, editor.revision(), hashKey([latest.data]),
      cached?.status === "success" ? cached.data?.source : undefined);
    if (message) {
      dispatch({ type: "block", operation, proposal, message });
      if (path) await body.refetch();
      return;
    }
    if (!accepted && proposal.before) {
      dispatch({ type: "propose", operation, proposal });
      return;
    }
    if (!accepted) dispatch({ type: "save", operation, proposal });
    if (!("fileId" in source)) {
      try {
        await editor.createScript(node.id, text, operation, source.canvas.revision);
      } catch (error) {
        if (!current(operation)) return;
        if (refused(error)) throw error;
        // 首次起稿没有已知正文身份，不能仅凭内容相同认领新挂接的文件。
        dispatch({ type: "block", operation, proposal, message: isTextVersionConflict(error)
          ? "正文版本冲突，起稿已保留，请核对最新正文" : "无法确认起稿结果，建议已保留，请核对最新正文" });
        await editor.refreshIfSaved(() => { if (!current(operation)) throw new Error("写作已结束"); });
      }
      return;
    }
    try {
      await saveCanvasText({ ...source, text }, operation);
    } catch (error) {
      if (!current(operation)) return;
      if (refused(error)) throw error;
      const conflict = isTextVersionConflict(error);
      const checked = await body.refetch();
      if (!current(operation)) return;
      if (!conflict && checked.isSuccess && applied(proposal, checked.data)) return;
      dispatch({ type: "block", operation, proposal, message: conflict
        ? "正文版本冲突，原文和建议已保留，请核对最新正文" : "无法确认保存结果，建议已保留，请核对最新正文" });
      return;
    }
    if (current(operation)) await queryClient.invalidateQueries({ queryKey: base });
  }

  async function suggest(operation: AbortSignal, target: CanvasNode, key?: string, revision?: string) {
    const saved = body.data;
    const canvas = editor.identity();
    if (revision && revision !== canvas.revision) throw new Error("画布已变化，请核对后再写作");
    if (path && !saved) throw new Error("请先读取正文");
    if (selected && !matches) throw new Error("正文已变化，请重新选择或清除选段");
    const source = { ...saved?.source, kind: "canvasText" as const, canvas, nodeId: node.id, range: selected?.range };
    const { providerId, modelId, prompt } = target.data!;
    dispatch({ type: "suggest", operation });
    let result: { text: string };
    try {
      result = await request({ method: "POST", url: "/api/workspaces/text/suggest",
        data: { source, providerId, modelId, prompt }, signal: operation });
    } catch (error) {
      if (!current(operation)) return;
      const problem = axios.isAxiosError(error) ? error.response?.data?.data : undefined;
      if (key && (problem?.code === "MODEL_INPUT_INVALID" || problem?.code === "WAITING_FOR_INPUT")) {
        if (problem.code === "WAITING_FOR_INPUT") waitForText(problem.sourceId);
        rejectInput({ key, message: errorText(error) });
        return;
      }
      if (!isTextVersionConflict(error)) throw error;
      dispatch({ type: "block", operation, message: "正文版本冲突，请核对最新正文" });
      if (saved) await body.refetch();
      return;
    }
    if (!current(operation)) return;
    resetSelection();
    const proposal = { source, before: saved?.text ?? "", text: result.text, nodeData: hashKey([target.data]) };
    await presentOrSave(operation, proposal);
  }

  type Intent = { type: "reload" } | { type: "write"; key?: string; revision?: string } | { type: "accept"; proposal: Proposal };
  async function run(intent: Intent) {
    const target = current();
    if (!target || target.data?.textPath !== node.data?.textPath || flight.current) return;
    const controller = new AbortController();
    flight.current = controller;
    const operation = controller.signal;
    if (intent.type === "accept") dispatch({ type: "save", operation, proposal: intent.proposal });
    else dispatch({ type: "check", operation, reload: intent.type === "reload" });
    try {
      if (intent.type === "reload") return await reload(operation);
      if (intent.type === "write") remember();
      clearRange();
      if (!await editor.flush()) throw new Error(editor.store.getState().error);
      const ready = current(operation);
      if (!ready) return;
      if (intent.type === "accept") return await presentOrSave(operation, intent.proposal, true);
      if (hashKey([ready.data]) !== hashKey([target.data])) throw new Error("节点已更改，请核对后再写作");
      await suggest(operation, target, intent.key, intent.revision);
    } catch (error) {
      if (current(operation)) dispatch({ type: "fail", operation, message: errorText(error) });
    } finally {
      if (flight.current === controller) {
        flight.current = undefined;
        dispatch({ type: "done", operation });
      }
    }
  }

  const refreshing = phase.stage === "checking" && phase.reload;
  const reading = refreshing || !!path && body.isFetching;
  const readError = (phase.stage === "idle" && phase.readError) || (active && path && body.isError ? errorText(body.error) : "");
  const proposal = "proposal" in phase ? phase.proposal : undefined;
  const busy = "operation" in phase && !refreshing;
  const source = !active || proposal || reading || readError || (path && !body.isSuccess) || (selected && !matches)
    ? undefined : { ...body.data?.source, kind: "canvasText" as const, nodeId: node.id, range: selected?.range };
  return {
    base, body, source, text: body.data?.text ?? "", reading, readError, reload: () => run({ type: "reload" }),
    selected, retained, matches, remember, resetSelection,
    selectRange(range?: TextRange) {
      if (busy || !active || !body.data) return;
      if (range) select({ ...body.data.source, range });
      else if (!retained) select();
    },
    waitForText, rejected, clear: (checked: Rejection) => rejectInput(previous => previous === checked ? undefined : previous),
    busy, proposal, conflict: phase.stage === "conflict", message: "message" in phase ? phase.message : undefined,
    dismiss() {
      if (flight.current && phase.stage !== "conflict") return;
      // 冲突后仅剩只读核对。关闭时解除占用，旧操作不能影响下一次写作。
      flight.current?.abort();
      flight.current = undefined;
      clearRange();
      dispatch({ type: "dismiss" });
    },
    accept: phase.stage === "awaiting" ? () => run({ type: "accept", proposal: phase.proposal }) : undefined,
    submit: source && phase.stage === "idle" ? (key?: string, revision?: string) => run({ type: "write", key, revision }) : undefined,
  };
}
