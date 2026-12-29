// @vitest-environment jsdom
import { cleanup, fireEvent, render, screen } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { Creation } from "@/creation";
import { SettingsContext } from "@/settings/store";

afterEach(cleanup);

it("创作区仅在可发送时响应 Ctrl 或 Command 加回车，输入法选字和长按不提交", () => {
  const submit = vi.fn();
  const form = (enabled: boolean) => <SettingsContext.Provider value={{ providers: [
    { id: "studio", label: "工作室", enabled, models: [{ id: "story", label: "剧本" }] },
  ] }}>
    <Creation active pending={false} submit={submit} />
  </SettingsContext.Provider>;
  const { rerender } = render(form(true));
  const prompt = screen.getByRole("textbox", { name: "创作描述" });
  expect(screen.queryByRole("button", { name: /创作项目|目标项目/ })).toBeNull();
  const enter = (modifiers = {}) => fireEvent.keyDown(prompt, { key: "Enter", ...modifiers });
  enter({ ctrlKey: true });
  fireEvent.change(prompt, { target: { value: "夜班列车" } });
  enter();
  enter({ ctrlKey: true, isComposing: true });
  enter({ ctrlKey: true, repeat: true });
  expect(submit).not.toHaveBeenCalled();
  enter({ ctrlKey: true });
  expect(submit).toHaveBeenCalledWith(expect.objectContaining({
    prompt: "夜班列车", providerId: "studio", modelId: "story",
  }));
  enter({ metaKey: true });
  expect(submit).toHaveBeenCalledTimes(2);
  rerender(form(false));
  enter({ metaKey: true });
  expect(submit).toHaveBeenCalledTimes(2);
});

it("只附文档时保持空提示词，正在创建时不重复发送", () => {
  const submit = vi.fn();
  const form = (pending: boolean) => <SettingsContext.Provider value={{ providers: [
    { id: "studio", label: "工作室", enabled: true, models: [{ id: "story", label: "剧本" }] },
  ] }}>
    <Creation active pending={pending} submit={submit} />
  </SettingsContext.Provider>;
  const { rerender, container } = render(form(false));
  const file = new File(["夜班列车"], "第一幕.md", { type: "text/markdown" });
  fireEvent.change(container.querySelector('input[type="file"]')!, { target: { files: [file] } });
  const prompt = screen.getByRole("textbox", { name: "创作描述" });
  fireEvent.keyDown(prompt, { key: "Enter", ctrlKey: true });
  expect(submit).toHaveBeenCalledWith(expect.objectContaining({
    prompt: "", enclosures: [expect.objectContaining({ kind: "privateMarkdownFile", file })],
  }));
  rerender(form(true));
  fireEvent.keyDown(prompt, { key: "Enter", ctrlKey: true });
  expect(submit).toHaveBeenCalledTimes(1);
});
