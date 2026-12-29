import { Button, Checkbox, Modal } from "@heroui/react";
import { AudioLines, Image, UserRound, Video, X } from "lucide-react";
import { useState } from "react";
import { errorText, queryClient, request } from "../session";
import { formatDurationClock, isComposedHistoryItem, itemName, type MediaItem } from "./history";
import { FolderPicker, PersonalButton, savedUrl } from "./personal";
import { PlacementButton } from "./placement";
import { subjectPreview, type PersonalSubject } from "./subjects";
import { mediaCoverUrl, mediaNames } from "./upload";

export type LibraryItem = MediaItem | PersonalSubject;
const icons = { image: Image, audio: AudioLines, video: Video, subject: UserRound };
const clock = new Intl.DateTimeFormat("zh-CN", { hour: "2-digit", minute: "2-digit", hourCycle: "h23" });
const calendar = new Intl.DateTimeFormat("sv-SE", { year: "numeric", month: "2-digit", day: "2-digit" });

export function itemDate(item: LibraryItem) {
  return new Date("savedAt" in item ? item.savedAt : "generatedAt" in item ? item.generatedAt : item.uploadedAt);
}

export function itemDay(item: LibraryItem) {
  return calendar.format(itemDate(item));
}

export function itemKey(item: LibraryItem) {
  return ("parts" in item ? "subject:" : "media:") + item.id;
}

function caption(item: LibraryItem, showProject: boolean) {
  if ("savedAt" in item) {
    const kind = "parts" in item ? item.category : mediaNames[item.mediaType];
    return kind + " · " + (item.folderName ?? "根目录");
  }
  return [
    "generatedAt" in item ? item.creator ?? "已注销用户" : mediaNames[item.mediaType],
    showProject ? item.projectName : "",
    clock.format(itemDate(item)),
  ].filter(Boolean).join(" · ");
}

function Cover({ item }: { item: LibraryItem }) {
  const subject = "parts" in item;
  const kind = subject ? item.parts[0] : item.mediaType;
  const Icon = icons[subject ? "subject" : item.mediaType];
  const composed = "origin" in item && isComposedHistoryItem(item);
  const duration = subject || kind === "image" ? "" : formatDurationClock(item.durationMs);
  const src = subject ? subjectPreview(item, 0) : mediaCoverUrl(item);
  return <span className="lib-cover">
    {kind === "audio" ? <span className="lib-cover-audio"><AudioLines size={24} /></span>
      : kind === "video" && (subject || !item.hasThumbnail)
        ? <video src={src} preload="metadata" muted />
        : <img loading="lazy" alt="" src={src} />}
    <span className="lib-type-badge"><Icon size={13} /></span>
    {composed && <span className="lib-composed-badge" aria-label="来源：合成">合成</span>}
    {duration && <span className="lib-dur-badge">{duration}</span>}
  </span>;
}

export function LibraryTile({ item, checked, toggle, inspect, showProject }: {
  item: LibraryItem; checked: boolean; toggle: () => void; inspect: () => void; showProject: boolean;
}) {
  const subject = "parts" in item;
  const name = subject ? item.name : itemName(item);
  const sub = caption(item, showProject);
  return <article className={"lib-tile" + (checked ? " picked" : "")}>
    <Button className="lib-tile-btn" variant="ghost" aria-label={(subject ? "查看主体 " : "查看 ") + name} onPress={inspect}>
      <Cover item={item} />
      <span className="lib-tile-meta">
        <span className="lib-tile-title" title={name}>{name}</span>
        <span className="lib-tile-sub" title={sub}>{sub}</span>
      </span>
    </Button>
    <Checkbox className="lib-check" aria-label={"选择 " + name} isSelected={checked} onChange={toggle}>
      <Checkbox.Content><Checkbox.Control className="lib-check-control"><Checkbox.Indicator /></Checkbox.Control></Checkbox.Content>
    </Checkbox>
  </article>;
}

function MoveSelection({ items, done }: { items: LibraryItem[]; done: (text: string) => void }) {
  const [open, setOpen] = useState(false);
  const [folder, setFolder] = useState("root");
  const [busy, setBusy] = useState(false);
  const [message, report] = useState("");
  async function move() {
    if (busy) return;
    setBusy(true);
    report("");
    try {
      await request({
        method: "POST", url: savedUrl + "/move", data: {
          folderId: folder,
          items: items.map(item => ({
            kind: "parts" in item ? "subject" : "media", id: item.id, expectedVersion: item.version,
          })),
        },
      });
      await queryClient.invalidateQueries({ queryKey: [savedUrl] });
      done("已移动 " + items.length + " 项");
    } catch (error) {
      report(errorText(error));
      await queryClient.invalidateQueries({ queryKey: [savedUrl] });
    } finally {
      setBusy(false);
    }
  }
  return <>
    <Button size="sm" variant="outline" onPress={() => { report(""); setOpen(true); }}>移至文件夹</Button>
    {open && <Modal.Backdrop isOpen variant="opaque" isDismissable={!busy} onOpenChange={value => !busy && setOpen(value)}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="移至文件夹">
          <Modal.Heading>移动所选的 {items.length} 项</Modal.Heading>
          <Modal.Body className="my-4 space-y-3 text-sm">
            <div className="flex items-center gap-2"><FolderPicker value={folder} onChange={value => { setFolder(value); report(""); }} disabled={busy} /></div>
            <ul className="max-h-40 overflow-auto">
              {items.map(item => <li key={itemKey(item)} className="wrap-anywhere">
                {"parts" in item ? "主体 · " + item.name : mediaNames[item.mediaType] + " · " + itemName(item)}
              </li>)}
            </ul>
            <p className="text-muted">遇到重名或内容已变更时，整批保留在原位置。</p>
            {message && <p role="alert" className="text-danger">{message}</p>}
          </Modal.Body>
          <Modal.Footer>
            <Button variant="ghost" isDisabled={busy} onPress={() => setOpen(false)}>取消</Button>
            <Button isDisabled={busy} onPress={() => void move()}>确认移动</Button>
          </Modal.Footer>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}

export function SelectionBar({ items, saved, done }: {
  items: LibraryItem[]; saved: boolean; done: (text: string) => void;
}) {
  const media = items.filter((item): item is MediaItem => !("parts" in item));
  return <section className="lib-batch-bar" aria-label="批量操作">
    <span role="status">已选 {items.length} 项</span>
    {saved ? <MoveSelection items={items} done={done} /> :
      <PersonalButton sources={media} onDone={() => done(items.length + " 份已存入「我保存的」")} />}
    {media.length === items.length ? <PlacementButton sources={media} /> :
      <span className="text-xs text-muted">主体请从详情单独添加到画布</span>}
    <Button aria-label="取消全选" variant="ghost" size="sm" isIconOnly onPress={() => done("")}><X size={15} /></Button>
  </section>;
}
