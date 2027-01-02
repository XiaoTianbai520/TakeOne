import { Button, Input, Label, Switch, Tabs } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { useRef, useState } from "react";
import { useLocation } from "react-router-dom";
import { useProjects } from "../projects";
import { api, errorText, queryClient, request, useUser, type AuthUser } from "../session";
import { SkillFiles } from "./skillFiles";
import { confirmDiscardSkill } from "./unsaved";

type Skill = { name: string; version?: string; displayName: string; description: string; enabled: boolean; scope: "personal" | "project" | "builtin" };
export type SkillTarget = { scope: "builtin" | "personal" } | { scope: "project"; projectId: number };
const origins = { personal: "个人", project: "项目", builtin: "内置" };

export default function Skills() {
  const { pathname, search } = useLocation();
  const id = Number(new URLSearchParams(search).get("projectId"));
  const projectId = pathname === "/workspace" && Number.isSafeInteger(id) && id > 0 ? id : undefined;
  return <SkillScope key={projectId} projectId={projectId} />;
}

function SkillScope({ projectId }: { projectId?: number }) {
  const projects = useProjects();
  const project = projects.data?.find(item => item.id === projectId);
  const tabs = useRef<HTMLDivElement>(null);
  const [scope, setScope] = useState("builtin");
  return <Tabs ref={tabs} aria-label="技能来源" selectedKey={scope} onSelectionChange={key => {
    if (key !== scope && confirmDiscardSkill(tabs.current)) setScope(String(key));
  }}>
    <Tabs.ListContainer>
      <Tabs.List aria-label="技能来源">
        <Tabs.Tab id="builtin">内置技能<Tabs.Indicator /></Tabs.Tab>
        <Tabs.Tab id="personal">个人技能<Tabs.Indicator /></Tabs.Tab>
        {projectId && <Tabs.Tab id="project">当前项目技能<Tabs.Indicator /></Tabs.Tab>}
      </Tabs.List>
    </Tabs.ListContainer>
    <Tabs.Panel id="builtin" className="pt-4">
      <SkillList target={{ scope: "builtin" }} />
    </Tabs.Panel>
    <Tabs.Panel id="personal" className="pt-4">
      <SkillList target={{ scope: "personal" }} />
    </Tabs.Panel>
    {projectId && <Tabs.Panel id="project" className="pt-4">
      {projects.isPending ? <p role="status">正在读取项目…</p> : !project ? <p role="alert">当前项目不可用</p>
        : <SkillList target={{ scope: "project", projectId }} manager={project.role === "owner" || project.role === "manager"} />}
    </Tabs.Panel>}
  </Tabs>;
}

const guidance = {
  builtin: "开关对全站所有账号生效。停用后，助手将无法加载该技能，管理员仍可查看和导出文件。",
  personal: "仅你自己的助手可以使用这些技能。同名时，个人技能优先于内置技能。",
  project: "仅加入本项目的系统管理员可以使用这些技能。同名时，项目技能优先于个人和内置技能。",
};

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

function SkillList({ target, manager = false }: { target: SkillTarget; manager?: boolean }) {
  const builtin = target.scope === "builtin";
  const { id } = useUser();
  const file = useRef<HTMLInputElement>(null);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState("");
  const [editing, edit] = useState<Skill>();
  const [removing, confirm] = useState<string>();
  const [address, setAddress] = useState("");
  const list = useQuery({
    queryKey: ["skills", id, target],
    gcTime: 0,
    queryFn: ({ signal }) => request<Skill[]>({ url: "/api/skills/get", params: target, signal }),
  });

  async function run(action: () => Promise<unknown>, refresh = true) {
    setError("");
    setPending(true);
    try {
      await action();
      confirm(undefined);
    } catch (reason) {
      setError(errorText(reason));
    } finally {
      // 写入后即使回执丢失，也要先读回实际的全站开关状态。
      if (refresh) await queryClient.invalidateQueries({ queryKey: ["skills", id] });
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

  if (editing) return <div className="grid gap-4 text-sm">
    <SkillFiles name={editing.name} target={target} readOnly={builtin} back={() => edit(undefined)} />
  </div>;
  return <div className="grid gap-4 text-sm">
    <p className="text-muted">{guidance[target.scope]}</p>
    {!builtin && <form className="flex gap-2" onSubmit={event => { event.preventDefault(); void run(() => install()); }}>
      <input type="file" hidden aria-label="本地技能文件" ref={file} accept=".md,.zip" onChange={event => {
        const selected = event.target.files?.[0];
        event.target.value = "";
        if (selected) void run(() => install(selected));
      }} />
      <Button isDisabled={pending} type="button" onPress={() => file.current?.click()}>安装本地技能</Button>
      <Input type="url" className="min-w-0 flex-1" placeholder="技能包 URL" aria-label="技能包 URL" maxLength={4096}
        value={address} onChange={event => setAddress(event.target.value)} />
      <Button isDisabled={pending || !address.trim()} type="submit" variant="secondary">从 URL 安装</Button>
    </form>}
    {error && <p role="alert" className="text-danger">{error}</p>}
    {list.isPending && <p role="status">正在读取技能…</p>}
    {list.isError && <p role="alert">技能状态未确认。{errorText(list.error)} <Button onPress={() => void list.refetch()}>重试</Button></p>}
    {list.data?.length === 0 && <p className="text-muted">暂无{origins[target.scope]}技能</p>}
    {list.data?.map(skill => {
      const data = { name: skill.name, ...target };
      const canManage = skill.scope !== "project" || manager;
      return <article key={skill.name} aria-label={skill.name} className="settings-card grid min-w-0 gap-2">
        <h3 className="font-semibold wrap-anywhere">{skill.displayName || skill.name}
          <span className="font-normal text-muted">
            {skill.displayName && skill.displayName !== skill.name && " · " + skill.name}
            {skill.version && " · v" + skill.version}
          </span>
        </h3>
        <p className="text-muted wrap-anywhere">{skill.description}</p>
        <div className="flex items-center gap-2">
          {removing === skill.name ? <>
            <span className="mr-auto">确定卸载该{origins[skill.scope]}技能及全部文件？</span>
            <Button isDisabled={pending} variant="ghost" onPress={() => confirm(undefined)}>取消</Button>
            <Button isDisabled={pending || !canManage} variant="danger"
              onPress={() => void run(() => request({ method: "DELETE", url: "/api/skills/uninstall", data }))}>确认卸载</Button>
          </> : <>
            <Switch className="mr-auto" isSelected={skill.enabled} aria-label={(builtin ? "全站启用 " : "启用 ") + skill.name} isDisabled={pending || list.isError || !canManage}
              onChange={enabled => void run(() => request({ method: "PUT", url: "/api/skills/setEnabled", data: { ...data, enabled } }))}>
              <Switch.Content><Label>{builtin ? "全站启用" : "启用"}</Label><Switch.Control><Switch.Thumb /></Switch.Control></Switch.Content>
            </Switch>
            <Button isDisabled={pending} variant="secondary" onPress={() => edit(skill)}>{builtin ? "查看" : "编辑"}</Button>
            <Button isDisabled={pending} variant="ghost" onPress={() => void run(() => exportSkill(skill.name, target), false)}>导出</Button>
            {!builtin && <Button isDisabled={pending || !canManage} variant="ghost" onPress={() => confirm(skill.name)}>卸载</Button>}
          </>}
        </div>
      </article>;
    })}
  </div>;
}
