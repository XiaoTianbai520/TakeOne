import { Button, ListBox, Modal, Select } from "@heroui/react";
import { Search } from "lucide-react";
import { useState } from "react";
import { errorText } from "../session";
import { saveSettings, useSettings, type Settings } from "./store";

const labels = { canvas: "当前画布", history: "生成历史", uploads: "我上传的", saved: "我保存的" };
const choices = { ask: "仅在我要求时", allow: "可主动搜索", project: "本项目", all: "全项目" };
type Source = keyof typeof labels;
type Choice = keyof typeof choices;
type Scope = Record<Source, Choice>;
export type SearchGrant = Partial<Scope>;
const defaults: Scope = { canvas: "allow", history: "project", uploads: "ask", saved: "ask" };
const sources = Object.keys(labels) as Source[];

function preferences(settings: Settings): Scope {
  return (settings.personalization as { assetSearch?: Scope } | undefined)?.assetSearch ?? defaults;
}

function Ranges({ value, change, once, disabled }: {
  value: SearchGrant; change: (source: Source, value?: Choice) => void; once?: boolean; disabled?: boolean;
}) {
  const account = preferences(useSettings());
  return <div className={once ? "grid gap-3 text-sm" : "settings-ranges"}>
    {sources.map(source => {
      const label = labels[source];
      const options: Choice[] = source === "canvas" || source === "saved" ? ["allow"] : ["project", "all"];
      const enabled = once ? options.slice(options.indexOf(account[source]) + 1) : ["ask" as const, ...options];
      const items = enabled.map(id => ({ id: String(id), label: once && id === "allow" ? "本次允许" : choices[id] }));
      if (once) items.unshift({ id: "default", label: "按偏好 · " + choices[account[source]] });
      return <div className={once ? "flex items-center justify-between gap-3" : "settings-source"} key={source}>
        {label}
        <Select aria-label={(once ? "本次" : "") + label} value={value[source] ?? "default"}
          isDisabled={disabled || enabled.length === 0}
          onChange={key => change(source, enabled.find(id => id === key))}>
          <Select.Trigger className={once ? "w-52" : "settings-range"}><Select.Value /><Select.Indicator /></Select.Trigger>
          <Select.Popover><ListBox>{items.map(item =>
            <ListBox.Item key={item.id} id={item.id} textValue={item.label}>{item.label}</ListBox.Item>)}</ListBox></Select.Popover>
        </Select>
      </div>;
    })}
  </div>;
}

export function SearchPreferences() {
  const value = preferences(useSettings());
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  async function save(source: Source, choice?: Choice) {
    if (!choice) return;
    setPending(true);
    setError("");
    try {
      await saveSettings(current => ({ personalization: {
        ...current.personalization as object, assetSearch: { ...preferences(current), [source]: choice },
      } }));
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }
  return <section className="settings-ranges" aria-label="助手主动搜索范围">
    <p className="text-muted">需审批、自主模式和子助手共用。全项目只包括你仍可访问的项目。手动 @ 只查当前画布。</p>
    <Ranges value={value} disabled={pending} change={save} />
    {error && <p role="alert" className="text-danger">{error}</p>}
  </section>;
}

export function SearchButton({ grant, apply }: { grant?: SearchGrant; apply: (value?: SearchGrant) => void }) {
  const [draft, setDraft] = useState<SearchGrant>();
  return <>
    <span title={grant ? "本次选材已扩展" : "本次选材"}><Button aria-label="本次选材" size="sm" isIconOnly variant={grant ? "primary" : "ghost"}
      aria-pressed={!!grant} onPress={() => setDraft(grant ?? {})}>
      <Search size={16} />
    </Button></span>
    {draft && <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && setDraft(undefined)}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="本次选材" className="w-[460px]">
          <Modal.Heading>本次选材</Modal.Heading>
          <Modal.Body className="my-4 grid gap-4">
            <p className="text-sm text-muted">只扩展下一次任务的搜索范围，不修改账号偏好。分享私人或其他项目的素材仍需单独确认。</p>
            <Ranges once value={draft} change={(key, value) => setDraft({ ...draft, [key]: value })} />
          </Modal.Body>
          <Modal.Footer>
            <Button variant="ghost" onPress={() => setDraft(undefined)}>取消</Button>
            <Button onPress={() => {
              apply(sources.some(key => draft[key]) ? draft : undefined);
              setDraft(undefined);
            }}>完成选择</Button>
          </Modal.Footer>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>}
  </>;
}
