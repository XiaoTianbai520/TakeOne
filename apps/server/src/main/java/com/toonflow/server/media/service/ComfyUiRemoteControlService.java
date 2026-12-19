package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * ComfyUI 远端队列检查、历史对账与定向安全取消客户端。
 * 严禁在未确认远端执行归属的情况下发送全局 POST /interrupt，防止误杀其他创作者或外部 ComfyUI 任务。
 */
@Service
public class ComfyUiRemoteControlService {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    public record CancelResult(
            boolean confirmed,
            String cancelState,
            String remoteState,
            String message) {
    }

    public record RemoteStatus(
            State state,
            JsonNode historyRecord,
            String message) {

        public enum State {
            COMPLETED,
            ERROR,
            RUNNING,
            PENDING,
            MISSING,
            UNREACHABLE
        }
    }

    private record QueueSnapshot(
            boolean reachable,
            Set<String> runningPromptIds,
            Set<String> pendingPromptIds,
            String errorMessage) {
    }

    private final MediaNetworkGuard networkGuard;
    private final ObjectMapper objectMapper;
    private final HttpClient directClient;
    private final HttpClient publicClient;

    public ComfyUiRemoteControlService(MediaNetworkGuard networkGuard, ObjectMapper objectMapper) {
        this.networkGuard = networkGuard;
        this.objectMapper = objectMapper;
        this.directClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(ProxySelector.of(null))
                .build();
        this.publicClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    /**
     * 对已记录 prompt_id 的 ComfyUI 远端任务执行安全定向取消。
     * 顺序：
     * 1. 若任务仍在 ComfyUI 待执行队列（queue_pending），通过 POST /queue {"delete":[promptId]} 精确移除；
     * 2. 尝试调用定向取消接口 POST /api/jobs/{promptId}/cancel；
     * 3. 若接口不可用（404/405），检查 GET /queue：仅当 queue_running 明确且唯一归属当前 promptId 时才调用 POST /interrupt；
     * 4. 其余情况严禁全局中断，检查 /history/{promptId} 并如实回报 uncertain 状态。
     */
    public CancelResult cancelRemotePrompt(ResolvedComfyUiInstance instance, String promptId) {
        if (instance == null || promptId == null || promptId.isBlank()) {
            return new CancelResult(false, "uncertain", "not_found", "缺少远端任务标识，无法向 ComfyUI 确认取消");
        }
        boolean wasInterrupted = Thread.interrupted();
        try {
            HttpClient client = selectClient(instance);
            QueueSnapshot initialQueue = fetchQueue(client, instance);

            // 1. 若任务处于远端待执行队列，先执行精准队列删除
            if (initialQueue.reachable() && initialQueue.pendingPromptIds().contains(promptId)) {
                HttpResponse<byte[]> deleteResp = postQueueDelete(client, instance, promptId);
                if (deleteResp != null && is2xx(deleteResp.statusCode())) {
                    return new CancelResult(true, "confirmed", "deleted_from_queue",
                            "已从 ComfyUI 待执行队列中移除任务");
                }
            }

            // 2. 优先尝试 ComfyUI 定向任务取消接口 POST /api/jobs/{promptId}/cancel
            String encodedId = URLEncoder.encode(promptId, StandardCharsets.UTF_8);
            HttpResponse<byte[]> jobCancelResp = sendPost(
                    client, instance, "/api/jobs/" + encodedId + "/cancel", null);
            if (jobCancelResp != null && is2xx(jobCancelResp.statusCode())) {
                return new CancelResult(true, "confirmed", "cancelled_via_api",
                        "已通过 ComfyUI 定向取消接口停止远端任务");
            }

            // 3. 若定向接口返回非 404/405 的明确错误（如鉴权失败或 5xx），仍继续核查队列状态但严禁盲目中断
            boolean apiUnsupported = jobCancelResp != null
                    && (jobCancelResp.statusCode() == 404 || jobCancelResp.statusCode() == 405);
            QueueSnapshot verifiedQueue = fetchQueue(client, instance);
            if (!verifiedQueue.reachable()) {
                return new CancelResult(false, "uncertain", "remote_error",
                        "无法连接 ComfyUI 或查询队列状态，无法确认远端任务是否已取消：" + verifiedQueue.errorMessage());
            }

            if (verifiedQueue.pendingPromptIds().contains(promptId)) {
                HttpResponse<byte[]> deleteResp = postQueueDelete(client, instance, promptId);
                if (deleteResp != null && is2xx(deleteResp.statusCode())) {
                    return new CancelResult(true, "confirmed", "deleted_from_queue",
                            "已从 ComfyUI 待执行队列中移除任务");
                }
                return new CancelResult(false, "uncertain", "remote_error",
                        "ComfyUI 拒绝从待执行队列移除任务，无法确认取消状态");
            }

            // 仅当 queue_running 明确包含当前 promptId 且不存在其他并发任务时，才发送带 prompt_id 的定向中断
            if (verifiedQueue.runningPromptIds().contains(promptId)
                    && verifiedQueue.runningPromptIds().size() == 1) {
                ObjectNode interruptBody = objectMapper.createObjectNode();
                interruptBody.put("prompt_id", promptId);
                HttpResponse<byte[]> interruptResp = sendPost(client, instance, "/interrupt", interruptBody);
                if (interruptResp != null && is2xx(interruptResp.statusCode())) {
                    return new CancelResult(true, "confirmed", "interrupted_verified",
                            "已核验 ComfyUI 正在执行本人任务并发送定向中断");
                }
                int code = interruptResp == null ? 0 : interruptResp.statusCode();
                return new CancelResult(false, "uncertain", "interrupt_rejected",
                        code > 0
                                ? "ComfyUI 中断请求未成功（HTTP " + code + "），无法确认远端任务已停止"
                                : "发送 ComfyUI 中断请求时网络异常，无法确认远端任务已停止");
            }

            // 4. 严禁全局中断：核查 /history/{promptId} 如实回报状态
            RemoteStatus historyStatus = inspectHistoryOnly(client, instance, promptId);
            if (historyStatus.state() == RemoteStatus.State.COMPLETED) {
                return new CancelResult(false, "uncertain", "already_completed",
                        "远端任务已执行完成，未能取消");
            }
            if (historyStatus.state() == RemoteStatus.State.ERROR) {
                return new CancelResult(false, "uncertain", "already_failed",
                        "远端任务已执行失败，无需取消");
            }

            if (!verifiedQueue.runningPromptIds().isEmpty()) {
                return new CancelResult(false, "uncertain", "other_job_running",
                        "ComfyUI 当前正在执行其他任务，未触发全局中断，无法确认目标任务是否已取消");
            }
            if (!apiUnsupported && jobCancelResp != null && jobCancelResp.statusCode() >= 400) {
                return new CancelResult(false, "uncertain", "remote_error",
                        "ComfyUI 取消接口返回 HTTP " + jobCancelResp.statusCode() + "，无法确认远端任务状态");
            }
            return new CancelResult(false, "uncertain", "not_found",
                    "未在 ComfyUI 队列或历史中找到目标任务，无法确认取消状态");
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 检查指定 promptId 在 ComfyUI 远端的真实状态（供后端重启恢复对账与状态核验使用）。
     */
    public RemoteStatus inspectRemoteStatus(ResolvedComfyUiInstance instance, String promptId) {
        if (instance == null || promptId == null || promptId.isBlank()) {
            return new RemoteStatus(RemoteStatus.State.MISSING, null, "缺少远端任务标识");
        }
        HttpClient client = selectClient(instance);
        RemoteStatus historyStatus = inspectHistoryOnly(client, instance, promptId);
        if (historyStatus.state() == RemoteStatus.State.COMPLETED
                || historyStatus.state() == RemoteStatus.State.ERROR
                || historyStatus.state() == RemoteStatus.State.UNREACHABLE) {
            return historyStatus;
        }
        QueueSnapshot queue = fetchQueue(client, instance);
        if (!queue.reachable()) {
            return new RemoteStatus(RemoteStatus.State.UNREACHABLE, null, queue.errorMessage());
        }
        if (queue.runningPromptIds().contains(promptId)) {
            return new RemoteStatus(RemoteStatus.State.RUNNING, null, "远端 ComfyUI 正在执行");
        }
        if (queue.pendingPromptIds().contains(promptId)) {
            return new RemoteStatus(RemoteStatus.State.PENDING, null, "远端 ComfyUI 正在排队");
        }
        return new RemoteStatus(RemoteStatus.State.MISSING, null, "ComfyUI 队列与历史中均未找到该任务");
    }

    private RemoteStatus inspectHistoryOnly(HttpClient client, ResolvedComfyUiInstance instance, String promptId) {
        String encodedId = URLEncoder.encode(promptId, StandardCharsets.UTF_8);
        HttpResponse<byte[]> resp = sendGet(client, instance, "/history/" + encodedId);
        if (resp == null) {
            return new RemoteStatus(RemoteStatus.State.UNREACHABLE, null, "无法连接到 ComfyUI 实例");
        }
        if (resp.statusCode() == 401 || resp.statusCode() == 403) {
            return new RemoteStatus(RemoteStatus.State.UNREACHABLE, null,
                    "ComfyUI 实例认证失败（HTTP " + resp.statusCode() + "）");
        }
        if (resp.statusCode() == 404) {
            return new RemoteStatus(RemoteStatus.State.MISSING, null, "历史中尚无记录");
        }
        if (!is2xx(resp.statusCode())) {
            return new RemoteStatus(RemoteStatus.State.UNREACHABLE, null,
                    "查询 ComfyUI /history 失败（HTTP " + resp.statusCode() + "）");
        }
        try {
            JsonNode root = objectMapper.readTree(resp.body());
            JsonNode record = root == null ? null : root.get(promptId);
            if (record != null && record.isObject()) {
                JsonNode status = record.path("status");
                String statusStr = status.path("status_str").asText("").toLowerCase(Locale.ROOT);
                boolean completed = status.path("completed").asBoolean(false);
                if ("error".equals(statusStr)) {
                    String errMsg = sanitize(extractComfyError(status), instance.secretValues());
                    return new RemoteStatus(RemoteStatus.State.ERROR, record, errMsg);
                }
                if (completed || "success".equals(statusStr)
                        || (record.path("outputs").isObject() && !record.path("outputs").isEmpty())) {
                    return new RemoteStatus(RemoteStatus.State.COMPLETED, record, "远端任务已完成");
                }
            }
            return new RemoteStatus(RemoteStatus.State.MISSING, null, "历史中尚无完成记录");
        } catch (IOException ex) {
            return new RemoteStatus(RemoteStatus.State.UNREACHABLE, null, "ComfyUI /history 返回了非法 JSON");
        }
    }

    private QueueSnapshot fetchQueue(HttpClient client, ResolvedComfyUiInstance instance) {
        HttpResponse<byte[]> resp = sendGet(client, instance, "/queue");
        if (resp == null) {
            return new QueueSnapshot(false, Set.of(), Set.of(), "无法连接到 ComfyUI 实例");
        }
        if (resp.statusCode() >= 300 && resp.statusCode() < 400) {
            return new QueueSnapshot(false, Set.of(), Set.of(), "ComfyUI /queue 返回重定向，已拒绝跟随");
        }
        if (resp.statusCode() == 401 || resp.statusCode() == 403) {
            return new QueueSnapshot(false, Set.of(), Set.of(), "ComfyUI 实例认证失败（HTTP " + resp.statusCode() + "）");
        }
        if (!is2xx(resp.statusCode())) {
            return new QueueSnapshot(false, Set.of(), Set.of(), "ComfyUI /queue 返回 HTTP " + resp.statusCode());
        }
        try {
            JsonNode tree = objectMapper.readTree(resp.body());
            if (tree == null || !tree.isObject()) {
                return new QueueSnapshot(false, Set.of(), Set.of(), "ComfyUI /queue 响应格式非法");
            }
            Set<String> running = extractPromptIds(tree.get("queue_running"));
            Set<String> pending = extractPromptIds(tree.get("queue_pending"));
            return new QueueSnapshot(true, running, pending, null);
        } catch (IOException ex) {
            return new QueueSnapshot(false, Set.of(), Set.of(), "解析 ComfyUI /queue 响应失败");
        }
    }

    private static Set<String> extractPromptIds(JsonNode listNode) {
        Set<String> ids = new LinkedHashSet<>();
        if (listNode == null || !listNode.isArray()) {
            return ids;
        }
        for (JsonNode each : listNode) {
            if (each.isArray() && each.size() >= 2 && each.get(1).isTextual()) {
                String id = each.get(1).textValue().trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            } else if (each.isObject()) {
                String id = each.path("prompt_id").asText("").trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            } else if (each.isTextual()) {
                String id = each.textValue().trim();
                if (!id.isEmpty()) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    private HttpResponse<byte[]> postQueueDelete(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            String promptId) {
        ObjectNode body = objectMapper.createObjectNode();
        ArrayNode deleteArr = body.putArray("delete");
        deleteArr.add(promptId);
        return sendPost(client, instance, "/queue", body);
    }

    private HttpResponse<byte[]> sendGet(HttpClient client, ResolvedComfyUiInstance instance, String path) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json")
                .GET();
        applyAuthHeaders(builder, instance.authHeaders());
        return sendSafely(client, builder.build());
    }

    private HttpResponse<byte[]> sendPost(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            String path,
            JsonNode jsonBody) {
        byte[] payloadBytes = new byte[0];
        if (jsonBody != null) {
            try {
                payloadBytes = objectMapper.writeValueAsBytes(jsonBody);
            } catch (IOException ex) {
                return null;
            }
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + path))
                .timeout(REQUEST_TIMEOUT)
                .header("Accept", "application/json");
        if (jsonBody != null) {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(payloadBytes));
        } else {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        }
        applyAuthHeaders(builder, instance.authHeaders());
        return sendSafely(client, builder.build());
    }

    private HttpResponse<byte[]> sendSafely(HttpClient client, HttpRequest request) {
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        } catch (IOException ex) {
            return null;
        }
    }

    private HttpClient selectClient(ResolvedComfyUiInstance instance) {
        NormalizedEndpoint endpoint = networkGuard.normalizeComfyUiEndpoint(instance.endpointUrl());
        return networkGuard.isPrivateOrLocalTarget(endpoint, true) ? directClient : publicClient;
    }

    private static void applyAuthHeaders(HttpRequest.Builder builder, Map<String, String> authHeaders) {
        if (authHeaders == null) {
            return;
        }
        for (Map.Entry<String, String> entry : authHeaders.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank() && entry.getValue() != null) {
                builder.header(entry.getKey(), entry.getValue());
            }
        }
    }

    private static boolean is2xx(int status) {
        return status >= 200 && status < 300;
    }

    private static String extractComfyError(JsonNode status) {
        JsonNode messages = status.path("messages");
        if (messages.isArray()) {
            for (JsonNode each : messages) {
                if (each.isArray() && each.size() >= 2 && "execution_error".equals(each.get(0).asText())) {
                    String msg = each.get(1).path("exception_message").asText("");
                    if (!msg.isBlank()) {
                        return msg;
                    }
                }
            }
        }
        return status.toString();
    }

    private static String sanitize(String message, Set<String> secretValues) {
        String sanitized = DeclarativeMediaProviderEngine.sanitizeSecrets(message, null);
        if (secretValues != null) {
            for (String each : secretValues) {
                if (each != null && each.length() >= 3) {
                    sanitized = sanitized.replace(each, "••••••");
                }
            }
        }
        return sanitized;
    }
}
