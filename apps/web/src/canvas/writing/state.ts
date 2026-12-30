import { validateTextRange, type CanvasTextRef, type TextReadResult } from "@/lib/canvasText";

export type Proposal = {
  source: CanvasTextRef | Omit<CanvasTextRef, "fileId" | "revision">;
  nodeData: string;
  before: string;
  text: string;
};

function sameBinding(a: CanvasTextRef, b: CanvasTextRef) {
  return a.fileId === b.fileId && a.nodeId === b.nodeId && a.canvas.fileId === b.canvas.fileId &&
    a.canvas.projectId === b.canvas.projectId && a.canvas.path === b.canvas.path;
}

export function applied(proposal: Proposal, latest: TextReadResult<CanvasTextRef>) {
  const { source, before, text } = proposal;
  if (!("fileId" in source) || !sameBinding(source, latest.source) ||
      source.canvas.revision !== latest.source.canvas.revision || source.revision === latest.source.revision) return false;
  const range = source.range;
  return latest.text === (range ? before.slice(0, range.start) + text + before.slice(range.end) : text);
}

export function validSelection(selected: CanvasTextRef, body: TextReadResult<CanvasTextRef>) {
  if (!selected.range || !sameBinding(selected, body.source) || selected.revision !== body.source.revision) return false;
  try {
    validateTextRange(body.text, selected.range);
    return true;
  } catch {
    return false;
  }
}

export function proposalProblem(proposal: Proposal, revision: string, nodeData: string, body?: CanvasTextRef) {
  const { source } = proposal;
  if (revision !== source.canvas.revision || nodeData !== proposal.nodeData) {
    return "画布版本冲突，建议已保留，请核对最新正文";
  }
  if ("fileId" in source && (!body || !sameBinding(source, body) || source.revision !== body.revision)) {
    return "正文版本冲突，原文和建议已保留，请核对最新正文";
  }
}

type Phase =
  | { stage: "idle"; message?: string; readError?: string }
  | { stage: "checking"; operation: AbortSignal; reload: boolean }
  | { stage: "suggesting"; operation: AbortSignal }
  | { stage: "awaiting"; proposal: Proposal }
  | { stage: "saving"; operation: AbortSignal; proposal: Proposal }
  | { stage: "conflict"; proposal?: Proposal; message: string };

type Action =
  | { type: "leave" }
  | { type: "dismiss" }
  | { type: "outdated"; message: string }
  | { type: "check"; operation: AbortSignal; reload: boolean }
  | { type: "suggest" | "done"; operation: AbortSignal }
  | { type: "propose" | "save"; operation: AbortSignal; proposal: Proposal }
  | { type: "block"; operation: AbortSignal; message: string; proposal?: Proposal }
  | { type: "fail"; operation: AbortSignal; message: string };

export const idle: Phase = { stage: "idle" };

export function transition(state: Phase, action: Action): Phase {
  if (action.type === "leave") return idle;
  if (action.type === "dismiss") return "operation" in state ? state : idle;
  if (action.type === "outdated") return state.stage === "awaiting"
    ? { stage: "conflict", proposal: state.proposal, message: action.message } : state;
  const { operation } = action;
  if (action.type === "check" && state.stage === "idle") return { stage: "checking", operation, reload: action.reload };
  if (action.type === "save" && state.stage === "awaiting" && state.proposal === action.proposal) {
    return { stage: "saving", operation, proposal: state.proposal };
  }
  if (!("operation" in state) || state.operation !== operation) return state;
  switch (action.type) {
    case "suggest":
      return state.stage === "checking" && !state.reload ? { stage: "suggesting", operation } : state;
    case "propose":
      return state.stage === "suggesting" ? { stage: "awaiting", proposal: action.proposal } : state;
    case "save":
      return state.stage === "suggesting" ? { stage: "saving", operation, proposal: action.proposal } : state;
    case "block":
      return { stage: "conflict", message: action.message, proposal: action.proposal };
    case "fail":
      if (state.stage === "saving") return { stage: "conflict", proposal: state.proposal, message: action.message };
      return state.stage === "checking" && state.reload
        ? { stage: "idle", readError: action.message } : { stage: "idle", message: action.message };
    case "done":
      return idle;
    default:
      return state;
  }
}
