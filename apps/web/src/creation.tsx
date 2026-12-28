import { useAttachments } from "./assistant/attachmentPicker";
import type { Enclosure } from "./assistant/attachments";
import { Button, ListBox, Select, TextArea } from "@heroui/react";
import { ArrowUp, Clapperboard, Megaphone, UserRound } from "lucide-react";
import { useRef, useState } from "react";
import { ModelPicker, useTextModels } from "./assistant/modelPicker";
import type { ModelChoice, Submission } from "./assistant/runtime";
import type { Project } from "./projects";

const templates = [
  { icon: Clapperboard, label: "故事分镜", text: "把这段雨夜重逢的故事拆成 6 个连贯分镜，补充景别、运镜、画面描述与时长。" },
  { icon: UserRound, label: "角色设定", text: "为赛博古风悬疑主角设计角色设定与三视图，保持面部与服饰一致。" },
  { icon: Megaphone, label: "产品宣传片", text: "创作一支 30 秒极简产品宣传片，拆成 5 个镜头，光影克制有质感。" },
];

export function Creation({ projects, submit }: {
  projects: Project[]; submit: (input: Submission, projectId?: number) => void;
}) {
  const textarea = useRef<HTMLTextAreaElement>(null);
  const [prompt, setPrompt] = useState("");
  const [projectId, setProjectId] = useState<number>();
  const [enclosures, setEnclosures] = useState<Enclosure[]>([]);
  const files = useAttachments(projectId, enclosures, setEnclosures);
  const models = useTextModels();
  const [choice, setChoice] = useState<ModelChoice>();
  const model = choice ? models.find(m => m.providerId === choice.providerId && m.modelId === choice.modelId) : models[0];
  const missing = projectId !== undefined && !projects.some(item => item.id === projectId);
  return <section aria-label="首页创作" className="mx-auto mt-6 mb-12 max-w-3xl">
    <div {...files.handlers} className="rounded-3xl border border-border bg-surface p-4 shadow-sm focus-within:border-muted">
      {files.chips}
      <TextArea className="min-h-24 w-full resize-none border-0 bg-transparent p-2 shadow-none" rows={3}
        aria-label="创作描述" placeholder="描述一个故事、角色或镜头…" value={prompt}
        ref={textarea} onChange={event => setPrompt(event.target.value)} />
      <div className="mt-3 flex items-center gap-2">
        {files.buttons}
        <ModelPicker models={models} model={model} choose={setChoice} />
        <Select aria-label="创作项目" className="min-w-0 max-w-48" value={projectId ?? "new"}
          onChange={key => {
            setProjectId(key === "new" ? undefined : Number(key));
            setEnclosures(enclosures.filter(item => item.kind !== "canvasText").map(item =>
              item.kind === "privateMarkdownFile" ? { key: item.key, kind: item.kind, name: item.name, file: item.file } : item));
          }}>
          <Select.Trigger className="max-w-full"><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
          <Select.Popover><ListBox>
            <ListBox.Item id="new" textValue="新建项目">新建项目</ListBox.Item>
            {missing && <ListBox.Item isDisabled id={projectId} textValue="项目已不可用">项目已不可用</ListBox.Item>}
            {projects.map(item => <ListBox.Item key={item.id} id={item.id} textValue={item.name}>{item.name}</ListBox.Item>)}
          </ListBox></Select.Popover>
        </Select>
        <Button className="ml-auto rounded-full" isDisabled={missing || !model || files.blocked || (!prompt.trim() && !enclosures.length)}
          onPress={() => model && submit({ prompt, enclosures, modelId: model.modelId, providerId: model.providerId }, projectId)}>
          开始创作<ArrowUp size={16} />
        </Button>
      </div>
    </div>
    <div className="mt-3 flex justify-center gap-3" role="group" aria-label="快捷创作模板">
      {templates.map(({ label, text, icon: Icon }) => <Button key={label} size="sm" variant="ghost" onPress={() => {
        setPrompt(current => current.trim() ? current + "\n" + text : text);
        textarea.current?.focus();
      }}><Icon size={16} />{label}</Button>)}
    </div>
  </section>;
}
