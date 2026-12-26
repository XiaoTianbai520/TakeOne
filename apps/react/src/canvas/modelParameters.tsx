import { workflowParameters } from "./workflowParameters";
import { Button } from "@heroui/react";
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
  const field = value !== undefined && <label className="grid min-w-0 flex-1 gap-2">{label}
    <select aria-label={label} className="min-w-0 w-full rounded-xl border border-border bg-background p-2 text-sm"
      value={value} onChange={event => update(choices.find(item => String(item) === event.target.value))}>
      {invalid && <option disabled value={value}>{original} 不可用</option>}
      {!choices.length && <option value="">默认</option>}
      {choices.map(item => <option key={item} value={item}>{display(item)}</option>)}
    </select>
  </label>;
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
      {generateAudio !== undefined && <label className="flex items-center gap-2">
        <input type="checkbox" checked={generateAudio} disabled={audio !== "optional"}
          onChange={event => patch({ generateAudio: event.target.checked })} />
        生成音轨
      </label>}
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
  const voice = option("音色", [...voices.keys()], data.voice, value => patch({ voice: value }), key => voices.get(String(key)) ?? String(key));
  const rate = option("采样率", positive(model?.supportedSampleRates), data.sampleRate, value => patch({ sampleRate: value }),
    value => value + " Hz");
  return {
    values: { voice: voice.value, sampleRate: rate.value },
    problems: [voice.problem, rate.problem].filter(Boolean),
    fields: (voice.field || rate.field) && <div className="flex gap-3">{voice.field}{rate.field}</div>,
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
        <input type="number" className="min-w-0 w-full rounded-xl border border-border bg-background p-2 text-sm"
          min={1} max={max} value={n || ""} disabled={max === 1 && n === 1}
          onChange={event => patch({ n: Number(event.target.value) })} />
      </label>
    </div>,
  };
}

export function modelParameters(type: MediaType, model: MediaModel | undefined, data: Data, patch: Patch) {
  const common = commonParameters(type, model, data, patch);
  const custom = workflowParameters(model, data, patch);
  return {
    invalidCount: "invalidCount" in common && common.invalidCount === true,
    values: { ...common.values, ...custom.values },
    fields: <>{common.fields}{custom.fields}</>,
    problems: [...common.problems, ...custom.problems],
  };
}
