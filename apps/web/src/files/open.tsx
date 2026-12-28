import { Modal } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useState, type ReactNode } from "react";
import type { ProjectFiles } from "../canvas/files";
import { MediaPlayer } from "../media/player";
import { errorText, request } from "../session";
import { Context, type Expected, type FileTarget, type Navigate } from "./context";
export { useProjectOpener } from "./context";

type FileStat = {
  type: "file" | "directory";
  id: string;
  revision: string;
  name: string;
  path: string;
  kind: "document" | "canvas" | "image" | "video" | "audio" | "binary";
};

type Props = { files: ProjectFiles; children: ReactNode; busy: boolean; navigate: Navigate };

// 通用项目文件管理、快速打开与独立文档编辑已按 #112 下线；
// 仅保留画布节点定位/打开正文（openNode）及交付媒体预览（openFile）。
export function ProjectOpener({ files, children, busy, navigate }: Props) {
  const [target, setTarget] = useState<FileTarget>();
  function openFile(path: string, expected?: Expected) {
    setTarget(current => current ?? { ...expected, path });
  }
  return (
    <Context value={{ openFile, openNode: navigate, busy }}>
      {children}
      {target && <MediaDeliveryPreview key={target.path} files={files} target={target} close={() => setTarget(undefined)} />}
    </Context>
  );
}

function MediaDeliveryPreview({ files, target, close }: { files: ProjectFiles; target: FileTarget; close: () => void }) {
  const { path, id, revision } = target;
  const [broken, setBroken] = useState(false);
  const result = useQuery({
    queryKey: ["projectMediaDelivery", files.projectId, path, id, revision],
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: async ({ signal }) => {
      const entry = await request<FileStat>({
        url: "/api/workspaces/files/stat",
        params: { projectId: files.projectId, path },
        signal,
      });
      if (
        entry.type !== "file" ||
        entry.path !== path ||
        (id !== undefined && id !== entry.id) ||
        (revision !== undefined && revision !== entry.revision)
      ) {
        throw new Error("交付媒体版本冲突或已移除，请重新核对");
      }
      return entry;
    },
  });
  const file = result.data;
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
    <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => { if (!open) close(); }}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="预览交付媒体" className="flex h-[82vh] w-[min(1100px,90vw)] max-w-none flex-col gap-3">
          <Modal.CloseTrigger aria-label="关闭预览" />
          <header className="flex items-center gap-3 pr-10">
            <Modal.Heading className="mr-auto truncate">{file?.name ?? path}</Modal.Heading>
            {file && url && (
              <a className="shrink-0 rounded-lg bg-default px-4 py-2 text-sm" download={file.name} href={url}>
                下载
              </a>
            )}
          </header>
          {result.error && <p role="alert" className="text-danger">{errorText(result.error)}</p>}
          {result.isPending && <p role="status">正在读取媒体…</p>}
          {file && !["image", "audio", "video"].includes(file.kind) && <p>无法预览此格式，可下载查看。</p>}
          {broken && <p role="alert" className="text-danger">图片加载失败，请检查文件版本与项目权限。</p>}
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
