export const languageOptions = [
  { label: "中文", value: "zh-CN" },
  { label: "英文", value: "en" },
];
export const sampleRateOptions = [8000, 16000, 24000, 48000];
export const formatOptions = ["wav", "mp3", "pcm", "ogg_opus"];

export interface AudioReferenceSourceItem {
  dataType: string | string[];
  value?: unknown;
}

export function buildAudioReferencePayload(
  references: AudioReferenceSourceItem[],
  transcript: string | undefined,
  acceptsAudioTranscript: boolean,
): { path: string; mimeType: string; text?: string }[] {
  const cleanTranscript = transcript?.trim() ?? "";
  const audios: { path: string; mimeType: string; text?: string }[] = [];
  for (const item of references) {
    if (item.dataType !== "AUDIO" || !item.value || typeof item.value !== "object") continue;
    const candidate = item.value as { url?: unknown; mimeType?: unknown };
    if (typeof candidate.url !== "string" || typeof candidate.mimeType !== "string") continue;
    const isFirstAudio = audios.length === 0;
    audios.push({
      path: candidate.url,
      mimeType: candidate.mimeType,
      ...(isFirstAudio && cleanTranscript && acceptsAudioTranscript ? { text: cleanTranscript } : {}),
    });
  }
  return audios;
}
