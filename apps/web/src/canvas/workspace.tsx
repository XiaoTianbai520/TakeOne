import { ProjectOpener, QuickButton } from "../files/open";
import { ScriptDialog } from "./script";
import { VideoEditorModal } from "./videoEditorModal";
import { VideoEditorPicker } from "./videoEditorPicker";
import { AssistantDock } from "../assistant/dock";
import { Button } from "@heroui/react";
import { ReactFlowProvider } from "@xyflow/react";
import { useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { workspacePath, type Project } from "../projects";
import { errorText, useUser } from "../session";
import { SettingsButton } from "../settings/dialog";
import { CanvasStage } from "./stage";
import { createEditor, EditorContext, type CanvasEditor } from "./editor";
import { createCanvas, firstCanvas, listCanvases, projectFiles, readCanvasDocument } from "./files";
import { CanvasNavigation } from "./navigation";
import { SaveStatus } from "./saveStatus";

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
  const [controller] = useState(() => new AbortController());
  const { signal } = controller;
  const scan = useRef<AbortController | null>(null);

  async function load(path: string, expectedId?: string) {
    const snapshot = await readCanvasDocument(files, path, signal);
    if (expectedId && snapshot.fileId !== expectedId) throw new Error("交付画布已被替换");
    sessionStorage.setItem(key, path);
    const next = createEditor(files, path, snapshot);
    setEditor(next);
    return next;
  }

  useEffect(() => {
    async function start() {
      const paths = await firstCanvas(files, signal);
      setPaths(paths);
      const previous = sessionStorage.getItem(key);
      const current = await load(previous && paths.includes(previous) ? previous : paths[0]);
      if (state?.draftId && state.path === current.path) {
        navigate(workspacePath(project.id), { replace: true, state: null });
        current.locate(state.draftId);
      }
    }
    void start().catch(reason => { if (!signal.aborted) setError(errorText(reason)); }).finally(() => setBusy(false));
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

  return <EditorContext value={editor ?? null}>
    {editor && <ScriptDialog key={editor.key} />}
    {editor && <VideoEditorModal key={editor.key + ":videoEditor"} onReloadConflict={() => void transition(() => load(editor.path), true)} />}
    {editor && <VideoEditorPicker key={editor.key + ":videoEditorPicker"} />}
    <ProjectOpener files={files} busy={busy} refresh={refresh}
      navigate={(path, nodeId, script, expected) => transition(async () => {
        const current = editor?.path === path ? editor : await load(path, expected?.canvasFileId);
        if (expected && current.fileId !== expected.canvasFileId) throw new Error("交付画布已被替换");
        if (expected && current === editor) await current.refreshIfSaved();
        if (nodeId) {
          if (script) current.openScript(nodeId, expected?.fileId);
          else current.locate(nodeId);
        }
      })}>
      <AssistantDock projectId={project.id}>
        {editor && <div className="size-full" inert={busy}>
          <ReactFlowProvider key={editor.key}><CanvasStage projectId={project.id} /></ReactFlowProvider>
        </div>}
        <div className="canvasIsland right-4 top-4">
          {editor && <SaveStatus busy={busy} reload={() => void transition(() => load(editor.path), true)} />}
          <QuickButton />
          <SettingsButton compact />
          <span title={user.nickname || user.username} className="mr-1 grid size-8 place-items-center rounded-full bg-default text-sm">
            {Array.from(user.nickname || user.username)[0]}
          </span>
        </div>
        <CanvasNavigation project={project} paths={paths} active={editor?.path} open={open} refresh={refresh}
          leave={url => void transition(() => navigate(url))} busy={busy} error={error} />
        {error && <div className="canvasIsland top-20 left-4 text-sm" role="alert">
          {error}<Button variant="ghost" onPress={() => setError("")}>关闭</Button>
        </div>}
        {busy && <p className="canvasIsland top-20 left-4 text-sm" role="status">正在切换…</p>}
      </AssistantDock>
    </ProjectOpener>
  </EditorContext>;
}
