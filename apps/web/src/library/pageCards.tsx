import { Button, Checkbox, Modal } from "@heroui/react";
import { AudioLines, Image, Video, X } from "lucide-react";
import { useState } from "react";
import { errorText, queryClient, request } from "../session";
import { formatDurationClock, isComposedHistoryItem, itemName, type MediaItem } from "./history";
import { FolderPicker, PersonalButton, savedUrl } from "./personal";
import { PlacementButton } from "./placement";
import { mediaCoverUrl, mediaNames } from "./upload";

export type LibraryItem = MediaItem;
const icons = { image: Image, audio: AudioLines, video: Video };
const clock = new Intl.DateTimeFormat("zh-CN", { hour: "2-digit", minute: "2-digit", hourCycle: "h23" });
const calendar = new Intl.DateTimeFormat("sv-SE", { year: "numeric", month: "2-digit", day: "2-digit" });

export function itemDate(item: LibraryItem) {
  return new Date("savedAt" in item ? item.savedAt : "generatedAt" in item ? item.generatedAt : item.uploadedAt);
}

export function itemDay(item: LibraryItem) {
  return calendar.format(itemDate(item));
}

export function itemKey(item: LibraryItem) {
  return item.id;
}

function caption(item: LibraryItem, showProject: boolean) {
  if ("savedAt" in item) {
    const kind = mediaNames[item.mediaType];
    return kind + " · " + (item.folderName ?? "根目录");
  }
  return [
    "generatedAt" in item ? item.creator ?? "已注销用户" : mediaNames[item.mediaType],
    showProject ? item.projectName : "",
    clock.format(itemDate(item)),
  ].filter(Boolean).join(" · ");
}

function Cover({ item }: { item: LibraryItem }) {
  const kind = item.mediaType;
  const Icon = icons[item.mediaType];
  const composed = "origin" in item && isComposedHistoryItem(item);
  const duration = kind === "image" ? "" : formatDurationClock(item.durationMs);
  const src = mediaCoverUrl(item);
  return <span className="lib-cover">
    {kind === "audio" ? <span className="lib-cover-audio"><AudioLines size={24} /></span>
      : kind === "video" && (!item.hasThumbnail)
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
  const name = itemName(item);
  const sub = caption(item, showProject);
  return <article className={"lib-tile" + (checked ? " picked" : "")}>
    <Button className="lib-tile-btn" variant="ghost" aria-label={"查看 " + name} onPress={inspect}>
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
            kind: "media", id: item.id, expectedVersion: item.version,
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
                {mediaNames[item.mediaType] + " · " + itemName(item)}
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
  return <section className="lib-batch-bar" aria-label="批量操作">
    <span role="status">已选 {items.length} 项</span>
    {saved ? <MoveSelection items={items} done={done} /> :
      <PersonalButton sources={items} onDone={() => done(items.length + " 份已存入「我保存的」")} />}
    <PlacementButton sources={items} />
    <Button aria-label="取消全选" variant="ghost" size="sm" isIconOnly onPress={() => done("")}><X size={15} /></Button>
  </section>;
}
