import { Button } from "@heroui/react";
import { PersonalButton } from "./personal";
import { SubjectForm } from "./subjects";
import { PlacementDialog, type ReferenceSelection } from "./placement";
import { useState } from "react";
import { MediaPlayer } from "../media/player";
import { assetUrl, type Upload } from "./upload";

type Kind = Upload["mediaType"];
type Part = { kind: Kind; mimeType: string; durationMs: number | null; role: string; inputIndex: number | null; keyframe: boolean };
export type Reference = {
  sourceId: string; kind: Kind | "subject"; name: string; category: string | null;
  description: string | null; parts: Part[];
};
export type Snapshot = {
  canRestore: boolean;
  mentions: { sourceId: string; start: number; end: number }[] | null;
  references: Reference[];
};
type Work = Pick<Upload, "id" | "version"> & Pick<Snapshot, "references" | "mentions">;

export function referenceUrl(item: Pick<Work, "id" | "version">, ordinal: number, index: number) {
  return assetUrl(item.id) + "/references/" + ordinal + "/" + index + "?version=" + item.version;
}

const numbers = { image: "图", audio: "音频", video: "视频" };

export function References({ item }: { item: Work }) {
  const [active, setActive] = useState<number>();
  if (!item.references.length) return null;
  return <div>
    <dt className="mb-2 text-xs text-muted">直接参考 · {item.references.length}</dt>
    <dd aria-label="直接参考" className="divide-y divide-border">
      {item.references.map((ref, ordinal) => {
        const count = item.mentions?.filter(m => m.sourceId === ref.sourceId).length;
        const open = active === ordinal;
        return <div key={ref.sourceId}>
          <Button variant="ghost" className="h-auto min-w-0 whitespace-normal flex px-0 w-full cursor-pointer items-center justify-between gap-2 py-2 text-left"
            aria-expanded={open} onPress={() => setActive(open ? undefined : ordinal)}>
            <span className="min-w-0 wrap-anywhere">{ref.name}</span>
            <span className="shrink-0 text-xs text-muted">
              {ref.category}{count ? " · 提及 " + count + " 次" : ""} {open ? "收起" : "展开"}
            </span>
          </Button>
          {open && <div className="grid grid-cols-2 gap-3 pb-3">
            <ReferenceActions reference={{ id: item.id, version: item.version, ordinal }} source={ref} />
            {ref.description && <p className="col-span-2 max-h-24 overflow-auto text-xs leading-5 whitespace-pre-wrap text-muted wrap-anywhere">{ref.description}</p>}
            {ref.parts.map((part, index) => {
              const url = referenceUrl(item, ordinal, index);
              const sent = part.inputIndex == null ? "未发送" : numbers[part.kind] + " " + part.inputIndex;
              const name = ref.name + " · " + part.role;
              return <figure key={url} className={part.kind === "image" && ref.parts.filter(p => p.kind === "image").length > 1
                ? "min-w-0" : "col-span-2 min-w-0"}>
                <figcaption className="mb-1 flex flex-wrap justify-between gap-1 text-xs text-muted">
                  <span>{part.role} · {sent}</span>
                  <a aria-label={"下载 " + name} href={url} download={name} className="shrink-0 underline">下载</a>
                </figcaption>
                <MediaPlayer src={url} name={name} output={part.kind} />
              </figure>;
            })}
          </div>}
        </div>;
      })}
    </dd>
  </div>;
}

function ReferenceActions({ reference, source }: { reference: ReferenceSelection; source: Reference }) {
  const [action, change] = useState<"place" | "save">();
  const [done, saved] = useState(false);
  const subject = source.kind === "subject";
  return <div className="col-span-2 flex flex-wrap items-center gap-2">
    <Button size="sm" onPress={() => change("place")}>{subject ? "放入主体" : "放入参考"}</Button>
    {subject ? <Button size="sm" variant="secondary" onPress={() => { saved(false); change("save"); }}>
      另存主体
    </Button> : <PersonalButton reference={reference} sources={[{ ...reference, displayName: source.name }]} />}
    {done && <span role="status" className="text-xs text-muted">已存入个人库</span>}
    {action === "place" && <PlacementDialog reference={reference} sources={[]} close={() => change(undefined)} />}
    {action === "save" && <SubjectForm action={{ reference, name: source.name }} close={result => {
      saved(!!result);
      change(undefined);
    }} />}
  </div>;
}
