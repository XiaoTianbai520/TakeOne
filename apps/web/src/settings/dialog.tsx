import { Button, Modal } from "@heroui/react";
import { BookOpen, Contrast, Settings, X } from "lucide-react";
import { lazy, Suspense, useRef, useState } from "react";
import { useUser } from "../session";
import { adminSections } from "./admin";
import { Appearance } from "./appearance";
import { comfySections } from "./comfy";
import { mediaSections } from "./media";
import { assistantSections, personalSections } from "./personal";
import "./settings.css";
import type { SettingsSection } from "./types";
import { confirmDiscardSkill } from "./unsaved";

const appearance: SettingsSection = { id: "appearance", label: "外观", icon: Contrast, component: Appearance };

const help: SettingsSection = { id: "help", label: "使用帮助", icon: BookOpen, component: lazy(() => import("./help")) };

export function SettingsButton({ compact = false }: { compact?: boolean }) {
  const user = useUser();
  const [selectedId, select] = useState(appearance.id);
  const [visitedMemory, setVisitedMemory] = useState(false);
  const [open, setOpen] = useState(false);
  const memory = useRef<HTMLElement>(null);
  const skills = useRef<HTMLElement>(null);
  const sections = [
    appearance, ...personalSections, ...mediaSections, ...comfySections, ...assistantSections,
    ...(user.role === "admin" ? adminSections : []), help,
  ];
  const current = sections.find(section => section.id === selectedId) ?? appearance;
  return <Modal isOpen={open} onOpenChange={next => {
    if (next) {
      select(appearance.id);
      setVisitedMemory(false);
    } else if (!confirmDiscardSkill(skills.current)) {
      return;
    } else if (memory.current?.querySelector("[data-unsaved]") &&
        !window.confirm("个人记忆或行为准则有未保存的修改。放弃修改并关闭设置？")) {
      return;
    }
    setOpen(next);
  }}>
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
                fullWidth className="settings-tab" onPress={() => {
                  if (id !== current.id && !confirmDiscardSkill(skills.current)) return;
                  if (id === "memory") setVisitedMemory(true);
                  select(id);
                }}>
                <Icon size={15} />{label}
              </Button>)}
            </nav>
          </aside>
          {/* 切换分类保留两个文档的草稿和读取版本，仅限当前账号、本次弹窗。 */}
          {sections.filter(s => s === current || (s.id === "memory" && visitedMemory)).map(({ id, label, component: Panel }) =>
            <section key={user.id + ":" + id} className="settings-body"
              ref={id === "memory" ? memory : id === "skills" ? skills : undefined}
              style={id !== current.id ? { display: "none" } : undefined}>
              <header className="settings-head">
                <h2>{label}</h2>
                <Modal.CloseTrigger aria-label="关闭设置" className="settings-close"><X size={17} /></Modal.CloseTrigger>
              </header>
              <Suspense fallback={<p role="status">正在加载…</p>}><Panel /></Suspense>
            </section>
          )}
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  </Modal>;
}
