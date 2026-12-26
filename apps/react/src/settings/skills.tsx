import { Button, Input, Label, Switch } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useRef, useState } from "react";
import { useLocation } from "react-router-dom";
import { api, errorText, queryClient, request, useUser, type AuthUser } from "../session";
import { SkillFiles } from "./skillFiles";

type Skill = { name: string; displayName: string; description: string; enabled: boolean; scope: "personal" | "project" | "builtin" };
export type SkillTarget = { scope: "personal" } | { scope: "project"; projectId: number };
const personal = { scope: "personal" } as const;
const origins = { personal: "个人", project: "项目", builtin: "内置" };

export function Skills() {
  const { pathname, search } = useLocation();
  const id = Number(new URLSearchParams(search).get("projectId"));
  const projectId = pathname === "/workspace" && Number.isSafeInteger(id) && id > 0 ? id : undefined;
  return <SkillScope key={projectId} projectId={projectId} />;
}

function SkillScope({ projectId }: { projectId?: number }) {
  const [shared, setShared] = useState(false);
  const user = useUser();
  const project = useQuery({
    queryKey: ["skillProject", user.id, projectId],
    enabled: shared && !!projectId,
    queryFn: ({ signal }) => request<{ role: string }>({ url: "/api/workspaces/check", params: { projectId }, signal }),
  });
  const target: SkillTarget = shared && projectId ? { scope: "project", projectId } : personal;
  return <div className="grid gap-4 text-sm">
    {projectId && <Switch isSelected={shared} onChange={setShared}>
      <Switch.Content>
        <Label>当前项目技能</Label>
        <Switch.Control><Switch.Thumb /></Switch.Control>
      </Switch.Content>
    </Switch>}
    {shared && <p className="text-muted">在此安装的技能由当前项目成员共享。项目技能优先于同名个人和内置技能。</p>}
    {shared && project.isError ? <p role="alert">{errorText(project.error)}</p>
      : <SkillList key={target.scope} target={target} manager={["owner", "manager"].includes(project.data?.role ?? "")} />}
  </div>;
}

async function encodeSkill(file: File) {
  if (!file.size || file.size > 20 * 1024 * 1024) throw new Error("请选择非空且不超过 20 MB 的技能文件");
  if (!/\.(zip|md)$/i.test(file.name) || /\.agent\.zip$/i.test(file.name)) throw new Error("请选择 .zip 或 .md 技能文件");
  return new Promise<string>((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result).split(",")[1]);
    reader.onerror = () => reject(reader.error);
    reader.readAsDataURL(file);
  });
}

async function exportSkill(name: string, target: SkillTarget) {
  const { data } = await api.get<Blob>("/api/plugins/export", { params: { type: "skill", name, ...target }, responseType: "blob" });
  const link = document.createElement("a");
  link.href = URL.createObjectURL(data);
  link.download = name + ".zip";
  link.click();
  setTimeout(() => URL.revokeObjectURL(link.href), 60000);
}

function SkillList({ target, manager }: { target: SkillTarget; manager: boolean }) {
  const { id } = useUser();
  const file = useRef<HTMLInputElement>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const [editing, edit] = useState<Skill>();
  const [removing, confirm] = useState<string>();
  const [address, setAddress] = useState("");
  const list = useQuery({
    queryKey: ["skills", id, target],
    queryFn: ({ signal }) => request<Skill[]>({ url: "/api/skills/get", params: target, signal }),
  });
  function owner(skill: Skill) {
    return skill.scope === "project" ? target : personal;
  }

  async function run(action: () => Promise<unknown>) {
    setError("");
    setPending(true);
    try {
      await action();
      confirm(undefined);
      await queryClient.invalidateQueries({ queryKey: ["skills", id] });
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      setPending(false);
    }
  }

  async function install(selected?: File) {
    let payload;
    if (selected) {
      payload = { fileName: selected.name, base64: await encodeSkill(selected) };
      if (queryClient.getQueryData<AuthUser>(["session"])?.id !== id) throw new Error("账号已更改");
    } else {
      const url = new URL(address.trim());
      if (!["http:", "https:"].includes(url.protocol) || url.username || url.password) throw new Error("请输入有效的 HTTP(S) 技能包 URL");
      payload = { url: url.href };
    }
    await request({ method: "POST", url: "/api/skills/install", data: { ...target, ...payload } });
    if (!selected) setAddress("");
  }

  if (editing) return <SkillFiles name={editing.name} target={owner(editing)} readOnly={editing.scope === "builtin"} back={() => edit(undefined)} />;
  return <>
    <form className="flex gap-2" onSubmit={event => { event.preventDefault(); void run(() => install()); }}>
      <input type="file" hidden aria-label="本地技能文件" ref={file} accept=".md,.zip" onChange={event => {
        const selected = event.target.files?.[0];
        event.target.value = "";
        if (selected) void run(() => install(selected));
      }} />
      <Button isDisabled={pending} type="button" onPress={() => file.current?.click()}>安装本地技能</Button>
      <Input type="url" className="min-w-0 flex-1" placeholder="技能包 URL" aria-label="技能包 URL" maxLength={4096}
        value={address} onChange={event => setAddress(event.target.value)} />
      <Button isDisabled={pending || !address.trim()} type="submit" variant="secondary">从 URL 安装</Button>
    </form>
    {error && <p role="alert" className="text-danger">{error}</p>}
    {list.isPending && <p role="status">正在读取技能…</p>}
    {list.isError && <p role="alert">{errorText(list.error)} <Button onPress={() => void list.refetch()}>重试</Button></p>}
    {list.data?.map(skill => {
      const data = { name: skill.name, ...owner(skill) };
      const canManage = skill.scope !== "project" || manager;
      return <article key={skill.name} aria-label={skill.name} className="grid gap-2 border-t border-border pt-4">
        <h3 className="font-semibold">{skill.displayName || skill.name} <span className="font-normal text-muted">· {origins[skill.scope]}</span></h3>
        <p className="text-muted wrap-anywhere">{skill.description}</p>
        <div className="flex items-center gap-2">
          {removing === skill.name ? <>
            <span className="mr-auto">确定卸载该{origins[skill.scope]}技能及全部文件？</span>
            <Button isDisabled={pending} variant="ghost" onPress={() => confirm(undefined)}>取消</Button>
            <Button isDisabled={pending || !canManage} variant="danger"
              onPress={() => void run(() => request({ method: "DELETE", url: "/api/skills/uninstall", data }))}>确认卸载</Button>
          </> : <>
            <Switch className="mr-auto" isSelected={skill.enabled} isDisabled={pending || !canManage}
              onChange={enabled => void run(() => request({ method: "PUT", url: "/api/skills/setEnabled", data: { ...data, enabled } }))}>
              <Switch.Content><Label>启用</Label><Switch.Control><Switch.Thumb /></Switch.Control></Switch.Content>
            </Switch>
            <Button isDisabled={pending} variant="secondary" onPress={() => edit(skill)}>{skill.scope === "builtin" ? "查看" : "编辑"}</Button>
            <Button isDisabled={pending} variant="ghost" onPress={() => void run(() => exportSkill(skill.name, owner(skill)))}>导出</Button>
            {skill.scope !== "builtin" && <Button isDisabled={pending || !canManage} variant="ghost" onPress={() => confirm(skill.name)}>卸载</Button>}
          </>}
        </div>
      </article>;
    })}
  </>;
}
