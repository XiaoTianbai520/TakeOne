type PresetInput = {
  id: string;
  label: string;
  rules?: readonly unknown[];
  models?: readonly unknown[];
};

const defaultComfyBaseUrl = "http://127.0.0.1:8188";
const localPriceHint = {
  price: "本地算力",
  tips: "消耗本机显存、内存与电力，无远程生成接口费用",
};

function buildQwenImage21Workflows() {
  const baseNodes = {
    "1": { class_type: "UNETLoader", inputs: { unet_name: "qwen_image_2.1_int8_convrot.safetensors", weight_dtype: "default" } },
    "2": { class_type: "CLIPLoader", inputs: { clip_name: "qwen3vl_8b_w4a8.safetensors", type: "qwen_image", device: "default" } },
    "3": { class_type: "VAELoader", inputs: { vae_name: "qwen_image_2.1_vae_bf16.safetensors" } },
    "5": { class_type: "EmptyLatentImage", inputs: { width: 1024, height: 1024, batch_size: 1 } },
    "6": { class_type: "QwenImage21Cache", inputs: { model: ["1", 0], device: "auto", dtype: "default" } },
    "7": { class_type: "KSampler", inputs: { model: ["6", 0], positive: ["4", 0], negative: ["4", 1], latent_image: ["5", 0], seed: 1338, steps: 25, cfg: 1.0, sampler_name: "euler", scheduler: "simple", denoise: 1.0 } },
    "8": { class_type: "VAEDecode", inputs: { samples: ["7", 0], vae: ["3", 0] } },
  };
  const commonBindings = {
    "4.inputs.prompt": "{{prompt}}",
    "4.inputs.negative_prompt": "{{negativePrompt}}",
    "4.inputs.resolution": "{{resolution}}",
    "5.inputs.width": "{{computedWidth}}",
    "5.inputs.height": "{{computedHeight}}",
    "6.inputs.device": "{{cacheDevice}}",
    "7.inputs.seed": "{{seed}}",
    "7.inputs.steps": "{{steps}}",
  };
  return {
    qwenImage21Text: {
      outputNodeId: "9",
      outputField: "images",
      graph: {
        ...baseNodes,
        "4": { class_type: "TextEncodeQwenImage21", inputs: { clip: ["2", 0], prompt: "", negative_prompt: "", resolution: 1024 } },
        "9": { class_type: "SaveImage", inputs: { images: ["8", 0], filename_prefix: "QwenImage21Local/textToImage" } },
      },
      bindings: commonBindings,
    },
    qwenImage21Edit: {
      outputNodeId: "9",
      outputField: "images",
      uploads: [{ varName: "image0", sourceField: "images.0", required: true }],
      graph: {
        ...baseNodes,
        "4": { class_type: "TextEncodeQwenImage21", inputs: { clip: ["2", 0], prompt: "", negative_prompt: "", resolution: 1024, vae: ["3", 0], "images.image_1": ["10", 0] } },
        "9": { class_type: "SaveImage", inputs: { images: ["8", 0], filename_prefix: "QwenImage21Local/imageToImage" } },
        "10": { class_type: "LoadImage", inputs: { image: "qwenImage21Reference.png" } },
      },
      bindings: { ...commonBindings, "10.inputs.image": "{{uploaded.image0}}" },
    },
  };
}

function buildH3Local3060Workflows() {
  const baseNodes = {
    "1": { class_type: "UNETLoader", inputs: { unet_name: "minimax_h3_fl2va_pruned_int8_convrot.safetensors", weight_dtype: "default" } },
    "2": { class_type: "CLIPLoader", inputs: { clip_name: "qwen3vl_32b_minimax_h3_int8_convrot.safetensors", type: "minimax", device: "default" } },
    "3": { class_type: "VAELoader", inputs: { vae_name: "minimax_h3_video_vae_fp16.safetensors" } },
    "4": { class_type: "VAELoader", inputs: { vae_name: "minimax_h3_audio_vae_fp32.safetensors" } },
    "6": { class_type: "BasicGuider", inputs: { model: ["23", 0], conditioning: ["5", 0] } },
    "7": { class_type: "BasicScheduler", inputs: { model: ["23", 0], scheduler: "simple", steps: 4, denoise: 1 } },
    "8": { class_type: "RandomNoise", inputs: { noise_seed: 1338 } },
    "9": { class_type: "KSamplerSelect", inputs: { sampler_name: "euler" } },
    "10": { class_type: "SamplerCustomAdvanced", inputs: { noise: ["8", 0], guider: ["6", 0], sampler: ["9", 0], sigmas: ["7", 0], latent_image: ["5", 1] } },
    "11": { class_type: "VAEDecode", inputs: { samples: ["10", 0], vae: ["3", 0] } },
    "12": { class_type: "VAEDecodeAudio", inputs: { samples: ["10", 0], vae: ["4", 0] } },
    "13": { class_type: "CreateVideo", inputs: { images: ["11", 0], audio: ["12", 0], fps: 24, bit_depth: 8 } },
    "14": { class_type: "SaveVideo", inputs: { video: ["13", 0], filename_prefix: "H3Local/output", format: "mp4", "format.codec": "h264", "format.codec.encoding": "auto" } },
    "20": { class_type: "LoraLoaderModelOnly", inputs: { model: ["1", 0], lora_name: "minimax_h3_fl2v_turbo_4step_v1.0_768p_comfyui_bf16.safetensors", strength_model: 1.0 } },
    "21": { class_type: "MiniMaxH3SigmaShift", inputs: { model: ["20", 0], shift_video: 6.0, shift_audio: 3.0 } },
    "22": { class_type: "PathchSageAttentionKJ", inputs: { model: ["21", 0], sage_attention: "sageattn_qk_int8_pv_fp16_cuda", allow_compile: false } },
    "23": { class_type: "MiniMaxChunkFeedForward", inputs: { model: ["22", 0], chunks: 4, seq_threshold: 4096 } },
  };
  const baseBindings = {
    "5.inputs.prompt": "{{prompt}}",
    "5.inputs.length": "{{computedLength}}",
    "8.inputs.noise_seed": "{{seed}}",
  };
  const t2v = {
    outputNodeId: "14",
    outputField: "videos",
    graph: {
      ...baseNodes,
      "5": { class_type: "MiniMaxH3ImageToVideo", inputs: { clip: ["2", 0], vae: ["3", 0], prompt: "", width: 608, height: 352, length: 124 } },
    },
    bindings: baseBindings,
  };
  const i2v = {
    outputNodeId: "14",
    outputField: "videos",
    uploads: [{ varName: "firstFrame", sourceField: "firstFrame", required: true }],
    graph: {
      ...baseNodes,
      "5": { class_type: "MiniMaxH3ImageToVideo", inputs: { clip: ["2", 0], vae: ["3", 0], prompt: "", width: 608, height: 352, length: 124, first_frame: ["15", 0] } },
      "15": { class_type: "LoadImage", inputs: { image: "h3LocalFirst.png" } },
    },
    bindings: { ...baseBindings, "15.inputs.image": "{{uploaded.firstFrame}}" },
  };
  const fl2v = {
    outputNodeId: "14",
    outputField: "videos",
    uploads: [
      { varName: "firstFrame", sourceField: "firstFrame", required: true },
      { varName: "lastFrame", sourceField: "lastFrame", required: true },
    ],
    graph: {
      ...baseNodes,
      "5": { class_type: "MiniMaxH3ImageToVideo", inputs: { clip: ["2", 0], vae: ["3", 0], prompt: "", width: 608, height: 352, length: 124, first_frame: ["15", 0], last_frame: ["16", 0] } },
      "15": { class_type: "LoadImage", inputs: { image: "h3LocalFirst.png" } },
      "16": { class_type: "LoadImage", inputs: { image: "h3LocalLast.png" } },
    },
    bindings: {
      ...baseBindings,
      "15.inputs.image": "{{uploaded.firstFrame}}",
      "16.inputs.image": "{{uploaded.lastFrame}}",
    },
  };
  return {
    default: t2v,
    video: t2v,
    h3LocalText: t2v,
    h3LocalImage: i2v,
    h3LocalFirstLast: fl2v,
  };
}

function buildBreezeTtsWorkflows() {
  const loaderNode = {
    "1": {
      class_type: "BreezeTTS2LoadModel",
      inputs: { checkpoint: "int8 hybrid (recommended)", decode_mode: "cuda_graphs", download_if_missing: false },
    },
  };
  const saveNode = {
    "9": {
      class_type: "SaveAudioAdvanced",
      inputs: { audio: ["2", 0], filename_prefix: "BreezeTtsLocal/audio", format: "flac" },
    },
  };
  const design = {
    outputNodeId: "9",
    outputField: "audio",
    graph: {
      ...loaderNode,
      "2": {
        class_type: "BreezeTTS2VoiceDesign",
        inputs: {
          breeze_model: ["1", 0],
          text: "",
          instruction: "自然清晰、富有情绪表现力的中文配音",
          cfg_scale: 4,
          max_new_tokens: 1500,
          temperature: 0.9,
          top_k: 50,
          top_p: 1,
          repetition_penalty: 1.1,
          depth_temperature: 0.9,
          depth_top_k: 50,
          depth_top_p: 1,
          seed: 1338,
        },
      },
      ...saveNode,
    },
    bindings: {
      "2.inputs.text": "{{prompt}}",
      "2.inputs.seed": "{{seed}}",
      "9.inputs.format": "{{format}}",
    },
  };
  const clone = {
    outputNodeId: "9",
    outputField: "audio",
    uploads: [{ varName: "refAudio", sourceField: "audios.0", required: true }],
    graph: {
      ...loaderNode,
      "2": { class_type: "LoadAudio", inputs: { audio: "breezeRef.wav" } },
      "3": {
        class_type: "BreezeWhisperTranscribe",
        inputs: { audio: ["2", 0], model: "whisper-large-v3-turbo", dtype: "auto", language: "auto", task: "transcribe", chunk_length_s: 30, download_if_missing: false },
      },
      "4": {
        class_type: "BreezeTTS2VoiceClone",
        inputs: {
          breeze_model: ["1", 0],
          text: "",
          reference_audio: ["2", 0],
          reference_text: ["3", 1],
          cfg_scale: 1,
          max_new_tokens: 1500,
          temperature: 0.9,
          top_k: 50,
          top_p: 1,
          repetition_penalty: 1.1,
          depth_temperature: 0.9,
          depth_top_k: 50,
          depth_top_p: 1,
          seed: 1338,
        },
      },
      "9": {
        class_type: "SaveAudioAdvanced",
        inputs: { audio: ["4", 0], filename_prefix: "BreezeTtsLocal/clone", format: "flac" },
      },
    },
    bindings: {
      "2.inputs.audio": "{{uploaded.refAudio}}",
      "4.inputs.text": "{{prompt}}",
      "4.inputs.seed": "{{seed}}",
      "9.inputs.format": "{{format}}",
    },
  };
  return {
    default: design,
    audio: design,
    breezeTtsDesign: design,
    breezeTtsClone: clone,
    breezeTtsDirection: clone,
  };
}

export function buildComfyUiDeclarativeTemplate(provider: PresetInput): string | null {
  let workflows: Record<string, unknown> | null = null;
  if (provider.id === "qwenImage21Local") workflows = buildQwenImage21Workflows();
  else if (provider.id === "h3Local3060") workflows = buildH3Local3060Workflows();
  else if (provider.id === "breezeTtsLocal") workflows = buildBreezeTtsWorkflows();
  if (!workflows) return null;

  return JSON.stringify({
    id: provider.id,
    label: provider.label,
    protocol: "comfyui",
    baseUrl: defaultComfyBaseUrl,
    rules: provider.rules ?? [],
    priceHint: localPriceHint,
    models: provider.models ?? [],
    comfyui: { workflows },
  }, null, 2);
}
