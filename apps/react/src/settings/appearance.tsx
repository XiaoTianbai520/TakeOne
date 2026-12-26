import { Button, Label, Radio, RadioGroup, Switch } from "@heroui/react";
import { Monitor, Moon, Sun } from "lucide-react";
import { useLayoutEffect, useState, type ReactNode } from "react";
import { errorText } from "../session";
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

  return <div className="grid gap-7">
    <RadioGroup value={theme} onChange={value => void update({ theme: value })}>
      <Label>界面主题</Label>
      <div className="grid grid-cols-3 gap-3">
        {themes.map(({ value, label, icon: Icon }) => <Radio value={value} key={value}>
          <Radio.Content className="w-full rounded-xl border border-border p-4" style={{ borderColor: theme === value ? "var(--foreground)" : undefined }}>
            <Icon size={18} />
            <Label className="flex-1">{label}</Label>
            <Radio.Control><Radio.Indicator /></Radio.Control>
          </Radio.Content>
        </Radio>)}
      </div>
    </RadioGroup>
    <Switch isSelected={reduceMotion} onChange={value => void update({ reduceMotion: value })}>
      <Switch.Content className="w-full justify-between">
        <Label>减少动态效果</Label>
        <Switch.Control><Switch.Thumb /></Switch.Control>
      </Switch.Content>
    </Switch>
    {error && <p role="alert" className="text-danger">{error}</p>}
  </div>;
}
