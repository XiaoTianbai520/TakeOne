export const nodeLabels = {
  textNode: "文本",
  imageNode: "图片",
  videoNode: "视频",
  audioNode: "音频",
};

export type NodeType = keyof typeof nodeLabels;
