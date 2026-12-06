import type { FfmpegCommand, FfmpegCommandOptions } from "./types";

export const chainMethods = [
  "input", "addInput", "mergeAdd", "withInputFormat", "inputFormat", "fromFormat",
  "withInputFps", "withInputFPS", "withFpsInput", "withFPSInput", "inputFPS", "inputFps", "fpsInput", "FPSInput",
  "nativeFramerate", "withNativeFramerate", "native", "setStartTime", "seekInput", "loop",
  "withNoAudio", "noAudio", "withAudioCodec", "audioCodec", "withAudioBitrate", "audioBitrate",
  "withAudioChannels", "audioChannels", "withAudioFrequency", "audioFrequency", "withAudioQuality", "audioQuality",
  "withAudioFilter", "withAudioFilters", "audioFilter", "audioFilters", "withNoVideo", "noVideo",
  "withVideoCodec", "videoCodec", "withVideoBitrate", "videoBitrate", "withVideoFilter", "withVideoFilters", "videoFilter", "videoFilters",
  "withOutputFps", "withOutputFPS", "withFpsOutput", "withFPSOutput", "withFps", "withFPS", "outputFPS", "outputFps", "fpsOutput", "FPSOutput", "fps", "FPS",
  "takeFrames", "withFrames", "frames", "keepPixelAspect", "keepDisplayAspect", "keepDisplayAspectRatio", "keepDAR",
  "withSize", "setSize", "size", "withAspect", "withAspectRatio", "setAspect", "setAspectRatio", "aspect", "aspectRatio",
  "applyAutopadding", "applyAutoPadding", "applyAutopad", "applyAutoPad", "withAutopadding", "withAutoPadding", "withAutopad", "withAutoPad", "autoPad", "autopad",
  "addOutput", "output", "seekOutput", "seek", "withDuration", "setDuration", "duration", "toFormat", "withOutputFormat", "outputFormat", "format", "map",
  "addInputOption", "addInputOptions", "withInputOption", "withInputOptions", "inputOption", "inputOptions",
  "addOutputOption", "addOutputOptions", "addOption", "addOptions", "withOutputOption", "withOutputOptions", "withOption", "withOptions", "outputOption", "outputOptions",
  "filterGraph", "complexFilter", "clone", "renice",
] as const satisfies readonly (keyof FfmpegCommand)[];

export const runMethods = [
  "run", "save", "saveToFile", "takeScreenshots", "thumbnail", "thumbnails", "screenshot", "screenshots", "mergeToFile", "concatenate", "concat",
] as const satisfies readonly (keyof FfmpegCommand)[];

export const queryMethods = [
  "ffprobe", "availableFilters", "getAvailableFilters", "availableCodecs", "getAvailableCodecs",
  "availableEncoders", "getAvailableEncoders", "availableFormats", "getAvailableFormats",
] as const satisfies readonly (keyof FfmpegCommand)[];

export type FfmpegCallOptions = Pick<FfmpegCommandOptions, "cwd" | "niceness" | "priority" | "stdoutLines" | "timeout"> & { source?: string };
export type FfmpegCall = { method: string; args: unknown[]; undefinedArgs?: number[] };
export type FfmpegRequest = { directory: string; requestId: string; options: FfmpegCallOptions; calls: FfmpegCall[]; operation: FfmpegCall };
export type FfmpegRemoteEvent = { event: string; args: unknown[] };
