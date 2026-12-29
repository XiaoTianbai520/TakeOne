import { useAttachments } from "./assistant/attachmentPicker";
import type { Enclosure } from "./assistant/attachments";
import { Button, TextArea } from "@heroui/react";
import { ArrowUp, Clapperboard, Megaphone, UserRound } from "lucide-react";
import { useRef, useState } from "react";
import { ModelPicker, useTextModels } from "./assistant/modelPicker";
import type { ModelChoice, Submission } from "./assistant/runtime";

const templates = [
  { icon: Clapperboard, label: "故事分镜", text: "把这段海边黄昏重逢的故事拆成 6 个连贯分镜，补充景别、运镜、画面描述与时长。" },
  { icon: UserRound, label: "角色设定", text: "为「夏禾」设计砖红色外套三视图与音色参考，保持面部与服饰跨镜头一致。" },
  { icon: Megaphone, label: "产品宣传片", text: "创作一支 30 秒极简海岸列车宣传片，拆成 5 个镜头，光影克制有电影质感。" },
];

export function Creation({ active, pending, submit, error, draft }: {
  draft?: React.RefObject<string>;
  active: boolean; pending: boolean; submit: (input: Submission) => void; error?: string;
}) {
  const textarea = useRef<HTMLTextAreaElement>(null);
  const [prompt, updatePrompt] = useState(draft?.current ?? "");
  function setPrompt(value: string) {
    if (draft) draft.current = value;
    updatePrompt(value);
  }
  const pointerFocus = useRef(false);
  const [keyboardFocus, setKeyboardFocus] = useState(false);
  const [enclosures, setEnclosures] = useState<Enclosure[]>([]);
  const files = useAttachments(undefined, enclosures, setEnclosures, pending || !active);
  const models = useTextModels();
  const [choice, setChoice] = useState<ModelChoice>();
  const model = choice ? models.find(m => m.providerId === choice.providerId && m.modelId === choice.modelId) : models[0];
  const disabled = !active || pending || !model || files.blocked || (!prompt.trim() && !enclosures.length);
  function start() {
    if (disabled || !model) return;
    submit({ prompt, enclosures, modelId: model.modelId, providerId: model.providerId });
  }
  return <section aria-label="首页创作" className="home-composer">
    <div {...files.handlers} className="home-composer-box" data-keyboard-focus={keyboardFocus || undefined}>
      {error && <p role="alert" className="mb-2 text-sm text-danger">{error}</p>}
      {!model && <p role="status" className="mb-2 text-sm text-muted">
        {models.length ? "所选模型已不可用，请重新选择文本模型。" : "请在「设置 → 文本模型」中启用或添加模型。"}
      </p>}
      {files.chips}
      <TextArea className="home-prompt" rows={3}
        aria-label="创作描述" placeholder="描述一个故事、角色或镜头，直接进入画布与助手协同创作…" value={prompt}
        ref={textarea} readOnly={pending}
        onPointerDown={() => { pointerFocus.current = true; setKeyboardFocus(false); }}
        onFocus={() => setKeyboardFocus(!pointerFocus.current)}
        onBlur={() => { pointerFocus.current = false; setKeyboardFocus(false); }}
        onChange={event => setPrompt(event.target.value)}
        onKeyDown={event => {
          if (event.nativeEvent.isComposing || event.key !== "Enter" || !(event.ctrlKey || event.metaKey)) return;
          event.preventDefault();
          if (!event.repeat) start();
        }} />
      <div className="home-composer-bar">
        {files.buttons}
        <ModelPicker models={models} model={model} choose={setChoice} disabled={pending} />
        <Button className="home-primary ml-auto" isDisabled={disabled} onPress={start}
          aria-keyshortcuts="Control+Enter Meta+Enter">
          {pending ? "正在创建…" : "开始创作"}<ArrowUp size={15} />
        </Button>
      </div>
    </div>
    <div className="home-templates" role="group" aria-label="快捷创作模板">
      {templates.map(({ label, text, icon: Icon }) => <Button key={label} className="home-template-btn" size="sm" variant="ghost"
        isDisabled={pending} onPress={event => {
          pointerFocus.current = event.pointerType !== "keyboard";
          setPrompt(prompt.trim() ? prompt + "\n" + text : text);
          textarea.current?.focus();
        }}><Icon size={14} />{label}</Button>)}
    </div>
  </section>;
}
