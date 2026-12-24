import { describe, expect, it } from "vitest";
import {
  ANALYSIS_PHASE_LABELS,
  analysisScopeLabel,
  analysisStatusLabel,
  analysisStatusTone,
  buildAnalysisCreatePayload,
  buildAuthorizationSummary,
  buildAuthorizePayload,
  buildCorrectPayload,
  buildFeeSummary,
  buildRejectPayload,
  coerceFieldValue,
  conflictText,
  confidenceLabel,
  contentHandlingSummary,
  contentModeLabel,
  contentSupportIssue,
  correctFieldOptions,
  correctProfileOptions,
  describeAnalysisFeedback,
  describeCurationError,
  fieldInputMode,
  formatMoney,
  groupSuggestionsByAsset,
  initialAnalysisState,
  mediaTypeLabel,
  modelCapabilitiesHint,
  modelOptionLabel,
  modelPricingHint,
  phaseFromStatus,
  proposedValueText,
  reduceAnalysisState,
  shouldPollAnalysis,
  suggestionEvidenceLines,
  suggestionKindLabel,
  suggestionListSummary,
  suggestionSourceLabel,
  suggestionStatusLabel,
  suggestionTitle,
  summarizeRunResult,
  type CurationAnalysis,
  type CurationSuggestion,
} from "../../src/components/assetLibrary/curationWorkbench";
import type { CreativeFieldDefinition } from "../../src/components/assetLibrary/types";

function suggestion(overrides: Partial<CurationSuggestion> = {}): CurationSuggestion {
  return {
    id: "s1",
    assetId: "a1",
    assetName: "林夏_立绘.png",
    assetMediaType: "image",
    kind: "link",
    source: "rule",
    status: "pending",
    profileId: "p1",
    profileName: "林夏",
    profileTypeName: "角色",
    confidence: 0.92,
    reason: "name_token",
    evidence: [
      { label: "文件名", detail: "林夏_立绘.png" },
      { label: "角色创作资产", detail: "林夏" },
    ],
    conflict: false,
    canConfirm: true,
    canCorrect: true,
    canSkip: true,
    canDismiss: true,
    ...overrides,
  };
}

function analysis(overrides: Partial<CurationAnalysis> = {}): CurationAnalysis {
  return {
    id: "an-1",
    scope: "project",
    ownerUserId: null,
    projectId: 8,
    status: "pending_authorization",
    createdBy: 3,
    providerId: "prov-1",
    modelId: "gpt-4o-mini",
    modelLabel: "OpenAI / gpt-4o-mini",
    protocol: "openai-completions",
    assetCount: 2,
    assetIds: ["a1", "a2"],
    items: [
      { assetId: "a1", displayName: "林夏_立绘.png", contentMode: "original_image" },
      { assetId: "a2", displayName: "林夏_表情.png", contentMode: "original_image" },
    ],
    scopeHash: "abc123hash",
    estimate: {
      inputTokens: 1200,
      maxOutputTokens: 1200,
      totalTokens: 2400,
      amount: 0.0123,
      priced: true,
      currency: "USD",
      note: "按模型配置单价估算，以供应商实际计费为准",
    },
    estimateNote: "按模型配置单价估算，以供应商实际计费为准",
    expiresAt: "2026-12-23T01:00:00+08:00",
    ...overrides,
  };
}

describe("curationWorkbench 候选转换与展示", () => {
  it("把规则/模型候选转换成可读标题、置信度、依据与冲突说明", () => {
    expect(confidenceLabel(0.92)).toBe("高");
    expect(confidenceLabel(0.85)).toBe("高");
    expect(confidenceLabel(0.6)).toBe("中");
    expect(confidenceLabel(0.59)).toBe("低");
    expect(confidenceLabel(Number.NaN)).toBe("低");
    expect(suggestionKindLabel("link")).toBe("创作资产关联");
    expect(suggestionKindLabel("field")).toBe("创作资产字段");
    expect(suggestionKindLabel("other")).toBe("建议");
    expect(suggestionSourceLabel("rule")).toBe("规则整理");
    expect(suggestionSourceLabel("model")).toBe("模型分析");
    expect(suggestionStatusLabel("pending")).toBe("待精选");
    expect(suggestionStatusLabel("confirmed")).toBe("已确认");
    expect(suggestionStatusLabel("corrected")).toBe("已更正");
    expect(suggestionStatusLabel("skipped")).toBe("已跳过");
    expect(suggestionStatusLabel("dismissed")).toBe("已解除");
    expect(suggestionStatusLabel("superseded")).toBe("已失效");

    const link = suggestion();
    expect(suggestionTitle(link)).toBe("关联到创作资产「林夏」（角色）");
    expect(suggestionTitle(suggestion({ profileTypeName: null }))).toBe("关联到创作资产「林夏」");
    expect(
      suggestionTitle(
        suggestion({
          kind: "field",
          fieldKey: "mood",
          fieldLabel: "气质",
          proposedValue: "温和",
        }),
      ),
    ).toBe("创作资产「林夏」· 气质");
    expect(proposedValueText(null)).toBe("（空）");
    expect(proposedValueText("  ")).toBe("（空）");
    expect(proposedValueText("温和")).toBe("温和");
    expect(proposedValueText(178)).toBe("178");
    expect(proposedValueText(false)).toBe("false");
    expect(proposedValueText(["冷峻", "温和"])).toBe("冷峻、温和");
    expect(proposedValueText({ key: "x" })).toBe('{"key":"x"}');

    expect(suggestionEvidenceLines(link)).toEqual(["文件名：林夏_立绘.png", "角色创作资产：林夏"]);
    expect(
      suggestionEvidenceLines(suggestion({ evidence: [], reason: "name_token" })),
    ).toEqual(["依据：name_token"]);
    expect(suggestionEvidenceLines(suggestion({ evidence: null, reason: null }))).toEqual([]);
    expect(conflictText(link)).toBe("");
    expect(conflictText(suggestion({ conflict: true }))).toBe("存在冲突，请人工核对后再确认");
  });

  it("按素材分组候选并生成待精选摘要", () => {
    const items = [
      suggestion(),
      suggestion({ id: "s2", kind: "field", fieldKey: "mood", fieldLabel: "气质", conflict: true }),
      suggestion({ id: "s3", assetId: "a2", assetName: "林夏_表情.png", profileId: "p1", profileName: "林夏" }),
    ];
    const groups = groupSuggestionsByAsset(items);
    expect(groups.map(group => group.assetId)).toEqual(["a1", "a2"]);
    expect(groups[0].items.map(item => item.id)).toEqual(["s1", "s2"]);
    expect(groups[0].assetMediaType).toBe("image");
    expect(groups[1].items.map(item => item.id)).toEqual(["s3"]);
    expect(suggestionListSummary({ items, total: 3, conflictCount: 1 })).toBe("共 3 条待精选，其中 1 条存在冲突");
    expect(suggestionListSummary({ items, total: 3, conflictCount: 0 })).toBe("共 3 条待精选");
    expect(suggestionListSummary({ items: [], total: 0, conflictCount: 0 })).toBe("暂无待精选建议");
  });
});

describe("curationWorkbench 人工更正载荷", () => {
  it("构造创作资产关联与字段更正的请求体，并阻止空目标", () => {
    const link = suggestion();
    expect(buildCorrectPayload(link, {})).toEqual({ profileId: "p1" });
    expect(buildCorrectPayload(link, { profileId: " p2 " })).toEqual({ profileId: "p2" });
    expect(() => buildCorrectPayload(suggestion({ profileId: null }), {})).toThrow("请选择目标创作资产");

    const field = suggestion({
      kind: "field",
      fieldKey: "mood",
      fieldLabel: "气质",
      proposedValue: "冷峻",
      profileId: "p1",
    });
    expect(buildCorrectPayload(field, {})).toEqual({ profileId: "p1", fieldKey: "mood", value: "冷峻" });
    expect(buildCorrectPayload(field, { profileId: "p2", fieldKey: "build", value: "高挑" })).toEqual({
      profileId: "p2",
      fieldKey: "build",
      value: "高挑",
    });
    expect(() => buildCorrectPayload(suggestion({ kind: "field", fieldKey: null }), {})).toThrow("请选择创作资产和字段");
  });

  it("按字段类型转换人工输入并生成可选创作资产/字段", () => {
    expect(coerceFieldValue("number", " 178 ")).toBe(178);
    expect(() => coerceFieldValue("number", "abc")).toThrow("请输入有效数字");
    expect(coerceFieldValue("boolean", "true")).toBe(true);
    expect(coerceFieldValue("boolean", "false")).toBe(false);
    expect(coerceFieldValue("multiSelect", "冷峻, 温和")).toEqual(["冷峻", "温和"]);
    expect(coerceFieldValue("select", " 温和 ")).toBe("温和");
    expect(coerceFieldValue("text", " 短发 ")).toBe("短发");
    expect(coerceFieldValue("textarea", "  ")).toBe("");

    const profiles = [
      { id: "p1", name: "林夏", typeName: "角色" },
      { id: "p2", name: "咖啡馆", typeName: "场景" },
    ];
    expect(correctProfileOptions(profiles)).toEqual([
      { value: "p1", label: "林夏（角色）" },
      { value: "p2", label: "咖啡馆（场景）" },
    ]);
    const fields: CreativeFieldDefinition[] = [
      { key: "mood", label: "气质", type: "select", required: false, options: ["冷峻", "温和"] },
      { key: "bio", label: "", type: "textarea", required: false, options: null },
    ];
    expect(correctFieldOptions({ fields })).toEqual([
      { value: "mood", label: "气质" },
      { value: "bio", label: "bio" },
    ]);
    expect(correctFieldOptions(null)).toEqual([]);
    expect(fieldInputMode(fields[0])).toBe("select");
    expect(fieldInputMode(fields[1])).toBe("text");
    expect(fieldInputMode(null)).toBe("text");
  });
});

describe("curationWorkbench 授权范围与费用摘要", () => {
  it("服务端授权载荷只来自待授权任务快照，拒绝不完整或被篡改的范围", () => {
    const view = analysis();
    const payload = buildAuthorizePayload(view);
    expect(payload).toEqual({
      confirm: true,
      scopeHash: "abc123hash",
      assetIds: ["a1", "a2"],
      providerId: "prov-1",
      modelId: "gpt-4o-mini",
    });
    view.assetIds.push("injected");
    expect(payload.assetIds).toEqual(["a1", "a2"]);

    const reject = buildRejectPayload(analysis());
    expect(reject).toEqual({ scopeHash: "abc123hash" });
    expect(buildRejectPayload(analysis({ scopeHash: "" }))).toEqual({});

    expect(() => buildAuthorizePayload(analysis({ scopeHash: "" }))).toThrow("授权范围不完整，请重新发起分析");
    expect(() => buildAuthorizePayload(analysis({ assetIds: [] }))).toThrow("授权范围不完整，请重新发起分析");
    expect(() => buildAuthorizePayload(analysis({ assetCount: 3 }))).toThrow("授权范围不完整，请重新发起分析");
    expect(() => buildAuthorizePayload(analysis({ modelId: " " }))).toThrow("授权范围不完整，请重新发起分析");
  });

  it("生成分析预览/发起载荷时去重素材并校验模型与幂等键", () => {
    expect(buildAnalysisCreatePayload([" a1", "a2", "a1", " "], " prov-1 ", "gpt-4o-mini", "idem-1")).toEqual({
      assetIds: ["a1", "a2"],
      providerId: "prov-1",
      modelId: "gpt-4o-mini",
      idempotencyKey: "idem-1",
    });
    expect(() => buildAnalysisCreatePayload([], "prov-1", "gpt-4o-mini", "idem-1")).toThrow("请先选择要分析的素材");
    expect(() => buildAnalysisCreatePayload(["a1"], "", "gpt-4o-mini", "idem-1")).toThrow("请选择模型后重试");
    expect(() => buildAnalysisCreatePayload(["a1"], "prov-1", "gpt-4o-mini", "")).toThrow("请选择模型后重试");
  });

  it("费用估算区分已配置单价与仅 token 估算，并注明以供应商实际计费为准", () => {
    expect(formatMoney(0.0123, "USD")).toBe("USD 0.0123");
    expect(formatMoney(1.2, "CNY")).toBe("CNY 1.2000");
    expect(formatMoney(null, "USD")).toBe("—");
    expect(formatMoney(undefined, undefined)).toBe("—");

    const priced = buildFeeSummary(analysis().estimate, analysis().estimateNote);
    expect(priced.tokensLine).toBe("预计输入约 1200 tokens，最多输出约 1200 tokens（合计上限约 2400 tokens）");
    expect(priced.costLine).toBe("按模型配置单价估算约 USD 0.0123，仅供参考，以供应商实际计费为准");
    expect(priced.noteLine).toBe("按模型配置单价估算，以供应商实际计费为准");

    const unpriced = buildFeeSummary(
      { inputTokens: 800, maxOutputTokens: 1200, priced: false, amount: null, currency: "USD" },
      null,
    );
    expect(unpriced.tokensLine).toBe("预计输入约 800 tokens，最多输出约 1200 tokens（合计上限约 2000 tokens）");
    expect(unpriced.costLine).toBe("当前模型未配置计费单价，仅估算 token 用量，费用以供应商实际计费为准");
    expect(unpriced.noteLine).toBe("以供应商实际计费为准");
    expect(buildFeeSummary(null, null).costLine).toContain("以供应商实际计费为准");
  });

  it("授权弹窗摘要展示拟处理对象、范围、模型、费用与有效期", () => {
    const summary = buildAuthorizationSummary(analysis(), { projectName: "星海计划" });
    expect(summary.confirmLabel).toBe("授权并分析");
    expect(summary.cancelLabel).toBe("取消");
    expect(summary.items).toEqual([
      { label: "拟处理对象", value: "2 个素材：林夏_立绘.png、林夏_表情.png" },
      { label: "范围", value: "项目「星海计划」" },
      { label: "使用模型", value: "OpenAI / gpt-4o-mini" },
      {
        label: "内容处理方式",
        value:
          "林夏_立绘.png：发送原始图片内容（Base64）；林夏_表情.png：发送原始图片内容（Base64）。内容仅在本次授权调用中传送，不写入建议",
      },
      {
        label: "预计费用",
        value:
          "预计输入约 1200 tokens，最多输出约 1200 tokens（合计上限约 2400 tokens）；按模型配置单价估算约 USD 0.0123，仅供参考，以供应商实际计费为准",
      },
      { label: "授权有效期", value: "2026-12-23T01:00:00+08:00 前有效，仅可授权一次" },
    ]);
    expect(summary.lines[0]).toBe("拟处理对象：2 个素材：林夏_立绘.png、林夏_表情.png");

    expect(analysisScopeLabel("personal", null, null)).toBe("个人素材库（仅本人）");
    expect(analysisScopeLabel("project", 8, null)).toBe("项目 #8");
    expect(analysisScopeLabel("project", 8, "星海计划")).toBe("项目「星海计划」");
    expect(buildAuthorizationSummary(analysis({ items: [], expiresAt: null, scope: "personal" })).items).toEqual([
      { label: "拟处理对象", value: "2 个素材：a1、a2" },
      { label: "范围", value: "个人素材库（仅本人）" },
      { label: "使用模型", value: "OpenAI / gpt-4o-mini" },
      {
        label: "内容处理方式",
        value: "仅发送授权范围内的素材元数据；内容仅在本次授权调用中传送，不写入建议",
      },
      {
        label: "预计费用",
        value:
          "预计输入约 1200 tokens，最多输出约 1200 tokens（合计上限约 2400 tokens）；按模型配置单价估算约 USD 0.0123，仅供参考，以供应商实际计费为准",
      },
      { label: "授权有效期", value: "仅可授权一次" },
    ]);
  });

  it("模型选项文案含价格提示与未定价说明", () => {
    expect(modelOptionLabel({ providerId: "prov-1", providerLabel: "OpenAI", modelId: "gpt-4o-mini", modelLabel: "gpt-4o-mini" })).toBe(
      "gpt-4o-mini（OpenAI）",
    );
    expect(modelOptionLabel({ providerId: "prov-1", modelId: "m1" })).toBe("m1（prov-1）");
    expect(
      modelPricingHint({ providerId: "p", modelId: "m", priced: true, inputPricePer1M: 0.15, outputPricePer1M: 0.6, currency: "USD" }),
    ).toBe("输入 USD 0.1500 / 1M tokens，输出 USD 0.6000 / 1M tokens；以供应商实际计费为准");
    expect(modelPricingHint({ providerId: "p", modelId: "m", priced: false })).toBe(
      "未配置计费单价，仅估算 token 用量；以供应商实际计费为准",
    );
  });

  it("展示实际内容处理方式、模型能力与授权前不支持提示", () => {
    expect(mediaTypeLabel("text")).toBe("文本");
    expect(mediaTypeLabel("image")).toBe("图片");
    expect(mediaTypeLabel("audio")).toBe("音频");
    expect(mediaTypeLabel("video")).toBe("视频");
    expect(mediaTypeLabel(null)).toBe("其他");
    expect(contentModeLabel("utf8_text")).toBe("读取原始 UTF-8 文本");
    expect(contentModeLabel("original_image")).toBe("发送原始图片内容（Base64）");
    expect(contentModeLabel("original_audio")).toBe("发送原始音频内容（Base64）");
    expect(contentModeLabel(null)).toBe("仅发送素材元数据");
    expect(contentHandlingSummary(analysis())).toContain("林夏_立绘.png：发送原始图片内容（Base64）");
    expect(contentHandlingSummary(analysis())).toContain("不写入建议");

    const model = {
      providerId: "prov-1",
      modelId: "m1",
      inputModalities: ["text", "image", "audio"],
    };
    expect(modelCapabilitiesHint(model)).toBe(
      "支持内容：文本、图片、音频；未支持的类型会在授权前提示并阻止调用，可继续手动整理",
    );
    expect(modelCapabilitiesHint({ providerId: "p", modelId: "m" })).toContain("仅按文本处理");
    expect(modelCapabilitiesHint(null)).toBe("");

    expect(
      contentSupportIssue(
        [
          { assetId: "a1", displayName: "设定.txt", mediaType: "text" },
          { assetId: "a2", displayName: "立绘.png", mediaType: "image" },
        ],
        model,
      ),
    ).toBe("");
    expect(
      contentSupportIssue([{ assetId: "v1", displayName: "分镜.mp4", mediaType: "video" }], model),
    ).toBe("所选模型不支持待分析素材的内容类型（视频：分镜.mp4），请更换模型或继续手动整理；不会调用模型");
    expect(
      contentSupportIssue([{ assetId: "i1", displayName: "表格.png", assetMediaType: "image" }], {
        providerId: "p",
        modelId: "text-only",
        inputModalities: ["text"],
      }),
    ).toBe("所选模型不支持待分析素材的内容类型（图片：表格.png），请更换模型或继续手动整理；不会调用模型");
    expect(
      contentSupportIssue([{ assetId: "i1", displayName: "表格.png", mediaType: "image" }], {
        providerId: "p",
        modelId: "unknown",
      }),
    ).toBe("");

    expect(
      buildFeeSummary(
        {
          inputTokens: 800,
          maxOutputTokens: 1200,
          priced: false,
          amount: null,
          note: "文本部分 token 用量仅供参考；图片或音频原件按供应商计费规则计费，无法仅按 token 单价预估完整费用",
        },
        null,
      ).costLine,
    ).toBe("文本部分 token 用量仅供参考；图片或音频原件按供应商计费规则计费，无法仅按 token 单价预估完整费用");
  });
});

describe("curationWorkbench 任务状态机", () => {
  it("从待授权预览到授权分析完成/失败/超时的状态迁移", () => {
    const initial = initialAnalysisState();
    expect(initial).toEqual({ phase: "idle", analysis: null, message: "", busy: false, canClose: true });
    expect(ANALYSIS_PHASE_LABELS.idle).toBe("选择模型");
    expect(analysisStatusLabel("pending_authorization")).toBe("待授权");
    expect(analysisStatusLabel("running")).toBe("分析中");
    expect(analysisStatusLabel("completed")).toBe("已完成");
    expect(analysisStatusLabel("failed")).toBe("失败");
    expect(analysisStatusLabel("timeout")).toBe("超时");
    expect(analysisStatusLabel("rejected")).toBe("已拒绝");
    expect(analysisStatusLabel("expired")).toBe("已过期");
    expect(analysisStatusTone("completed")).toBe("success");
    expect(analysisStatusTone("timeout")).toBe("danger");
    expect(analysisStatusTone("rejected")).toBe("muted");
    expect(phaseFromStatus("pending_authorization")).toBe("preview");
    expect(phaseFromStatus("completed")).toBe("completed");

    const loading = reduceAnalysisState(initial, { type: "preview_requested" });
    expect(loading).toMatchObject({ phase: "loading", busy: true, canClose: false });
    // 加载中不能直接授权或重复发起。
    expect(reduceAnalysisState(loading, { type: "authorize_started" })).toBe(loading);
    expect(reduceAnalysisState(loading, { type: "preview_requested" })).toBe(loading);

    const preview = reduceAnalysisState(loading, { type: "preview_ready", analysis: analysis() });
    expect(preview.phase).toBe("preview");
    expect(preview.busy).toBe(false);
    expect(preview.canClose).toBe(true);
    expect(preview.message).toContain("尚未授权，不会调用模型");
    // idle 状态不允许直接授权
    expect(reduceAnalysisState(initial, { type: "authorize_started" })).toBe(initial);

    const authorizing = reduceAnalysisState(preview, { type: "authorize_started" });
    expect(authorizing.phase).toBe("authorizing");
    expect(authorizing.busy).toBe(true);
    expect(authorizing.canClose).toBe(false);
    expect(authorizing.message).toContain("模型分析进行中");
    // 忙时禁止重置/重复授权/取消
    expect(reduceAnalysisState(authorizing, { type: "reset" })).toBe(authorizing);
    expect(reduceAnalysisState(authorizing, { type: "authorize_started" })).toBe(authorizing);
    expect(reduceAnalysisState(authorizing, { type: "reject_started" })).toBe(authorizing);

    const completedView = analysis({
      status: "completed",
      resultSummary: { suggested: 2, applied: 0 },
      suggestions: [suggestion({ id: "m1", source: "model", analysisRequestId: "an-1" })],
    });
    const completed = reduceAnalysisState(authorizing, { type: "authorize_settled", analysis: completedView });
    expect(completed.phase).toBe("completed");
    expect(completed.busy).toBe(false);
    expect(completed.canClose).toBe(true);
    expect(completed.analysis?.suggestions).toHaveLength(1);
    expect(completed.message).toBe("分析完成：新增 2 条候选建议（已应用 0 条）。模型建议仅进入待精选，不覆盖人工决定。");

    const failed = reduceAnalysisState(authorizing, {
      type: "authorize_settled",
      analysis: analysis({ status: "failed", errorCode: "PROVIDER_FAILED", errorMessage: "provider secret stack" }),
    });
    expect(failed.phase).toBe("failed");
    expect(failed.message).toBe("模型分析失败（PROVIDER_FAILED），未生成建议。素材仍可正常查看与手动整理，可稍后重试。");
    expect(failed.message).not.toContain("secret");

    const timeout = reduceAnalysisState(authorizing, {
      type: "authorize_settled",
      analysis: analysis({ status: "timeout", errorCode: "PROVIDER_TIMEOUT" }),
    });
    expect(timeout.phase).toBe("timeout");
    expect(timeout.message).toBe("模型分析超时（PROVIDER_TIMEOUT），未生成建议。素材仍可正常查看与手动整理，可稍后重试。");

    // 网络/处理异常：进入可关闭的错误态，保留待核对任务；刷新状态后回到对应阶段。
    const errored = reduceAnalysisState(authorizing, { type: "authorize_failed", message: "网络异常，请稍后重试" });
    expect(errored).toMatchObject({ phase: "error", busy: false, canClose: true, message: "网络异常，请稍后重试" });
    expect(errored.analysis?.id).toBe("an-1");
    const refreshed = reduceAnalysisState(errored, { type: "status_refreshed", analysis: completedView });
    expect(refreshed.phase).toBe("completed");
    expect(reduceAnalysisState(preview, { type: "status_refreshed", analysis: completedView }).phase).toBe("completed");
  });

  it("拒绝授权、过期与重置路径不进入模型调用阶段", () => {
    const preview = reduceAnalysisState(
      reduceAnalysisState(initialAnalysisState(), { type: "preview_requested" }),
      { type: "preview_ready", analysis: analysis() },
    );
    const rejecting = reduceAnalysisState(preview, { type: "reject_started" });
    expect(rejecting).toMatchObject({ phase: "rejecting", busy: true, canClose: false });
    expect(reduceAnalysisState(rejecting, { type: "reject_started" })).toBe(rejecting);
    expect(reduceAnalysisState(rejecting, { type: "authorize_started" })).toBe(rejecting);
    const rejected = reduceAnalysisState(rejecting, {
      type: "reject_settled",
      analysis: analysis({ status: "rejected" }),
    });
    expect(rejected.phase).toBe("rejected");
    expect(rejected.busy).toBe(false);
    expect(rejected.canClose).toBe(true);
    expect(rejected.message).toBe("已取消授权，未调用模型。素材不受影响，可随时手动整理。");

    const rejectFailed = reduceAnalysisState(rejecting, { type: "reject_failed", message: "取消失败，请重试" });
    expect(rejectFailed).toMatchObject({ phase: "preview", busy: false, canClose: true, message: "取消失败，请重试" });
    expect(rejectFailed.analysis?.status).toBe("pending_authorization");

    const expired = reduceAnalysisState(rejecting, {
      type: "reject_settled",
      analysis: analysis({ status: "expired" }),
    });
    expect(expired.phase).toBe("expired");
    expect(expired.message).toBe("授权已过期，未调用模型。请重新发起分析，素材仍可正常查看与手动整理。");

    expect(reduceAnalysisState(rejected, { type: "reset" })).toEqual(initialAnalysisState());
    expect(reduceAnalysisState(erroredState(), { type: "reset" })).toEqual(initialAnalysisState());
  });

  it("识别进行中状态并给出各状态的固定反馈文案", () => {
    expect(shouldPollAnalysis("running")).toBe(true);
    expect(shouldPollAnalysis("completed")).toBe(false);
    expect(shouldPollAnalysis("pending_authorization")).toBe(false);
    expect(describeAnalysisFeedback(analysis({ status: "running" }))).toBe(
      "模型分析进行中，请稍候…素材仍可正常查看与手动整理。",
    );
    expect(describeAnalysisFeedback(analysis({ status: "rejected" }))).toBe(
      "已取消授权，未调用模型。素材不受影响，可随时手动整理。",
    );
    expect(describeAnalysisFeedback(analysis({ status: "failed" }))).toBe(
      "模型分析失败，未生成建议。素材仍可正常查看与手动整理，可稍后重试。",
    );
  });
});

function erroredState() {
  const preview = reduceAnalysisState(
    reduceAnalysisState(initialAnalysisState(), { type: "preview_requested" }),
    { type: "preview_ready", analysis: analysis() },
  );
  const authorizing = reduceAnalysisState(preview, { type: "authorize_started" });
  return reduceAnalysisState(authorizing, { type: "authorize_failed", message: "失败" });
}

describe("curationWorkbench 运行结果与错误文案", () => {
  it("整理结果摘要与固定错误文案不回显服务端内部信息", () => {
    expect(
      summarizeRunResult({ processedAssets: 3, autoLinked: 1, suggestionsCreated: 2, pendingSuggestions: 2, protectedAssets: 1 }),
    ).toBe("已整理 3 个素材：自动关联 1 个，新增候选 2 条，当前待精选 2 条，保留人工决定 1 个。");
    expect(
      summarizeRunResult({ processedAssets: 1, autoLinked: 0, suggestionsCreated: 0, pendingSuggestions: 0, protectedAssets: 1 }),
    ).toBe("已整理 1 个素材：没有新增候选，保留人工决定 1 个。");

    const errorWith = (code: string | null, message = "internal stack secret") => ({
      response: { status: 409, data: { code: 409, message, data: code ? { code } : undefined } },
    });
    expect(describeCurationError(errorWith("AUTHORIZATION_MISMATCH"), "操作失败")).toBe("授权信息与待授权任务不一致，请刷新后重试");
    expect(describeCurationError(errorWith("ANALYSIS_EXPIRED"), "操作失败")).toBe("授权已过期，请重新发起分析");
    expect(describeCurationError(errorWith("CONFIRMATION_REQUIRED"), "操作失败")).toBe("需要明确授权后才能调用模型分析");
    expect(describeCurationError(errorWith("SCOPE_CHANGED"), "操作失败")).toBe("授权范围内的素材或模型配置已变化，请重新发起分析");
    expect(describeCurationError(errorWith("MODEL_NOT_AVAILABLE"), "操作失败")).toBe("模型配置已失效或不再可用，请重新选择模型");
    expect(describeCurationError(errorWith("ANALYSIS_NOT_AUTHORIZABLE"), "操作失败")).toBe("当前任务状态不可授权，请刷新状态");
    expect(describeCurationError(errorWith("ANALYSIS_CONTENT_UNSUPPORTED"), "操作失败")).toBe(
      "所选模型不支持待分析素材的内容类型，请更换模型或继续手动整理；未调用模型",
    );
    expect(describeCurationError(errorWith("ANALYSIS_CONTENT_TOO_LARGE"), "操作失败")).toBe(
      "所选素材超出分析体积上限（文本 64 KB、图片/音频 4 MB、总计 8 MB），请分批分析或继续手动整理；未调用模型",
    );
    expect(describeCurationError(errorWith("ANALYSIS_CONTENT_UNAVAILABLE"), "操作失败")).toBe(
      "素材内容不可读取，请稍后重试或继续手动整理；未调用模型",
    );
    expect(describeCurationError(errorWith("UNKNOWN_INTERNAL"), "操作失败，请稍后重试")).toBe("操作失败，请稍后重试");
    expect(describeCurationError(new Error("socket secret"), "网络异常")).toBe("网络异常");
    expect(describeCurationError(errorWith("AUTHORIZATION_MISMATCH"), "x")).not.toContain("stack");
  });
});
