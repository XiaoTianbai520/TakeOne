import { createContext, useContext } from "react";

export type Expected = { id?: string; revision?: string };
export type FileTarget = Expected & { path: string };
export type OpenNodeMode = "locate" | "script";
export type Navigate = (
  path: string,
  nodeId?: string,
  script?: boolean | OpenNodeMode,
  expected?: { canvasFileId?: string; fileId?: string; composed?: boolean; exportJobId?: string },
) => Promise<boolean>;

type Opener = {
  openFile: (path: string, expected?: Expected) => void;
  openNode: Navigate;
  busy: boolean;
};

export const Context = createContext<Opener | null>(null);

export function useProjectOpener() {
  const opener = useContext(Context);
  if (!opener) throw new Error("请先打开项目");
  return opener;
}
