import { Button, Label, Switch } from "@heroui/react";
import { Bot, Brain, Pencil, Plus, Puzzle, Search, SlidersHorizontal, Trash2, UserRound } from "lucide-react";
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
  const [returnTo, setReturnTo] = useState<{ id?: string }>();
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

  function closeEditor() {
    setReturnTo({ id: editing === "new" ? undefined : editing?.id });
    edit(undefined);
  }
  if (editing) return <ProviderForm original={editing === "new" ? undefined : editing}
    onSaved={closeEditor} onCancel={closeEditor} />;

  return <div className="settings-models">
    {list.map(item => <article key={item.id} className="settings-card settings-provider">
      <div className="settings-provider-head">
        <h3 className="wrap-anywhere"><strong>{item.label}</strong> <span>{item.id}</span></h3>
        <Switch aria-label={"启用 " + item.label} isSelected={item.enabled} isDisabled={pending}
          onChange={enabled => void change(item, { ...item, enabled })}>
          <Switch.Content className="settings-status">
            <Label className="settings-status-label">{item.enabled ? "已启用" : "已停用"}</Label>
          </Switch.Content>
        </Switch>
      </div>
      <div className="flex items-center justify-between gap-3">
        <ul className="settings-model-names">
          {item.models.map(model => <li key={model.id} title={model.id}>{model.label || model.id}</li>)}
        </ul>
        <div className="flex gap-1">
          <Button isDisabled={pending} size="sm" variant="ghost" isIconOnly aria-label={"编辑 " + item.label}
            autoFocus={returnTo?.id === item.id} onPress={() => edit(item)}><Pencil size={14} /></Button>
          <Button isDisabled={pending} size="sm" variant="ghost" isIconOnly aria-label={"删除 " + item.label}
            onPress={() => confirm(item)}><Trash2 size={14} /></Button>
        </div>
      </div>
      {deleting === item && <div className="flex items-center gap-2">
        <span className="mr-auto text-sm">确定删除该供应商、密钥和全部模型配置？</span>
        <Button isDisabled={pending} variant="ghost" onPress={() => confirm(undefined)}>取消</Button>
        <Button isDisabled={pending} variant="danger" onPress={() => void change(item, null)}>确认删除</Button>
      </div>}
    </article>)}
    {error && <p role="alert" className="text-danger">{error}</p>}
    <Button isDisabled={pending} className="settings-add" autoFocus={!!returnTo && !list.some(item => item.id === returnTo.id)}
      onPress={() => edit("new")}><Plus size={15} />添加供应商</Button>
  </div>;
}

export const personalSections: SettingsSection[] = [
  { id: "preferences", label: "界面偏好", icon: SlidersHorizontal, component: Preferences },
  { id: "personalization", label: "个性化", icon: Search, component: SearchPreferences },
  { id: "profile", label: "个人账号", icon: UserRound, component: Profile },
  { id: "textModels", label: "文本模型", icon: Bot, component: TextModels },
];

export const assistantSections: SettingsSection[] = [
  { id: "memory", label: "个人记忆", icon: Brain, component: Memory },
  { id: "skills", label: "技能", icon: Puzzle, component: SkillPanel },
];
