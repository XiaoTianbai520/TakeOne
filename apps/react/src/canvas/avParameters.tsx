import type { MediaModel } from "../mediaModels";

type Data = Record<string, unknown>;
type Patch = (changes: Data) => void;

function positive(values?: number[]) {
  return Array.isArray(values) ? values.filter(value => Number.isSafeInteger(value) && value > 0) : [];
}

function strings(values?: string[]) {
  return Array.isArray(values) ? values.filter(value => typeof value === "string" && value.trim()) : [];
}

function option<T extends number | string>(label: string, choices: T[], selected: unknown, update: (value?: T) => void,
  display: (value: T) => string = String) {
  const value = typeof selected === "string" || typeof selected === "number" ? selected : choices[0];
  const invalid = value !== undefined && !choices.some(item => item === value);
  const field = value !== undefined && <label className="grid min-w-0 flex-1 gap-2">{label}
    <select aria-label={label} className="min-w-0 w-full rounded-xl border border-border bg-background p-2 text-sm"
      value={value} onChange={event => update(choices.find(item => String(item) === event.target.value))}>
      {invalid && <option disabled value={value}>{value} 不可用</option>}
      {!choices.length && <option value="">默认</option>}
      {choices.map(item => <option key={item} value={item}>{display(item)}</option>)}
    </select>
  </label>;
  return { field, value, problem: invalid ? "当前模型不支持所选" + label : "" };
}

function videoParameters(model: MediaModel, data: Data, patch: Patch) {
  const formats = Array.isArray(model.durationResolutionMap) ? model.durationResolutionMap : [];
  const durations = [...new Set(formats.flatMap(item => positive(item?.duration)))].sort((a, b) => a - b);
  function resolutions(seconds: unknown) {
    return [...new Set(formats.filter(item => positive(item?.duration).some(s => s === seconds))
      .flatMap(item => strings(item.resolution)))];
  }

  const duration = option("时长", durations, data.duration, seconds => {
    const available = resolutions(seconds);
    patch({ duration: seconds, resolution: available.find(value => value === resolution.value) ?? available[0] });
  }, value => value + " 秒");
  const resolution = option("分辨率", resolutions(duration.value), data.resolution, value => patch({ resolution: value }));
  const ratio = option("画面比例", strings(model.supportedRatios), data.ratio, value => patch({ ratio: value }));
  const generateAudio = model.audio === "optional" ? data.generateAudio === true :
    typeof model.audio === "boolean" ? model.audio : undefined;

  return {
    values: { duration: duration.value, resolution: resolution.value, ratio: ratio.value, generateAudio },
    problem: duration.problem || resolution.problem || ratio.problem,
    fields: <>
      {(duration.field || resolution.field || ratio.field) && <div className="flex gap-3">
        {duration.field}{resolution.field}{ratio.field}
      </div>}
      {generateAudio !== undefined && <label className="flex items-center gap-2">
        <input type="checkbox" checked={generateAudio} disabled={model.audio !== "optional"}
          onChange={event => patch({ generateAudio: event.target.checked })} />
        生成音轨
      </label>}
    </>,
  };
}

function audioParameters(model: MediaModel, data: Data, patch: Patch) {
  const voices = new Map<string, string>();
  if (Array.isArray(model.voices)) {
    for (const item of model.voices) {
      if (typeof item?.voice === "string" && item.voice.trim() && typeof item.title === "string") {
        voices.set(item.voice, item.title || item.voice);
      }
    }
  }
  const voice = option("音色", [...voices.keys()], data.voice, value => patch({ voice: value }), key => voices.get(key)!);
  const rate = option("采样率", positive(model.supportedSampleRates), data.sampleRate, value => patch({ sampleRate: value }),
    value => value + " Hz");
  return {
    values: { voice: voice.value, sampleRate: rate.value },
    problem: voice.problem || rate.problem,
    fields: (voice.field || rate.field) && <div className="flex gap-3">{voice.field}{rate.field}</div>,
  };
}

export function avParameters(model: MediaModel | undefined, data: Data, patch: Patch) {
  if (model?.type === "video") return videoParameters(model, data, patch);
  if (model?.type === "audio") return audioParameters(model, data, patch);
}
