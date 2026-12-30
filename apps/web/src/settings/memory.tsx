import { Button, TextArea } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import axios from "axios";
import { useRef, useState } from "react";
import { errorText, queryClient, request, useUser } from "../session";
import { PreferenceRow } from "./preferenceRow";
import { saveSettings, useSettings } from "./store";

type Snapshot = { content: string; revision: string };

export function Memory() {
  const personalization = useSettings().personalization as { memoryEnabled?: boolean } | undefined;
  const [error, setError] = useState("");

  async function toggle(memoryEnabled: boolean) {
    setError("");
    try {
      await saveSettings(current => ({
        personalization: { ...current.personalization as object, memoryEnabled },
      }));
    } catch (reason) {
      setError(errorText(reason));
    }
  }

  return <div className="grid gap-3 text-sm">
    <PreferenceRow label="启用个人记忆" description="助手会在后续对话中参考你的偏好。关闭后仍保留已保存的内容。"
      selected={personalization?.memoryEnabled !== false} onChange={value => void toggle(value)} />
    {error && <p role="alert" className="text-danger">{error}</p>}
    <DocumentEditor name="memory" title="个人记忆" />
    <DocumentEditor name="agents" title="AGENTS.md 行为准则" />
  </div>;
}

function DocumentEditor({ name, title }: { name: "memory" | "agents"; title: string }) {
  const key = ["personalization", useUser().id, name];
  const query = useQuery({
    queryKey: key,
    queryFn: ({ signal }) => request<Snapshot>({ url: "/api/settings/personalization/get", params: { document: name }, signal }),
    staleTime: Infinity,
    gcTime: 0,
  });
  const [draft, setDraft] = useState<string>();
  const input = useRef<HTMLTextAreaElement>(null);
  const [pending, setPending] = useState(false);
  const [confirm, setConfirm] = useState<"reload" | "delete">();
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");
  const [conflict, setConflict] = useState(false);
  const content = draft ?? query.data?.content ?? "";
  const dirty = draft !== undefined && draft !== query.data?.content;
  const busy = pending || query.isFetching;

  async function reload() {
    input.current?.focus({ preventScroll: true });
    setConfirm(undefined);
    setStatus("");
    const result = await query.refetch();
    if (!result.isSuccess) return;
    setError("");
    setConflict(false);
    setDraft(undefined);
  }

  async function save(value: string) {
    if (!query.data || busy || conflict) return;
    // 保存按钮即将禁用。让焦点留在当前文档，Esc 仍能触发弹窗的草稿保护。
    input.current?.focus({ preventScroll: true });
    setConfirm(undefined);
    setPending(true);
    setError("");
    setStatus("");
    try {
      const next = await request<Snapshot>({
        method: "PUT", url: "/api/settings/personalization/save",
        data: { document: name, content: value, revision: query.data.revision },
      });
      if (queryClient.getQueryData<Snapshot>(key)?.revision === query.data.revision) queryClient.setQueryData(key, next);
      setDraft(undefined);
      setStatus(title + (value ? "已保存" : "已清空"));
    } catch (reason) {
      if (axios.isAxiosError(reason) && reason.response?.status === 409) {
        setConflict(true);
        setError("内容已在其他位置修改，已保留本页草稿。请先复制草稿，再重新加载。");
      } else setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  return <section className="settings-card grid gap-2" data-unsaved={dirty || undefined}>
    <div className="flex items-center justify-between">
      <h3 className="font-semibold">{title}</h3>
      <span className="text-muted">{dirty && "未保存 · "}{content.length} / 20000</span>
    </div>
    <TextArea ref={input} fullWidth rows={4} maxLength={20000} aria-label={title + "内容"} value={content}
      disabled={!query.data} readOnly={busy} onChange={event => {
        setDraft(event.target.value);
        setConfirm(undefined);
        setStatus("");
      }} />
    {query.isError && <p role="alert" className="text-danger">{errorText(query.error)}</p>}
    {error && <p role="alert" className="text-danger">{error}</p>}
    {status && <p role="status">{status}</p>}
    <div className="flex items-center gap-2">
      {confirm ? <>
          <span className="mr-auto">{confirm === "delete" ? "将清空所有项目共用的" + title + "及该栏草稿，无法撤销。" : "将放弃「" + title + "」未保存的修改。"}</span>
        <Button variant="ghost" onPress={() => setConfirm(undefined)}>取消</Button>
        {confirm === "delete" ? <Button variant="danger" onPress={() => void save("")}>确认删除</Button>
          : <Button onPress={() => void reload()}>放弃修改并加载</Button>}
      </> : <>
        {name === "memory" && <Button variant="ghost" isDisabled={busy || conflict || !query.data?.content}
          onPress={() => setConfirm("delete")}>删除个人记忆</Button>}
        <Button className="ml-auto" variant="ghost" aria-label={"重新加载" + title} isDisabled={busy}
          onPress={() => dirty ? setConfirm("reload") : void reload()}>重新加载</Button>
        <Button aria-label={"保存" + title} isDisabled={busy || !query.data || !dirty || conflict}
          onPress={() => content.trim() ? void save(content) : setConfirm("delete")}>保存</Button>
      </>}
    </div>
  </section>;
}
