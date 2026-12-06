export type PluginType = "skill";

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
}
