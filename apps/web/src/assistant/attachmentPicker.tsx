import { Button } from "@heroui/react";
import { FileText, Lock, Paperclip, Share2, X } from "lucide-react";
import { useEffect, useRef, useState, type ClipboardEvent, type DragEvent } from "react";
import { uploadPrivateMarkdown, validateMarkdownFile, type PrivateMarkdownRef } from "@/lib/canvasText";
import { TextTransferDialog } from "../markdown/transferDialog";
import { errorText } from "../session";
import { localFile, type Enclosure } from "./attachments";

const CHAT_ATTACHMENT_ACCEPT = "image/*,video/*,audio/*,.md,.markdown";

export function useAttachments(
  projectId: number | undefined,
  items: Enclosure[],
  update: (next: Enclosure[]) => void,
  disabled = false,
  scopeKey?: string,
) {
  const [error, report] = useState("");
  const [sharing, setSharing] = useState<{
    source: PrivateMarkdownRef;
    text: string;
    name: string;
  }>();
  const [uploadingShareKey, setUploadingShareKey] = useState<string>();
  const input = useRef<HTMLInputElement>(null);

  const itemsRef = useRef(items);
  itemsRef.current = items;
  const updateRef = useRef(update);
  updateRef.current = update;
  const scope = `${projectId ?? ""}:${scopeKey ?? ""}`;
  const scopeRef = useRef(scope);
  scopeRef.current = scope;
  const mountedRef = useRef(true);
  const shareAbortRef = useRef<AbortController | null>(null);

  useEffect(() => {
    mountedRef.current = true;
    return () => {
      mountedRef.current = false;
      shareAbortRef.current?.abort();
      shareAbortRef.current = null;
    };
  }, []);

  useEffect(() => {
    shareAbortRef.current?.abort();
    shareAbortRef.current = null;
    setUploadingShareKey(undefined);
    setSharing(undefined);
    report("");
  }, [scope]);

  function append(next: Enclosure[]) {
    const unique = Array.from(new Map([...itemsRef.current, ...next].map(item => [item.key, item])).values());
    if (unique.length > 20) return report("每条消息最多 20 个附件");
    report("");
    updateRef.current(unique);
  }

  function attach(files: FileList) {
    if (disabled || !files.length) return;
    try {
      append(Array.from(files, localFile));
    } catch (reason) {
      report(errorText(reason));
    }
  }

  async function openPrivateShare(item: Extract<Enclosure, { kind: "privateMarkdownFile" }>) {
    if (!projectId || uploadingShareKey) return;
    shareAbortRef.current?.abort();
    const controller = new AbortController();
    shareAbortRef.current = controller;
    const activeScope = scopeRef.current;
    setUploadingShareKey(item.key);
    report("");
    try {
      const parsed = await validateMarkdownFile(item.file);
      if (controller.signal.aborted || !mountedRef.current || scopeRef.current !== activeScope) return;
      const uploaded =
        item.uploaded ??
        (await uploadPrivateMarkdown(
          {
            projectId,
            fileName: parsed.fileName,
            mimeType: parsed.mimeType,
            base64: parsed.base64,
          },
          controller.signal,
        ));
      if (controller.signal.aborted || !mountedRef.current || scopeRef.current !== activeScope) return;
      const latest = itemsRef.current;
      if (!latest.some(entry => entry.key === item.key)) return;
      if (!item.uploaded) {
        updateRef.current(latest.map(entry => (entry.key === item.key ? { ...entry, uploaded, text: parsed.text } : entry)));
      }
      setSharing({
        source: uploaded,
        text: item.text ?? parsed.text,
        name: parsed.fileName.replace(/\.(?:md|markdown)$/i, ""),
      });
    } catch (reason) {
      if (controller.signal.aborted || !mountedRef.current || scopeRef.current !== activeScope) return;
      report(errorText(reason));
    } finally {
      if (shareAbortRef.current === controller) {
        shareAbortRef.current = null;
        if (mountedRef.current) setUploadingShareKey(undefined);
      }
    }
  }

  return {
    blocked: false,
    handlers: {
      onDragOver(event: DragEvent) {
        if (event.dataTransfer.types.includes("Files")) event.preventDefault();
      },
      onDrop(event: DragEvent) {
        if (!event.dataTransfer.files.length) return;
        event.preventDefault();
        attach(event.dataTransfer.files);
      },
      onPasteCapture(event: ClipboardEvent) {
        if (!event.clipboardData.files.length) return;
        event.preventDefault();
        event.stopPropagation();
        attach(event.clipboardData.files);
      },
    },
    buttons: (
      <>
        <input hidden ref={input} type="file" multiple accept={CHAT_ATTACHMENT_ACCEPT} onChange={event => {
          if (event.target.files) attach(event.target.files);
          event.target.value = "";
        }} />
        <span title="添加媒体或私人 Markdown 文档">
          <Button
            isIconOnly
            size="sm"
            variant="ghost"
            className="attachment-trigger"
            aria-label="添加附件"
            isDisabled={disabled}
            onPress={() => input.current?.click()}>
            <Paperclip size={16} />
          </Button>
        </span>
      </>
    ),
    chips: (
      <>
        {error && <p role="alert" className="mb-1 text-xs text-danger">{error}</p>}
        {!!items.length && (
          <div className="mb-2 flex max-h-32 flex-wrap gap-1.5 overflow-y-auto text-xs">
            {items.map(item => (
              <div
                key={item.key}
                className="attachment-chip flex max-w-full items-center gap-1.5 rounded-xl border border-border bg-default px-2 py-1">
                {item.kind === "media" && <Paperclip size={12} className="attachment-media-icon hidden shrink-0" />}
                {item.kind === "privateMarkdownFile" && <Lock size={12} className="shrink-0 text-muted" />}
                {item.kind === "canvasText" && <FileText size={12} className="shrink-0 text-muted" />}
                <span className="truncate" title={item.name}>{item.name}</span>
                {item.kind === "privateMarkdownFile" && (
                  <>
                    <span className="shrink-0 rounded-md bg-surface px-1.5 py-0.5 text-[11px] text-muted">
                      仅本人与助手可读
                    </span>
                    {projectId && (
                      <Button
                        size="sm"
                        variant="ghost"
                        className="h-6 px-1.5 text-xs"
                        aria-label={"分享 " + item.name + " 到画布"}
                        isDisabled={disabled || uploadingShareKey === item.key}
                        onPress={() => void openPrivateShare(item)}>
                        <Share2 size={12} />分享到画布
                      </Button>
                    )}
                  </>
                )}
                {item.kind === "canvasText" && item.scopeLabel && (
                  <span className="shrink-0 rounded-md bg-surface px-1.5 py-0.5 text-[11px] text-muted">
                    {item.scopeLabel}
                  </span>
                )}
                <Button
                  size="sm"
                  variant="ghost"
                  isIconOnly
                  isDisabled={disabled}
                  className="attachment-remove"
                  aria-label={"移除附件 " + item.name}
                  onPress={() => updateRef.current(itemsRef.current.filter(entry => entry.key !== item.key))}>
                  <X size={13} />
                </Button>
              </div>
            ))}
          </div>
        )}
        {sharing && projectId && (
          <TextTransferDialog
            mode="sharePrivate"
            source={sharing.source}
            fullText={sharing.text}
            defaultLabel={sharing.name}
            currentProjectId={projectId}
            onClose={() => setSharing(undefined)}
          />
        )}
      </>
    ),
  };
}
