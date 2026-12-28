import { Button, Checkbox, ListBox, Modal, Select } from "@heroui/react";
import { useInfiniteQuery } from "@tanstack/react-query";
import { AudioLines, Images, Video } from "lucide-react";
import { useEffect, useLayoutEffect, useRef, useState, type MutableRefObject } from "react";
import { useProjects, type Project } from "../projects";
import { errorText, request, useUser } from "../session";
import { FolderPicker, PersonalButton, savedUrl } from "./personal";
import { MediaDetail } from "./detail";
import {
  formatDurationClock,
  generationUrl,
  isComposedHistoryItem,
  itemName,
  permissionErrorText,
  type MediaItem,
} from "./history";
import { assetUrl, mediaNames, uploadsKey, uploadsUrl } from "./upload";
import { UploadButton } from "./uploadButton";
import { CloseLibrary, PlacementButton } from "./placement";
import { SubjectGrid, SubjectFilter, useSubjects } from "./subjects";
import "./library.css";

const dateLabel = new Intl.DateTimeFormat("zh-CN", { year: "numeric", month: "long", day: "numeric" });

type LibraryProps = { projectId?: number; usage?: { canvasFileId: string; subjectId: string } };
type MediaPage = { items: MediaItem[]; total: number; page: number; size: number };

type LibraryTab = "生成历史" | "我保存的" | "我上传的";
type HistoryOriginFilter = "" | "generated" | "composed";

type PersistedBrowserState = {
  scope: string;
  folder: string;
  mediaType: string;
  origin: HistoryOriginFilter;
  category: string;
  selected: MediaItem[];
  scrollTop: number;
};

type BrowserStateStore = MutableRefObject<Partial<Record<LibraryTab, PersistedBrowserState>>>;

export function LibraryModal({
  open,
  onOpenChange,
  projectId,
  initialTab,
}: LibraryProps & { open: boolean; onOpenChange: (open: boolean) => void; initialTab?: LibraryTab }) {
  const [tab, setTab] = useState<LibraryTab>(initialTab ?? "我上传的");
  const persistedRef = useRef<Partial<Record<LibraryTab, PersistedBrowserState>>>({});
  useEffect(() => {
    if (open && initialTab !== undefined) setTab(initialTab);
  }, [open, initialTab]);
  return (
    <CloseLibrary value={() => onOpenChange(false)}>
      <Modal.Backdrop isOpen={open} onOpenChange={onOpenChange} variant="opaque">
        <Modal.Container placement="center">
          <Modal.Dialog aria-label="素材库" className="libraryDialog">
            <Modal.CloseTrigger aria-label="关闭素材库" />
            <header className="flex items-center gap-8 border-b border-border px-7 py-5">
              <Modal.Heading className="text-lg font-semibold">素材库</Modal.Heading>
              <nav aria-label="素材来源" className="flex items-center gap-2">
                {(["生成历史", "我保存的", "我上传的"] as const).map(label => (
                  <Button
                    size="sm"
                    key={label}
                    aria-pressed={tab === label}
                    onPress={() => setTab(label)}
                    variant={tab === label ? "secondary" : "ghost"}>
                    {label}
                  </Button>
                ))}
              </nav>
            </header>
            {tab === "我保存的" ? (
              <Browser saved projects={[]} membership="" generated={false} tabKey="我保存的" persistedStore={persistedRef} />
            ) : (
              <ProjectMedia key={tab} projectId={projectId} generated={tab === "生成历史"} tabKey={tab} persistedStore={persistedRef} />
            )}
          </Modal.Dialog>
        </Modal.Container>
      </Modal.Backdrop>
    </CloseLibrary>
  );
}

export function LibraryButton({ compact, projectId }: LibraryProps & { compact?: boolean }) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <Button
        variant="ghost"
        aria-label="素材库"
        onPress={() => setOpen(true)}
        isIconOnly={compact}
        fullWidth={!compact}
        className={compact ? "" : "justify-start rounded-xl"}>
        <Images size={18} />
        {!compact && "素材库"}
      </Button>
      <LibraryModal open={open} onOpenChange={setOpen} projectId={projectId} />
    </>
  );
}

export function SubjectHistory({ projectId, usage, close, name }: Required<LibraryProps> & { close: () => void; name: string }) {
  return <CloseLibrary value={close}>
    <Modal.Backdrop isOpen variant="opaque" onOpenChange={open => !open && close()}>
      <Modal.Container placement="center">
        <Modal.Dialog aria-label="主体使用记录" className="nodrag nopan nowheel libraryDialog">
          <Modal.CloseTrigger aria-label="关闭使用记录" />
          <Modal.Heading className="px-7 pt-5">引用「{name}」的生成作品</Modal.Heading>
          <Browser generated projects={[]} membership="" projectId={projectId} usage={usage} />
        </Modal.Dialog>
      </Modal.Container>
    </Modal.Backdrop>
  </CloseLibrary>;
}

function ProjectMedia({
  projectId,
  generated,
  tabKey,
  persistedStore,
}: LibraryProps & { generated: boolean; tabKey?: LibraryTab; persistedStore?: BrowserStateStore }) {
  const projects = useProjects();
  if (projects.isError) return <p className="m-auto" role="alert">{errorText(projects.error)}</p>;
  if (!projects.data) return <p className="m-auto" role="status">正在读取项目…</p>;
  // 成员列表变更后卸载失效的详情、勾选与旧分页。最近打开顺序变化不重置浏览位置。
  const membership = projects.data.map(p => p.id).sort().join(",");
  return (
    <Browser
      generated={generated}
      key={membership}
      membership={membership}
      projectId={projectId}
      projects={projects.data}
      tabKey={tabKey}
      persistedStore={persistedStore}
    />
  );
}

function Browser({ projectId, projects, membership, generated, saved, usage, tabKey, persistedStore }: LibraryProps & {
  projects: Project[];
  membership: string;
  generated: boolean;
  saved?: boolean;
  tabKey?: LibraryTab;
  persistedStore?: BrowserStateStore;
}) {
  const title = saved ? "个人素材" : generated ? "生成历史" : "上传记录";
  const user = useUser();
  const persisted = tabKey ? persistedStore?.current[tabKey] : undefined;
  const [scope, setScope] = useState(persisted?.scope ?? (projectId ? "here" : "all"));
  const [folder, setFolder] = useState(persisted?.folder ?? "all");
  const [mediaType, setMediaType] = useState(persisted?.mediaType ?? "");
  const [origin, setOrigin] = useState<HistoryOriginFilter>(persisted?.origin ?? "");
  const onlySubjects = mediaType === "subject";
  const [category, classify] = useState(persisted?.category ?? "all");
  const showSubjects = !!saved && (!mediaType || onlySubjects);
  const subjects = useSubjects(folder, onlySubjects ? category : "all", showSubjects);
  const [selected, select] = useState<MediaItem[]>(persisted?.selected ?? []);
  const [savedCount, setSavedCount] = useState(0);
  const [detail, inspect] = useState<string>();
  const scrollRef = useRef<HTMLElement>(null);
  const scrollTopRef = useRef(persisted?.scrollTop ?? 0);

  useEffect(() => {
    if (!tabKey || !persistedStore) return;
    persistedStore.current[tabKey] = {
      scope,
      folder,
      mediaType,
      origin,
      category,
      selected,
      scrollTop: scrollTopRef.current,
    };
  }, [tabKey, persistedStore, scope, folder, mediaType, origin, category, selected]);

  useLayoutEffect(() => {
    if (scrollRef.current && scrollTopRef.current > 0) {
      scrollRef.current.scrollTop = scrollTopRef.current;
    }
  }, []);

  const source = scope === "all" ? undefined : scope === "here" ? projectId : Number(scope);
  const history = useInfiniteQuery({
    enabled: !onlySubjects,
    queryKey: [
      ...(saved ? [savedUrl, folder] : generated ? ["generationHistory"] : uploadsKey),
      user.id,
      membership,
      source,
      mediaType,
      generated ? origin : "",
      usage,
    ],
    gcTime: 0,
    initialPageParam: 0,
    queryFn: ({ signal, pageParam }) => request<MediaPage>({
      url: saved ? savedUrl : generated ? generationUrl : uploadsUrl, signal,
      params: {
        ...usage,
        projectId: source,
        folderId: saved ? folder : undefined,
        mediaType: mediaType || undefined,
        origin: generated && origin ? origin : undefined,
        page: pageParam,
        size: 36,
      },
    }),
    getNextPageParam: last => (last.page + 1) * last.size < last.total ? last.page + 1 : undefined,
  });
  const records = onlySubjects ? [] : history.data?.pages.flatMap(p => p.items) ?? [];
  const subjectTotal = showSubjects ? subjects.data?.pages[0]?.total ?? 0 : 0;
  const groups = Map.groupBy(records, item => {
    const date = "savedAt" in item ? item.savedAt : "generatedAt" in item ? item.generatedAt : item.uploadedAt;
    return dateLabel.format(new Date(date));
  });
  const options = [
    ...(projectId ? [{ id: "here", label: "本项目" }] : []),
    { id: "all", label: "全项目" },
    ...projects.map(p => ({ id: String(p.id), label: p.name })),
  ];

  return <>
    <div className="flex flex-wrap items-center gap-2 px-7 py-4">
      {usage ? null : saved ? <FolderPicker filter value={folder} onChange={setFolder} /> : <Select aria-label="来源项目" value={scope} onChange={key => setScope(String(key))}>
        <Select.Trigger className="w-48"><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
        <Select.Popover>
          <ListBox>{options.map(({ id, label }) =>
            <ListBox.Item key={id} id={id} textValue={label}>{label}</ListBox.Item>)}</ListBox>
        </Select.Popover>
      </Select>}
      <div className="ml-3 flex gap-1" role="group" aria-label="文件类型">
        {Object.entries({ "": "全部", ...mediaNames }).map(([value, name]) =>
          <Button size="sm" variant={value === mediaType ? "primary" : "ghost"} key={value}
            aria-pressed={value === mediaType} onPress={() => setMediaType(value)}>{name}</Button>)}
        {saved && <Button size="sm" variant={onlySubjects ? "primary" : "ghost"} aria-pressed={onlySubjects}
          onPress={() => setMediaType("subject")}>主体</Button>}
      </div>
      {generated && !usage && (
        <div className="ml-2 flex gap-1 border-l border-border pl-3" role="group" aria-label="作品来源">
          {([["", "全部来源"], ["generated", "模型生成"], ["composed", "合成"]] as const).map(([value, label]) => (
            <Button
              size="sm"
              key={value || "all-origin"}
              variant={value === origin ? "primary" : "ghost"}
              aria-pressed={value === origin}
              onPress={() => setOrigin(value)}>
              {label}
            </Button>
          ))}
        </div>
      )}
      {onlySubjects && <SubjectFilter value={category} change={classify} />}
      <span className="mr-auto text-sm text-muted">{subjectTotal + (onlySubjects ? 0 : history.data?.pages[0]?.total ?? 0)} 份</span>
      {!saved && !generated && <UploadButton projects={projects} projectId={source} userId={user.id} onFinish={() => setMediaType("")} />}
    </div>
    <section
      ref={scrollRef}
      key={scope + mediaType + origin + folder}
      aria-label={title}
      onScroll={event => {
        scrollTopRef.current = event.currentTarget.scrollTop;
        if (tabKey && persistedStore?.current[tabKey]) {
          persistedStore.current[tabKey]!.scrollTop = scrollTopRef.current;
        }
      }}
      className="min-h-0 flex-1 overflow-y-auto px-7 pb-7"
    >
      {showSubjects && <SubjectGrid query={subjects} filtered={onlySubjects} />}
      {history.isError && <div role="alert" className="flex flex-wrap items-center justify-center gap-3 px-4 py-8 text-center text-sm">
        <span>{generated ? permissionErrorText(history.error, "history") : errorText(history.error)}</span>
        <Button size="sm" onPress={() => void history.refetch()}>重新加载</Button>
      </div>}
      {!onlySubjects && history.isPending && <p className="mt-20 text-center text-sm text-muted" role="status">正在读取{title}…</p>}
      {history.isSuccess && !records.length && (!showSubjects || (subjects.isSuccess && !subjectTotal)) && <div className="grid h-full place-content-center justify-items-center gap-3">
        <Images size={32} className="text-muted" /><p>还没有{title}</p>
        <p className="text-sm text-muted">{saved ? "从生成历史或上传记录保存作品，或在画布上保存完整主体，之后即可跨项目使用" : generated ? "项目成员和助手成功生成的图片、视频和音频会显示在这里"
          : projects.length ? "上传的图片、视频和音频仅你可见" : "创建项目后即可上传媒体"}</p>
      </div>}
      {Array.from(groups, ([day, items]) => <section key={day} className="mb-6">
        <h3 className="mb-3 text-sm font-medium">{day}</h3>
        <div className="grid grid-cols-[repeat(auto-fill,minmax(156px,1fr))] gap-4">
          {items.map(item => <MediaCard key={item.id} item={item} inspect={() => inspect(item.id)}
            selected={selected.some(s => s.id === item.id)}
            toggle={checked => {
              setSavedCount(0);
              select(prev => checked ? [...prev, item] : prev.filter(s => s.id !== item.id));
            }} />)}
        </div>
      </section>)}
      {history.hasNextPage && <Button className="mx-auto flex" variant="secondary" isDisabled={history.isFetching}
        onPress={() => void history.fetchNextPage()}>加载更多</Button>}
    </section>
    <footer className="flex h-16 shrink-0 items-center gap-3 border-t border-border px-7 text-sm">
      <span role="status">{savedCount ? savedCount + " 份已存入「我保存的」" : "已选 " + selected.length + " 份"}</span>
      {!!selected.length && <Button size="sm" variant="ghost" onPress={() => select([])}>清空选择</Button>}
      {!!selected.length && !saved && <PersonalButton sources={selected} onDone={() => {
        setSavedCount(selected.length);
        select([]);
      }} />}
      {!!selected.length && <PlacementButton sources={selected} />}
    </footer>
    {detail && <MediaDetail saved={saved} generated={generated} id={detail} close={() => inspect(undefined)}
      onEdited={() => select(items => items.filter(i => i.id !== detail))} />}
  </>;
}

function MediaCard({ item, inspect, selected, toggle }: {
  item: MediaItem; inspect: () => void; selected: boolean; toggle: (checked: boolean) => void;
}) {
  const name = itemName(item);
  const url = assetUrl(item.id);
  const composed = "origin" in item && isComposedHistoryItem(item);
  const durationBadge = item.mediaType === "video" ? formatDurationClock(item.durationMs) : "";
  return <article className="relative min-w-0">
    <Button variant="ghost" aria-label={"查看 " + name} onPress={inspect}
      className="block h-auto min-w-0 whitespace-normal p-0 w-full cursor-pointer rounded-xl text-left outline-offset-2 hover:opacity-85">
      <span className={"relative grid aspect-[4/3] place-items-center overflow-hidden rounded-xl bg-default " +
        (selected ? "ring-2 ring-foreground" : "ring-1 ring-border/60")}>
        {item.mediaType === "audio" ? <AudioLines size={36} />
          : item.hasThumbnail
            ? <img loading="lazy" src={url + "/thumbnail"} alt="" className="size-full min-h-0 object-cover" />
            : item.mediaType === "video"
              ? <video src={url + "/raw"} preload="metadata" muted className="size-full min-h-0 object-cover" />
              : <img loading="lazy" src={url + "/raw"} alt="" className="size-full min-h-0 object-cover" />}
        {(composed || item.mediaType === "video") && (
          <span className="absolute top-2 right-2 flex items-center gap-1">
            {composed && (
              <span
                aria-label="来源：合成"
                className="rounded-md bg-surface/95 px-1.5 py-0.5 text-[11px] font-semibold text-foreground shadow-xs ring-1 ring-border"
              >
                合成
              </span>
            )}
            {item.mediaType === "video" && <Video className="rounded-lg bg-surface p-1 text-foreground" />}
          </span>
        )}
        {durationBadge && (
          <span className="absolute right-2 bottom-2 rounded bg-black/75 px-1.5 py-0.5 text-[10.5px] tabular-nums text-white">
            {durationBadge}
          </span>
        )}
      </span>
      <span title={name} className="mt-2 block truncate text-sm">{name}</span>
      <span className="block truncate text-xs text-muted">{"savedAt" in item ? item.folderName ?? "根目录" : item.projectName}</span>
    </Button>
    <Checkbox aria-label={"选择 " + name} isSelected={selected} onChange={toggle}
      className="absolute top-2 left-2 rounded-lg bg-surface p-1">
      <Checkbox.Content><Checkbox.Control><Checkbox.Indicator /></Checkbox.Control></Checkbox.Content>
    </Checkbox>
  </article>;
}
