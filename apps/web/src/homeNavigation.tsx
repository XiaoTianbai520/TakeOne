import { Button } from "@heroui/react";
import { Folder, FolderOpen, House, Moon, PanelLeftClose, PanelLeftOpen, Sun } from "lucide-react";
import { useEffect, useState } from "react";
import { useNavigate } from "react-router-dom";
import logo from "@toonflow/assets/logo.svg";
import { AccountMenu } from "./canvas/actionsMenu";
import { errorText } from "./session";
import { SettingsButton } from "./settings/dialog";
import { saveSettings, useSettings } from "./settings/store";
import "./homeNavigation.css";

export function ThemeButton({ compact, canvas = false }: { compact: boolean; canvas?: boolean }) {
  const { ui } = useSettings();
  const [lightSystem, setLightSystem] = useState(() => matchMedia("(prefers-color-scheme: light)").matches);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  useEffect(() => {
    const system = matchMedia("(prefers-color-scheme: light)");
    const update = () => setLightSystem(system.matches);
    system.addEventListener("change", update);
    return () => system.removeEventListener("change", update);
  }, []);
  const light = ui?.theme === "light" || (ui?.theme === "system" && lightSystem);
  const label = light ? "深色主题" : "浅色主题";
  const Icon = light ? Moon : Sun;
  async function toggle() {
    setPending(true);
    setError("");
    try {
      await saveSettings(current => ({ ui: { ...current.ui, theme: light ? "dark" : "light" } }));
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }
  return <>
    <Button variant="ghost" aria-label={label} isIconOnly={canvas} className={canvas ? undefined : "home-nav-item"}
      isDisabled={pending} onPress={() => void toggle()}><Icon size={17} />{!compact && label}</Button>
    {error && <p role="alert" className="text-xs text-danger">{error}</p>}
  </>;
}

export function HomeNavigation({ all, library }: { all: boolean; library: boolean }) {
  const navigate = useNavigate();
  const [compact, collapse] = useState(false);
  const Toggle = compact ? PanelLeftOpen : PanelLeftClose;
  const toggleLabel = compact ? "展开导航" : "收起导航";
  return <aside aria-label="侧边导航" className={compact ? "home-nav compact" : "home-nav"}>
    <div className="home-nav-head">
      {!compact && <div className="home-nav-brand"><span><img src={logo} alt="" /></span>TakeOne</div>}
      <Button variant="ghost" isIconOnly aria-label={toggleLabel} aria-expanded={!compact}
        className="home-toggle" onPress={() => collapse(!compact)}><Toggle size={17} /></Button>
    </div>
    <nav aria-label="主导航" className="home-nav-list">
      {[
        { name: "首页", Icon: House, active: !all && !library, path: "/home" },
        { name: "项目", Icon: FolderOpen, active: all, path: "/home?view=projects" },
        { name: "素材库", Icon: Folder, active: library, path: "/home?view=library" },
      ].map(({ name, Icon, active, path }) => <Button key={name} aria-label={name}
        aria-current={active ? "page" : undefined} variant="ghost" className="home-nav-item"
        onPress={() => void navigate(path)}><Icon size={17} />{!compact && name}</Button>)}
    </nav>
    <div className="home-nav-foot">
      <ThemeButton compact={compact} />
      <SettingsButton compact={compact} />
      <div className="home-user">
        <AccountMenu compact={compact} onOpenSaved={() => navigate("/home?view=library&tab=saved")} />
      </div>
    </div>
  </aside>;
}
