import { Router } from "express";
import { z } from "zod";
import u from "@/utils";
import { validateFields } from "@/lib/middleware";
import { success } from "@/lib/responseFormat";
import { sessionDirectory } from "@/utils/context";

export default Router().patch("/", validateFields({
  directory: z.string().min(1).max(4096),
  sessionFile: z.string().regex(/^[\w-]+\.jsonl$/),
  name: z.string().trim().min(1).max(80),
}), async (req, res) => {
  const { directory, sessionFile, name } = req.body as { directory: string; sessionFile: string; name: string };
  // 会话文件只允许来自当前成员的 .agent/sessions/<userId>/ 目录。
  const root = await u.workspace.resolveWorkspace(req, directory);
  const { path } = await u.workspaceFile.resolveWorkspacePath(sessionDirectory(root), sessionFile);
  res.json(success(await u.agent.renameAgentSession(root, path, name.trim())));
});
