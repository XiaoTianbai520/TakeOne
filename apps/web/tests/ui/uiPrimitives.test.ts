import fs from "node:fs";
import path from "node:path";
import { effectScope, ref } from "vue";
import { afterEach, describe, expect, it, vi } from "vitest";
import { useLiquidSurface } from "@/components/ui/motionTokens";

function readSource(relativePath: string) {
  return fs.readFileSync(path.resolve(process.cwd(), relativePath), "utf-8");
}

describe("UI primitives accessibility & resource lifecycle", () => {
  afterEach(() => {
    vi.useRealTimers();
    vi.restoreAllMocks();
  });

  it("modelPickerButton declares focus-visible rings, listbox ARIA, and deduplicated modelKey", () => {
    const source = readSource("src/nodes/nodeCore/components/modelPickerButton.vue");
    expect(source).toContain('aria-haspopup="listbox"');
    expect(source).toContain(':aria-controls="open ? listboxId : undefined"');
    expect(source).toContain("export function modelKey(");
    const focusVisibleCount = (source.match(/&:focus-visible\s*\{[\s\S]*?outline:\s*2px solid var\(--tf-accent\)/g) ?? []).length;
    expect(focusVisibleCount).toBeGreaterThanOrEqual(2);
    expect((source.match(/JSON\.stringify\(\[item\.providerId,\s*item\.modelId\]\)/g) ?? []).length).toBe(1);
  });

  it("springSegmented supports roving tabindex and arrow-key switching", () => {
    const source = readSource("src/components/ui/springSegmented.vue");
    expect(source).toContain(':tabindex="tabIndexFor(item.value, index)"');
    expect(source).toContain('@keydown="onOptionKeydown($event, index)"');
    expect(source).toContain("ArrowRight");
    expect(source).toContain("ArrowDown");
  });

  it("useLiquidSurface cleans up pending ripple timers on scope dispose", () => {
    vi.useFakeTimers();
    const removed: unknown[] = [];
    const appended: unknown[] = [];
    const fakeEl = {
      getBoundingClientRect: () => ({ left: 0, top: 0, width: 100, height: 40 }),
      style: { setProperty: vi.fn() },
      appendChild: (node: unknown) => appended.push(node),
      querySelectorAll: () => [{ remove: () => removed.push("query") }],
    } as unknown as HTMLElement;

    const fakeDoc = {
      createElement: () => ({
        className: "",
        style: {},
        remove: () => removed.push("timer"),
      }),
    };
    const fakeWin = {
      matchMedia: () => ({ matches: false }),
      requestAnimationFrame: () => 1,
      cancelAnimationFrame: vi.fn(),
      setTimeout: globalThis.setTimeout.bind(globalThis),
      clearTimeout: globalThis.clearTimeout.bind(globalThis),
    };

    vi.stubGlobal("document", fakeDoc);
    vi.stubGlobal("window", fakeWin);

    const scope = effectScope();
    const targetRef = ref<HTMLElement | undefined>(fakeEl);
    const surface = scope.run(() => useLiquidSurface(targetRef, { ripple: true }))!;

    surface.handlers.onPointerdown({ clientX: 20, clientY: 10 } as PointerEvent);
    expect(appended).toHaveLength(1);

    scope.stop();
    expect(removed).toEqual(["query"]);

    vi.advanceTimersByTime(1000);
    // Timer must have been cleared on dispose, so callback does not fire later
    expect(removed).toEqual(["query"]);
  });
});
