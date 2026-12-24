import { describe, expect, it } from "vitest";
import { buildAudioReferencePayload } from "@/nodes/audioGenerationNode/audioSettings";
import { validateModelReferencesForCanvas } from "@/components/settings/panels/mediaModel/comfyUiWorkflowApi";
import {
  findCanvasMediaModel,
  resolveCanvasModelSelectValue,
} from "@/components/settings/panels/mediaModel/comfyUiPresetApi";

describe("Breeze TTS 2 audio canvas", () => {
  const models = [
    {
      providerId: "cui_breeze_1",
      providerLabel: "本地 ComfyUI（127.0.0.1:8188）",
      modelId: "breezeTtsDesign",
      label: "Breeze 声音设计 · TEXT_TO_SPEECH",
      type: "audio" as const,
    },
    {
      providerId: "cui_breeze_1",
      providerLabel: "本地 ComfyUI（127.0.0.1:8188）",
      modelId: "breezeTtsClone",
      label: "Breeze 音色克隆 · VOICE_CLONE",
      type: "audio" as const,
    },
    {
      providerId: "cui_breeze_1",
      providerLabel: "本地 ComfyUI（127.0.0.1:8188）",
      modelId: "breezeTtsDirection",
      label: "Breeze 声音导演 · VOICE_DIRECTION",
      type: "audio" as const,
    },
  ];

  it("matches all three current Breeze models", () => {
    for (const modelId of ["breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection"]) {
      const key = JSON.stringify(["cui_breeze_1", modelId]);
      const matched = findCanvasMediaModel(models, key);
      expect(matched?.providerId).toBe("cui_breeze_1");
      expect(matched?.modelId).toBe(modelId);
      expect(resolveCanvasModelSelectValue(models, key))
        .toBe(JSON.stringify(["cui_breeze_1", modelId]));
    }
  });

  it("attaches reference transcript to the first AUDIO item even when preceded by STRING references", () => {
    const payload = buildAudioReferencePayload(
      [
        { dataType: "STRING", value: "额外参考台词" },
        { dataType: "AUDIO", value: { url: "assets/ref-speaker.wav", mimeType: "audio/wav" } },
      ],
      "  参考音频的逐字稿  ",
      true,
    );
    expect(payload).toEqual([
      { path: "assets/ref-speaker.wav", mimeType: "audio/wav", text: "参考音频的逐字稿" },
    ]);

    const withoutTranscript = buildAudioReferencePayload(
      [{ dataType: "AUDIO", value: { url: "assets/ref-speaker.wav", mimeType: "audio/wav" } }],
      "   ",
      true,
    );
    expect(withoutTranscript).toEqual([
      { path: "assets/ref-speaker.wav", mimeType: "audio/wav" },
    ]);

    const disabledTranscript = buildAudioReferencePayload(
      [{ dataType: "AUDIO", value: { url: "assets/ref-speaker.wav", mimeType: "audio/wav" } }],
      "忽略",
      false,
    );
    expect(disabledTranscript).toEqual([
      { path: "assets/ref-speaker.wav", mimeType: "audio/wav" },
    ]);
  });

  it("validates Breeze TTS reference audio constraints for Design vs Clone/Direction", () => {
    const designSpec = {
      images: { enabled: false, required: false },
      audios: { enabled: false, required: false },
    };
    const cloneOrDirectionSpec = {
      images: { enabled: false, required: false },
      audios: { enabled: true, required: true, minCount: 1, maxCount: 1 },
      maxTotalCount: 1,
    };

    expect(validateModelReferencesForCanvas(designSpec, { images: 0, audios: 0 })).toBeNull();
    expect(validateModelReferencesForCanvas(designSpec, { images: 0, audios: 1 })).toContain("不支持");

    expect(validateModelReferencesForCanvas(cloneOrDirectionSpec, { images: 0, audios: 0 })).toContain("参考音频");
    expect(validateModelReferencesForCanvas(cloneOrDirectionSpec, { images: 0, audios: 1 })).toBeNull();
    expect(validateModelReferencesForCanvas(cloneOrDirectionSpec, { images: 0, audios: 2 })).toContain("超出");
  });
});
