import { describe, expect, it } from "vitest";
import {
  createEmptyFieldDraft,
  fieldsToDrafts,
  parseOptions,
  profileGroupSummary,
  profileToDraft,
  reconcileProfileFilter,
  toggleProfileFilter,
  validateProfileDraft,
  validateTypeDraft,
} from "../../src/components/assetLibrary/creativeProfiles";
import type { CreativeFieldDefinition, CreativeProfileView } from "../../src/components/assetLibrary/types";

const fields: CreativeFieldDefinition[] = [
  { key: "height", label: "身高", type: "number", required: true, options: null },
  { key: "mood", label: "气质", type: "select", required: false, options: ["冷峻", "温和"] },
  { key: "bio", label: "简介", type: "textarea", required: false, options: null },
];

describe("creativeProfiles type validation", () => {
  it("maps field definitions into editable drafts and parses select options", () => {
    const drafts = fieldsToDrafts(fields);
    expect(drafts[1]).toMatchObject({ key: "mood", type: "select", required: false, optionsText: "冷峻\n温和" });
    expect(parseOptions(" 冷峻, 温和\n\n冷峻 ")).toEqual(["冷峻", "温和", "冷峻"]);
    expect(createEmptyFieldDraft()).toEqual({ key: "", label: "", type: "text", required: false, optionsText: "" });
  });

  it("accepts valid custom type drafts and deduplicates select options", () => {
    const result = validateTypeDraft("原创角色", fieldsToDrafts(fields));
    expect(result.ok).toBe(true);
    if (!result.ok) return;
    expect(result.payload.name).toBe("原创角色");
    expect(result.payload.fields[1].options).toEqual(["冷峻", "温和"]);
    expect(result.payload.fields[0]).toMatchObject({ key: "height", type: "number", required: true, options: null });
  });

  it("rejects empty type, duplicate or malformed keys, and select without options", () => {
    const empty = validateTypeDraft("  ", []);
    expect(empty.ok).toBe(false);
    const result = validateTypeDraft("坏类型", [
      { key: "bad-key", label: "", type: "text", required: false, optionsText: "" },
      { key: "good", label: "A", type: "text", required: false, optionsText: "" },
      { key: "good", label: "B", type: "select", required: false, optionsText: " , " },
    ]);
    expect(result.ok).toBe(false);
    if (result.ok) return;
    expect(result.errors.join("\n")).toContain("标识须以字母开头");
    expect(result.errors.join("\n")).toContain("重复");
    expect(result.errors.join("\n")).toContain("单选字段至少需要一个选项");
  });
});

describe("creativeProfiles value validation", () => {
  it("converts existing profile values into string drafts", () => {
    expect(
      profileToDraft({ fields, values: { height: 175.5, mood: "冷峻", bio: null } }),
    ).toEqual({ height: "175.5", mood: "冷峻", bio: "" });
  });

  it("builds a typed payload, omits blank optional fields, and trims text", () => {
    const result = validateProfileDraft(" 阿青 ", fields, { height: "175.5", mood: "温和", bio: "  北境剑客 " });
    expect(result.ok).toBe(true);
    if (!result.ok) return;
    expect(result.payload).toEqual({
      name: "阿青",
      values: { height: 175.5, mood: "温和", bio: "北境剑客" },
    });
    const optional = validateProfileDraft("阿青", fields, { height: "175", mood: "", bio: "" });
    expect(optional.ok).toBe(true);
    if (optional.ok) expect(optional.payload.values).toEqual({ height: 175 });
  });

  it("rejects missing required/name, non-finite number, and unlisted select option", () => {
    const missing = validateProfileDraft("", fields, {});
    expect(missing.ok).toBe(false);
    if (!missing.ok) {
      expect(missing.errors.join("\n")).toContain("请输入创作资产名称");
      expect(missing.errors.join("\n")).toContain("身高");
    }
    const invalid = validateProfileDraft("阿青", fields, { height: "abc", mood: "狂暴" });
    expect(invalid.ok).toBe(false);
    if (!invalid.ok) {
      expect(invalid.errors.join("\n")).toContain("有效数字");
      expect(invalid.errors.join("\n")).toContain("不在可选选项中");
    }
  });
});

describe("creativeProfiles grouping helpers", () => {
  const profiles = [
    { id: "p1", assetCount: 2 },
    { id: "p2", assetCount: 2 },
    { id: "p3", assetCount: 1 },
  ] as CreativeProfileView[];

  it("toggles a group filter and clears stale selections after refresh or deletion", () => {
    expect(toggleProfileFilter("", "p1")).toBe("p1");
    expect(toggleProfileFilter("p1", "p1")).toBe("");
    expect(toggleProfileFilter("p1", "p2")).toBe("p2");
    expect(reconcileProfileFilter(profiles, "p2")).toBe("p2");
    expect(reconcileProfileFilter(profiles.slice(0, 1), "p2")).toBe("");
    expect(reconcileProfileFilter([], "")).toBe("");
  });

  it("reports profile count and overlapping link sum without pretending it is the deduplicated total", () => {
    expect(profileGroupSummary(profiles)).toEqual({ profileCount: 3, assignedLinks: 5 });
    expect(profileGroupSummary([])).toEqual({ profileCount: 0, assignedLinks: 0 });
  });
});
