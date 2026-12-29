import { Button, Modal } from "@heroui/react";
import { BookOpen, Contrast, Settings, X } from "lucide-react";
import { lazy, Suspense, useState } from "react";
import { useUser } from "../session";
import { adminSections } from "./admin";
import { Appearance } from "./appearance";
import { comfySections } from "./comfy";
import { mediaSections } from "./media";
import { assistantSections, personalSections } from "./personal";
import "./settings.css";
import type { SettingsSection } from "./types";

const appearance: SettingsSection = { id: "appearance", label: "外观", icon: Contrast, component: Appearance };

const help: SettingsSection = { id: "help", label: "使用帮助", icon: BookOpen, component: lazy(() => import("./help")) };

export function SettingsButton({ compact = false }: { compact?: boolean }) {
  const user = useUser();
  const [selectedId, select] = useState(appearance.id);
  const sections = [
    appearance, ...personalSections, ...mediaSections, ...comfySections, ...assistantSections,
    ...(user.role === "admin" ? adminSections : []), help,
  ];
  const current = sections.find(section => section.id === selectedId) ?? appearance;
  const Panel = current.component;
  return <Modal onOpenChange={open => { if (open) select(appearance.id); }}>
    <Button variant="ghost" aria-label="设置" isIconOnly={compact}>
      <Settings size={17} />{!compact && "设置"}
    </Button>
    <Modal.Backdrop variant="opaque" className="settings-backdrop">
      <Modal.Container placement="center" className="settings-container">
        <Modal.Dialog aria-label="设置" className="settingsDialog">
          <aside className="settings-sidebar">
            <Modal.Heading className="settings-name">设置</Modal.Heading>
            <nav aria-label="设置分类" className="settings-nav">
              {sections.map(({ id, label, icon: Icon }) => <Button key={id}
                variant={id === current.id ? "secondary" : "ghost"}
                aria-current={id === current.id ? "page" : undefined}
                fullWidth className="settings-tab" onPress={() => select(id)}>
                <Icon size={15} />{label}
              </Button>)}
            </nav>
          </aside>
          <section key={current.id} className="settings-body">
            <header className="settings-head">
              <h2>{current.label}</h2>
              <Modal.CloseTrigger aria-label="关闭设置" className="settings-close"><X size={17} /></Modal.CloseTrigger>
            </header>
            <Suspense fallback={<p role="status">正在加载…</p>}><Panel /></Suspense>
          </section>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  </Modal>;
}
