import { beforeEach, describe, expect, it, vi } from "vitest";
import axios from "axios";
import {
  buildComfyUiInstancePayload,
  buildComfyUiProbePayload,
  formatAccessPolicySummary,
  getComfyUiStatusMeta,
  groupComfyUiInstances,
  listComfyUiInstances,
  testComfyUiInstance,
  type ComfyUiInstance,
  type ComfyUiInstanceFormState,
} from "@/components/settings/panels/mediaModel/comfyUiApi";

vi.mock("axios", () => ({
  default: {
    get: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    delete: vi.fn(),
    isAxiosError: vi.fn(() => false),
  },
}));

describe("ComfyUI 实例表单与连接状态逻辑", () => {
  beforeEach(() => {
    vi.clearAllMocks();
  });

  it("编辑实例未重填密钥时不覆盖原凭据，勾选清除时下发 clearCredentials", () => {
    const baseForm: ComfyUiInstanceFormState = {
      name: "工作室主实例",
      scope: "personal",
      endpointUrl: "http://127.0.0.1:8188",
      authType: "bearer",
      token: "",
      username: "",
      password: "",
      headerName: "",
      headerValue: "",
      clearCredentials: false,
      enabled: true,
      accessPolicy: "owner_only",
      grantedUserIds: [],
    };

    const keepSecret = buildComfyUiInstancePayload(baseForm, true, "rev-1");
    expect(keepSecret.auth).toBeUndefined();
    expect(keepSecret.clearCredentials).toBe(false);
    expect(keepSecret.revision).toBe("rev-1");

    const clearSecret = buildComfyUiInstancePayload({ ...baseForm, clearCredentials: true }, true, "rev-1");
    expect(clearSecret.clearCredentials).toBe(true);
    expect(clearSecret.auth).toBeUndefined();

    const updateSecret = buildComfyUiInstancePayload({ ...baseForm, token: "new-token-123" }, true, "rev-1");
    expect(updateSecret.auth).toEqual({ token: "new-token-123" });
  });

  it("构造公共实例与未保存连接探测载荷时保留权限配置与已有实例引用", () => {
    const publicForm: ComfyUiInstanceFormState = {
      name: "团队公共算力",
      scope: "public",
      endpointUrl: " http://192.168.1.50:8188 ",
      authType: "header",
      token: "",
      username: "",
      password: "",
      headerName: "X-API-Key",
      headerValue: "",
      clearCredentials: false,
      enabled: true,
      accessPolicy: "selected_creators",
      grantedUserIds: [2, 5],
    };

    const savePayload = buildComfyUiInstancePayload(publicForm, false);
    expect(savePayload.scope).toBe("public");
    expect(savePayload.endpointUrl).toBe("http://192.168.1.50:8188");
    expect(savePayload.accessPolicy).toBe("selected_creators");
    expect(savePayload.grantedUserIds).toEqual([2, 5]);
    expect(savePayload.auth).toEqual({ headerName: "X-API-Key" });

    const probePayload = buildComfyUiProbePayload(publicForm, "cui_existing");
    expect(probePayload.scope).toBe("public");
    expect(probePayload.instanceId).toBe("cui_existing");
    expect(probePayload.endpointUrl).toBe("http://192.168.1.50:8188");
    expect(probePayload.authType).toBe("header");
  });

  it("把五类连接状态映射为可理解的中文文案与标签类型", () => {
    expect(getComfyUiStatusMeta("reachable")).toEqual({ label: "已连通", type: "success" });
    expect(getComfyUiStatusMeta("auth_failed")).toEqual({ label: "认证失败", type: "danger" });
    expect(getComfyUiStatusMeta("endpoint_not_authorized")).toEqual({ label: "地址未授权", type: "warning" });
    expect(getComfyUiStatusMeta("offline")).toEqual({ label: "服务离线", type: "danger" });
    expect(getComfyUiStatusMeta("invalid_response")).toEqual({ label: "响应异常", type: "warning" });
    expect(getComfyUiStatusMeta(null)).toEqual({ label: "未检测", type: "info" });
  });

  it("按公共与个人分组实例并正确格式化授权摘要", () => {
    const publicAll = {
      id: "cui_pub",
      name: "公共实例",
      scope: "public",
      accessPolicy: "all_creators",
      grantedUserIds: [],
    } as unknown as ComfyUiInstance;
    const publicSelected = {
      id: "cui_pub2",
      name: "指定实例",
      scope: "public",
      accessPolicy: "selected_creators",
      grantedUserIds: [2, 3],
    } as unknown as ComfyUiInstance;
    const personal = {
      id: "cui_me",
      name: "我的实例",
      scope: "personal",
      accessPolicy: "owner_only",
    } as unknown as ComfyUiInstance;

    const grouped = groupComfyUiInstances([personal, publicAll, publicSelected]);
    expect(grouped.publicInstances.map((each) => each.id)).toEqual(["cui_pub", "cui_pub2"]);
    expect(grouped.personalInstances.map((each) => each.id)).toEqual(["cui_me"]);
    expect(formatAccessPolicySummary(publicAll)).toBe("全部创作者可用");
    expect(formatAccessPolicySummary(publicSelected)).toBe("指定 2 位创作者");
    expect(formatAccessPolicySummary(personal)).toBe("仅本人可用");
  });

  it("调用后端列表与连接检测接口并解包数据", async () => {
    vi.mocked(axios.get).mockResolvedValueOnce({ data: { code: 200, data: [{ id: "cui_1", name: "测试" }] } });
    const list = await listComfyUiInstances();
    expect(axios.get).toHaveBeenCalledWith("/api/comfyui/instances", { headers: { "Cache-Control": "no-cache" } });
    expect(list).toHaveLength(1);

    vi.mocked(axios.post).mockResolvedValueOnce({
      data: {
        code: 200,
        data: {
          probe: { status: "reachable", reachable: true, message: "连接正常" },
          instance: { id: "cui_1", lastCheckStatus: "reachable" },
        },
      },
    });
    const result = await testComfyUiInstance("cui_1");
    expect(axios.post).toHaveBeenCalledWith("/api/comfyui/instances/cui_1/test", {}, { timeout: 20000 });
    expect(result.probe.reachable).toBe(true);
    expect(result.instance.id).toBe("cui_1");
  });
});
