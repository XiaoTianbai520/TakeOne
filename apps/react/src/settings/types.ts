import type { LucideIcon } from "lucide-react";
import type { ComponentType } from "react";

export type SettingsSection = {
  id: string;
  label: string;
  icon: LucideIcon;
  component: ComponentType;
};
