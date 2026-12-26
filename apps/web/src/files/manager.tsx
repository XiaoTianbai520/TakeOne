import { Button, Checkbox, Input } from "@heroui/react";
import { useQuery } from "@tanstack/react-query";
import { ArrowUp, File, Folder, RefreshCw } from "lucide-react";
import { useContext, useState } from "react";
import { EditorContext } from "../canvas/editor";
import type { ProjectFiles } from "../canvas/files";
import { errorText } from "../session";
import { list, type Entry } from "./entries";
import { useProjectOpener } from "./context";

const actions = ["新建文件", "新建文件夹", "复制", "移动或重命名", "删除"] as const;
type Action = (typeof actions)[number];
type Props = { files: ProjectFiles; refresh: () => void; lock: (locked: boolean) => void };

function protectedPath(path: string) {
  return /^(?:\.agent|\.toonflow|assets)(?:\/|$)/i.test(path);
}
function validate(path: string) {
  if (
    !path ||
    path.split("/").some((part) => !part.trim() || part !== part.trim() || part === "." || part === ".." || /[<>:"\\|?*\x00-\x1f]/.test(part))
  )
    throw new Error("请输入有效的项目相对路径");
  if (protectedPath(path)) throw new Error("此目录用于系统文件或节点引用，请使用其他目录");
}

export function Manager({ files, refresh, lock }: Props) {
  const { openFile } = useProjectOpener();
  const active = useContext(EditorContext)?.path;
  const [folder, setFolder] = useState("");
  const [selected, select] = useState<Entry[]>([]);
  const [command, setCommand] = useState<Action>();
  const [target, setTarget] = useState("");
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);
  const listing = useQuery({
    queryKey: ["fileManager", files.projectId, folder],
    gcTime: 0,
    refetchOnWindowFocus: false,
    refetchOnReconnect: false,
    queryFn: ({ signal }) => list(files, signal, folder, false),
  });
  const parent = folder.split("/").slice(0, -1).join("/");
  const prefix = folder ? folder + "/" : "";
  const creating = command === "新建文件" || command === "新建文件夹";
  const multiple = selected.length > 1;
  const inUse = selected.some((item) => item.path === active || active?.startsWith(item.path + "/") || protectedPath(item.path));

  function enter(path: string) {
    select([]);
    setError("");
    if (path === folder) void listing.refetch();
    else setFolder(path);
  }

  function start(action: Action) {
    setCommand(action);
    setError("");
    setTarget(action === "移动或重命名" && !multiple ? selected[0].path : multiple && !action.startsWith("新建") ? folder : prefix);
  }

  async function submit() {
    if (!command || busy) return;
    setBusy(true);
    lock(true);
    setError("");
    let completed = 0;
    try {
      if (command !== "删除" && (creating || !multiple || target)) validate(target);
      if (command === "新建文件") await files.write(target, "", true);
      else if (command === "新建文件夹") await files.mkdir(target);
      else
        for (const item of selected) {
          const destination = multiple ? (target ? target + "/" : "") + item.name : target;
          if (command === "复制") await files.copy(item.path, destination);
          else if (command === "移动或重命名") await files.rename(item.path, destination);
          else if (item.type === "file") await files.remove(item.path, false, item);
          else await files.remove(item.path, true);
          completed++;
        }
      setCommand(undefined);
      select([]);
      await listing.refetch();
    } catch (reason) {
      const problem = files.isRevisionConflict(reason) ? "版本冲突，已保留原文件，请刷新后重试" : errorText(reason);
      setError(completed ? "已完成 " + completed + " 项，后续操作已停止。" + problem : problem);
      if (completed) {
        setCommand(undefined);
        select([]);
        await listing.refetch();
      }
    } finally {
      refresh();
      setBusy(false);
      lock(false);
    }
  }

  return (
    <>
      <div className="flex items-center gap-2 text-sm">
        <Button isIconOnly size="sm" variant="ghost" aria-label="上级目录" isDisabled={!folder || !!command} onPress={() => enter(parent)}>
          <ArrowUp size={16} />
        </Button>
        <Button size="sm" variant="ghost" onPress={() => enter("")} isDisabled={!!command}>
          项目根目录
        </Button>
        <span className="mr-auto truncate">{folder && "/ " + folder}</span>
        <Button isIconOnly size="sm" variant="ghost" aria-label="刷新文件" isDisabled={!!command || listing.isFetching} onPress={() => enter(folder)}>
          <RefreshCw size={16} />
        </Button>
      </div>
      {command ? (
        <form
          className="grid gap-3 rounded-xl bg-default/50 p-4 text-sm"
          onSubmit={(event) => {
            event.preventDefault();
            void submit();
          }}>
          <strong>
            {command}
            {!creating && " · " + selected.length + " 项"}
          </strong>
          {!creating && <p className="max-h-20 overflow-auto break-all">{selected.map((item) => item.path).join("、")}</p>}
          {command === "删除" ? (
            <p>确认从项目中删除所选内容？文件夹内的文件也将删除，所有成员都会受到影响。此操作无法撤销。</p>
          ) : (
            <label>
              目标路径 · {multiple && !creating ? "目标文件夹，留空为项目根目录" : "从项目根目录开始，包含名称"}
              <Input
                autoFocus
                aria-label="目标路径"
                className="mt-1 w-full"
                value={target}
                onChange={(event) => setTarget(event.target.value)}
                disabled={busy}
              />
            </label>
          )}
          <div className="flex justify-end gap-2">
            <Button
              size="sm"
              variant="ghost"
              isDisabled={busy}
              onPress={() => {
                setCommand(undefined);
                setError("");
              }}>
              取消
            </Button>
            <Button size="sm" type="submit" isDisabled={busy} variant={command === "删除" ? "danger" : "primary"}>
              确认{command}
            </Button>
          </div>
        </form>
      ) : (
        <div className="flex flex-wrap items-center gap-2">
          {actions.map((action) => (
            <Button
              variant={action === "删除" ? "danger-soft" : "secondary"}
              size="sm"
              key={action}
              isDisabled={
                listing.isFetching || (action.startsWith("新建") ? protectedPath(folder) : !selected.length || (inUse && action !== "复制"))
              }
              onPress={() => start(action)}>
              {action}
            </Button>
          ))}
          <Button
            size="sm"
            variant="ghost"
            isDisabled={selected.length !== 1}
            onPress={() => void navigator.clipboard.writeText(selected[0].path).catch((reason) => setError(errorText(reason)))}>
            复制路径
          </Button>
        </div>
      )}
      {(error || listing.error) && (
        <p role="alert" className="text-sm text-danger">
          {error || errorText(listing.error)}
        </p>
      )}
      {inUse && <p className="text-xs text-muted">当前画布、所在目录及节点资源不能在这里移动或删除。</p>}
      <div className="min-h-0 overflow-auto">
        {listing.isFetching && <p role="status">正在读取…</p>}
        {!listing.isFetching && !listing.data?.length && <p className="text-sm text-muted">此目录为空</p>}
        {!listing.isFetching &&
          listing.data?.map((item) => (
            <div className="flex items-center gap-2 px-1" key={item.path}>
              <Checkbox
                aria-label={"选择 " + item.path}
                isSelected={selected.includes(item)}
                isDisabled={!!command}
                onChange={(checked) => select(checked ? [...selected, item] : selected.filter((row) => row !== item))}>
                <Checkbox.Content>
                  <Checkbox.Control>
                    <Checkbox.Indicator />
                  </Checkbox.Control>
                </Checkbox.Content>
              </Checkbox>
              <Button
                variant="ghost"
                className="min-w-0 flex-1 justify-start"
                isDisabled={!!command}
                aria-label={(item.type === "directory" ? "进入 " : "打开 ") + item.path}
                onPress={() => (item.type === "directory" ? enter(item.path) : openFile(item.path, { id: item.id }))}>
                {item.type === "directory" ? <Folder size={16} /> : <File size={16} />}
                <span className="truncate">{item.name}</span>
                {item.path === active && <span className="ml-auto text-xs text-muted">当前画布</span>}
              </Button>
            </div>
          ))}
      </div>
    </>
  );
}
