import { Button, Label, Radio, RadioGroup } from "@heroui/react";
import { Check, Monitor, Moon, Sun } from "lucide-react";
import { useLayoutEffect, useState, type ReactNode } from "react";
import { errorText } from "../session";
import { PreferenceRow } from "./preferenceRow";
import { saveSettings, SettingsContext, useSettings, useSettingsQuery } from "./store";

const themes = [
  { value: "dark", label: "深色", icon: Moon },
  { value: "light", label: "浅色", icon: Sun },
  { value: "system", label: "跟随系统", icon: Monitor },
];

function useAppearance() {
  const { ui } = useSettings();
  return {
    theme: themes.find(item => item.value === ui?.theme)?.value ?? "dark",
    reduceMotion: ui?.reduceMotion === true,
  };
}

function ApplyAppearance() {
  const { theme, reduceMotion } = useAppearance();
  useLayoutEffect(() => {
    const system = window.matchMedia("(prefers-color-scheme: light)");
    const root = document.documentElement;
    const apply = () => {
      root.dataset.theme = theme === "system" ? (system.matches ? "light" : "dark") : theme;
      root.dataset.reduceMotion = String(reduceMotion);
    };
    apply();
    system.addEventListener("change", apply);
    return () => {
      system.removeEventListener("change", apply);
      root.dataset.theme = "dark";
      delete root.dataset.reduceMotion;
    };
  }, [theme, reduceMotion]);
  return null;
}

export function AccountSettings({ children }: { children: ReactNode }) {
  const settings = useSettingsQuery();
  if (settings.isPending) return <p role="status">正在读取个人设置…</p>;
  if (settings.isError) return <main role="alert">
    {errorText(settings.error)} <Button onPress={() => void settings.refetch()}>重试</Button>
  </main>;
  return <SettingsContext value={settings.data}>
    <ApplyAppearance />
    {children}
  </SettingsContext>;
}

export function Appearance() {
  const { theme, reduceMotion } = useAppearance();
  const [error, setError] = useState("");

  async function update(patch: { theme?: string; reduceMotion?: boolean }) {
    setError("");
    try {
      await saveSettings(current => ({ ui: { ...current.ui, ...patch } }));
    } catch (reason) {
      setError(errorText(reason));
    }
  }

  return <div className="settings-appearance">
    <RadioGroup className="settings-theme-group" value={theme} onChange={value => void update({ theme: value })}>
      <Label className="settings-option-label">界面主题</Label>
      <div className="settings-themes">
        {themes.map(({ value, label, icon: Icon }) => <Radio className="settings-choice" value={value} key={value}>
          <Radio.Content className="settings-theme">
            <Icon size={17} />
            <Label className="settings-option-label"><span>{label}</span>{value === "dark" && "（默认）"}</Label>
            {theme === value && <Check aria-hidden className="ml-auto" size={16} />}
          </Radio.Content>
        </Radio>)}
      </div>
    </RadioGroup>
    <PreferenceRow label="减少动态效果" description="关闭非必要过渡与画布视角平滑动画"
      selected={reduceMotion} onChange={value => void update({ reduceMotion: value })} />
    {error && <p role="alert" className="text-danger">{error}</p>}
  </div>;
}
