import { z } from "zod";

export const toolDefinitions = {
  setVideo: { name: "setVideo", description: "选择项目资产库中的视频资产作为节点输出", parameters: z.strictObject({
    assetId: z.string().min(1).max(36),
  }) },
};
