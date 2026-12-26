import { createContext, useContext } from "react";
import type { Match } from "./search";

export type Expected = { id?: string; revision?: string; match?: Match };
export type FileTarget = Expected & { path: string };
export type Navigate = (path: string, nodeId?: string, script?: boolean, expected?: {canvasFileId: string; fileId: string}) => Promise<boolean>;
type Opener = {
  openFile: (path: string, expected?: Expected) => void;
  openNode: Navigate;
  quick: () => void;
  busy: boolean;
};
export const Context = createContext<Opener | null>(null);

export function useProjectOpener() {
  const opener = useContext(Context);
  if (!opener) throw new Error("请先打开项目");
  return opener;
}
