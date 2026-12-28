import { Button, Dropdown } from "@heroui/react";
import { Check, ChevronDown, ShieldAlert, ShieldCheck } from "lucide-react";
import type { AgentApprovalMode } from "@/lib/agentTypes";

const modes: {
  id: AgentApprovalMode;
  title: string;
  description: string;
}[] = [
  {
    id: "required",
    title: "需审批",
    description: "发起媒体生成前按镜头展示提示词原文、模型、参数与请求数量并等待本人确认",
  },
  {
    id: "autonomous",
    title: "自主模式",
    description: "免审批直接生成媒体并自动提取视频主体关键帧；持续生成可能产生供应商费用，可随时切回「需审批」或停止执行。永久删除与向共享项目分享私人内容仍须本人确认。",
  },
];

export function ApprovalModePicker({
  mode,
  disabled,
  onChange,
}: {
  mode: AgentApprovalMode;
  disabled?: boolean;
  onChange: (next: AgentApprovalMode) => void;
}) {
  const autonomous = mode === "autonomous";
  return <Dropdown>
    <Button
      size="sm"
      variant="ghost"
      aria-label="切换审批模式"
      isDisabled={disabled}
      className={autonomous
        ? "approvalAutonomous h-7 gap-1 rounded-full border px-2.5 text-xs font-medium"
        : "h-7 gap-1 rounded-full border border-border bg-surface px-2.5 text-xs font-medium text-foreground"}
    >
      {autonomous ? <ShieldAlert size={13} /> : <ShieldCheck size={13} />}
      <span>{autonomous ? "自主模式" : "需审批"}</span>
      <ChevronDown size={12} />
    </Button>
    <Dropdown.Popover placement="top start" className="w-80 p-1.5">
      <p className="px-2.5 pt-1.5 pb-1 text-xs text-muted">助手审批模式 · 仅当前对话生效</p>
      <Dropdown.Menu
        aria-label="审批模式"
        selectionMode="single"
        disallowEmptySelection
        selectedKeys={new Set([mode])}
        onSelectionChange={keys => {
          if (keys === "all") return;
          const next = keys.values().next().value;
          if (next === "required" || next === "autonomous") onChange(next);
        }}
      >
        {modes.map(item => <Dropdown.Item
          key={item.id}
          id={item.id}
          textValue={item.title}
          className="items-start gap-2 rounded-lg px-2.5 py-2"
        >
          <div className="min-w-0 flex-1 space-y-0.5">
            <div className={item.id === "autonomous" ? "text-xs font-medium text-[var(--warning)]" : "text-xs font-medium"}>
              {item.title}
            </div>
            <p className="whitespace-normal text-xs leading-relaxed text-muted">{item.description}</p>
          </div>
          {mode === item.id && <Check size={14} className={item.id === "autonomous" ? "mt-0.5 shrink-0 text-[var(--warning)]" : "mt-0.5 shrink-0"} />}
        </Dropdown.Item>)}
      </Dropdown.Menu>
    </Dropdown.Popover>
  </Dropdown>;
}
