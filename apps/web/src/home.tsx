import { Creation } from "./creation";
import { stageCreation } from "./assistant/creation";
import type { Submission } from "./assistant/runtime";
import { Button, Input, Label, Modal, TextField } from "@heroui/react";
import { useMutation } from "@tanstack/react-query";
import { ChevronRight, Pencil, Plus, Search, Trash2, Users, X } from "lucide-react";
import { useEffect, useRef, useState, type FormEvent } from "react";
import { Link, useNavigate, useSearchParams } from "react-router-dom";
import { HomeNavigation } from "./homeNavigation";
import "./home.css";
import "./projectGrid.css";
import { ProjectCover } from "./projectCover";
import { LibraryPage } from "./library/page";
import { ProjectMembers } from "./projectMembers";
import { projectsUrl, roleNames, useProjects, workspacePath, type ListedProject, type Project } from "./projects";
import { errorText, queryClient, request, useUser } from "./session";

type ProjectAction = { type: "create" } | { type: "rename" | "delete"; project: Project };

type Action = ProjectAction | { type: "members"; project: Project };

export function Home({ prompt }: { prompt: React.RefObject<string> }) {
  const user = useUser();
  const projects = useProjects();
  const [params] = useSearchParams();
  const all = params.get("view") === "projects";
  const library = params.get("view") === "library";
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
  const search = useRef<HTMLInputElement>(null);
  function clearSearch() {
    setFilter("");
    search.current?.focus();
  }
  const query = filter.trim().toLowerCase();
  const visible = all ? items.filter(p => p.name.toLowerCase().includes(query)) : items.slice(0, 3);
  const navigate = useNavigate();
  const draft = useRef<Submission | null>(null);
  // 离开首页后，迟到的创建回包不能把用户带走或代发草稿。
  useEffect(() => {
    if (all || library) draft.current = null;
  }, [all, library]);
  const creation = useMutation({
    mutationFn: () => request<Project>({ method: "POST", url: projectsUrl, data: { name: "未命名项目" } }),
    onSuccess: () => queryClient.invalidateQueries({ queryKey: ["projects", user.id] }),
  });
  function submit(input: Submission) {
    if (draft.current || creation.isPending) return;
    draft.current = input;
    creation.mutate(undefined, {
      onSuccess: project => {
        if (draft.current) {
          const state = stageCreation(user.id, project.id, draft.current);
          prompt.current = "";
          void navigate(workspacePath(project.id), { state });
        }
      },
      onSettled: () => { draft.current = null; },
    });
  }
  function act(next: Action) {
    draft.current = null;
    setAction(next);
  }
  const create = () => act({ type: "create" });
  return <div className="flex h-screen">
    <HomeNavigation all={all} library={library} />
    {library && <LibraryPage />}
    <main hidden={library} className={all ? "home-main all-projects" : "home-main"}>
      <div className="home-inner">
        <div hidden={all}>
          <h1 className="home-greeting" title={user.nickname}>欢迎回来，{user.nickname}</h1>
          <Creation draft={prompt} submit={submit} active={!library && !all} pending={creation.isPending}
            error={creation.isError ? errorText(creation.error) : undefined} />
        </div>
        <header className="home-section-head">
          {all ? <>
            <h1>全部项目</h1>
            <div className="project-search">
              <Search size={15} aria-hidden />
              <Input ref={search} aria-label="搜索项目" placeholder="搜索项目名称" value={filter}
                onChange={e => setFilter(e.target.value)}
                onKeyDown={event => {
                  if (event.key === "Escape" && !event.nativeEvent.isComposing) clearSearch();
                }} />
              {filter && <Button variant="ghost" isIconOnly aria-label="清空搜索" onPress={clearSearch}>
                <X size={14} />
              </Button>}
            </div>
          </> : <>
            <h2>最近项目</h2>
            <Link className="home-more" to="/home?view=projects">查看全部<ChevronRight size={15} /></Link>
          </>}
        </header>
        <div className="project-grid">
          <Button variant="ghost" className="project-card project-card-new" onPress={create}>
            <Plus size={22} /><span>空白项目</span>
          </Button>
          {visible.map(project => <ProjectItem key={project.id} project={project} all={all} act={act} now={projects.dataUpdatedAt} />)}
          {projects.isPending && <p className="home-message" role="status">正在读取项目…</p>}
          {projects.isError && <div className="home-message" role="alert">
            {errorText(projects.error)} <Button size="sm" variant="secondary" onPress={() => void projects.refetch()}>重试</Button>
          </div>}
          {projects.isSuccess && !visible.length && <p className="home-message" role="status">
            {items.length ? "未找到匹配的项目" : "还没有项目，创建空白项目开始创作"}
          </p>}
        </div>
      </div>
    </main>
    {action?.type === "members" ? selected && <ProjectMembers key={selected.id} project={selected} close={() => setAction(undefined)} /> :
      action && <ProjectDialog action={action} close={() => setAction(undefined)} />}
  </div>;
}

function openedAt(iso: string | null, now: number) {
  if (!iso) return "尚未打开";
  const at = new Date(iso);
  const today = new Date(now);
  if (today >= at && today.valueOf() - at.valueOf() < 60_000) return "刚刚";
  const yesterday = new Date(today);
  yesterday.setDate(today.getDate() - 1);
  if (at.toDateString() === today.toDateString()) return "今天";
  if (at.toDateString() === yesterday.toDateString()) return "昨天";
  if (at.getFullYear() !== today.getFullYear()) return at.toLocaleDateString("zh-CN");
  return `${at.getMonth() + 1} 月 ${at.getDate()} 日`;
}

function ProjectItem({ project, all, act, now }: {
  project: ListedProject; all: boolean; act: (action: Action) => void; now: number;
}) {
  const { id, name, role, lastOpenedAt } = project;
  const owner = "所有者 · " + project.ownerNickname;
  return <article aria-label={name} className="project-card">
    <Link to={workspacePath(id)} aria-label={"打开项目 " + name} aria-description={all ? owner : undefined}>
      <ProjectCover project={project} owner={all ? owner : undefined} />
      <div className="project-body">
        <div title={name} className="project-title">{name}</div>
        <div className="project-meta">
          <span className="flex items-center gap-1" title={project.memberCount + " 名成员"}>
            <Users size={12} />{project.memberCount}
          </span>
          <span>· {roleNames[role]}</span>
          <span title={lastOpenedAt ? "最近打开 " + new Date(lastOpenedAt).toLocaleString("zh-CN") : undefined}>
            {openedAt(lastOpenedAt, now)}
          </span>
        </div>
      </div>
    </Link>
    <div className="project-actions">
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
  const title = creating ? "创建空白项目" : deleting ? "删除项目" : "重命名项目";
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
      if (creating && result) void navigate(workspacePath(result.id));
    } });
  }
  return <Modal.Backdrop isOpen onOpenChange={open => !open && !change.isPending && close()} variant="opaque">
    <Modal.Container placement="center">
      <Modal.Dialog aria-label={title}>
        <Modal.Heading>{title}</Modal.Heading>
        <form className="mt-4 grid gap-5" onSubmit={submit}>
          {deleting ? <p className="break-all text-sm">将永久删除「{action.project.name}」的项目文件和内容，所有成员都将失去访问权限。此操作无法撤销。</p> :
            <TextField autoFocus isRequired name="name" defaultValue={creating ? "" : action.project.name}>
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
