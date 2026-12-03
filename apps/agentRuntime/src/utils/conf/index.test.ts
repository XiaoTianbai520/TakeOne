import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import { mkdtemp, rm, mkdir, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

let dataDirectory: string;

beforeAll(async () => {
  dataDirectory = await mkdtemp(join(tmpdir(), "takeone-runtime-conf-"));
  process.env.TOONFLOW_DATA_DIR = dataDirectory;
});

afterAll(async () => {
  await rm(dataDirectory, { recursive: true, force: true });
  delete process.env.TOONFLOW_DATA_DIR;
});

async function writeSettings(userId: string, settings: Record<string, unknown>) {
  const directory = join(dataDirectory, "users", userId);
  await mkdir(directory, { recursive: true });
  await writeFile(join(directory, "settings.json"), JSON.stringify({ settings, toolConfigs: {}, disabledSkills: [] }));
}

describe("AsyncLocalStorage 用户配置缓存隔离", () => {
  test("不同 userId 的 conf 缓存互不串号", async () => {
    const conf = (await import("@/utils/conf")).default;
    const { runInRequestContext } = await import("@/utils/context");
    await writeSettings("101", { general: { theme: "dark" }, marker: "user-101" });
    await writeSettings("202", { general: { theme: "light" }, marker: "user-202" });
    const contextFor = (userId: string) => ({ userId, dataDirectory, sandbox: { roots: [] as string[] } });
    const readMarker = (userId: string) => runInRequestContext(contextFor(userId), () => conf.get("settings.marker"));
    expect(readMarker("101")).toBe("user-101");
    expect(readMarker("202")).toBe("user-202");
    // 交替读取与并发读取都不串号。
    expect(readMarker("101")).toBe("user-101");
    const [a, b] = await Promise.all([
      runInRequestContext(contextFor("101"), async () => { await Bun.sleep(5); return conf.get("settings.marker"); }),
      runInRequestContext(contextFor("202"), async () => { await Bun.sleep(1); return conf.get("settings.marker"); }),
    ]);
    expect(a).toBe("user-101");
    expect(b).toBe("user-202");
  });

  test("快照更新后按 revision 刷新且不跨用户污染", async () => {
    const conf = (await import("@/utils/conf")).default;
    const { runInRequestContext } = await import("@/utils/context");
    const contextFor = (userId: string) => ({ userId, dataDirectory, sandbox: { roots: [] as string[] } });
    await writeSettings("303", { marker: "v1" });
    expect(runInRequestContext(contextFor("303"), () => conf.get("settings.marker"))).toBe("v1");
    await writeSettings("303", { marker: "v2" });
    expect(runInRequestContext(contextFor("303"), () => conf.get("settings.marker"))).toBe("v2");
    // 其他用户不受影响。
    await writeSettings("404", { marker: "other" });
    expect(runInRequestContext(contextFor("404"), () => conf.get("settings.marker"))).toBe("other");
    expect(runInRequestContext(contextFor("303"), () => conf.get("settings.marker"))).toBe("v2");
  });

  test("媒体供应商源码按用户目录隔离", async () => {
    const { runInRequestContext } = await import("@/utils/context");
    const { getMediaProvider, listMediaProviders } = await import("@/media/provider");
    const sourceA = 'export default { id: "demo", label: "A 供应商", models: [{ id: "m1", label: "M1", type: "image" }] };';
    const sourceB = 'export default { id: "demo", label: "B 供应商", models: [{ id: "m2", label: "M2", type: "video" }] };';
    for (const [userId, source] of [["501", sourceA], ["502", sourceB]] as const) {
      const providers = join(dataDirectory, "users", userId, "providers");
      await mkdir(providers, { recursive: true });
      await writeFile(join(providers, "demo.ts"), source);
    }
    const contextFor = (userId: string) => ({ userId, dataDirectory, sandbox: { roots: [] as string[] } });
    const providerA = await runInRequestContext(contextFor("501"), () => getMediaProvider("demo"));
    const providerB = await runInRequestContext(contextFor("502"), () => getMediaProvider("demo"));
    expect(providerA.label).toBe("A 供应商");
    expect(providerB.label).toBe("B 供应商");
    expect(providerA.models[0].id).toBe("m1");
    expect(providerB.models[0].id).toBe("m2");
    const listA = await runInRequestContext(contextFor("501"), () => listMediaProviders());
    expect(listA.map(item => item.label)).toEqual(["A 供应商"]);
  });

  test("无可信用户时读取配置抛出 401", async () => {
    const conf = (await import("@/utils/conf")).default;
    expect(() => conf.get("settings.marker")).toThrow();
  });
});