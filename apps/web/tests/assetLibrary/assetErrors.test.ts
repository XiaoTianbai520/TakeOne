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
});
