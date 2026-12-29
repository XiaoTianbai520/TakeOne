import { Button, Input, ListBox, Select } from "@heroui/react";
import { Folder, Search } from "lucide-react";
import { useEffect, useState } from "react";
import { useSearchParams } from "react-router-dom";
import { useProjects, type Project } from "../projects";
import { errorText, useUser } from "../session";
import { MediaDetail } from "./detail";
import { permissionErrorText } from "./history";
import { itemDate, itemDay, itemKey, LibraryTile, SelectionBar, type LibraryItem } from "./pageCards";
import { FolderButton, FolderPicker } from "./personal";
import { useLibraryMedia } from "./queries";
import { SubjectDetail, SubjectFilter, useSubjects } from "./subjects";
import { mediaNames } from "./upload";
import { UploadButton } from "./uploadButton";
import "./page.css";

const tabs = { history: "生成历史", saved: "我保存的", uploads: "我上传的" };
const origins = { "": "全部来源", generated: "模型生成", composed: "合成" };
type Tab = keyof typeof tabs;

export function LibraryPage() {
  const [params, setParams] = useSearchParams();
  const user = useUser();
  const projects = useProjects();
  const value = params.get("tab");
  const tab = value === "uploads" || value === "saved" ? value : "history";
  const membership = tab === "saved" ? "" : projects.data?.map(p => p.id).sort().join(",") ?? "";
  function switchTab(next: Tab) {
    setParams(next === "history" ? { view: "library" } : { view: "library", tab: next }, { replace: true });
  }
  return <main className="homeLibrary" aria-label="素材库" key={tab}>
    {tab !== "saved" && projects.isError ? <p role="alert">{errorText(projects.error)}
      <Button onPress={() => void projects.refetch()}>重新加载</Button></p>
      : tab !== "saved" && !projects.data ? <p role="status">正在读取项目…</p>
      : <LibraryContent key={user.id + ":" + membership} userId={user.id} projects={projects.data ?? []}
          membership={membership} tab={tab} switchTab={switchTab} />}
  </main>;
}

function LibraryContent({ tab, projects, membership, userId, switchTab }: {
  tab: Tab; projects: Project[]; membership: string; userId: number; switchTab: (next: Tab) => void;
}) {
  const saved = tab === "saved";
  const generated = tab === "history";
  const title = saved ? "个人素材" : generated ? "生成历史" : "上传记录";
  const [scope, setScope] = useState("all");
  const [folder, setFolder] = useState("all");
  const [mediaType, setType] = useState("");
  const [category, setCategory] = useState("all");
  const [origin, setOrigin] = useState("");
  const [input, setInput] = useState("");
  const [query, setQuery] = useState("");
  const [selection, select] = useState<LibraryItem[]>([]);
  const [message, report] = useState("");
  const [detail, inspect] = useState<LibraryItem>();
  useEffect(() => report(""), [input, scope, category, folder, mediaType, origin]);
  const source = scope === "all" ? undefined : Number(scope);
  const showSubjects = saved && (!mediaType || mediaType === "subject");
  const showMedia = mediaType !== "subject";
  useEffect(() => {
    const timer = window.setTimeout(() => setQuery(input.trim()), 220);
    return () => window.clearTimeout(timer);
  }, [input]);
  const q = query || undefined;
  const media = useLibraryMedia({ userId, membership, generated, saved, source, folder, mediaType, origin, q });
  const subjects = useSubjects(folder, showMedia ? "all" : category, showSubjects, q);
  const pending = input.trim() !== query || (showMedia && media.isPending) || (showSubjects && subjects.isPending);
  const total = (showMedia ? media.data?.pages[0]?.total ?? 0 : 0)
    + (showSubjects ? subjects.data?.pages[0]?.total ?? 0 : 0);
  const records: LibraryItem[] = [
    ...(showMedia ? media.data?.pages.flatMap(p => p.items) ?? [] : []),
    ...(showSubjects ? subjects.data?.pages.flatMap(p => p.items) ?? [] : []),
  ];
  if (saved) records.sort((a, b) => itemDate(b).getTime() - itemDate(a).getTime());
  const groups = Map.groupBy(records, item => saved ? "" : itemDay(item));
  const error = (showMedia && media.error) || (showSubjects && subjects.error);

  function reset(text = "") {
    select([]);
    report(text);
  }
  function toggle(item: LibraryItem) {
    report("");
    if (selection.some(s => itemKey(s) === itemKey(item))) {
      select(selection.filter(s => itemKey(s) !== itemKey(item)));
    } else if (selection.length >= 100) {
      report("一次最多选择 100 项");
    } else {
      select([...selection, item]);
    }
  }
  function uploaded() {
    if (tab !== "uploads") switchTab("uploads");
    else {
      setInput("");
      setType("");
      reset();
    }
  }
  function edited() {
    if (detail) select(items => items.filter(i => itemKey(i) !== itemKey(detail)));
  }

  return <div className="lib-page">
    <header className="lib-page-head">
      <div>
        <h1>素材库</h1>
        <p>浏览跨项目生成历史、个人独立保存的资产与主体，以及你上传的原始素材</p>
      </div>
      <div className="flex items-center gap-2.5">
        {saved && <FolderButton onChange={setFolder} />}
        <UploadButton label="上传素材" projects={projects} projectId={source} userId={userId} onFinish={uploaded} />
      </div>
    </header>
    <nav className="lib-page-tabs" aria-label="素材来源">
      {(Object.keys(tabs) as Tab[]).map(key => <Button key={key} className="lib-tab" variant="ghost"
        aria-pressed={key === tab} onPress={() => switchTab(key)}>{tabs[key]}</Button>)}
      <div className="ml-auto flex items-center gap-2">
        {saved ? <FolderPicker filter separateCreate value={folder} onChange={setFolder} /> :
          <Select aria-label="来源项目" value={scope} onChange={key => setScope(String(key))}>
            <Select.Trigger className="lib-project"><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
            <Select.Popover><ListBox>
              <ListBox.Item id="all" textValue="全部可访问项目">全部可访问项目</ListBox.Item>
              {projects.map(p => <ListBox.Item key={p.id} id={String(p.id)} textValue={p.name}>{p.name}</ListBox.Item>)}
            </ListBox></Select.Popover>
          </Select>}
      </div>
    </nav>
    <div className="lib-page-filters">
      <div role="group" aria-label="文件类型" className="flex items-center gap-1.5">
        {Object.entries({ "": "全部", ...mediaNames, ...(saved ? { subject: "主体" } : {}) }).map(([key, label]) =>
          <Button variant="ghost" key={key} className="lib-filter-pill" aria-pressed={mediaType === key}
            onPress={() => setType(key)}>{label}</Button>)}
        <span className="lib-count" aria-live="polite">{pending ? "查询中…" : "共 " + total + " 项"}</span>
      </div>
      {generated && <Select aria-label="作品来源" value={origin || "all"}
        onChange={key => setOrigin(key === "all" ? "" : String(key))}>
        <Select.Trigger className="lib-origin"><Select.Value /><Select.Indicator /></Select.Trigger>
        <Select.Popover><ListBox>{Object.entries(origins).map(([key, label]) =>
          <ListBox.Item key={key} id={key || "all"} textValue={label}>{label}</ListBox.Item>)}</ListBox></Select.Popover>
      </Select>}
      {!showMedia && <SubjectFilter value={category} change={setCategory} />}
      <label className="lib-search">
        <Search size={14} />
        <Input aria-label="搜索素材名称" maxLength={256} placeholder="搜索素材名称…" value={input}
          onChange={event => setInput(event.target.value)} />
      </label>
    </div>
    <section aria-label={title} aria-busy={pending}>
      {message && <p role="status" className="mb-3 text-sm">{message}</p>}
      {error && <p role="alert" className="mb-3 text-sm">
        {generated ? permissionErrorText(error, "history") : errorText(error)}
        <Button variant="ghost" onPress={() => {
          if (media.isError) void media.refetch();
          if (subjects.isError) void subjects.refetch();
        }}>重新加载</Button>
      </p>}
      {pending ? <p role="status" className="lib-empty">正在读取{title}…</p> :
        !records.length && !error ? <div className="lib-empty">
          <Folder size={30} />
          <p>{query ? "没有匹配的素材" : "还没有" + title}</p>
          {!query && tab === "uploads" && !projects.length && <p>创建项目后即可上传媒体</p>}
        </div> : Array.from(groups, ([day, items]) => <section className="lib-section" key={day}>
          {day && <h2 className="lib-date">{day}</h2>}
          <div className="lib-page-grid">
            {items.map(item => <LibraryTile key={itemKey(item)} item={item} showProject={!source}
              checked={selection.some(s => itemKey(s) === itemKey(item))}
              toggle={() => toggle(item)} inspect={() => inspect(item)} />)}
          </div>
        </section>)}
      <div className="mt-5 flex justify-center gap-2">
        {showMedia && media.hasNextPage && <Button variant="secondary" isDisabled={media.isFetching}
          onPress={() => void media.fetchNextPage()}>加载更多</Button>}
        {showSubjects && subjects.hasNextPage && <Button variant="secondary" isDisabled={subjects.isFetching}
          onPress={() => void subjects.fetchNextPage()}>加载更多主体</Button>}
      </div>
    </section>
    {!!selection.length && <SelectionBar items={selection} saved={saved} done={reset} />}
    {detail && ("parts" in detail
      ? <SubjectDetail initial={detail} close={() => inspect(undefined)} onEdited={edited} />
      : <MediaDetail saved={saved} generated={generated} id={detail.id} close={() => inspect(undefined)}
          onEdited={edited} />)}
  </div>;
}
