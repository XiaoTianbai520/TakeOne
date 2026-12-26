import { workflowParameters } from "./workflowParameters";
import { Button, Checkbox, Input, Label, ListBox, Select, TextArea } from "@heroui/react";
import type { MediaModel, MediaType } from "../mediaModels";

type Data = Record<string, unknown>;
type Patch = (changes: Data) => void;

function positive(values?: number[]) {
  return Array.isArray(values) ? values.filter(value => Number.isSafeInteger(value) && value > 0) : [];
}

function strings(values?: string[]) {
  return Array.isArray(values) ? values.filter(value => typeof value === "string" && value.trim()) : [];
}

function option<T extends number | string>(label: string, choices: T[], selected: unknown, update: (value?: T) => void,
  display: (value: string | number) => string = String) {
  const value = typeof selected === "string" || typeof selected === "number" ? selected : choices[0];
  const invalid = value !== undefined && !choices.some(item => item === value);
  const original = value === undefined ? "" : display(value);
  const field = value !== undefined && <Select className="min-w-0 flex-1" value={"choice:" + String(value)}
    onChange={key => update(choices.find(item => "choice:" + String(item) === key))}>
    <Label>{label}</Label>
    <Select.Trigger className="w-full"><Select.Value className="truncate" /><Select.Indicator /></Select.Trigger>
    <Select.Popover><ListBox>
      {invalid && <ListBox.Item isDisabled id={"choice:" + String(value)} textValue={original + " 不可用"}>{original} 不可用</ListBox.Item>}
      {!choices.length && <ListBox.Item id="default" textValue="默认">默认</ListBox.Item>}
      {choices.map(item => <ListBox.Item key={item} id={"choice:" + String(item)} textValue={display(item)}>{display(item)}</ListBox.Item>)}
    </ListBox></Select.Popover>
  </Select>;
  const options = choices.length ? choices.map(display).join("、") : "模型默认值";
  return { field, value, problem: invalid ? label + " " + original + " 不可用，可选 " + options : "" };
}

function videoParameters(model: MediaModel | undefined, data: Data, patch: Patch) {
  const formats = Array.isArray(model?.durationResolutionMap) ? model.durationResolutionMap : [];
  const durations = [...new Set(formats.flatMap(item => positive(item?.duration)))].sort((a, b) => a - b);
  function resolutions(seconds: unknown) {
    return [...new Set(formats.filter(item => positive(item?.duration).some(s => s === seconds))
      .flatMap(item => strings(item.resolution)))];
  }

  const duration = option("时长", durations, data.duration, seconds => {
    const available = resolutions(seconds);
    patch({ duration: seconds, resolution: available.find(value => value === resolution.value) ?? available[0] });
  }, value => value + " 秒");
  const validResolutions = duration.problem
    ? [...new Set(durations.flatMap(resolutions))]
    : resolutions(duration.value);
  const resolution = option("分辨率", validResolutions, data.resolution, value => patch({ resolution: value }));
  const ratio = option("画面比例", strings(model?.supportedRatios), data.ratio, value => patch({ ratio: value }));
  const audio = model?.audio;
  const generateAudio = typeof data.generateAudio === "boolean" ? data.generateAudio :
    audio === "optional" ? false : audio;
  const audioConflict = model && audio !== "optional" && generateAudio !== audio;
  const audioChoice = audio === undefined ? "默认音轨设置" : audio ? "开启音轨" : "关闭音轨";

  return {
    values: { duration: duration.value, resolution: resolution.value, ratio: ratio.value, generateAudio },
    problems: [duration.problem, resolution.problem, ratio.problem,
      audioConflict && ("音轨" + (generateAudio ? "开启" : "关闭") + "不可用，可改为" + audioChoice)].filter(Boolean),
    fields: <>
      {(duration.field || resolution.field || ratio.field) && <div className="flex gap-3">
        {duration.field}{resolution.field}{ratio.field}
      </div>}
      {generateAudio !== undefined && <Checkbox isSelected={generateAudio} isDisabled={audio !== "optional"}
        onChange={value => patch({ generateAudio: value })}>
        <Checkbox.Content>
          <Checkbox.Control><Checkbox.Indicator /></Checkbox.Control>
          <Label>生成音轨</Label>
        </Checkbox.Content>
      </Checkbox>}
      {audioConflict && <Button size="sm" variant="secondary" onPress={() => patch({ generateAudio: audio })}>
        改为{audioChoice}
      </Button>}
    </>,
  };
}

function audioParameters(model: MediaModel | undefined, data: Data, patch: Patch) {
  const voices = new Map<string, string>();
  if (Array.isArray(model?.voices)) {
    for (const item of model.voices) {
      if (typeof item?.voice === "string" && item.voice.trim() && typeof item.title === "string") {
        voices.set(item.voice, item.title || item.voice);
      }
    }
  }
  const workflow = model?.protocol === "comfyui" ? model : undefined;
  const custom = workflow?.allowCustomVoice;
  const selected = typeof data.voice === "string" ? data.voice : undefined;
  if (custom && selected !== undefined && !voices.has(selected)) voices.set(selected, "自定义音色");
  const voice = option("音色", [...voices.keys()], data.voice, value => patch({ voice: value }), key => voices.get(String(key)) ?? String(key));
  const rate = option("采样率", positive(model?.supportedSampleRates), data.sampleRate, value => patch({ sampleRate: value }),
    value => value + " Hz");
  const language = option("语言", strings(workflow?.supportedLanguages), data.language, value => patch({ language: value }));
  const format = option("音频格式", strings(workflow?.supportedFormats), data.format, value => patch({ format: value }));
  // 逐字稿只更新画布，由预览把文本绑定到实际提交的参考音频。
  const transcript = typeof data.referenceAudioTranscript === "string" ? data.referenceAudioTranscript : "";
  return {
    values: { voice: voice.value, sampleRate: rate.value, language: language.value, format: format.value },
    problems: [voice.problem, rate.problem, language.problem, format.problem,
      transcript && !workflow?.acceptsAudioTranscript && "此模型不支持参考转写，请清空或更换模型"].filter(Boolean),
    fields: <>
      {(voice.field || rate.field) && <div className="flex gap-3">{voice.field}{rate.field}</div>}
      {custom && <label className="grid gap-1">音色描述
        <TextArea rows={2} value={selected ?? voice.value ?? ""} onChange={e => patch({voice: e.target.value})} />
      </label>}
      {(language.field || format.field) && <div className="flex gap-3">{language.field}{format.field}</div>}
      {(workflow?.acceptsAudioTranscript || transcript) && <label className="grid gap-1">参考转写
        <TextArea rows={2} maxLength={2000} value={transcript} onChange={e => patch({referenceAudioTranscript: e.target.value || undefined})} />
      </label>}
    </>,
  };
}

function commonParameters(type: MediaType, model: MediaModel | undefined, data: Data, patch: Patch) {
  if (type === "video") return videoParameters(model, data, patch);
  if (type === "audio") return audioParameters(model, data, patch);

  const size = option("分辨率", strings(model?.imageSizes), data.size, value => patch({ size: value }));
  const ratio = option("画面比例", strings(model?.imageRatios), data.ratio, value => patch({ ratio: value }));
  const n = typeof data.n === "number" ? data.n : 1;
  const max = model?.batch ? 100 : 1;
  return {
    values: { n, size: size.value, ratio: ratio.value },
    problems: [size.problem, ratio.problem, max === 1 && n !== 1 && ("请求 " + n + " 张不可用，此模型每次只能生成 1 张")].filter(Boolean),
    invalidCount: !Number.isInteger(n) || n < 1 || n > max,
    fields: <div className="flex gap-3">
      {size.field}{ratio.field}
      <label className="grid min-w-0 flex-1 gap-2">请求张数
        <Input type="number" className="min-w-0 w-full"
          min={1} max={max} value={n || ""} disabled={max === 1 && n === 1}
          onChange={event => patch({ n: Number(event.target.value) })} />
      </label>
    </div>,
  };
}

function restoredParameters(model: MediaModel | undefined, data: Data, patch: Patch) {
  const values: Data = {};
  const problems: string[] = [];
  const controls = [
    ["negativePrompt", "反向提示词", model?.negativePromptEnabled],
    ["speed", "语速", model?.audioControls?.includes("speed")],
    ["volume", "音量", model?.audioControls?.includes("volume")],
    ["pitch", "音调", model?.audioControls?.includes("pitch")],
    ["seed", "随机种子", model?.numericControls?.includes("seed")],
    ["steps", "采样步数", model?.numericControls?.includes("steps")],
  ] as const;
  const fields = controls.map(([key, title, supported]) => {
    const value = data[key];
    if (value === undefined && (!supported || key === "seed" || key === "steps")) return null;
    if (!supported) {
      problems.push("当前模型不支持" + title + "（" + String(value) + "）");
      return <Button size="sm" key={key} variant="secondary" onPress={() => patch({[key]:undefined})}>移除{title}</Button>;
    }
    if (value !== undefined) values[key] = value;
    if (key === "negativePrompt") {
      if (value !== undefined && typeof value !== "string") problems.push("请核对反向提示词");
      return <label key={key} className="grid gap-1">{title}
        <TextArea aria-label={title} rows={2} maxLength={100000} value={typeof value === "string" ? value : ""}
          onChange={event => patch({[key]:event.target.value})} />
      </label>;
    }
    if (value !== undefined && (typeof value !== "number" || !Number.isFinite(value) ||
        (key === "steps" || key === "seed") && !Number.isSafeInteger(value))) problems.push("请核对" + title);
    return <label key={key} className="grid gap-1">{title}
      <Input aria-label={title} type="number" step="any" value={typeof value === "number" ? String(value) : ""}
        onChange={event => patch({[key]:event.target.value ? Number(event.target.value) : undefined})} />
    </label>;
  });
  return { values, problems, fields };
}

export function modelParameters(type: MediaType, model: MediaModel | undefined, data: Data, patch: Patch) {
  const common = commonParameters(type, model, data, patch);
  const restored = restoredParameters(model, data, patch);
  const custom = workflowParameters(model, data, patch);
  return {
    invalidCount: "invalidCount" in common && common.invalidCount === true,
    values: { ...common.values, ...restored.values, ...custom.values },
    fields: <>{common.fields}{restored.fields}{custom.fields}</>,
    problems: [...common.problems, ...restored.problems, ...custom.problems],
  };
}
