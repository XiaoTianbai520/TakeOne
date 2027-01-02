import { Button, Modal } from "@heroui/react";
import {
  ArrowUpRight,
  AudioLines,
  BookOpen,
  ChevronDown,
  Clapperboard,
  FileText,
  Film,
  FolderOpen,
  House,
  Image,
  Images,
  LayoutGrid,
  Library,
  LogIn,
  PanelsTopLeft,
  Puzzle,
  RotateCw,
  Search,
  Settings,
  SlidersHorizontal,
  SquareDashed,
  UserPlus,
  Video,
  Waypoints,
  X,
} from "lucide-react";
import { useEffect, useState } from "react";
import { covers } from "./media";
import "./navigation.css";

const groups = [
  [
    "创作空间",
    [
      ["home", "创作首页", House],
      ["projects", "全部项目", FolderOpen],
      ["home-library", "首页素材库", Images],
      ["settings", "设置", Settings],
      ["admin-skills", "管理员技能管理", Puzzle],
      ["help", "使用帮助", BookOpen],
    ],
  ],
  [
    "画布与协作",
    [
      ["flow", "全流程画布", Waypoints],
      ["empty", "空白画布", SquareDashed],
      ["panels", "画布管理与助手", PanelsTopLeft],
      ["search", "快速搜索", Search],
      ["library", "画布素材库", Library],
    ],
  ],
  [
    "内容创作",
    [
      ["text-toc", "长文编辑", FileText],
      ["text-inline", "文本写作", FileText],
      ["image-inline", "图片提示词", Image],
      ["audio-inline", "音频提示词", AudioLines],
      ["video-inline", "视频提示词", Video],
      ["generation-retry", "生成重试", RotateCw],
    ],
  ],
  [
    "拼接与成片",
    [
      ["splice", "拼接视频", Clapperboard],
      ["composed-detail", "成片详情", Film],
    ],
  ],
  [
    "账号与引导",
    [
      ["login", "登录", LogIn],
      ["register", "注册", UserPlus],
      ["hello", "首次配置文本模型", SlidersHorizontal],
    ],
  ],
] as const;

const requested = new URLSearchParams(location.search).get("scene");
export const scene = groups.some(([, entries]) => entries.some(([id]) => id === requested)) ? requested! : "home";
export const start =
  scene === "projects"
    ? "/home?view=projects"
    : scene === "home-library"
      ? "/home?view=library"
      : ["home", "settings", "help", "login", "register", "hello"].includes(scene)
        ? "/home"
        : "/workspace?projectId=1";

export function PrototypeNav() {
  const [open, setOpen] = useState(false);
  const [hidden, setHidden] = useState(false);
  useEffect(() => {
    function key(event: KeyboardEvent) {
      if (event.key !== "F2" || event.repeat) return;
      event.preventDefault();
      setHidden(false);
      setOpen((value) => !value);
    }
    document.addEventListener("keydown", key, true);
    return () => document.removeEventListener("keydown", key, true);
  }, []);
  const theme = document.documentElement.dataset.theme;
  return (
    <>
      {!hidden && (
        <button
          type="button"
          className="preview-launch"
          aria-keyshortcuts="F2"
          aria-haspopup="dialog"
          onClick={() => setOpen(true)}
          title="按 F2 打开原型导航">
          <LayoutGrid size={14} />
          原型导航
          <ChevronDown size={13} />
        </button>
      )}
      <Modal isOpen={open} onOpenChange={setOpen}>
        <Modal.Backdrop className="preview-backdrop" UNSTABLE_portalContainer={document.querySelector<HTMLDialogElement>("dialog:modal") ?? undefined}>
          <Modal.Container placement="center">
            <Modal.Dialog aria-label="原型导航" className="preview-map">
              <header style={{ backgroundImage: "linear-gradient(90deg, #101419 28%, #101419dd 36%, transparent 75%),url(" + covers[0] + ")" }}>
                <p>TakeOne　 /　 离线预览</p>
                <Modal.Heading>原型导航</Modal.Heading>
                <Modal.CloseTrigger aria-label="关闭导航">
                  <X size={18} />
                </Modal.CloseTrigger>
              </header>
              <nav aria-label="原型场景">
                {groups.map(([title, entries]) => (
                  <section key={title}>
                    <h2>{title}</h2>
                    {entries.map(([id, label, Icon]) => (
                      <a
                        key={id}
                        href={"?scene=" + id + "&theme=" + theme}
                        onClick={(event) => {
                          if (event.currentTarget.search === location.search && !event.ctrlKey && !event.metaKey) {
                            event.preventDefault();
                            history.replaceState(null, "", event.currentTarget.href);
                            location.reload();
                          }
                        }}>
                        <Icon size={17} />
                        {label}
                        <ArrowUpRight size={14} />
                      </a>
                    ))}
                  </section>
                ))}
              </nav>
              <footer>
                <span>切换场景将重置样例。请勿输入真实密码或密钥。</span>
                <Button
                  size="sm"
                  variant="ghost"
                  onPress={() => {
                    setHidden(true);
                    setOpen(false);
                  }}>
                  隐藏导航入口　F2 恢复
                </Button>
              </footer>
            </Modal.Dialog>
          </Modal.Container>
        </Modal.Backdrop>
      </Modal>
    </>
  );
}
