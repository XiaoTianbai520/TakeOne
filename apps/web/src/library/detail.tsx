import { Button, Modal } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { Download, Film, LocateFixed } from "lucide-react";
import { useContext, useState } from "react";
import { useNavigate } from "react-router-dom";
import { createStore, useStore } from "zustand";
import { EditorContext, type CanvasEditor } from "../canvas/editor";
import { Context as ProjectOpenerContext } from "../files/context";
import { MediaPlayer } from "../media/player";
import { workspacePath } from "../projects";
import { errorText, queryClient, request, useUser } from "../session";
import { DeleteButton } from "./deleteButton";
import {
  composedFields,
  generationFields,
  generationUrl,
  isComposedHistoryItem,
  itemName,
  OriginalPrompt,
  permissionErrorText,
  resolveComposedJumpTargets,
  type GenerationDetail,
} from "./history";
import { PersonalButton, savedUrl, type Saved } from "./personal";
import { CloseLibrary, PlacementButton } from "./placement";
import { References } from "./references";
import { assetUrl, mediaNames, uploadsKey, uploadsUrl, type Upload } from "./upload";

const EMPTY_NODES: Array<{ id: string; type?: string }> = [];

function useLiveCanvasNodes(editor: CanvasEditor | null) {
  return useStore(
    editor?.store ?? fallbackStore,
    state => state.document.nodes,
  );
}

// 轻量只读兜底 store，供未进入画布页面（如首页打开素材库）时稳定调用 useStore
const fallbackStore = createStore(() => ({ document: { nodes: EMPTY_NODES } }));

export function MediaDetail({ id, generated, saved, close, onEdited, canvas }: {
  canvas?: boolean;
  id: string; generated: boolean; saved?: boolean; close: () => void; onEdited: () => void;
}) {
  const title = saved ? "个人素材详情" : generated ? "生成详情" : "上传详情";
  const url = saved ? savedUrl : generated ? generationUrl : uploadsUrl;
  const detail = useQuery({
    queryKey: [url, id], gcTime: 0,
    queryFn: ({ signal }) => request<Upload | GenerationDetail | Saved>({ url: url + "/" + id, signal }),
  });
  return <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
    <Modal.Container className={canvas ? "ws-container" : undefined} placement="center">
      <Modal.Dialog className={canvas ? "libraryDialog libraryDetail ws-detail" : "libraryDialog libraryDetail"} aria-label={title}>
        <Modal.CloseTrigger aria-label="关闭详情" />
        {detail.isError ? <p role="alert" className="m-auto max-w-md px-6 text-center text-sm">
          {generated ? permissionErrorText(detail.error, "detail") : errorText(detail.error)}
        </p>
          : detail.data ? <MediaInfo item={detail.data} closeDetail={close} onEdited={onEdited} onDeleted={() => {
            onEdited();
            close();
            void queryClient.invalidateQueries({
              queryKey: saved ? [savedUrl] : generated ? ["generationHistory"] : uploadsKey,
            });
          }} /> : <p role="status" className="m-auto">正在读取{title}…</p>}
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}

function MediaInfo({ item, closeDetail, onEdited, onDeleted }: {
  item: Upload | GenerationDetail | Saved; closeDetail: () => void; onEdited: () => void; onDeleted: () => void;
}) {
  const editor = useContext(EditorContext);
  const opener = useContext(ProjectOpenerContext);
  const closeLibrary = useContext(CloseLibrary);
  const navigate = useNavigate();
  const user = useUser();
  const liveNodes = useLiveCanvasNodes(editor);
  const [jumpError, setJumpError] = useState("");

  const name = itemName(item);
  const raw = assetUrl(item.id) + "/raw";
  const isComposed = "origin" in item && isComposedHistoryItem(item);
  const isGeneratedSnapshot = !isComposed && "parameters" in item;

  const jumpTargets = isComposed
    ? resolveComposedJumpTargets(
      item as GenerationDetail,
      editor
        ? {
          projectId: editor.files.projectId,
          canvasPath: editor.path,
          canvasFileId: editor.fileId,
          nodes: liveNodes,
        }
        : null,
    )
    : { canLocate: false, canOpenEditor: false, exportedNodeMissing: false, sourceEditorMissing: false };

  async function jumpToCanvas(mode: "locate" | "videoEditor") {
    if (!isComposed || "savedAt" in item) return;
    const detailItem = item as GenerationDetail & { projectId: number };
    const targetPath = detailItem.canvasPath;
    const targetNodeId = mode === "locate" ? detailItem.exportedNodeId : detailItem.sourceEditorNodeId;
    if (!targetPath || !targetNodeId) return;
    setJumpError("");

    const expected = detailItem.canvasFileId ? { canvasFileId: detailItem.canvasFileId } : undefined;
    if (opener && editor && detailItem.projectId === editor.files.projectId) {
      try {
        const opened = await opener.openNode(targetPath, targetNodeId, mode, expected);
        if (opened) {
          closeDetail();
          closeLibrary?.();
        } else {
          setJumpError("无法定位目标画布或节点，请刷新画布后重试");
        }
      } catch (err) {
        setJumpError(errorText(err));
      }
      return;
    }

    sessionStorage.setItem("takeOne.canvas." + user.id + "." + detailItem.projectId, targetPath);
    closeDetail();
    closeLibrary?.();
    navigate(workspacePath(detailItem.projectId), {
      state: {
        path: targetPath,
        ...(detailItem.canvasFileId ? { canvasFileId: detailItem.canvasFileId } : {}),
        ...(mode === "locate" ? { locateNodeId: targetNodeId } : { openVideoEditorId: targetNodeId }),
      },
    });
  }

  const fields = isComposed
    ? composedFields(item as GenerationDetail)
    : isGeneratedSnapshot
      ? generationFields(item as GenerationDetail)
      : [
        ["原文件名", ("fileName" in item ? item.fileName : null) ?? "未记录"],
        ...("savedAt" in item ? [
          ["保存时间", new Date(item.savedAt).toLocaleString("zh-CN", { hour12: false })],
          ["个人文件夹", item.folderName ?? "根目录"],
        ] : [
          ["上传人", (item as Upload).uploader], ["来源项目", (item as Upload).projectName],
          ["上传时间", new Date((item as Upload).uploadedAt).toLocaleString("zh-CN", { hour12: false })],
        ]),
        ["文件类型", mediaNames[item.mediaType]], ["格式", item.mimeType],
        ["文件大小", typeof item.sizeBytes === "number" ? item.sizeBytes.toLocaleString("zh-CN") + " 字节" : null],
        ["尺寸", item.width && item.height ? item.width + " × " + item.height : null],
        ["时长", item.durationMs == null ? null : item.durationMs / 1000 + " 秒"],
        ["采样率", "sampleRateHz" in item && item.sampleRateHz ? item.sampleRateHz + " Hz" : null],
      ];

  const compactGrid = isComposed || isGeneratedSnapshot;

  return <>
    <section aria-label="完整媒体" className="grid min-h-0 min-w-0 place-items-center bg-background p-5">
      <MediaPlayer src={raw} name={name} output={item.mediaType} expanded />
    </section>
    <aside className="flex min-h-0 min-w-0 flex-col border-l border-border">
      <Modal.Heading className="flex shrink-0 items-center gap-2 p-5 pr-14 text-base font-semibold" title={name}>
        <span className="truncate">{name}</span>
        {isComposed && (
          <span className="shrink-0 rounded-md bg-default px-2 py-0.5 text-xs font-semibold text-foreground">
            合成
          </span>
        )}
      </Modal.Heading>
      <dl className={"min-h-0 flex-1 overflow-y-auto px-5 pb-6 text-sm " +
        (compactGrid ? "space-y-2.5" : "space-y-5")}>
        {isGeneratedSnapshot && <OriginalPrompt prompt={(item as GenerationDetail).originalPrompt ?? null} />}
        {isGeneratedSnapshot && "references" in item && item.references && (
          <References item={{ id: item.id, version: item.version, mentions: item.mentions ?? null, references: item.references }} />
        )}
        {fields.map(([label, value], index) => value != null && <div key={label + "-" + index}
          className={compactGrid ? "grid grid-cols-[4.5rem_1fr] items-baseline gap-2" : ""}>
          <dt className="mb-1 text-xs text-muted">{label}</dt>
          <dd className="wrap-anywhere">{value}</dd>
        </div>)}
        {isComposed && (
          <div className="mt-3 space-y-1 rounded-xl border border-border bg-background p-3 text-xs leading-5 text-muted">
            <p>成片独立于剪辑草稿保存；修改草稿、断开上游或删除剪辑器不会改变此版本。</p>
            {jumpTargets.exportedNodeMissing && <p>· 原导出的视频节点已不存在，已隐藏「定位到画布」。</p>}
            {jumpTargets.sourceEditorMissing && <p>· 原剪辑器已不存在，已隐藏「打开剪辑器」；仍可播放、下载或添加到画布。</p>}
          </div>
        )}
        {jumpError && <p role="alert" className="text-xs text-danger">{jumpError}</p>}
      </dl>
      <footer className="grid shrink-0 gap-2 border-t border-border p-5">
        {isComposed && (jumpTargets.canLocate || jumpTargets.canOpenEditor) && (
          <div className={`grid gap-2 ${jumpTargets.canLocate && jumpTargets.canOpenEditor ? "grid-cols-2" : "grid-cols-1"}`}>
            {jumpTargets.canLocate && (
              <Button size="sm" variant="secondary" aria-label="定位到画布" onPress={() => void jumpToCanvas("locate")}>
                <LocateFixed size={14} />定位到画布
              </Button>
            )}
            {jumpTargets.canOpenEditor && (
              <Button size="sm" variant="primary" aria-label="打开剪辑器" onPress={() => void jumpToCanvas("videoEditor")}>
                <Film size={14} />打开剪辑器
              </Button>
            )}
          </div>
        )}
        {"savedAt" in item && <PersonalButton item={item} onDone={onEdited} />}
        {!("savedAt" in item) && <PersonalButton sources={[item]} />}
        {isGeneratedSnapshot && (item as GenerationDetail).canRestore ? <div className="grid grid-cols-2 gap-2">
          <PlacementButton sources={[item]} />
          <PlacementButton draft={item} />
        </div> : <PlacementButton sources={[item]} />}
        <a className="flex items-center justify-center gap-2 rounded-full bg-accent p-2 text-sm text-accent-foreground"
          href={raw} download={name}><Download size={16} />下载</a>
        {(!("generatedAt" in item) || ("canDelete" in item && item.canDelete)) && <DeleteButton
          label={"savedAt" in item ? "删除个人副本" : "generatedAt" in item ? "删除生成历史" : "删除上传记录"}
          name={"savedAt" in item ? name : (item as Upload | GenerationDetail & { projectName: string }).projectName + " / " + name}
          url={assetUrl(item.id)} version={item.version} onDeleted={onDeleted} />}
      </footer>
    </aside>
  </>;
}
