import { describe, expect, it } from "vitest";
import {
  ASSET_LIBRARY_DRAG_TYPE,
  readAssetDragPayload,
  writeAssetDragPayload,
} from "@/components/assetLibrary/assetDrag";

class FakeTransfer {
  private readonly store = new Map<string, string>();
  readonly types: string[] = [];

  setData(type: string, value: string): void {
    if (!this.store.has(type)) this.types.push(type);
    this.store.set(type, value);
  }

  getData(type: string): string {
    return this.store.get(type) ?? "";
  }
}

describe("素材库拖入画布的载荷", () => {
  it("写入素材标识、名称、MIME 与媒体类型", () => {
    const transfer = new FakeTransfer();
    writeAssetDragPayload(transfer, {
      id: "asset-1",
      name: "收藏.png",
      mimeType: "image/png",
      mediaType: "image",
    });
    expect(ASSET_LIBRARY_DRAG_TYPE).toBe("application/toonflow-library-asset");
    expect(transfer.types).toContain(ASSET_LIBRARY_DRAG_TYPE);
    expect(JSON.parse(transfer.getData(ASSET_LIBRARY_DRAG_TYPE))).toEqual({
      id: "asset-1",
      name: "收藏.png",
      mimeType: "image/png",
      mediaType: "image",
    });
    expect(readAssetDragPayload(transfer)).toEqual({
      id: "asset-1",
      name: "收藏.png",
      mimeType: "image/png",
      mediaType: "image",
    });
  });

  it("缺少或不完整的外部载荷返回 null，不抛出异常", () => {
    const transfer = new FakeTransfer();
    expect(readAssetDragPayload(transfer)).toBeNull();
    transfer.setData(ASSET_LIBRARY_DRAG_TYPE, "{not json");
    expect(readAssetDragPayload(transfer)).toBeNull();
    transfer.setData(ASSET_LIBRARY_DRAG_TYPE, JSON.stringify({ id: "a1", name: "x.png" }));
    expect(readAssetDragPayload(transfer)).toBeNull();
    transfer.setData(
      ASSET_LIBRARY_DRAG_TYPE,
      JSON.stringify({ id: "a1", name: "x.png", mimeType: "image/png", mediaType: "image" }),
    );
    expect(readAssetDragPayload(transfer)?.id).toBe("a1");
  });

  it("携带作用域与归属项目时原样往返，且旧载荷不会凭空获得作用域", () => {
    const transfer = new FakeTransfer();
    writeAssetDragPayload(transfer, {
      id: "p1",
      name: "个人角色.png",
      mimeType: "image/png",
      mediaType: "image",
      scope: "personal",
      projectId: null,
    });
    expect(readAssetDragPayload(transfer)).toEqual({
      id: "p1",
      name: "个人角色.png",
      mimeType: "image/png",
      mediaType: "image",
      scope: "personal",
      projectId: null,
    });
    writeAssetDragPayload(transfer, {
      id: "a1",
      name: "项目场景.png",
      mimeType: "image/png",
      mediaType: "image",
      scope: "project",
      projectId: 7,
    });
    expect(readAssetDragPayload(transfer)?.scope).toBe("project");
    expect(readAssetDragPayload(transfer)?.projectId).toBe(7);
    transfer.setData(
      ASSET_LIBRARY_DRAG_TYPE,
      JSON.stringify({ id: "old", name: "旧.png", mimeType: "image/png", mediaType: "image" }),
    );
    expect(readAssetDragPayload(transfer)).toEqual({ id: "old", name: "旧.png", mimeType: "image/png", mediaType: "image" });
  });

  it("忽略被篡改的作用域与非法项目 ID", () => {
    const transfer = new FakeTransfer();
    transfer.setData(
      ASSET_LIBRARY_DRAG_TYPE,
      JSON.stringify({ id: "a1", name: "x.png", mimeType: "image/png", mediaType: "image", scope: "admin", projectId: "7" }),
    );
    const payload = readAssetDragPayload(transfer);
    expect(payload?.id).toBe("a1");
    expect(payload?.scope).toBeUndefined();
    expect(payload?.projectId).toBeUndefined();
  });
});
