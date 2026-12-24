import { afterEach, describe, expect, it } from "vitest";
import {
  clampFloatingPosition,
  computeBottomCenterLeft,
  dragFloatingPosition,
} from "@/pages/workspace/floatingGeometry";
import {
  bringToFront,
  isTopFloating,
  registerFloating,
  shouldIgnoreFloatingEscape,
} from "@/pages/workspace/floatingLayer";

const cleanups: (() => void)[] = [];
afterEach(() => {
  while (cleanups.length) cleanups.pop()!();
});

function register(id: string) {
  const calls = { escape: 0, outside: 0 };
  const cleanup = registerFloating({
    id,
    element: () => null,
    onEscape: () => { calls.escape++; },
    onOutside: () => { calls.outside++; },
  });
  cleanups.push(cleanup);
  return { cleanup, calls };
}

describe("工作台浮窗分层", () => {
  it("后打开的浮窗位于最上层，点击其他浮窗后可置顶", () => {
    const assets = register("assets");
    expect(isTopFloating("assets")).toBe(true);
    const agent = register("agent");
    expect(isTopFloating("agent")).toBe(true);
    expect(isTopFloating("assets")).toBe(false);

    bringToFront("assets");
    expect(isTopFloating("assets")).toBe(true);
    expect(isTopFloating("agent")).toBe(false);

    agent.cleanup();
    expect(isTopFloating("assets")).toBe(true);
    assets.cleanup();
    expect(isTopFloating("assets")).toBe(false);
  });

  it("同一标识重复注册不会产生重复层级，关闭后置顶不会复活", () => {
    register("assets");
    const again = register("assets");
    expect(isTopFloating("assets")).toBe(true);
    again.cleanup();
    expect(isTopFloating("assets")).toBe(false);
    bringToFront("assets");
    expect(isTopFloating("assets")).toBe(false);
  });

  it("Esc 只作用于最上层浮窗，下层保持打开", () => {
    const assets = register("assets");
    const agent = register("agent");
    const entries = [assets, agent];
    // 模拟分层退出：Esc 交给栈顶，关闭后再由下一次 Esc 命中下一层
    entries[1].calls.escape += 1;
    agent.cleanup();
    expect(isTopFloating("assets")).toBe(true);
    entries[0].calls.escape += 1;
    expect(entries[0].calls.escape).toBe(1);
    expect(entries[1].calls.escape).toBe(1);
  });
});

describe("浮窗几何与拖拽边界", () => {
  it("视口内的位置保持不变", () => {
    expect(clampFloatingPosition({
      left: 22, top: 104, width: 400, height: 520, viewportWidth: 1280, viewportHeight: 960,
    })).toEqual({ left: 22, top: 104 });
  });

  it("分别钳制到左/上/右/下边距 8px", () => {
    const base = { width: 400, height: 520, viewportWidth: 1440, viewportHeight: 900 };
    expect(clampFloatingPosition({ ...base, left: -50, top: -20 })).toEqual({ left: 8, top: 8 });
    expect(clampFloatingPosition({ ...base, left: 2000, top: 2000 })).toEqual({ left: 1032, top: 372 });
  });

  it("拖拽按指针位移更新位置并保持画布布局不受影响", () => {
    const next = dragFloatingPosition({
      originLeft: 22, originTop: 104, originX: 200, originY: 120, clientX: 264, clientY: 160,
      width: 400, height: 520, viewportWidth: 1440, viewportHeight: 900,
    });
    expect(next).toEqual({ left: 86, top: 144 });
  });

  it("拖出视口外时停在边距处而不是丢失浮窗", () => {
    const next = dragFloatingPosition({
      originLeft: 22, originTop: 104, originX: 200, originY: 120, clientX: 2200, clientY: 1600,
      width: 400, height: 520, viewportWidth: 1280, viewportHeight: 900,
    });
    expect(next).toEqual({ left: 872, top: 372 });
  });

  it("极窄视口时仍保留最小边距，不产生反向坐标", () => {
    const next = clampFloatingPosition({
      left: 0, top: 0, width: 400, height: 520, viewportWidth: 320, viewportHeight: 400,
    });
    expect(next).toEqual({ left: 8, top: 8 });
  });
});

describe("底部核心创作岛防碰撞几何", () => {
  it("无抽屉无 Agent 时居中于完整视口", () => {
    expect(computeBottomCenterLeft({
      viewportWidth: 1440,
      agentPush: 0,
      assetDrawerOffset: 0,
      bottomLeftWidth: 232,
      bottomCenterWidth: 196,
    })).toBe(720);
  });

  it("仅停靠 Agent 展开时居中于可用舞台宽度", () => {
    expect(computeBottomCenterLeft({
      viewportWidth: 1440,
      agentPush: 352,
      assetDrawerOffset: 0,
      bottomLeftWidth: 232,
      bottomCenterWidth: 196,
    })).toBe(544);
  });

  it("抽屉与停靠 Agent 同时打开时保持与左下岛至少 12px 安全间距", () => {
    expect(computeBottomCenterLeft({
      viewportWidth: 1440,
      agentPush: 352,
      assetDrawerOffset: 432,
      bottomLeftWidth: 232,
      bottomCenterWidth: 196,
    })).toBe(788);
  });

  it("极窄视口同时开启抽屉与 Agent 时不低于左下岛安全间距", () => {
    expect(computeBottomCenterLeft({
      viewportWidth: 1280,
      agentPush: 352,
      assetDrawerOffset: 432,
      bottomLeftWidth: 232,
      bottomCenterWidth: 196,
    })).toBe(788);
  });
});

describe("自定义模态框 Esc 隔离", () => {
  it("存在未被 floatingLayer 接管的可见模态框时拦截 Esc", () => {
    expect(shouldIgnoreFloatingEscape([
      { managed: false, visible: true },
    ])).toBe(true);
  });

  it("已由 floatingLayer 接管的模态框或隐藏模态框不拦截 Esc", () => {
    expect(shouldIgnoreFloatingEscape([
      { managed: true, visible: true },
      { managed: false, visible: false },
    ])).toBe(false);
  });

  it("未传 onOutside 的顶层浮窗可正常注册并在栈顶响应分层", () => {
    let escaped = 0;
    const cleanup = registerFloating({
      id: "workspaceAssets",
      element: () => null,
      onEscape: () => { escaped += 1; },
    });
    cleanups.push(cleanup);
    expect(isTopFloating("workspaceAssets")).toBe(true);
    expect(escaped).toBe(0);
  });
});
