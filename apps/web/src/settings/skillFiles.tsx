import { Button, Input, TextArea } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useState } from "react";
import { errorText, queryClient, request, useUser } from "../session";
import type { SkillTarget } from "./skills";

type Props = { name: string; target: SkillTarget; readOnly: boolean; back: () => void };

export function SkillFiles({ name, target, readOnly, back }: Props) {
  const { id } = useUser();
  const params = { name, ...target };
  const [selected, select] = useState<string>();
  const [draft, setDraft] = useState<string>();
  const [pending, setPending] = useState(false);
  const [status, setStatus] = useState("");
  const [error, setError] = useState("");
  const [destination, setDestination] = useState("");
  const [discard, setDiscard] = useState<() => void>();
  const list = useQuery({
    queryKey: ["skillFiles", id, params],
    queryFn: ({ signal }) => request<{ mainPath: string; files: string[] }>({ url: "/api/skills/list", params, signal }),
    gcTime: 0,
  });
  const path = selected ?? list.data?.mainPath;
  const location = path === list.data?.mainPath ? params : { ...params, path };
  const file = useQuery({
    queryKey: ["skillContent", id, location],
    enabled: !!path,
    queryFn: ({ signal }) => request<{ content: string }>({ url: "/api/skills/read", params: location, signal }),
    staleTime: Infinity,
    gcTime: 0,
  });
  const dirty = draft !== undefined && draft !== file.data?.content;
  const auxiliary = !!path && path !== list.data?.mainPath;
  const others = list.data?.files.filter(item => item !== list.data?.mainPath) ?? [];
  const index = path ? others.indexOf(path) : -1;

  function navigate(action: () => void) {
    const proceed = () => {
      setDraft(undefined);
      setDiscard(undefined);
      setStatus("");
      setError("");
      action();
    };
    if (dirty) setDiscard(() => proceed);
    else proceed();
  }

  async function change(action: "save" | "create" | "move" | "order", offset = 0) {
    setPending(true);
    setError("");
    setStatus("");
    try {
      const next = destination.trim();
      const order = [...others];
      if (action === "order") [order[index], order[index + offset]] = [order[index + offset], order[index]];
      const data = {
        save: { ...location, content: draft },
        create: { ...params, path: next },
        move: { ...params, path, target: next },
        order: { ...params, order },
      }[action];
      await request({ method: action === "create" ? "POST" : "PUT", url: "/api/skills/" + action, data });
      if (action === "save") {
        await file.refetch({ throwOnError: true });
        setDraft(undefined);
        setStatus("文件已保存");
        await queryClient.invalidateQueries({ queryKey: ["skills", id] });
      } else {
        await list.refetch({ throwOnError: true });
        if (action !== "order") {
          select(next);
          setDraft(undefined);
          setDestination("");
        }
      }
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  return <>
    <div className="flex items-center justify-between">
      <h3 className="font-semibold">{name} · {readOnly ? "内置只读" : target.scope === "personal" ? "个人" : "项目共享"}</h3>
      <Button variant="ghost" isDisabled={pending} onPress={() => navigate(back)}>返回技能列表</Button>
    </div>
    {list.isError && <p role="alert">{errorText(list.error)} <Button onPress={() => void list.refetch()}>重试</Button></p>}
    <div className="grid grid-cols-[180px_minmax(0,1fr)] gap-4">
      <nav aria-label="技能文件" className="grid max-h-80 grid-cols-1 content-start gap-1 overflow-auto">
        {list.data?.files.map(item => <Button key={item} variant={path === item ? "secondary" : "ghost"} isDisabled={pending}
          fullWidth className="min-w-0 justify-start" onPress={() => navigate(() => select(item))}>
          <span className="truncate" title={item}>{item}</span>
        </Button>)}
      </nav>
      <div className="grid gap-2">
        <p className="wrap-anywhere" data-unsaved={dirty || undefined}>{path}{dirty && " · 未保存"}</p>
        <TextArea aria-label="技能文件内容" rows={12} fullWidth value={draft ?? file.data?.content ?? ""}
          readOnly={readOnly || pending || !file.data} onChange={event => {
            setDraft(event.target.value);
            setDiscard(undefined);
            setStatus("");
          }} />
        {file.isError && <p role="alert">{errorText(file.error)}</p>}
        <div className="flex justify-end gap-2">
          <Button variant="ghost" isDisabled={pending || !path} onPress={() => navigate(() => void file.refetch())}>重新加载</Button>
          {!readOnly && <Button isDisabled={!dirty || pending || !file.data} onPress={() => void change("save")}>保存文件</Button>}
        </div>
      </div>
    </div>
    {discard && <div className="flex items-center gap-3">
      即将放弃当前文件未保存的修改。
      <Button variant="ghost" onPress={() => setDiscard(undefined)}>继续编辑</Button>
      <Button variant="danger" onPress={discard}>放弃修改</Button>
    </div>}
    {error && <p role="alert" className="text-danger">{error}</p>}
    {status && <p role="status">{status}</p>}
    {!readOnly && <div className="flex items-center gap-2">
      <Input className="min-w-0 flex-1" aria-label="附属文件路径" placeholder="如 references/镜头.md" value={destination}
        onChange={event => setDestination(event.target.value)} />
      <Button variant="secondary" isDisabled={pending || dirty || !destination.trim()} onPress={() => void change("create")}>新建文件</Button>
      {auxiliary && <>
        <Button variant="secondary" isDisabled={pending || dirty || !destination.trim()} onPress={() => void change("move")}>移动到此路径</Button>
        <Button variant="ghost" isDisabled={pending || index < 1} onPress={() => void change("order", -1)}>上移</Button>
        <Button variant="ghost" isDisabled={pending || index < 0 || index === others.length - 1} onPress={() => void change("order", 1)}>下移</Button>
      </>}
    </div>}
  </>;
}
