import { getModelIcon } from "@toonflow/model-icons";
import { Box } from "lucide-react";

export function ModelIcon({ id }: { id: string }) {
  const icon = getModelIcon(id);
  if (!icon) return <Box size={16} aria-hidden />;
  return <img width={16} height={16} alt="" className={icon.monochrome ? "modelIconMono" : undefined} src={icon.src} />;
}
