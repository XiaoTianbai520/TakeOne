// @vitest-environment jsdom
import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AccountMenu, CanvasMoreMenu } from "@/canvas/actionsMenu";

const { logoutMock } = vi.hoisted(() => ({ logoutMock: vi.fn() }));

vi.mock("@/session", () => ({
  errorText: (err: unknown) => (err instanceof Error ? err.message : String(err)),
  logout: logoutMock,
  request: vi.fn().mockResolvedValue({ items: [], total: 0, page: 0, size: 36 }),
  useUser: () => ({ id: 1, username: "smoke", nickname: "林晓", role: "user", status: "active", helloCompleted: true }),
}));

vi.mock("@/projects", () => ({
  useProjects: () => ({ data: [] }),
}));

function renderWithQuery(node: React.ReactNode) {
  const client = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(<QueryClientProvider client={client}>{node}</QueryClientProvider>);
}

describe("画布更多操作与账号菜单", () => {
  afterEach(() => {
    cleanup();
    logoutMock.mockReset();
  });

  it("「更多操作」仅提供「复制画布」和「自动整理画布」，不包含已移除入口", async () => {
    const onDuplicate = vi.fn();
    const onArrange = vi.fn();
    renderWithQuery(
      <CanvasMoreMenu busy={false} canArrange onDuplicate={onDuplicate} onArrange={onArrange} />,
    );

    fireEvent.click(screen.getByRole("button", { name: "更多操作" }));
    const dup = await screen.findByRole("menuitem", { name: "复制画布" });
    const arrange = await screen.findByRole("menuitem", { name: "自动整理画布" });

    expect(screen.queryByRole("menuitem", { name: /查看项目文件/ })).toBeNull();
    expect(screen.queryByRole("menuitem", { name: /查看空白画布/ })).toBeNull();
    expect(screen.queryByRole("menuitem", { name: /我保存的/ })).toBeNull();

    fireEvent.click(dup);
    expect(onDuplicate).toHaveBeenCalledTimes(1);

    fireEvent.click(screen.getByRole("button", { name: "更多操作" }));
    fireEvent.click(await screen.findByRole("menuitem", { name: "自动整理画布" }));
    expect(onArrange).toHaveBeenCalledTimes(1);
    expect(arrange).toBeTruthy();
  });

  it("「账号菜单」可打开素材库的「我保存的」标签页", async () => {
    const onLeaveHome = vi.fn();
    renderWithQuery(<AccountMenu projectId={42} onLeaveHome={onLeaveHome} />);

    fireEvent.click(screen.getByRole("button", { name: "账号菜单" }));
    fireEvent.click(await screen.findByRole("menuitem", { name: "我保存的" }));

    const dialog = await screen.findByRole("dialog", { name: "素材库" });
    expect(dialog).toBeTruthy();
    const savedTab = screen.getByRole("button", { name: "我保存的" });
    expect(savedTab.getAttribute("aria-pressed")).toBe("true");
  });
});
