import { useQuery } from "@tanstack/react-query";
import { Link, useSearchParams } from "react-router-dom";
import { requireProjectId } from "../../web/src/lib/projectId";
import { SettingsButton } from "./settings/dialog";
import { errorText, request, useUser } from "./session";

export type Project = {
  id: number;
  name: string;
  role: "owner" | "manager" | "editor";
  memberCount: number;
  ownerUsername: string;
  ownerNickname: string;
  lastOpenedAt: string | null;
};

export const roleNames = { owner: "所有者", manager: "项目管理员", editor: "编辑者" };
export const projectsUrl = "/api/workspaces/projects";
export const workspacePath = (projectId: number) => "/workspace?projectId=" + requireProjectId(projectId);

export function useProjects() {
  const user = useUser();
  return useQuery({
    queryKey: ["projects", user.id],
    queryFn: ({ signal }) => request<Project[]>({ url: projectsUrl, signal }),
    refetchInterval: 5000,
    gcTime: 0,
  });
}

export function ProjectRoute() {
  const [search] = useSearchParams();
  let projectId: number;
  try {
    if (search.has("directory") || search.getAll("projectId").length !== 1) throw new Error();
    projectId = requireProjectId(search.get("projectId"));
  } catch {
    return <ProjectError message="无效的项目 ID" />;
  }
  return <OpenProject key={projectId} projectId={projectId} />;
}

function OpenProject({ projectId }: { projectId: number }) {
  const user = useUser();
  const projects = useProjects();
  // check 会更新本人的最近打开时间，仅进入时调用。角色变化和撤权由项目列表同步。
  const access = useQuery({
    queryKey: ["projectAccess", user.id, projectId],
    queryFn: ({ signal }) => request({ url: "/api/workspaces/check", params: { projectId }, signal }),
    staleTime: Infinity,
    gcTime: 0,
  });
  if (access.isError) return <ProjectError message={errorText(access.error)} />;
  if (projects.isError && !projects.data) return <ProjectError message={errorText(projects.error)} />;
  if (access.isPending || !projects.data) return <p role="status">正在打开项目…</p>;
  const project = projects.data.find(item => item.id === projectId);
  if (!project) return <ProjectError message="项目已删除或你已无权访问" />;
  return <ProjectLanding project={project} />;
}

function ProjectError({ message }: { message: string }) {
  return <main className="grid min-h-screen place-content-center justify-items-center gap-6">
    <p role="alert">{message}</p>
    <Link to="/home" className="underline">返回首页</Link>
  </main>;
}

function ProjectLanding({ project }: { project: Project }) {
  return <main className="grid min-h-screen place-content-center justify-items-center gap-6">
    <h1 className="max-w-2xl break-all text-2xl font-semibold">{project.name}</h1>
    <p className="text-muted">{roleNames[project.role]} · {project.memberCount} 名成员</p>
    <SettingsButton />
    <Link to="/home" className="underline">返回首页</Link>
  </main>;
}
