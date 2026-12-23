import { describe, expect, it } from "vitest";
import {
  assetErrorCode,
  describeAssetError,
  isAssetConflictError,
  isPresignExpiredError,
} from "@/components/assetLibrary/assetErrors";
import { UploadTransportError } from "@/components/assetLibrary/uploadManager";

function httpError(status: number, message: string, code?: string) {
  return {
    response: {
      status,
      data: { code: status, message, data: code ? { code } : null },
    },
  };
}

describe("assetErrors", () => {
  it("读取服务端错误码", () => {
    expect(assetErrorCode(httpError(409, "版本冲突", "VERSION_CONFLICT"))).toBe("VERSION_CONFLICT");
    expect(assetErrorCode(httpError(409, "版本冲突"))).toBeNull();
    expect(assetErrorCode(new Error("x"))).toBeNull();
  });

  it("版本冲突给用户刷新提示", () => {
    const error = httpError(409, "版本冲突", "VERSION_CONFLICT");
    expect(isAssetConflictError(error)).toBe(true);
    expect(describeAssetError(error, "更新失败")).toContain("刷新");
  });

  it("优先展示服务端 message", () => {
    expect(describeAssetError(httpError(403, "无权访问该素材"), "加载失败")).toBe("无权访问该素材");
    expect(describeAssetError(new Error("网络异常"), "加载失败")).toBe("网络异常");
    expect(describeAssetError({}, "加载失败")).toBe("加载失败");
  });

  it("识别预签名过期错误", () => {
    expect(isPresignExpiredError(new UploadTransportError(403, "expired"))).toBe(true);
    expect(isPresignExpiredError(httpError(403, "AccessDenied"))).toBe(true);
    expect(isPresignExpiredError(httpError(500, "boom"))).toBe(false);
    expect(isPresignExpiredError(new UploadTransportError(400, "bad"))).toBe(false);
  });

  it("复制与主动更新错误给出可操作的中文提示", () => {
    expect(describeAssetError(httpError(409, "幂等键已用于不同的复制请求", "IDEMPOTENCY_KEY_CONFLICT"), "复制失败")).toBe(
      "本次操作编号已失效，请重试",
    );
    expect(describeAssetError(httpError(400, "x", "IDEMPOTENCY_KEY_REQUIRED"), "复制失败")).toContain("重新打开");
    expect(describeAssetError(httpError(400, "x", "INVALID_IDEMPOTENCY_KEY"), "复制失败")).toContain("重新打开");
    const unavailable = describeAssetError(httpError(409, "原件内容暂不可用，请稍后再试", "SOURCE_UNAVAILABLE"), "更新失败");
    expect(unavailable).toContain("原件暂不可用");
    expect(unavailable).toContain("副本保持不变");
    const sourceConflict = describeAssetError(httpError(409, "x", "SOURCE_VERSION_CONFLICT"), "更新失败");
    expect(sourceConflict).toContain("原件");
    expect(sourceConflict).toContain("重新确认");
    const targetGone = describeAssetError(httpError(409, "目标副本已不存在", "COPY_TARGET_GONE"), "更新失败");
    expect(targetGone).toContain("不存在");
    expect(targetGone).toContain("刷新");
    expect(describeAssetError(httpError(400, "x", "NOT_A_COPY"), "更新失败")).toContain("复制副本");
    expect(describeAssetError(httpError(400, "必须指定目标项目", "TARGET_PROJECT_REQUIRED"), "复制失败")).toBe("必须指定目标项目");
    expect(describeAssetError(httpError(400, "不能把项目素材复制到同一项目", "INVALID_TARGET_PROJECT"), "复制失败")).toBe(
      "不能把项目素材复制到同一项目",
    );
    expect(describeAssetError(httpError(400, "", "TARGET_PROJECT_REQUIRED"), "复制失败")).toContain("目标项目");
    expect(describeAssetError(httpError(400, "expectedVersion 必须为正整数", "INVALID_VERSION"), "更新失败")).toContain("版本");
    // 既有冲突文案保持稳定
    expect(describeAssetError(httpError(409, "x", "VERSION_CONFLICT"), "更新失败")).toBe("素材已被其他操作更新，请刷新后重试");
  });
});
