import { Button, Label, Switch } from "@heroui/react";
import { Bot, Brain, Plus, Puzzle, Search, SlidersHorizontal, UserRound } from "lucide-react";
import { lazy, Suspense, useState } from "react";
import { errorText } from "../session";
import { SearchPreferences } from "./search";
import { Memory } from "./memory";
import { Profile, Preferences } from "./profile";
import { ProviderForm } from "./providerForm";
import { providers, saveProvider, type Provider } from "./providers";
import { useSettings } from "./store";
import type { SettingsSection } from "./types";

const Skills = lazy(() => import("./skills").then(module => ({ default: module.Skills })));

function SkillPanel() {
  return <Suspense fallback={<p role="status">正在读取技能…</p>}><Skills /></Suspense>;
}

function TextModels() {
  const list = providers(useSettings());
  const [editing, edit] = useState<Provider | "new">();
  const [deleting, confirm] = useState<Provider>();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");

  async function change(provider: Provider, value: Provider | null) {
    setPending(true);
    setError("");
    try {
      await saveProvider(provider, value);
      confirm(undefined);
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  if (editing) return <ProviderForm original={editing === "new" ? undefined : editing}
    onSaved={() => edit(undefined)} onCancel={() => edit(undefined)} />;

  return <div className="grid gap-4">
    {list.map(item => <article key={item.id} className="grid gap-3 rounded-2xl border border-border p-4">
      <div className="flex items-center justify-between gap-3">
        <h3 className="font-semibold wrap-anywhere">{item.label} <span className="text-sm font-normal text-muted">{item.id}</span></h3>
        <Switch isSelected={item.enabled} isDisabled={pending} onChange={enabled => void change(item, { ...item, enabled })}>
          <Switch.Content><Label>启用 {item.label}</Label><Switch.Control><Switch.Thumb /></Switch.Control></Switch.Content>
        </Switch>
      </div>
      <ul className="flex flex-wrap gap-2">
        {item.models.map(model => <li className="rounded-lg bg-default px-2 py-1 text-sm wrap-anywhere" key={model.id}>{model.label || model.id}</li>)}
      </ul>
      <div className="flex items-center gap-2">
        {deleting === item ? <>
          <span className="mr-auto text-sm">确定删除该供应商、密钥和全部模型配置？</span>
          <Button isDisabled={pending} variant="ghost" onPress={() => confirm(undefined)}>取消</Button>
          <Button isDisabled={pending} variant="danger" onPress={() => void change(item, null)}>确认删除</Button>
        </> : <>
          <Button isDisabled={pending} variant="secondary" aria-label={"编辑 " + item.label} onPress={() => edit(item)}>编辑</Button>
          <Button isDisabled={pending} variant="ghost" aria-label={"删除 " + item.label} onPress={() => confirm(item)}>删除</Button>
        </>}
      </div>
    </article>)}
    {error && <p role="alert" className="text-danger">{error}</p>}
    <Button autoFocus isDisabled={pending} className="justify-self-start" onPress={() => edit("new")}><Plus size={16} />添加供应商</Button>
  </div>;
}

export const personalSections: SettingsSection[] = [
  { id: "profile", label: "个人账号", icon: UserRound, component: Profile },
  { id: "preferences", label: "界面偏好", icon: SlidersHorizontal, component: Preferences },
  { id: "personalization", label: "个性化", icon: Search, component: SearchPreferences },
  { id: "memory", label: "个人记忆", icon: Brain, component: Memory },
  { id: "skills", label: "技能", icon: Puzzle, component: SkillPanel },
  { id: "textModels", label: "文本模型", icon: Bot, component: TextModels },
];
