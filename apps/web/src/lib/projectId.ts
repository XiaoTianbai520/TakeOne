/** 工作区视图以十进制 ID 字符串作为缓存键，所有 API 都传正整数。 */
export function requireProjectId(value: unknown): number {
  if (typeof value === "string" && /^[1-9]\d*$/.test(value)) value = Number(value);
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value <= 0) throw new Error("无效的项目 ID");
  return value;
}
