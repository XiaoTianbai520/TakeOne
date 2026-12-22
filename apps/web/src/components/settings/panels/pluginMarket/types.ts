export type PluginType = "skill";

/** 技能真实归属：personal 个人；project 项目（项目成员共享）；builtin 内置只读。 */
export type PluginScope = "personal" | "project" | "builtin";

export interface Plugin {
  key: string;
  type: PluginType;
  name: string;
  displayName: string;
  author?: string;
  description?: string;
  github?: string;
  version?: string;
  enabled?: boolean;
  /** 服务端返回的技能真实归属；项目视图下列表可能混合项目、个人与内置同名技能。 */
  scope?: PluginScope | string | null;
}
