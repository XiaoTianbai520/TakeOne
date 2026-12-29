import { createContext, useContext } from "react";
import type { CanvasTextRef } from "@/lib/canvasText";

export type AssistantHandoff = {
  openConversation: () => void;
  attachCanvasText: (source: CanvasTextRef, label: string, scopeLabel?: string) => void;
};

export const AssistantHandoffContext = createContext<AssistantHandoff | null>(null);

export function useAssistantHandoff() {
  return useContext(AssistantHandoffContext);
}
