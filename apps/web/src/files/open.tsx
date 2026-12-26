import { Button, Modal } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { Search } from "lucide-react";
import { lazy, Suspense, useEffect, useState, type ReactNode } from "react";
import type { ProjectFiles } from "../canvas/files";
import { MediaPlayer } from "../media/player";
import { errorText, request } from "../session";
import type { Entry } from "./entries";
import { SearchPanel } from "./searchPanel";
import { Context, type Expected, type FileTarget, type Navigate, useProjectOpener } from "./context";
export { useProjectOpener } from "./context";
import { Manager } from "./manager";
import { Quick } from "./quick";

const MarkdownDialog = lazy(() => import("../markdown/dialog").then((module) => ({ default: module.MarkdownDialog })));
export function QuickButton() {
  const { quick, busy } = useProjectOpener();
  return (
    <Button variant="ghost" isIconOnly aria-label="快速打开" aria-keyshortcuts="Control+P Meta+P" isDisabled={busy} onPress={quick}>
      <Search size={17} />
    </Button>
  );
}

type Props = { files: ProjectFiles; children: ReactNode; busy: boolean; refresh: () => void; navigate: Navigate };
export function ProjectOpener({ files, children, busy, navigate, refresh }: Props) {
  const panels = ["快速打开", "全文搜索", "文件管理"] as const;
  const [panel, setPanel] = useState<(typeof panels)[number]>();
  const [locked, lock] = useState(false);
  const [target, setTarget] = useState<FileTarget>();
  const close = () => setPanel(undefined);
  function openFile(path: string, expected?: Expected) {
    close();
    setTarget((current) => current ?? { ...expected, path });
  }
  const openNode: Navigate = (...args) => {
    close();
    return navigate(...args);
  };
  useEffect(() => {
    function shortcut(event: KeyboardEvent) {
      if (busy || event.defaultPrevented || event.altKey || !(event.ctrlKey || event.metaKey) || document.querySelector('[role="dialog"]')) return;
      const search = event.shiftKey && event.key.toLowerCase() === "f";
      if (!search && event.key.toLowerCase() !== "p") return;
      event.preventDefault();
      setPanel(search ? "全文搜索" : "快速打开");
    }
    window.addEventListener("keydown", shortcut);
    return () => window.removeEventListener("keydown", shortcut);
  }, [busy]);
  return (
    <Context value={{ openFile, openNode, quick: () => setPanel("快速打开"), busy }}>
      {children}
      {panel && (
        <Modal.Backdrop
          isOpen
          variant="opaque"
          onOpenChange={(open) => {
            if (!open && !locked) close();
          }}>
          <Modal.Container placement="center">
            <Modal.Dialog aria-label="项目文件" className="flex h-[min(630px,82vh)] w-[min(800px,90vw)] max-w-none flex-col gap-4">
              {!locked && <Modal.CloseTrigger aria-label="关闭项目文件" />}
              <nav aria-label="文件操作" className="flex gap-1">
                {panels.map((item) => (
                  <Button
                    key={item}
                    variant={panel === item ? "secondary" : "ghost"}
                    aria-pressed={panel === item}
                    isDisabled={locked}
                    onPress={() => setPanel(item)}>
                    {item}
                  </Button>
                ))}
              </nav>
              {panel === "快速打开" && <Quick files={files} />}
              {panel === "全文搜索" && <SearchPanel files={files} lock={lock} />}
              {panel === "文件管理" && <Manager files={files} lock={lock} refresh={refresh} />}
            </Modal.Dialog>
          </Modal.Container>
        </Modal.Backdrop>
      )}
      {target && <OpenFile key={target.path} files={files} target={target} close={() => setTarget(undefined)} />}
    </Context>
  );
}

function OpenFile({ files, target, close }: { files: ProjectFiles; target: FileTarget; close: () => void }) {
  const { path, id, revision } = target;
  const [broken, setBroken] = useState(false);
  const { openNode } = useProjectOpener();
  const result = useQuery({
    queryKey: ["projectFile", files.projectId, path, id, revision],
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: async ({ signal }) => {
      const entry = await request<Entry>({ url: "/api/workspaces/files/stat", params: { projectId: files.projectId, path }, signal });
      if (
        entry.type !== "file" ||
        entry.path !== path ||
        (id !== undefined && id !== entry.id) ||
        (revision !== undefined && revision !== entry.revision)
      )
        throw new Error("文件版本冲突，请重新查找文件");
      return entry;
    },
  });
  const file = result.data;
  useEffect(() => {
    if (file?.kind === "canvas") {
      close();
      void openNode(path);
    }
  }, [file]);
  if (file?.kind === "document" || (file?.kind === "binary" && target.match))
    return (
      <Suspense fallback={<p role="status">正在打开正文…</p>}>
        <MarkdownDialog
          files={files}
          path={path}
          title={path}
          onClose={close}
          match={target.match}
          load={(signal) => files.readTextSnapshot(path, { signal, expectedFileId: file.id, expectedRevision: file.revision })}
        />
      </Suspense>
    );
  const url =
    file &&
    "/api/workspaces/files/read?" +
      new URLSearchParams({
        projectId: String(files.projectId),
        path,
        expectedFileId: file.id,
        expectedRevision: file.revision,
      });
  return (
    <Modal.Backdrop
      isOpen
      variant="opaque"
      onOpenChange={(open) => {
        if (!open) close();
      }}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="预览项目文件" className="flex h-[82vh] w-[min(1100px,90vw)] max-w-none flex-col gap-3">
          <Modal.CloseTrigger aria-label="关闭预览" />
          <header className="flex items-center gap-3 pr-10">
            <Modal.Heading className="mr-auto truncate">{path}</Modal.Heading>
            {file && url && (
              <a className="shrink-0 rounded-lg bg-default px-4 py-2 text-sm" download={file.name} href={url}>
                下载
              </a>
            )}
          </header>
          {result.error && <p role="alert">{errorText(result.error)}</p>}
          {result.isPending && <p role="status">正在读取文件…</p>}
          {file?.kind === "binary" && <p>无法预览此格式，可下载查看。</p>}
          {broken && <p role="alert">图片加载失败，请检查文件版本与项目权限。</p>}
          {file && url && !broken && ["image", "audio", "video"].includes(file.kind) && (
            <div
              className="flex min-h-0 flex-1 items-center justify-center"
              onErrorCapture={() => {
                if (file.kind === "image") setBroken(true);
              }}>
              <MediaPlayer src={url} name={file.name} output={file.kind} expanded />
            </div>
          )}
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  );
}
