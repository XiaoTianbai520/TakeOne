import { QuickSearch } from "./search";
import { ThemeButton } from "../homeNavigation";
import { LeaveGuard } from "./leaveGuard";
import { ProjectOpener } from "../files/open";
import { ScriptDialog } from "./script";
import { AssistantDock } from "../assistant/dock";
import { Button } from "@heroui/react";
import { ReactFlowProvider } from "@xyflow/react";
import { useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { duplicateCanvas, nextCanvasCopyPath } from "@/lib/canvasText";
import { workspacePath, type Project } from "../projects";
import type { PlacementResult } from "../library/placement";
import { errorText, queryClient, useUser } from "../session";
import { SettingsButton } from "../settings/dialog";
import { AccountMenu, CanvasMoreMenu } from "./actionsMenu";
import { ManagerPanel } from "./manager";
import { CanvasStage } from "./stage";
import { createEditor, EditorContext, type CanvasEditor } from "./editor";
import { createCanvas, firstCanvas, listCanvases, projectFiles, readCanvasDocument } from "./files";
import { CanvasNavigation } from "./navigation";
import { SaveStatus } from "./saveStatus";
import { useStore } from "zustand";

const homeCanvas = "未命名画布.json";

function locate(editor: CanvasEditor, nodeId: string, expected?: { composed?: boolean; exportJobId?: string }) {
  if (expected?.composed || expected?.exportJobId) {
    const target = editor.store.getState().document.nodes.find(node => node.id === nodeId);
    if (target?.type !== "videoNode" || target.data?.origin !== "composed" || !target.data.exportJobId ||
        (expected.exportJobId && target.data.exportJobId !== expected.exportJobId)) {
      throw new Error("原成片已被移除或替换，请从历史查看");
    }
  }
  editor.locate(nodeId);
}

export default function CanvasWorkspace({ project }: { project: Project }) {
  const user = useUser();
  const navigate = useNavigate();
  const { state } = useLocation();
  const key = "takeOne.canvas." + user.id + "." + project.id;
  const [files] = useState(() => projectFiles(project.id, user.id));
  const [paths, setPaths] = useState<string[]>([]);
  const [editor, setEditor] = useState<CanvasEditor>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(true);
  const [initialLoadFailed, setInitialLoadFailed] = useState(false);
  const [controller] = useState(() => new AbortController());
  const { signal } = controller;
  const scan = useRef<AbortController | null>(null);

  async function load(path: string, expectedId?: string) {
    const snapshot = await readCanvasDocument(files, path, signal);
    if (expectedId && snapshot.fileId !== expectedId) throw new Error("交付画布已被替换，无法按同名内容替代");
    sessionStorage.setItem(key, path);
    const next = createEditor(files, path, snapshot);
    setEditor(next);
    return next;
  }

  useEffect(() => {
    async function start() {
      const paths = await firstCanvas(files, signal, state?.creation ? homeCanvas : undefined);
      setPaths(paths);
      const previous = sessionStorage.getItem(key);
      const requestedPath = typeof state?.path === "string" && paths.includes(state.path) ? state.path : undefined;
      const targetPath = requestedPath ?? (previous && paths.includes(previous) ? previous : paths[0]);
      const expectedFileId = requestedPath && typeof state?.canvasFileId === "string" ? state.canvasFileId : undefined;
      const current = await load(targetPath, expectedFileId);
      if (typeof state?.placement === "string") {
        const queryKey = ["placement", user.id, project.id, state.placement];
        const receipt = queryClient.getQueryData<PlacementResult>(queryKey);
        queryClient.removeQueries({queryKey, exact:true});
        navigate(workspacePath(project.id), {replace:true, state:null});
        if (receipt?.path === current.path && receipt.revision === current.revision()) {
          current.receivePlacement(receipt.nodeIds);
        }
      }
      if (state?.locateNodeId && state.path === current.path) {
        navigate(workspacePath(project.id), { replace: true, state: null });
        locate(current, state.locateNodeId, state);
      }
    }
    void start().catch(reason => {
      if (signal.aborted) return;
      setInitialLoadFailed(true);
      setError(errorText(reason));
    }).finally(() => setBusy(false));
    return () => {
      scan.current?.abort();
      controller.abort();
    };
  }, [files]);

  useEffect(() => {
    if (!editor) return;
    const { store } = editor;
    const flush = () => {
      if (store.getState().status === "pending") void editor.flush();
    };
    function beforeUnload(event: BeforeUnloadEvent) {
      if (store.getState().status !== "saved") {
        flush();
        event.preventDefault();
        event.returnValue = true;
      }
    }
    window.addEventListener("beforeunload", beforeUnload);
    document.addEventListener("visibilitychange", flush);
    return () => {
      window.removeEventListener("beforeunload", beforeUnload);
      document.removeEventListener("visibilitychange", flush);
      flush();
    };
  }, [editor]);

  function refresh() {
    scan.current?.abort();
    const request = new AbortController();
    scan.current = request;
    void listCanvases(files, request.signal).then(setPaths, reason => {
      if (!request.signal.aborted) setError(errorText(reason));
    });
  }

  async function transition(action: () => unknown, discard = false) {
    if (busy) return false;
    setBusy(true);
    setError("");
    scan.current?.abort();
    try {
      if (!discard && editor && !await editor.flush()) return false;
      signal.throwIfAborted();
      await action();
      return true;
    } catch (reason) {
      if (!signal.aborted) setError(errorText(reason));
      return false;
    } finally {
      setBusy(false);
    }
  }

  function open(path: string, create = false) {
    return transition(async () => {
      if (create) {
        await createCanvas(files, path);
        setPaths(current => [...current, path]);
      }
      await load(path);
    });
  }

  function duplicateCurrentCanvas() {
    if (!editor) return;
    void transition(async () => {
      const latestPaths = await listCanvases(files, signal);
      const target = nextCanvasCopyPath(latestPaths, editor.path);
      const duplicated = await duplicateCanvas(editor.identity(), target, signal);
      setPaths(Array.from(new Set([...latestPaths, duplicated.path])).sort((a, b) => a.localeCompare(b, "zh", { numeric: true })));
      await load(duplicated.path, duplicated.fileId);
    });
  }

  async function arrangeCurrentCanvas() {
    if (!editor) return;
    setError("");
    try {
      const view = editor.store.getState().view;
      if (!view) throw new Error("画布尚未就绪");
      await view.arrange();
    } catch {
      setError("无法自动整理画布，请检查编组和连线后重试");
    }
  }

  return (
    <EditorContext value={editor ?? null}>
      {editor && <LeaveGuard editor={editor} />}
      <ProjectOpener
        files={files}
        busy={busy}
        navigate={(path, nodeId, script, expected) => transition(async () => {
          const current = editor?.path === path ? editor : await load(path, expected?.canvasFileId);
          if (expected?.canvasFileId && current.fileId !== expected.canvasFileId) throw new Error("交付画布已被替换，无法按同名内容替代");
          if (expected && current === editor) await current.refreshIfSaved();
          const mode = script === true || script === "script" ? "script" : "locate";
          if (nodeId) {
            if (mode === "script") current.openScript(nodeId, expected?.fileId);
            else locate(current, nodeId, expected);
          }
        })}>
        <AssistantDock manager={editor && <ManagerPanel />} projectId={project.id} canSendCreation={!initialLoadFailed && editor?.path === homeCanvas}>
          {editor && <ScriptDialog key={editor.key} />}
          {editor && (
            <div className="size-full" inert={busy}>
              <ReactFlowProvider key={editor.key}>
                <CanvasStage projectId={project.id} />
              </ReactFlowProvider>
            </div>
          )}
          <div className="ws-tr">
            {editor && <SaveStatus busy={busy} reload={() => void transition(() => load(editor.path), true)} />}
            {editor && <QuickSearch busy={busy} />}
            <ThemeButton compact canvas />
            <SettingsButton compact />
            {editor && (
              <WorkspaceMoreMenu
                editor={editor}
                busy={busy}
                onDuplicate={duplicateCurrentCanvas}
                onArrange={() => void arrangeCurrentCanvas()}
              />
            )}
            <AccountMenu projectId={project.id} onLeaveHome={() => void transition(() => navigate("/home"))} />
          </div>
          <CanvasNavigation
            project={project}
            paths={paths}
            active={editor?.path}
            open={open}
            refresh={refresh}
            leave={url => void transition(() => navigate(url))}
            busy={busy}
            error={error}
          />
          {error && (
            <div className="canvasIsland top-20 left-4 text-sm" role="alert">
              {error}
              <Button variant="ghost" onPress={() => setError("")}>关闭</Button>
            </div>
          )}
          {busy && <p className="canvasIsland top-20 left-4 text-sm" role="status">正在切换…</p>}
        </AssistantDock>
      </ProjectOpener>
    </EditorContext>
  );
}

function WorkspaceMoreMenu({
  editor,
  busy,
  onDuplicate,
  onArrange,
}: {
  editor: CanvasEditor;
  busy: boolean;
  onDuplicate: () => void;
  onArrange: () => void;
}) {
  const canArrange = useStore(editor.store, state => state.document.nodes.length > 0);
  return <CanvasMoreMenu busy={busy} canArrange={canArrange} onDuplicate={onDuplicate} onArrange={onArrange} />;
}
