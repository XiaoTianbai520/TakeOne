package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswer;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 媒体生成与画布生成节点统一算力确认门控：
 * 1. 调用 {@link DeclarativeMediaProviderEngine#estimatePrice} 获取实时估价（或本地算力/未知提示）；
 * 2. 通过 {@link UserQuestionBridge.QuestionSession} 向前端弹出算力确认卡并挂起等待用户决策；
 * 3. 支持 {@code authorizeCanvasGenerationBatch} 一次合并授权多个画布节点，后续 {@code node:generate*} 自动放行。
 */
public class GenerationAuthorizationGate {

    private static final String OPTION_CONFIRM = "确认生成";
    private static final String OPTION_CANCEL = "取消";

    private final long userId;
    private final UserQuestionBridge.QuestionSession questionSession;
    private final Supplier<String> activeToolCallIdSupplier;
    private final DeclarativeMediaProviderEngine mediaEngine;
    private final ObjectMapper objectMapper;
    private final Set<String> authorizedCanvasNodeIds = ConcurrentHashMap.newKeySet();

    public GenerationAuthorizationGate(
            long userId,
            UserQuestionBridge.QuestionSession questionSession,
            Supplier<String> activeToolCallIdSupplier,
            DeclarativeMediaProviderEngine mediaEngine,
            ObjectMapper objectMapper) {
        this.userId = userId;
        this.questionSession = questionSession;
        this.activeToolCallIdSupplier = activeToolCallIdSupplier;
        this.mediaEngine = mediaEngine;
        this.objectMapper = objectMapper;
    }

    /** 媒体生成工具（generateImage/Video/Audio）执行前的估价与算力确认卡门控。 */
    public void authorizeMedia(
            String mediaType,
            String providerId,
            String modelId,
            String prompt,
            Map<String, Object> params) {
        if (questionSession == null) {
            return;
        }
        String priceSummary = queryPriceSummary(providerId, modelId, params);
        String summaryPrompt = truncate(prompt, 240);
        String detail = "即将调用 " + mediaType + " 生成：\n"
                + "- 供应商 / 模型：" + providerId + " / " + modelId + "\n"
                + "- 预计消耗：" + priceSummary + "\n"
                + "- 提示词摘要：" + summaryPrompt;
        requireUserConfirmation("算力消耗确认（" + mediaType + "）", detail);
    }

    /** 画布动态生成节点（node:generate*）执行前门控：若已在批量授权集合中则直接消耗放行，否则单节点弹窗确认。 */
    public void authorizeCanvasNode(String nodeId, String toolName, Map<String, Object> args) {
        if (nodeId != null && authorizedCanvasNodeIds.remove(nodeId)) {
            return;
        }
        if (questionSession == null) {
            return;
        }
        String providerId = stringArg(args, "providerId");
        String modelId = stringArg(args, "modelId");
        String priceSummary = (providerId != null && modelId != null)
                ? queryPriceSummary(providerId, modelId, args)
                : "算力消耗未知";
        String detail = "即将触发画布节点生成：\n"
                + "- 节点 ID：" + nodeId + "（" + toolName + "）\n"
                + (modelId != null ? "- 模型：" + providerId + " / " + modelId + "\n" : "")
                + "- 预计消耗：" + priceSummary;
        requireUserConfirmation("画布节点算力确认", detail);
    }

    /**
     * 批量画布生成节点合并授权（authorizeCanvasGenerationBatch）：
     * 汇总所有待生成节点的模型、提示词摘要与报价，弹出单张确认卡，用户确认后登记为本会话已授权节点。
     */
    public Map<String, Object> authorizeCanvasBatch(List<BatchItem> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("批量授权节点列表不能为空");
        }
        List<String> nodeIds = new ArrayList<>(items.size());
        StringBuilder sb = new StringBuilder();
        sb.append("本次将批量触发 ").append(items.size()).append(" 个画布生成节点：\n");

        double knownTotal = 0.0;
        boolean hasUnknown = false;
        boolean allLocal = true;

        for (int i = 0; i < items.size(); i++) {
            BatchItem item = items.get(i);
            nodeIds.add(item.nodeId());
            PriceProbe probe = probePrice(item.providerId(), item.modelId(), item.params());
            if (probe.localFree()) {
                // 本地免费算力
            } else {
                allLocal = false;
                if (probe.knownAmount() != null) {
                    knownTotal += probe.knownAmount();
                } else {
                    hasUnknown = true;
                }
            }
            sb.append(i + 1).append(". 节点 `").append(item.nodeId()).append("`");
            if (item.label() != null && !item.label().isBlank()) {
                sb.append("（").append(item.label()).append("）");
            }
            if (item.modelId() != null && !item.modelId().isBlank()) {
                sb.append(" · ").append(item.providerId()).append("/").append(item.modelId());
            }
            sb.append(" · 预计：").append(probe.displayText());
            if (item.summary() != null && !item.summary().isBlank()) {
                sb.append(" · ").append(truncate(item.summary(), 80));
            }
            sb.append("\n");
        }

        String totalLine = allLocal
                ? "本地算力（无远程费用）"
                : (knownTotal > 0 ? String.format("约 %.2f CNY%s", knownTotal, hasUnknown ? "（部分未知）" : "") : "算力消耗未知");
        sb.append("\n合计预计消耗：").append(totalLine);

        if (questionSession != null) {
            requireUserConfirmation("批量画布生成算力确认（" + items.size() + " 项）", sb.toString());
        }
        authorizedCanvasNodeIds.addAll(nodeIds);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("authorized", true);
        result.put("nodeIds", nodeIds);
        result.put("estimatedTotal", totalLine);
        return result;
    }

    public boolean isNodeAuthorized(String nodeId) {
        return nodeId != null && authorizedCanvasNodeIds.contains(nodeId);
    }

    private void requireUserConfirmation(String title, String detail) {
        String toolCallId = activeToolCallIdSupplier == null ? null : activeToolCallIdSupplier.get();
        QuestionRequest request = new QuestionRequest(title, detail, List.of(OPTION_CONFIRM, OPTION_CANCEL), null);
        QuestionAnswer answer = questionSession.ask(toolCallId, request);
        if (Boolean.TRUE.equals(answer.skipped()) || !OPTION_CONFIRM.equals(answer.answer())) {
            throw new IllegalStateException("用户取消或未授权本次算力消耗，已中止生成");
        }
    }

    private String queryPriceSummary(String providerId, String modelId, Map<String, Object> params) {
        return probePrice(providerId, modelId, params).displayText();
    }

    private PriceProbe probePrice(String providerId, String modelId, Map<String, Object> params) {
        if (mediaEngine == null || providerId == null || providerId.isBlank() || modelId == null || modelId.isBlank()) {
            return new PriceProbe("算力消耗未知", null, false);
        }
        try {
            JsonNode paramsNode = params == null ? null : objectMapper.valueToTree(params);
            Map<String, Object> priceMap = mediaEngine.estimatePrice(userId, providerId, modelId, paramsNode);
            String priceText = priceMap.get("price") == null ? "" : String.valueOf(priceMap.get("price"));
            String tips = priceMap.get("tips") == null ? "" : String.valueOf(priceMap.get("tips"));
            if ("本地算力".equals(priceText)) {
                return new PriceProbe(tips.isBlank() ? "本地算力" : ("本地算力（" + tips + "）"), 0.0, true);
            }
            Object amountObj = priceMap.get("amount");
            if (amountObj instanceof Number n && n.doubleValue() > 0) {
                return new PriceProbe(priceText.isBlank() ? String.format("%.2f CNY", n.doubleValue()) : priceText,
                        n.doubleValue(), false);
            }
            return new PriceProbe(priceText.isBlank() ? "算力消耗未知" : priceText, null, false);
        } catch (RuntimeException ignored) {
            return new PriceProbe("算力消耗未知", null, false);
        }
    }

    private static String stringArg(Map<String, Object> args, String key) {
        if (args == null) {
            return null;
        }
        Object v = args.get(key);
        return v instanceof String s && !s.isBlank() ? s.trim() : null;
    }

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String clean = text.trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen) + "...";
    }

    public record BatchItem(
            String nodeId,
            String label,
            String providerId,
            String modelId,
            String summary,
            Map<String, Object> params) {
    }

    private record PriceProbe(String displayText, Double knownAmount, boolean localFree) {
    }
}
