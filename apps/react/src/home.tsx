import { Creation } from "./creation";
import { stageCreation } from "./assistant/creation";
import type { Submission } from "./assistant/runtime";
import { Button, Input, Label, Modal, TextField } from "@heroui/react";
import { useMutation } from "@tanstack/react-query";
import { ChevronRight, Folder, FolderOpen, House, PanelLeftClose, PanelLeftOpen, Pencil, Plus, Trash2, Users } from "lucide-react";
import { useEffect, useState, type FormEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { LibraryButton } from "./library/dialog";
import { ProjectMembers } from "./projectMembers";
import { Brand } from "./brand";
import { LogoutButton } from "./logout";
import { projectsUrl, roleNames, useProjects, workspacePath, type Project } from "./projects";
import { errorText, queryClient, request, useUser } from "./session";
import { SettingsButton } from "./settings/dialog";

type ProjectAction = { type: "create"; input?: Submission } | { type: "rename" | "delete"; project: Project };

type Action = ProjectAction | { type: "members"; project: Project };

function Navigation({ all }: { all: boolean }) {
  const user = useUser();
  const navigate = useNavigate();
  const [compact, collapse] = useState(false);
  const Toggle = compact ? PanelLeftOpen : PanelLeftClose;
  const toggleLabel = compact ? "展开导航" : "收起导航";
  return <aside className={`flex shrink-0 flex-col gap-8 border-r border-border p-4 ${compact ? "w-18 items-center" : "w-56"}`}>
    <header className="flex items-center justify-between">
      {!compact && <Brand />}
      <Button variant="ghost" isIconOnly aria-label={toggleLabel} aria-expanded={!compact}
        onPress={() => collapse(!compact)}><Toggle size={18} /></Button>
    </header>
    <nav aria-label="主导航" className="grid gap-1">
      {[
        { name: "首页", Icon: House, active: !all, path: "/home" },
        { name: "项目", Icon: FolderOpen, active: all, path: "/home?view=projects" },
      ].map(({ name, Icon, active, path }) => <Button key={name} aria-label={name}
        aria-current={active ? "page" : undefined} variant={active ? "secondary" : "ghost"}
        isIconOnly={compact} fullWidth={!compact} className={compact ? "" : "justify-start rounded-xl"}
        onPress={() => navigate(path)}><Icon size={18} />{!compact && name}</Button>)}
      <LibraryButton compact={compact} />
    </nav>
    <div className="mt-auto flex flex-col items-start gap-2">
      <SettingsButton compact={compact} />
      <div className="flex w-full items-center gap-2 border-t border-border pt-4" title={user.username}>
        <span className="grid size-9 shrink-0 place-content-center rounded-full bg-default">{Array.from(user.nickname)[0]}</span>
        {!compact && <span className="truncate text-sm">{user.nickname}</span>}
      </div>
      <LogoutButton compact={compact} />
    </div>
  </aside>;
}

export function Home() {
  const user = useUser();
  const projects = useProjects();
  const [params] = useSearchParams();
  const all = params.get("view") === "projects";
  const [action, setAction] = useState<Action>();
  const [filter, setFilter] = useState("");
  const items = projects.data ?? [];
  const selected = action && action.type !== "create" ? items.find(p => p.id === action.project.id) : undefined;
  // 其他成员改名、转让或移除成员后，不能沿用旧项目和权限下的操作确认。
  useEffect(() => {
    if (!action || action.type === "create") return;
    if (!selected || (action.type !== "members" &&
      (action.project.role !== selected.role || action.project.name !== selected.name))) setAction(undefined);
  }, [action, selected]);
  const visible = all ? items.filter(p => p.name.toLowerCase().includes(filter.trim().toLowerCase())) : items.slice(0, 3);
  const navigate = useNavigate();
  function submit(input: Submission, projectId?: number) {
    if (!projectId) setAction({ type: "create", input });
    else void navigate(workspacePath(projectId), { state: stageCreation(user.id, projectId, input) });
  }
  const create = () => setAction({ type: "create" });
  return <div className="flex h-screen">
    <Navigation all={all} />
    <main className="min-w-0 flex-1 overflow-y-auto px-12">
      <div className="mx-auto max-w-6xl py-14">
        {!all && <h1 className="mt-[4vh] truncate text-center text-3xl font-semibold">欢迎回来，{user.nickname}</h1>}
        {!all && <Creation projects={items} submit={submit} />}
        <header className="mb-5 flex items-center gap-4">
          {all ? <>
            <h1 className="mr-auto text-2xl font-semibold">全部项目</h1>
            <Input className="w-60" aria-label="搜索项目" placeholder="搜索项目名称" value={filter} onChange={e => setFilter(e.target.value)} />
            <Button onPress={create}><Plus size={17} />空白项目</Button>
          </> : <>
            <h2 className="mr-auto text-lg font-semibold">最近项目</h2>
            <Link className="flex items-center gap-1 text-sm text-muted hover:text-foreground" to="/home?view=projects">
              查看全部<ChevronRight size={16} />
            </Link>
          </>}
        </header>
        {projects.isPending && <p role="status">正在读取项目…</p>}
        {projects.isError && <p role="alert">{errorText(projects.error)} <Button onPress={() => void projects.refetch()}>重试</Button></p>}
        <div className={all ? "divide-y divide-border border-y border-border" : "grid grid-cols-4 gap-4"}>
          {!all && <Button variant="outline" className="h-44 flex-col rounded-2xl border-dashed" fullWidth onPress={create}>
            <Plus />空白项目
          </Button>}
          {visible.map(project => <ProjectItem key={project.id} project={project} all={all} act={setAction} />)}
          {projects.isSuccess && all && !visible.length && <p className="py-12 text-center text-muted">
            {items.length ? "未找到匹配的项目" : "还没有项目，创建空白项目开始创作"}
          </p>}
        </div>
      </div>
    </main>
    {action?.type === "members" ? selected && <ProjectMembers key={selected.id} project={selected} close={() => setAction(undefined)} /> :
      action && <ProjectDialog action={action} close={() => setAction(undefined)} />}
  </div>;
}

function ProjectItem({ project, all, act }: { project: Project; all: boolean; act: (action: Action) => void }) {
  const { id, name, role, lastOpenedAt } = project;
  const time = lastOpenedAt ? new Date(lastOpenedAt).toLocaleDateString("zh-CN") : "尚未打开";
  return <article aria-label={name} className={all ? "flex items-center gap-2 py-4" :
    "relative flex h-44 flex-col rounded-2xl border border-border bg-surface p-4 hover:border-muted"}>
    <Link to={workspacePath(id)} aria-label={"打开项目 " + name}
      className={all ? "flex min-w-0 flex-1 items-center gap-4 hover:underline" : "flex flex-1 flex-col justify-between after:absolute after:inset-0"}>
      <Folder size={23} className="shrink-0" />
      <span title={name} className="truncate font-semibold">{name}</span>
    </Link>
    {all && <span className="w-40 truncate text-sm text-muted" title={project.ownerUsername}>所有者 · {project.ownerNickname}</span>}
    <div className={all ? "flex w-76 items-center gap-6 text-sm text-muted" : "mt-2 flex items-center gap-2 text-xs text-muted"}>
      <span className="flex items-center gap-1"><Users size={14} />{project.memberCount}</span>
      <span className="flex-1">{roleNames[role]}</span>
      <span>{time}</span>
    </div>
    <div className={all ? "flex w-28 justify-end" : "absolute top-3 right-3 flex"}>
      <Button size="sm" variant="ghost" isIconOnly aria-label={"项目成员 " + name}
        onPress={() => act({ type: "members", project })}><Users size={15} /></Button>
      {role !== "editor" && <Button size="sm" variant="ghost" isIconOnly aria-label={"重命名 " + name}
        onPress={() => act({ type: "rename", project })}><Pencil size={15} /></Button>}
      {role === "owner" && <Button size="sm" variant="ghost" isIconOnly aria-label={"删除项目 " + name}
        onPress={() => act({ type: "delete", project })}><Trash2 size={15} /></Button>}
    </div>
  </article>;
}

function ProjectDialog({ action, close }: { action: ProjectAction; close: () => void }) {
  const user = useUser();
  const navigate = useNavigate();
  const deleting = action.type === "delete";
  const creating = action.type === "create";
  const input = creating ? action.input : undefined;
  const title = input ? "新建创作项目" : creating ? "创建空白项目" : deleting ? "删除项目" : "重命名项目";
  const change = useMutation({
    mutationFn: async (name: string) => {
      if (deleting) return request<null>({ method: "DELETE", url: projectsUrl + "/" + action.project.id });
      if (!name || name.length > 64 || Array.from(name).length > 56) throw new Error("项目名称需为 1 到 56 个字");
      return request<Project>({
        method: creating ? "POST" : "PATCH",
        url: creating ? projectsUrl : projectsUrl + "/" + action.project.id,
        data: { name },
      });
    },
    onSettled: () => queryClient.invalidateQueries({ queryKey: ["projects", user.id] }),
  });
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (change.isPending) return;
    const name = new FormData(event.currentTarget).get("name");
    change.mutate(String(name ?? "").trim(), { onSuccess: result => {
      close();
      if (creating && result) void navigate(workspacePath(result.id), {
        state: input && stageCreation(user.id, result.id, input),
      });
    } });
  }
  return <Modal.Backdrop isOpen onOpenChange={open => !open && !change.isPending && close()} variant="opaque">
    <Modal.Container placement="center">
      <Modal.Dialog aria-label={title}>
        <Modal.Heading>{title}</Modal.Heading>
        <form className="mt-4 grid gap-5" onSubmit={submit}>
          {deleting ? <p className="break-all text-sm">将永久删除「{action.project.name}」的项目文件和内容，所有成员都将失去访问权限。此操作无法撤销。</p> :
            <TextField autoFocus isRequired name="name" defaultValue={creating ? (input ? "新创作" : "") : action.project.name}>
              <Label>项目名称</Label><Input placeholder="最多 56 个字" />
            </TextField>}
          {change.isError && <p role="alert" className="text-sm text-danger">{errorText(change.error)}</p>}
          <Modal.Footer>
            <Button type="button" variant="ghost" isDisabled={change.isPending} onPress={close}>取消</Button>
            <Button type="submit" variant={deleting ? "danger" : "primary"} isDisabled={change.isPending}>
              {creating ? "创建" : deleting ? "确认删除" : "保存"}
            </Button>
          </Modal.Footer>
        </form>
      </Modal.Dialog>
    </Modal.Container>
  </Modal.Backdrop>;
}
