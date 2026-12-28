import { Button, Input, Label, Modal, TextField } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useContext, useMemo, useState } from "react";
import {
  cancelTextShare,
  confirmTextShare,
  copyCanvasText,
  formatShareMembers,
  prepareTextShare,
  validateTextRange,
  type CanvasRef,
  type CanvasTextRef,
  type TextRange,
  type TextSharePlan,
  type TextSourceRef,
} from "@/lib/canvasText";
import { EditorContext, type CanvasEditor } from "../canvas/editor";
import { canvasEntries, projectFiles } from "../canvas/files";
import { useProjects } from "../projects";
import { errorText, useUser } from "../session";
import { parseHeadings } from "./outline";

export type TextTransferMode = "split" | "copy" | "sharePrivate";

type Props = {
  mode: TextTransferMode;
  source: TextSourceRef;
  fullText: string;
  defaultRange?: TextRange;
  defaultScopeLabel?: string;
  defaultLabel: string;
  currentProjectId: number;
  onDone?: (created: CanvasTextRef) => void;
  onClose: () => void;
};

function defaultPosition(editor: CanvasEditor | null) {
  const nodes = editor?.store.getState().document.nodes ?? [];
  if (!nodes.length) return { x: 160, y: 120 };
  const maxX = Math.max(...nodes.map(node => node.position.x));
  const firstY = nodes[0].position.y;
  return { x: Math.round(maxX + 340), y: Math.round(firstY) };
}

export function TextTransferDialog({
  mode,
  source,
  fullText,
  defaultRange,
  defaultScopeLabel,
  defaultLabel,
  currentProjectId,
  onDone,
  onClose,
}: Props) {
  const editor = useContext(EditorContext);
  const user = useUser();
  const projects = useProjects();
  const headings = useMemo(() => parseHeadings(fullText), [fullText]);

  const [scopeKey, setScopeKey] = useState<string>(defaultRange ? "default" : "full");
  const [chapterQuery, setChapterQuery] = useState("");
  const [label, setLabel] = useState(defaultLabel);
  const [projectId, setProjectId] = useState<number>(currentProjectId);
  const [selectedCanvas, setSelectedCanvas] = useState<{ path: string; id: string; revision: string } | undefined>(() => {
    if (mode === "split" && editor?.fileId) {
      return { path: editor.path, id: editor.fileId, revision: editor.revision() };
    }
    return undefined;
  });
  const [plan, setPlan] = useState<TextSharePlan>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");

  const canvases = useQuery({
    queryKey: ["textTransferCanvases", user.id, projectId],
    gcTime: 0,
    enabled: mode !== "split" && !!projectId,
    queryFn: ({ signal }) => canvasEntries(projectFiles(projectId, user.id), signal),
  });

  const filteredHeadings = useMemo(() => {
    const term = chapterQuery.trim().toLowerCase();
    if (!term) return headings;
    return headings.filter(heading => heading.text.toLowerCase().includes(term));
  }, [headings, chapterQuery]);

  const activeRange: TextRange | undefined = useMemo(() => {
    if (scopeKey === "full") return undefined;
    if (scopeKey === "default") return defaultRange;
    const heading = headings.find(item => item.id === scopeKey);
    return heading ? { start: heading.start, end: heading.sectionEnd } : undefined;
  }, [scopeKey, defaultRange, headings]);

  const activeScopeDescription = useMemo(() => {
    if (!activeRange) return `全文（${fullText.length.toLocaleString()} 字）`;
    if (scopeKey === "default" && defaultScopeLabel) {
      return `${defaultScopeLabel}（${(activeRange.end - activeRange.start).toLocaleString()} 字）`;
    }
    const heading = headings.find(item => item.id === scopeKey);
    if (heading) {
      return `章节「${heading.text}」（${(activeRange.end - activeRange.start).toLocaleString()} 字）`;
    }
    return `选段（${(activeRange.end - activeRange.start).toLocaleString()} 字）`;
  }, [activeRange, fullText.length, scopeKey, defaultScopeLabel, headings]);

  const needsShareConfirm = mode === "sharePrivate" || source.kind === "privateMarkdown" || projectId !== currentProjectId;

  function resolveTargetCanvas(): CanvasRef {
    if (mode === "split") {
      if (!editor) throw new Error("请先打开画布");
      return editor.identity();
    }
    if (editor && projectId === editor.files.projectId && selectedCanvas?.path === editor.path) {
      return editor.identity();
    }
    if (!selectedCanvas) throw new Error("请选择目标画布");
    return { projectId, path: selectedCanvas.path, fileId: selectedCanvas.id, revision: selectedCanvas.revision };
  }

  function buildSourceWithRange(): TextSourceRef {
    if (!activeRange) {
      const { range: _ignored, ...rest } = source;
      return rest as TextSourceRef;
    }
    const valid = validateTextRange(fullText, activeRange);
    return { ...source, range: valid };
  }

  async function syncCurrentCanvas(expectedRevision: string, created: CanvasTextRef) {
    if (editor && editor.files.projectId === created.canvas.projectId && editor.path === created.canvas.path) {
      await editor.acceptPlacement(expectedRevision, created.canvas.revision);
      editor.locate(created.nodeId);
    }
  }

  async function handleNextOrCopy() {
    if (busy) return;
    const trimmed = label.trim();
    if (!trimmed) {
      setError("请输入新文本节点名称");
      return;
    }
    setBusy(true);
    setError("");
    try {
      if (editor && projectId === editor.files.projectId && (mode === "split" || selectedCanvas?.path === editor.path)) {
        if (!await editor.flush()) throw new Error("请先处理画布保存冲突");
      }
      const targetCanvas = resolveTargetCanvas();
      const sourceWithRange = buildSourceWithRange();
      const position = defaultPosition(editor);

      if (needsShareConfirm) {
        const prepared = await prepareTextShare({
          source: sourceWithRange,
          canvas: targetCanvas,
          label: trimmed,
          position,
        });
        setPlan(prepared);
      } else {
        if (sourceWithRange.kind !== "canvasText") {
          throw new Error("私人文档必须经过分享确认");
        }
        const created = await copyCanvasText({
          source: sourceWithRange,
          canvas: targetCanvas,
          label: trimmed,
          position,
        });
        await syncCurrentCanvas(targetCanvas.revision, created);
        onDone?.(created);
        onClose();
      }
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setBusy(false);
    }
  }

  async function handleConfirmShare() {
    if (!plan || busy) return;
    setBusy(true);
    setError("");
    try {
      const created = await confirmTextShare(plan.token);
      await syncCurrentCanvas(plan.canvas.revision, created);
      setPlan(undefined);
      onDone?.(created);
      onClose();
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setBusy(false);
    }
  }

  async function handleCancel() {
    if (busy) return;
    if (plan) {
      setBusy(true);
      try {
        await cancelTextShare(plan.token);
      } catch {
        // 令牌已失效或取消失败时仍关闭弹窗，不写入画布。
      } finally {
        setBusy(false);
        setPlan(undefined);
      }
    }
    onClose();
  }

  const headingTitle = plan
    ? "确认分享到画布"
    : mode === "split"
      ? "主动拆分为新文本节点"
      : mode === "sharePrivate"
        ? "分享私人 Markdown 到画布"
        : "跨画布复制正文";

  const canSubmitStep1 = !!label.trim() && (mode === "split" || !!selectedCanvas);
  const memberNames = plan ? formatShareMembers(plan.members) : [];

  return (
    <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy} onOpenChange={open => { if (!open) void handleCancel(); }}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label={headingTitle} className="w-[min(560px,92vw)] max-w-none">
          <Modal.Heading>{headingTitle}</Modal.Heading>
          <Modal.Body className="my-4 space-y-4 text-sm">
            {plan ? (
              <>
                <div className="rounded-xl border border-border bg-background p-3 space-y-1.5">
                  <p className="font-medium wrap-anywhere">
                    目标项目：{plan.projectName} / {plan.canvas.path.replace(/\.json$/i, "")}
                  </p>
                  <p className="text-xs text-muted">目标节点名称：{plan.label}</p>
                  <p className="text-xs text-muted">
                    可见成员（{memberNames.length} 人）：<span className="text-foreground">{memberNames.join("、") || "仅项目成员"}</span>
                  </p>
                  <p className="text-xs text-muted">
                    分享范围：{plan.source.range
                      ? `选段（UTF-16 ${plan.source.range.start}–${plan.source.range.end}，共 ${plan.text.length.toLocaleString()} 字）`
                      : `全文（共 ${plan.text.length.toLocaleString()} 字）`}
                  </p>
                </div>
                <div className="space-y-1">
                  <p className="text-xs font-medium text-muted">实际将共享的正文内容</p>
                  <pre className="max-h-48 overflow-auto rounded-xl border border-border bg-default p-3 text-xs leading-6 whitespace-pre-wrap break-words">
                    {plan.text}
                  </pre>
                </div>
                <p className="text-xs text-muted">
                  无论当前处于需审批还是自主模式，均须本人确认后才会放入目标画布。原件、未选章节与私人对话不会被共享。
                </p>
              </>
            ) : (
              <>
                <TextField isRequired isDisabled={busy} value={label} onChange={value => { setLabel(value); setError(""); }}>
                  <Label>新文本节点名称</Label>
                  <Input placeholder="例如，终章草稿" />
                </TextField>

                <div className="space-y-2">
                  <div className="flex items-center justify-between gap-2">
                    <p className="text-xs font-medium text-muted">内容范围：{activeScopeDescription}</p>
                    {headings.length > 0 && (
                      <span className="shrink-0 text-[11px] text-muted">共 {headings.length} 章</span>
                    )}
                  </div>
                  {headings.length > 6 && (
                    <TextField
                      aria-label="筛选章节"
                      isDisabled={busy}
                      value={chapterQuery}
                      onChange={setChapterQuery}>
                      <Input placeholder="输入关键词筛选章节…" className="h-8 text-xs" />
                    </TextField>
                  )}
                  <div className="flex max-h-44 flex-wrap gap-1.5 overflow-y-auto pr-1" role="group" aria-label="选择内容范围">
                    {defaultRange && (
                      <Button
                        size="sm"
                        variant={scopeKey === "default" ? "primary" : "secondary"}
                        aria-pressed={scopeKey === "default"}
                        isDisabled={busy}
                        onPress={() => setScopeKey("default")}>
                        {defaultScopeLabel || "当前选段"}
                      </Button>
                    )}
                    <Button
                      size="sm"
                      variant={scopeKey === "full" ? "primary" : "secondary"}
                      aria-pressed={scopeKey === "full"}
                      isDisabled={busy}
                      onPress={() => setScopeKey("full")}>
                      全文
                    </Button>
                    {filteredHeadings.map(heading => (
                      <Button
                        key={heading.id}
                        size="sm"
                        variant={scopeKey === heading.id ? "primary" : "secondary"}
                        aria-pressed={scopeKey === heading.id}
                        isDisabled={busy}
                        onPress={() => setScopeKey(heading.id)}>
                        {heading.text}
                      </Button>
                    ))}
                    {chapterQuery.trim() && filteredHeadings.length === 0 && (
                      <p className="w-full py-1 text-xs text-muted">未找到匹配章节</p>
                    )}
                  </div>
                </div>

                {mode !== "split" && (
                  <>
                    <div className="space-y-1.5">
                      <p className="text-xs font-medium text-muted">目标项目</p>
                      <div className="grid max-h-32 gap-1 overflow-auto">
                        {projects.data?.map(project => (
                          <Button
                            key={project.id}
                            size="sm"
                            className="justify-start"
                            variant={projectId === project.id ? "secondary" : "ghost"}
                            isDisabled={busy}
                            onPress={() => {
                              setProjectId(project.id);
                              setSelectedCanvas(undefined);
                              setError("");
                            }}>
                            {project.name}
                          </Button>
                        ))}
                      </div>
                    </div>

                    <div className="space-y-1.5">
                      <p className="text-xs font-medium text-muted">目标画布</p>
                      {canvases.isPending && <p role="status" className="text-xs text-muted">正在读取画布…</p>}
                      {canvases.error && <p role="alert" className="text-xs text-danger">{errorText(canvases.error)}</p>}
                      <div className="grid max-h-36 gap-1 overflow-auto">
                        {canvases.data?.map(entry => (
                          <Button
                            key={entry.path}
                            size="sm"
                            className="justify-start"
                            variant={selectedCanvas?.path === entry.path ? "secondary" : "ghost"}
                            isDisabled={busy}
                            onPress={() => {
                              setSelectedCanvas({ path: entry.path, id: entry.id, revision: entry.revision });
                              setError("");
                            }}>
                            {entry.path.replace(/\.json$/i, "")}
                          </Button>
                        ))}
                      </div>
                    </div>
                  </>
                )}
              </>
            )}

            {error && <p role="alert" className="text-danger">{error}</p>}
          </Modal.Body>
          <Modal.Footer>
            <Button variant="ghost" isDisabled={busy} onPress={() => void handleCancel()}>
              取消
            </Button>
            {plan ? (
              <Button isDisabled={busy} onPress={() => void handleConfirmShare()}>
                {busy ? "正在分享…" : "确认分享到画布"}
              </Button>
            ) : (
              <Button isDisabled={busy || !canSubmitStep1} onPress={() => void handleNextOrCopy()}>
                {busy ? "处理中…" : needsShareConfirm ? "下一步" : mode === "split" ? "拆分为新节点" : "复制到目标画布"}
              </Button>
            )}
          </Modal.Footer>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  );
}
