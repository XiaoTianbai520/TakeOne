import axios from "axios";

export type ComfyUiInstanceScope = "public" | "personal";
export type ComfyUiAuthType = "none" | "bearer" | "basic" | "header";
export type ComfyUiAccessPolicy = "all_creators" | "selected_creators" | "owner_only";
export type ComfyUiCheckStatus =
  | "reachable"
  | "auth_failed"
  | "endpoint_not_authorized"
  | "offline"
  | "invalid_response";

export type ComfyUiInstance = {
  id: string;
  name: string;
  scope: ComfyUiInstanceScope;
  ownerUserId: number | null;
  endpointUrl: string;
  endpointOrigin: string;
  serviceKey: string;
  authType: ComfyUiAuthType;
  hasCredentials: boolean;
  authHeaderName: string | null;
  authUsername: string | null;
  authSecretMasked: string | null;
  accessPolicy: ComfyUiAccessPolicy;
  grantedUserIds?: number[];
  enabled: boolean;
  lastCheckStatus: ComfyUiCheckStatus | null;
  lastCheckMessage: string | null;
  lastCheckedAt: string | null;
  revision: string;
  canEdit: boolean;
  canDelete: boolean;
  canManageAccess: boolean;
  createdAt: string | null;
  updatedAt: string | null;
};

export type ComfyUiProbeResult = {
  status: ComfyUiCheckStatus;
  reachable: boolean;
  message: string;
  httpStatus: number | null;
  latencyMs: number;
  comfyuiVersion: string | null;
  devices: string[];
  checkedAt: string | null;
};

export type ComfyUiAuthorizedEndpoint = {
  id: string;
  endpointOrigin: string;
  description: string | null;
  createdBy: number | null;
  createdAt: string | null;
};

export type CreatorOption = {
  id: number;
  username: string;
  nickname: string;
  role: "admin" | "user";
  status: "active" | "disabled";
};

export type ComfyUiInstanceFormState = {
  name: string;
  scope: ComfyUiInstanceScope;
  endpointUrl: string;
  authType: ComfyUiAuthType;
  token: string;
  username: string;
  password: string;
  headerName: string;
  headerValue: string;
  clearCredentials: boolean;
  enabled: boolean;
  accessPolicy: ComfyUiAccessPolicy;
  grantedUserIds: number[];
};

const noCacheHeaders = { "Cache-Control": "no-cache" };

export function extractApiError(error: unknown, fallback: string): string {
  if (axios.isAxiosError<{ message?: string }>(error)) {
    return error.response?.data?.message || error.message || fallback;
  }
  return error instanceof Error ? error.message : fallback;
}

export function getComfyUiStatusMeta(
  status: ComfyUiCheckStatus | string | null | undefined,
): { label: string; type: "success" | "danger" | "warning" | "info" } {
  switch (status) {
    case "reachable":
      return { label: "已连通", type: "success" };
    case "auth_failed":
      return { label: "认证失败", type: "danger" };
    case "endpoint_not_authorized":
      return { label: "地址未授权", type: "warning" };
    case "offline":
      return { label: "服务离线", type: "danger" };
    case "invalid_response":
      return { label: "响应异常", type: "warning" };
    default:
      return { label: "未检测", type: "info" };
  }
}

export function getAuthTypeLabel(authType: ComfyUiAuthType): string {
  switch (authType) {
    case "bearer":
      return "Bearer 令牌";
    case "basic":
      return "Basic 认证";
    case "header":
      return "自定义请求头";
    default:
      return "无认证";
  }
}

export function formatAccessPolicySummary(instance: Pick<ComfyUiInstance, "scope" | "accessPolicy" | "grantedUserIds">): string {
  if (instance.scope === "personal") {
    return "仅本人可用";
  }
  if (instance.accessPolicy === "all_creators") {
    return "全部创作者可用";
  }
  if (Array.isArray(instance.grantedUserIds)) {
    return `指定 ${instance.grantedUserIds.length} 位创作者`;
  }
  return "指定创作者可用";
}

export function groupComfyUiInstances(instances: ComfyUiInstance[]): {
  publicInstances: ComfyUiInstance[];
  personalInstances: ComfyUiInstance[];
} {
  const publicInstances: ComfyUiInstance[] = [];
  const personalInstances: ComfyUiInstance[] = [];
  for (const each of instances) {
    if (each.scope === "public") publicInstances.push(each);
    else personalInstances.push(each);
  }
  return { publicInstances, personalInstances };
}

function buildAuthFragment(form: ComfyUiInstanceFormState): Record<string, string> | undefined {
  if (form.authType === "none" || form.clearCredentials) {
    return undefined;
  }
  if (form.authType === "bearer") {
    const token = form.token.trim();
    return token ? { token } : undefined;
  }
  if (form.authType === "basic") {
    const out: Record<string, string> = {};
    if (form.username.trim()) out.username = form.username.trim();
    if (form.password.trim()) out.password = form.password.trim();
    return Object.keys(out).length > 0 ? out : undefined;
  }
  if (form.authType === "header") {
    const out: Record<string, string> = {};
    if (form.headerName.trim()) out.headerName = form.headerName.trim();
    if (form.headerValue.trim()) out.headerValue = form.headerValue.trim();
    return Object.keys(out).length > 0 ? out : undefined;
  }
  return undefined;
}

export function buildComfyUiInstancePayload(
  form: ComfyUiInstanceFormState,
  isEdit: boolean,
  revision?: string,
): Record<string, unknown> {
  const payload: Record<string, unknown> = {
    name: form.name.trim(),
    endpointUrl: form.endpointUrl.trim(),
    authType: form.authType,
    enabled: form.enabled,
  };
  if (!isEdit) {
    payload.scope = form.scope;
  } else {
    payload.clearCredentials = form.clearCredentials;
    if (revision) payload.revision = revision;
  }
  const auth = buildAuthFragment(form);
  if (auth) {
    payload.auth = auth;
  }
  if (form.scope === "public") {
    payload.accessPolicy = form.accessPolicy === "selected_creators" ? "selected_creators" : "all_creators";
    if (payload.accessPolicy === "selected_creators") {
      payload.grantedUserIds = [...form.grantedUserIds];
    }
  }
  return payload;
}

export function buildComfyUiProbePayload(
  form: ComfyUiInstanceFormState,
  existingInstanceId?: string,
): Record<string, unknown> {
  const payload: Record<string, unknown> = {
    scope: form.scope,
    endpointUrl: form.endpointUrl.trim(),
    authType: form.authType,
    clearCredentials: form.clearCredentials,
  };
  if (existingInstanceId) {
    payload.instanceId = existingInstanceId;
  }
  const auth = buildAuthFragment(form);
  if (auth) {
    payload.auth = auth;
  }
  return payload;
}

export async function listComfyUiInstances(): Promise<ComfyUiInstance[]> {
  const { data } = await axios.get<{ code: number; data: ComfyUiInstance[]; message?: string }>(
    "/api/comfyui/instances",
    { headers: noCacheHeaders },
  );
  if (data.code !== 200 || !Array.isArray(data.data)) {
    throw new Error(data.message || "读取 ComfyUI 实例失败");
  }
  return data.data;
}

export async function createComfyUiInstance(payload: Record<string, unknown>): Promise<ComfyUiInstance> {
  const { data } = await axios.post<{ code: number; data: ComfyUiInstance; message?: string }>(
    "/api/comfyui/instances",
    payload,
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "添加 ComfyUI 实例失败");
  }
  return data.data;
}

export async function updateComfyUiInstance(id: string, payload: Record<string, unknown>): Promise<ComfyUiInstance> {
  const { data } = await axios.put<{ code: number; data: ComfyUiInstance; message?: string }>(
    `/api/comfyui/instances/${encodeURIComponent(id)}`,
    payload,
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "更新 ComfyUI 实例失败");
  }
  return data.data;
}

export async function deleteComfyUiInstance(id: string): Promise<void> {
  const { data } = await axios.delete<{ code: number; message?: string }>(
    `/api/comfyui/instances/${encodeURIComponent(id)}`,
  );
  if (data.code !== 200) {
    throw new Error(data.message || "删除 ComfyUI 实例失败");
  }
}

export async function testComfyUiInstance(
  id: string,
): Promise<{ probe: ComfyUiProbeResult; instance: ComfyUiInstance }> {
  const { data } = await axios.post<{
    code: number;
    data: { probe: ComfyUiProbeResult; instance: ComfyUiInstance };
    message?: string;
  }>(`/api/comfyui/instances/${encodeURIComponent(id)}/test`, {}, { timeout: 20000 });
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "检测 ComfyUI 连接失败");
  }
  return data.data;
}

export async function testComfyUiConnection(payload: Record<string, unknown>): Promise<ComfyUiProbeResult> {
  const { data } = await axios.post<{ code: number; data: ComfyUiProbeResult; message?: string }>(
    "/api/comfyui/instances/test-connection",
    payload,
    { timeout: 20000 },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "检测 ComfyUI 连接失败");
  }
  return data.data;
}

export async function listAuthorizedComfyUiEndpoints(): Promise<ComfyUiAuthorizedEndpoint[]> {
  const { data } = await axios.get<{ code: number; data: ComfyUiAuthorizedEndpoint[]; message?: string }>(
    "/api/comfyui/authorized-endpoints",
    { headers: noCacheHeaders },
  );
  if (data.code !== 200 || !Array.isArray(data.data)) {
    throw new Error(data.message || "读取授权内网地址失败");
  }
  return data.data;
}

export async function addAuthorizedComfyUiEndpoint(
  endpointUrl: string,
  description: string,
): Promise<ComfyUiAuthorizedEndpoint> {
  const { data } = await axios.post<{ code: number; data: ComfyUiAuthorizedEndpoint; message?: string }>(
    "/api/comfyui/authorized-endpoints",
    { endpointUrl: endpointUrl.trim(), description: description.trim() || undefined },
  );
  if (data.code !== 200 || !data.data) {
    throw new Error(data.message || "添加授权内网地址失败");
  }
  return data.data;
}

export async function deleteAuthorizedComfyUiEndpoint(id: string): Promise<void> {
  const { data } = await axios.delete<{ code: number; message?: string }>(
    `/api/comfyui/authorized-endpoints/${encodeURIComponent(id)}`,
  );
  if (data.code !== 200) {
    throw new Error(data.message || "移除授权内网地址失败");
  }
}

export async function listActiveCreators(): Promise<CreatorOption[]> {
  const { data } = await axios.get<{ code: number; data: { items: CreatorOption[] }; message?: string }>(
    "/api/admin/users",
    { headers: noCacheHeaders, params: { status: "active", page: 1, pageSize: 100 } },
  );
  if (data.code !== 200 || !Array.isArray(data.data?.items)) {
    throw new Error(data.message || "读取创作者列表失败");
  }
  return data.data.items;
}
