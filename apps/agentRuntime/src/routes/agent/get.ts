import { Router } from "express";
import { z } from "zod";
import u from "@/utils";
import { validateFields } from "@/lib/middleware";
import { success } from "@/lib/responseFormat";
import { sessionDirectory } from "@/utils/context";

export default Router().get("/", validateFields({
  directory: z.string().min(1).max(4096), sessionFile: z.string().regex(/^[\w-]+\.jsonl$/),
}, "query"), async (req, res) => {
  const { directory, sessionFile } = req.query as { directory: string; sessionFile: string };
  // 会话文件只允许来自当前成员的 .agent/sessions/<userId>/ 目录。
  const root = await u.workspace.resolveWorkspace(req, directory);
  const { path } = await u.workspaceFile.resolveWorkspacePath(sessionDirectory(root), sessionFile);
  res.set("Cache-Control", "no-store").json(success(await u.agent.getAgentSession(root, path)));
});
