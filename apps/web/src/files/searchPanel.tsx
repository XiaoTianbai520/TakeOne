import { Button, Checkbox, Input, Label } from "@heroui/react";
import { useEffect, useRef, useState } from "react";
import type { ProjectFiles } from "../canvas/files";
import { previewKey } from "../markdown/draft";
import { errorText, queryClient } from "../session";
import { useProjectOpener } from "./context";
import { replaceMatches, search, type Result } from "./search";

type Props = { files: ProjectFiles; lock: (locked: boolean) => void };

export function SearchPanel({ files, lock }: Props) {
  const { openFile } = useProjectOpener();
  const [query, setQuery] = useState("");
  const [sensitive, setSensitive] = useState(false);
  const [replacement, setReplacement] = useState("");
  const [preview, setPreview] = useState(false);
  const [busy, setBusy] = useState<"search" | "replace">();
  const [rows, setRows] = useState<Result[]>([]);
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");
  const operation = useRef<AbortController>(null);
  useEffect(() => () => operation.current?.abort(), []);
  const selected = rows.filter((row) => row.selected);
  const count = (items: Result[]) => items.reduce((total, row) => total + row.matches.length, 0);

  function reset() {
    setRows([]);
    setStatus("");
    setError("");
    setPreview(false);
  }
  async function run() {
    if (!query || busy) return;
    reset();
    setBusy("search");
    const controller = (operation.current = new AbortController());
    try {
      const { rows, errors, limited, skipped } = await search(files, controller.signal, query, sensitive);
      controller.signal.throwIfAborted();
      setRows(rows);
      setStatus(
        rows.length +
          " 个文件，" +
          count(rows) +
          " 处匹配" +
          (limited ? " · 已达上限，仅列出部分结果" : "") +
          (skipped ? " · 跳过 " + skipped + " 个过大或二进制文件" : ""),
      );
      if (errors.length) setError("部分文件读取失败 · " + errors.slice(0, 3).join("，"));
    } catch (reason) {
      if (controller.signal.aborted) setStatus("已取消搜索");
      else setError(errorText(reason));
    } finally {
      setBusy(undefined);
    }
  }
  function update(row: Result, patch: Partial<Result>) {
    setRows((current) => current.map((item) => (item === row ? { ...row, ...patch } : item)));
  }
  async function replace() {
    if (busy || !preview) return;
    const controller = (operation.current = new AbortController());
    setBusy("replace");
    lock(true);
    let saved = 0;
    let failed = 0;
    try {
      for (const row of selected) {
        if (controller.signal.aborted) break;
        try {
          const text = replaceMatches(row, replacement);
          if (text !== row.snapshot.text) await files.writeTextSnapshot(row.path, text, row.snapshot);
          void queryClient.invalidateQueries({ queryKey: previewKey(files, row.path) });
          update(row, { saved: true, selected: false, error: undefined });
          saved++;
        } catch (reason) {
          failed++;
          update(row, { error: files.isRevisionConflict(reason) ? "版本冲突，已保留原文件，请重新搜索" : errorText(reason) });
        }
      }
      setStatus(
        "已处理 " + saved + " 个文件，失败 " + failed + " 个，未处理 " + (selected.length - saved - failed) + " 个。请重新搜索查看最新内容。",
      );
    } finally {
      lock(false);
      setBusy(undefined);
      setPreview(false);
    }
  }
  return (
    <>
      <form
        className="flex items-center gap-3"
        onSubmit={(event) => {
          event.preventDefault();
          void run();
        }}>
        <Input
          autoFocus
          className="min-w-0 flex-1"
          aria-label="查找文本"
          placeholder="查找文本"
          value={query}
          disabled={!!busy}
          onChange={(event) => {
            reset();
            setQuery(event.target.value);
          }}
        />
        <Checkbox
          isSelected={sensitive}
          isDisabled={!!busy}
          onChange={(value) => {
            reset();
            setSensitive(value);
          }}>
          <Checkbox.Content>
            <Checkbox.Control>
              <Checkbox.Indicator />
            </Checkbox.Control>
            <Label>区分大小写</Label>
          </Checkbox.Content>
        </Checkbox>
        {busy === "search" ? (
          <Button type="button" onPress={() => operation.current?.abort()}>
            取消搜索
          </Button>
        ) : (
          <Button type="submit" isDisabled={!query || !!busy}>
            搜索
          </Button>
        )}
      </form>
      <div className="flex gap-3">
        <Input
          className="min-w-0 flex-1"
          aria-label="替换文本"
          placeholder="替换为（留空表示删除）"
          value={replacement}
          readOnly={!!busy || preview}
          onChange={(event) => setReplacement(event.target.value)}
        />
        {preview ? (
          busy ? (
            <Button onPress={() => operation.current?.abort()}>停止后续替换</Button>
          ) : (
            <>
              <Button variant="ghost" onPress={() => setPreview(false)}>
                取消替换
              </Button>
              <Button onPress={() => void replace()}>确认替换</Button>
            </>
          )
        ) : (
          <Button variant="secondary" isDisabled={!selected.length || !!busy} onPress={() => setPreview(true)}>
            预览替换
          </Button>
        )}
      </div>
      {preview && (
        <div className="text-sm">
          <strong>
            替换 {selected.length} 个文件中的 {count(selected)} 处匹配？
          </strong>
          <p className="text-muted">逐份保存，冲突文件保留原文。停止或失败不会撤销已完成的替换。</p>
        </div>
      )}
      <p role="status" className="text-xs text-muted">
        {busy === "search"
          ? "正在搜索…"
          : busy
            ? "正在替换…"
            : status || "搜索已保存正文，跳过画布与媒体。每份最多 2 MiB，共 1000 份、20 MiB，最多显示 500 处。"}
      </p>
      {error && (
        <p role="alert" className="max-h-20 overflow-auto text-sm break-all text-danger">
          {error}
        </p>
      )}
      <div className="min-h-0 overflow-auto">
        {(preview ? selected : rows).map((row) => (
          <section key={row.path} className="mb-4">
            <div className="flex items-center gap-2 pb-1 text-sm">
              <Checkbox
                isSelected={row.selected}
                aria-label={"选择替换 " + row.path}
                isDisabled={preview || row.saved || row.incomplete}
                onChange={(selected) => update(row, { selected })}>
                <Checkbox.Content>
                  <Checkbox.Control>
                    <Checkbox.Indicator />
                  </Checkbox.Control>
                </Checkbox.Content>
              </Checkbox>
              <strong className="truncate">{row.path}</strong>
              {row.incomplete && <span>部分匹配，无法替换</span>}
              {row.saved && <span>已替换</span>}
              {row.error && (
                <span role="alert" className="text-danger">
                  {row.error}
                </span>
              )}
            </div>
            {!row.saved &&
              row.matches.map((m) => (
                <Button
                  key={m.start}
                  variant="ghost"
                  className="h-auto w-full justify-start py-2 text-left text-sm data-[disabled=true]:opacity-100"
                  aria-label={"打开 " + row.path + " 第 " + m.line + " 行第 " + m.column + " 列"}
                  isDisabled={preview}
                  onPress={() => openFile(row.path, { id: row.snapshot.fileId, revision: row.snapshot.revision, match: m })}>
                  <span className="shrink-0 text-xs text-muted">
                    {m.line} · {m.column}
                  </span>
                  <span className="break-all whitespace-pre-wrap">
                    {preview && "− "}
                    {m.before}
                    <mark className="rounded bg-foreground/15 text-foreground">{m.text}</mark>
                    {m.after}
                    {preview && (
                      <span className="block">
                        + {m.before}
                        <mark className="rounded bg-foreground text-background">{replacement}</mark>
                        {m.after}
                      </span>
                    )}
                  </span>
                </Button>
              ))}
          </section>
        ))}
      </div>
    </>
  );
}
