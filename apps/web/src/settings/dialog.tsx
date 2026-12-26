import { Button, Modal } from "@heroui/react";
import { BookOpen, Contrast, Settings } from "lucide-react";
import { lazy, Suspense, useState } from "react";
import { useUser } from "../session";
import { adminSections } from "./admin";
import { Appearance } from "./appearance";
import { comfySections } from "./comfy";
import { mediaSections } from "./media";
import { personalSections } from "./personal";
import type { SettingsSection } from "./types";

const appearance: SettingsSection = { id: "appearance", label: "外观", icon: Contrast, component: Appearance };

const help: SettingsSection = { id: "help", label: "使用帮助", icon: BookOpen, component: lazy(() => import("./help")) };

export function SettingsButton({ compact = false }: { compact?: boolean }) {
  const user = useUser();
  const [selectedId, select] = useState(appearance.id);
  const sections = [
    appearance, ...personalSections, ...mediaSections, ...comfySections,
    ...(user.role === "admin" ? adminSections : []), help,
  ];
  const current = sections.find(section => section.id === selectedId) ?? appearance;
  const Panel = current.component;
  return <Modal>
    <Button variant="ghost" aria-label="设置" isIconOnly={compact}>
      <Settings size={17} />{!compact && "设置"}
    </Button>
    <Modal.Backdrop variant="opaque">
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="设置" className="settingsDialog">
          <Modal.CloseTrigger aria-label="关闭设置" />
          <aside className="flex min-h-0 flex-col gap-5 border-r border-border bg-background p-5">
            <Modal.Heading className="pl-3 text-lg font-semibold">设置</Modal.Heading>
            <nav aria-label="设置分类" className="grid gap-1 overflow-y-auto p-1">
              {sections.map(({ id, label, icon: Icon }) => <Button key={id}
                variant={id === current.id ? "secondary" : "ghost"}
                aria-current={id === current.id ? "page" : undefined}
                fullWidth className="justify-start rounded-xl" onPress={() => select(id)}>
                <Icon size={16} />{label}
              </Button>)}
            </nav>
          </aside>
          <section key={current.id} className="min-h-0 min-w-0 overflow-y-auto p-9">
            <h2 className="mb-8 text-xl font-semibold">{current.label}</h2>
            <Suspense fallback={<p role="status">正在加载…</p>}><Panel /></Suspense>
          </section>
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  </Modal>;
}
