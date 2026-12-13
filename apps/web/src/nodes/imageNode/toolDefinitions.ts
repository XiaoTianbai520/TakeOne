import { z } from "zod";

export const toolDefinitions = {
  setImage: { name: "setImage", description: "选择项目资产库中的图片资产作为节点输出", parameters: z.strictObject({
    assetId: z.string().min(1).max(36),
  }) },
};
