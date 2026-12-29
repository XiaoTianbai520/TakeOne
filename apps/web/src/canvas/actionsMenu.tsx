import { Button, Dropdown } from "@heroui/react";
import { Bookmark, Copy, Ellipsis, House, LogOut, Workflow } from "lucide-react";
import { useState } from "react";
import { LibraryModal } from "../library/dialog";
import { errorText, logout, useUser } from "../session";

export function CanvasMoreMenu({
  busy,
  canArrange,
  onDuplicate,
  onArrange,
}: {
  busy: boolean;
  canArrange: boolean;
  onDuplicate: () => void;
  onArrange: () => void;
}) {
  return (
    <Dropdown>
      <Button variant="ghost" isIconOnly aria-label="更多操作" isDisabled={busy}>
        <Ellipsis size={17} />
      </Button>
      <Dropdown.Popover placement="bottom end" className="w-52">
        <Dropdown.Menu aria-label="更多操作">
          <Dropdown.Item id="duplicate" textValue="复制画布" onAction={onDuplicate}>
            <Copy size={15} />
            <span>复制画布</span>
          </Dropdown.Item>
          <Dropdown.Item id="arrange" textValue="自动整理画布" isDisabled={!canArrange} onAction={onArrange}>
            <Workflow size={15} />
            <span>自动整理画布</span>
          </Dropdown.Item>
        </Dropdown.Menu>
      </Dropdown.Popover>
    </Dropdown>
  );
}

export function AccountMenu({
  projectId,
  onLeaveHome,
  onOpenSaved,
  compact = true,
}: {
  projectId?: number;
  onLeaveHome?: () => void;
  onOpenSaved?: () => void;
  compact?: boolean;
}) {
  const user = useUser();
  const [savedOpen, setSavedOpen] = useState(false);
  const [error, setError] = useState("");
  const displayName = user.nickname || user.username;
  const initial = Array.from(displayName)[0] ?? "我";

  return (
    <>
      <Dropdown>
        <Button
          variant="ghost"
          isIconOnly={compact}
          fullWidth={!compact}
          aria-label="账号菜单"
          className={compact ? "rounded-full p-0" : "justify-start gap-2 rounded-xl px-1"}>
          <span title={displayName} className="grid size-8 shrink-0 place-items-center rounded-full bg-default text-sm font-medium">{initial}</span>
          {!compact && <span className="truncate text-sm">{displayName}
            {onOpenSaved && <span className="block text-[11px] text-muted">个人工作空间</span>}
          </span>}
        </Button>
        <Dropdown.Popover placement={compact ? "bottom end" : "top start"} className="w-52">
          <div className="border-b border-border px-3 py-2 text-xs">
            <p className="truncate font-medium text-foreground">{displayName}</p>
            <p className="truncate text-muted">{user.username}</p>
          </div>
          <Dropdown.Menu aria-label="账号操作">
            <Dropdown.Item id="saved" textValue="我保存的" onAction={onOpenSaved ?? (() => setSavedOpen(true))}>
              <Bookmark size={15} />
              <span>我保存的</span>
            </Dropdown.Item>
            {onLeaveHome && (
              <Dropdown.Item id="home" textValue="返回首页" onAction={onLeaveHome}>
                <House size={15} />
                <span>返回首页</span>
              </Dropdown.Item>
            )}
            <Dropdown.Item
              id="logout"
              textValue="退出登录"
              onAction={() => void logout().catch(reason => setError(errorText(reason)))}>
              <LogOut size={15} />
              <span>退出登录</span>
            </Dropdown.Item>
          </Dropdown.Menu>
        </Dropdown.Popover>
      </Dropdown>
      {error && (
        <span role="alert" className="text-xs text-danger">
          {error}
        </span>
      )}
      {!onOpenSaved && <LibraryModal open={savedOpen} onOpenChange={setSavedOpen} projectId={projectId} initialTab="我保存的" />}
    </>
  );
}
