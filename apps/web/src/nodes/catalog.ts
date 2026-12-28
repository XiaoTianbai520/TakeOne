export const nodeLabels = {
  textNode: "文本",
  imageNode: "图片",
  imageGenerationNode: "图片生成",
  videoNode: "视频",
  videoGenerationNode: "视频生成",
  audioNode: "音频",
  audioGenerationNode: "音频生成",
  videoEditorNode: "剪辑器",
};

export type NodeType = keyof typeof nodeLabels;
