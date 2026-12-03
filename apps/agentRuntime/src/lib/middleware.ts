import type { Request, Response, NextFunction } from "express";
import { resolve } from "node:path";
import { error } from "./responseFormat";
import { translateMessage, validationOptions } from "./messages";
import { requestSandbox } from "./sandbox";
import { runInRequestContext, type RequestContext } from "@/utils/context";
import { resolveProjectDirectory } from "@/utils/workspace";
import { z } from "zod";

export function internalAuthentication(req: Request, res: Response, next: NextFunction) {
  const token = process.env.TOONFLOW_INTERNAL_TOKEN;
  if (!token || req.get("X-Toonflow-Internal-Token") !== token) {
    res.status(403).json(error("禁止访问", null, 403));
    return;
  }
  next();
}

const userIdPattern = /^[1-9]\d*$/;

export const dataDirectory = () => resolve(process.env.TOONFLOW_DATA_DIR ?? resolve(import.meta.dirname, "../../../data"));

/** 内部头校验与用户上下文绑定；须在恢复请求体后、路由之前挂载，才能读到工作区 directory。 */
export async function trustedUserContext(req: Request, res: Response, next: NextFunction) {
  const userId = req.get("X-TakeOne-User-Id") ?? "";
  if (!userIdPattern.test(userId)) {
    res.status(401).json(error("未登录或登录已过期", { code: "UNAUTHENTICATED" }, 401));
    return;
  }
  const data = dataDirectory();
  const directory = [req.body?.directory, req.query?.directory].find((value: unknown) => typeof value === "string" && value);
  const cwd = typeof directory === "string" ? await resolveProjectDirectory(directory, data) : undefined;
  const context: RequestContext = { userId, cwd, dataDirectory: data, sandbox: await requestSandbox(userId, data, cwd) };
  runInRequestContext(context, () => next());
}

export function validateFields(
  shape: Record<string, z.ZodType>,
  source: "body" | "query" | "params" = "body", // 默认校验 body
) {
  const schema = z.object(shape);

  return (req: Request, res: Response, next: NextFunction) => {
    const data = req[source];
    const parseResult = schema.safeParse(data, validationOptions());
    if (!parseResult.success) {
      const errors = parseResult.error.issues.map((issue) => ({ ...issue, message: translateMessage(issue.message) }));
      return res.status(400).json(error("参数错误", errors));
    }
    next();
  };
}
