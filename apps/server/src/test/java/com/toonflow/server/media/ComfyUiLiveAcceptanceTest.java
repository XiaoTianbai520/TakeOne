package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.media.service.ComfyUiReferenceAssetUploader;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.GradientPaint;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * 针对真实运行中的 ComfyUI 服务（如 http://127.0.0.1:8188）执行端到端真机验收测试。
 * <p>
 * 默认在未提供 {@code -Dcomfyui.live.url=...} 时通过 {@link Assumptions#assumeTrue} 跳过，
 * 不影响常规 {@code mvn test} 或 {@code bun run test:integration}。
 * 可选参数：
 * <ul>
 *   <li>{@code -Dcomfyui.live.url=http://127.0.0.1:8188}：真实 ComfyUI 地址（必填才能启用本测试）</li>
 *   <li>{@code -Dcomfyui.live.group=all|probe|qwen|breeze|h3}：选择执行分组（默认 {@code all}）</li>
 *   <li>{@code -Dcomfyui.live.timeoutSeconds=600}：单个任务最长等待秒数（默认 600 秒）</li>
 * </ul>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiLiveAcceptanceTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "LiveComfy-Pass-98765!";

    private static final List<String> ALL_PRESET_FAMILIES = List.of(
            "qwenImage21",
            "breezeTts",
            "minimaxH3"
    );
    private static final HttpClient BINARY_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private String liveUrl;
    private String group;
    private long taskTimeoutMs;

    private TestHttp admin;
    private TestHttp creator;
    private long projectId;
    private String projectDir;
    private String instanceId;

    private final Map<String, String> workflowIdsByModel = new LinkedHashMap<>();
    private final Map<String, Boolean> publishedByModel = new LinkedHashMap<>();
    private final Map<String, String> validationSummaryByModel = new LinkedHashMap<>();

    private String qwenTextRelativePath;
    private String breezeDesignRelativePath;
    private String breezeDesignMimeType;
    private String h3T2vRelativePath;

    @BeforeAll
    void setupLiveEnvironment() throws Exception {
        liveUrl = System.getProperty("comfyui.live.url", "").trim();
        Assumptions.assumeTrue(
                !liveUrl.isBlank(),
                "Skipping live ComfyUI acceptance test (pass -Dcomfyui.live.url=http://127.0.0.1:8188 to enable)");

        group = System.getProperty("comfyui.live.group", "all").trim().toLowerCase(Locale.ROOT);
        long timeoutSec = Long.parseLong(System.getProperty("comfyui.live.timeoutSeconds", "600").trim());
        taskTimeoutMs = Math.max(30L, timeoutSec) * 1000L;

        admin = register("live_comfy_admin", PASSWORD);
        creator = register("live_comfy_creator", PASSWORD);

        var projResp = creator.request("POST", "/api/workspaces/projects", Map.of("name", "liveComfyProject"));
        assertThat(projResp.status()).isEqualTo(200);
        projectId = projResp.data().path("id").asLong();
        projectDir = projResp.data().path("directory").asText();

        var authResp = admin.request("POST", "/api/comfyui/authorized-endpoints",
                Map.of("endpointUrl", liveUrl, "description", "Live ComfyUI Acceptance"));
        assertThat(authResp.status()).isEqualTo(200);

        var instResp = creator.request("POST", "/api/comfyui/instances", Map.of(
                "scope", "personal",
                "name", "Live ComfyUI 0.37.0",
                "endpointUrl", liveUrl,
                "authType", "none"));
        assertThat(instResp.status()).isEqualTo(200);
        instanceId = instResp.data().path("id").asText();
        assertThat(instanceId).isNotBlank();

        System.out.printf("[LIVE-ACCEPTANCE] Connected setup: liveUrl=%s instanceId=%s projectId=%d projectDir=%s group=%s%n",
                liveUrl, instanceId, projectId, projectDir, group);
    }

    @Test
    @Order(1)
    void probeInstanceAndInstallValidatePublishAllTenPresets() throws Exception {
        // 1. 真实连接探测
        var probeResp = creator.request("POST", "/api/comfyui/instances/" + instanceId + "/test", null);
        assertThat(probeResp.status()).isEqualTo(200);
        JsonNode probeData = probeResp.data();
        System.out.println("[LIVE-ACCEPTANCE] Probe result: " + probeData.toString());
        JsonNode probe = probeData.path("probe");
        assertThat(probe.path("reachable").asBoolean()).isTrue();
        assertThat(probe.path("comfyuiVersion").asText()).isNotBlank();

        // 2. 安装全部 3 个家族（共 10 个内置预设），先不自动发布以便逐个采集完整校验诊断
        int totalInstalled = 0;
        for (String familyId : ALL_PRESET_FAMILIES) {
            var installResp = creator.request("POST",
                    "/api/comfyui/instances/" + instanceId + "/preset-families/" + familyId + "/install",
                    Map.of("scope", "personal", "autoPublish", false));
            assertThat(installResp.status()).isEqualTo(200);
            JsonNode famData = installResp.data();
            JsonNode items = famData.path("items");
            assertThat(items.isArray()).isTrue();
            for (JsonNode item : items) {
                JsonNode wf = item.path("workflow");
                String wfId = wf.path("id").asText();
                String modelId = wf.path("modelId").asText();
                String name = wf.path("name").asText();
                workflowIdsByModel.put(modelId, wfId);
                totalInstalled++;

                // 3. 逐个调用真实 /object_info 校验
                var valResp = creator.request("POST", "/api/comfyui/workflows/" + wfId + "/validate", null);
                assertThat(valResp.status()).isEqualTo(200);
                JsonNode valData = valResp.data().path("validation");
                boolean valid = valData.path("valid").asBoolean();
                JsonNode errors = valData.path("errors");
                JsonNode warnings = valData.path("warnings");

                boolean published = false;
                String publishError = "";
                if (valid) {
                    var pubResp = creator.request("POST", "/api/comfyui/workflows/" + wfId + "/publish", null);
                    if (pubResp.status() == 200) {
                        published = true;
                    } else {
                        publishError = pubResp.body() == null ? "" : pubResp.body().toString();
                    }
                }
                publishedByModel.put(modelId, published);
                String summary = String.format("valid=%s published=%s errors=%s warnings=%s publishError=%s",
                        valid, published, errors, warnings, publishError);
                validationSummaryByModel.put(modelId, summary);
                System.out.printf("[LIVE-ACCEPTANCE] PRESET %-20s (%s) -> %s%n", modelId, name, summary);
            }
        }
        assertThat(totalInstalled).isEqualTo(10);
        assertThat(workflowIdsByModel.keySet()).containsExactlyInAnyOrder(
                "qwenImage21Text", "qwenImage21Edit",
                "breezeTtsDesign", "breezeTtsClone", "breezeTtsDirection",
                "h3T2v", "h3I2v", "h3Fl2v", "h3L2v", "h3R2v");
    }

    @Test
    @Order(2)
    void executeQwenImage21PresetsLive() throws Exception {
        Assumptions.assumeTrue(shouldRun("qwen"), "Skipping qwen group (group=" + group + ")");

        if (isPublished("qwenImage21Text")) {
            qwenTextRelativePath = runAndVerifyTask("qwenImage21Text", Map.of(
                    "directory", projectDir,
                    "mediaType", "image",
                    "providerId", instanceId,
                    "modelId", "qwenImage21Text",
                    "prompt", "阳光下的红色陶瓷咖啡杯，放在原木桌面上，自然光写实摄影",
                    "size", "0.5MP",
                    "ratio", "1:1",
                    "other", Map.of("steps", 8, "seed", 1024)), "image");
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP qwenImage21Text (not published)");
        }

        if (isPublished("qwenImage21Edit") && qwenTextRelativePath != null) {
            runAndVerifyTask("qwenImage21Edit", Map.of(
                    "directory", projectDir,
                    "mediaType", "image",
                    "providerId", instanceId,
                    "modelId", "qwenImage21Edit",
                    "prompt", "把红色陶瓷咖啡杯改成天蓝色陶瓷杯，保持木质桌面与光线不变",
                    "size", "0.5MP",
                    "ratio", "1:1",
                    "images", List.of(Map.of("path", qwenTextRelativePath, "mimeType", "image/png")),
                    "other", Map.of("steps", 8, "seed", 2048)), "image");
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP qwenImage21Edit (not published or missing base image)");
        }
    }

    @Test
    @Order(3)
    void executeBreezeTtsPresetsLive() throws Exception {
        Assumptions.assumeTrue(shouldRun("breeze"), "Skipping breeze group (group=" + group + ")");

        if (isPublished("breezeTtsDesign")) {
            breezeDesignRelativePath = runAndVerifyTask("breezeTtsDesign", Map.of(
                    "directory", projectDir,
                    "mediaType", "audio",
                    "providerId", instanceId,
                    "modelId", "breezeTtsDesign",
                    "prompt", "你好，欢迎来到微光影像工作室，今天天气真不错。",
                    "voice", "一位温和自然的青年女声，吐字清晰，语速适中。",
                    "format", "mp3",
                    "sampleRate", 24000,
                    "other", Map.of("seed", 4242)), "audio");
            breezeDesignMimeType = breezeDesignRelativePath.endsWith(".flac") ? "audio/flac" : "audio/mpeg";
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP breezeTtsDesign (not published)");
        }

        if (isPublished("breezeTtsClone") && breezeDesignRelativePath != null) {
            runAndVerifyTask("breezeTtsClone", Map.of(
                    "directory", projectDir,
                    "mediaType", "audio",
                    "providerId", instanceId,
                    "modelId", "breezeTtsClone",
                    "prompt", "音色克隆验证成功，声音自然流畅。",
                    "format", "mp3",
                    "audios", List.of(Map.of(
                            "path", breezeDesignRelativePath,
                            "mimeType", breezeDesignMimeType,
                            "text", "你好，欢迎来到微光影像工作室，今天天气真不错。")),
                    "other", Map.of("seed", 4243)), "audio");
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP breezeTtsClone (not published or missing ref audio)");
        }

        if (isPublished("breezeTtsDirection") && breezeDesignRelativePath != null) {
            runAndVerifyTask("breezeTtsDirection", Map.of(
                    "directory", projectDir,
                    "mediaType", "audio",
                    "providerId", instanceId,
                    "modelId", "breezeTtsDirection",
                    "prompt", "嘘，窗外好像有人走过，我们小声一点。",
                    "voice", "压低声音轻声耳语，语速放慢，带有神秘感。",
                    "format", "mp3",
                    "audios", List.of(Map.of(
                            "path", breezeDesignRelativePath,
                            "mimeType", breezeDesignMimeType,
                            "text", "你好，欢迎来到微光影像工作室，今天天气真不错。")),
                    "other", Map.of("seed", 4244)), "audio");
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP breezeTtsDirection (not published or missing ref audio)");
        }
    }

    @Test
    @Order(4)
    void executeMiniMaxH3PresetsLive() throws Exception {
        Assumptions.assumeTrue(shouldRun("h3"), "Skipping h3 group (group=" + group + ")");

        // 仅跑 h3 分组时直接生成轻量本地 PNG（512x512）与 WAV（3s 16kHz PCM），避免在 12GB 显存上先加载 Qwen/Breeze 再切换 H3
        String firstFrameRel = qwenTextRelativePath;
        String lastFrameRel = qwenTextRelativePath;
        if (firstFrameRel == null) {
            firstFrameRel = "assets/h3-ref-first.png";
            lastFrameRel = "assets/h3-ref-last.png";
            writeReferenceAsset(firstFrameRel, syntheticPngBytes(512, 512, new Color(220, 90, 60), new Color(245, 210, 150)));
            writeReferenceAsset(lastFrameRel, syntheticPngBytes(512, 512, new Color(50, 110, 195), new Color(180, 225, 245)));
        }
        String refAudioRel = breezeDesignRelativePath;
        String refAudioMime = breezeDesignMimeType;
        if (refAudioRel == null) {
            refAudioRel = "assets/h3-ref-audio.wav";
            refAudioMime = "audio/wav";
            writeReferenceAsset(refAudioRel, syntheticWavBytes(16000, 3.0));
        }

        List<String> failures = new ArrayList<>();

        if (isPublished("h3T2v")) {
            try {
                h3T2vRelativePath = runAndVerifyTask("h3T2v", Map.ofEntries(
                        Map.entry("directory", projectDir),
                        Map.entry("mediaType", "video"),
                        Map.entry("providerId", instanceId),
                        Map.entry("modelId", "h3T2v"),
                        Map.entry("mode", "text"),
                        Map.entry("prompt", "阳光洒在原木桌面的红色陶瓷咖啡杯上，热气缓缓升腾，镜头轻微推进，环境安静温暖。"),
                        Map.entry("resolution", "352p"),
                        Map.entry("ratio", "16:9"),
                        Map.entry("duration", 5),
                        Map.entry("generateAudio", true),
                        Map.entry("other", Map.of("profile", "turbo4", "seed", 3061))), "video");
            } catch (Throwable ex) {
                failures.add("h3T2v: " + ex.getMessage());
            }
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP h3T2v (not published)");
        }

        if (isPublished("h3I2v")) {
            try {
                runAndVerifyTask("h3I2v", Map.ofEntries(
                        Map.entry("directory", projectDir),
                        Map.entry("mediaType", "video"),
                        Map.entry("providerId", instanceId),
                        Map.entry("modelId", "h3I2v"),
                        Map.entry("mode", "singleImage"),
                        Map.entry("prompt", "暖色调画面轻轻流动，光线柔和变化，镜头缓慢推进。"),
                        Map.entry("resolution", "352p"),
                        Map.entry("ratio", "16:9"),
                        Map.entry("duration", 5),
                        Map.entry("firstFrame", Map.of("path", firstFrameRel, "mimeType", "image/png")),
                        Map.entry("other", Map.of("profile", "turbo4", "seed", 3062))), "video");
            } catch (Throwable ex) {
                failures.add("h3I2v: " + ex.getMessage());
            }
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP h3I2v (not published)");
        }

        if (isPublished("h3Fl2v")) {
            try {
                runAndVerifyTask("h3Fl2v", Map.ofEntries(
                        Map.entry("directory", projectDir),
                        Map.entry("mediaType", "video"),
                        Map.entry("providerId", instanceId),
                        Map.entry("modelId", "h3Fl2v"),
                        Map.entry("mode", "startEndRequired"),
                        Map.entry("prompt", "暖色光影平滑过渡到清新蓝色调画面，镜头稳定柔和。"),
                        Map.entry("resolution", "352p"),
                        Map.entry("ratio", "16:9"),
                        Map.entry("duration", 5),
                        Map.entry("firstFrame", Map.of("path", firstFrameRel, "mimeType", "image/png")),
                        Map.entry("lastFrame", Map.of("path", lastFrameRel, "mimeType", "image/png")),
                        Map.entry("other", Map.of("profile", "turbo4", "seed", 3063))), "video");
            } catch (Throwable ex) {
                failures.add("h3Fl2v: " + ex.getMessage());
            }
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP h3Fl2v (not published)");
        }

        if (isPublished("h3L2v")) {
            try {
                runAndVerifyTask("h3L2v", Map.ofEntries(
                        Map.entry("directory", projectDir),
                        Map.entry("mediaType", "video"),
                        Map.entry("providerId", instanceId),
                        Map.entry("modelId", "h3L2v"),
                        Map.entry("mode", "startFrameOptional"),
                        Map.entry("prompt", "镜头缓缓拉远并稳定定格在清新蓝色调尾帧画面。"),
                        Map.entry("resolution", "352p"),
                        Map.entry("ratio", "16:9"),
                        Map.entry("duration", 5),
                        Map.entry("lastFrame", Map.of("path", lastFrameRel, "mimeType", "image/png")),
                        Map.entry("other", Map.of("profile", "turbo4", "seed", 3064))), "video");
            } catch (Throwable ex) {
                failures.add("h3L2v: " + ex.getMessage());
            }
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP h3L2v (not published)");
        }

        if (isPublished("h3R2v") && h3T2vRelativePath != null) {
            try {
                String r2vPrompt = """
                        subject_definitions: <Subject 1> from <Picture 1>; camera motion from <Video 1>; audio tone from <Audio 2>.

                        summary: Generate a 5-second multi-reference video blending warm colors and gentle motion.

                        retention_analysis: Preserve the color palette from <Picture 1> and smooth camera drift from <Video 1>.

                        detailed_description: [Shot 1] Warm sunlight washes softly across the scene with gentle ambient motion and calm background tone.

                        overall_soundscape: Soft ambient tone with quiet room atmosphere.

                        non_diegetic_music: N/A
                        """;
                runAndVerifyTask("h3R2v", Map.ofEntries(
                        Map.entry("directory", projectDir),
                        Map.entry("mediaType", "video"),
                        Map.entry("providerId", instanceId),
                        Map.entry("modelId", "h3R2v"),
                        Map.entry("mode", List.of("imageReference:9", "videoReference:3", "audioReference:3")),
                        Map.entry("prompt", r2vPrompt),
                        Map.entry("resolution", "352p"),
                        Map.entry("ratio", "16:9"),
                        Map.entry("duration", 5),
                        Map.entry("images", List.of(Map.of("path", firstFrameRel, "mimeType", "image/png"))),
                        Map.entry("videos", List.of(Map.of("path", h3T2vRelativePath, "mimeType", "video/mp4"))),
                        Map.entry("audios", List.of(Map.of("path", refAudioRel, "mimeType", refAudioMime))),
                        Map.entry("other", Map.of("profile", "turbo4", "referenceVideoAudio", true, "seed", 3065))), "video");
            } catch (Throwable ex) {
                failures.add("h3R2v: " + ex.getMessage());
            }
        } else {
            System.out.println("[LIVE-ACCEPTANCE] SKIP h3R2v (not published or h3T2v did not produce a reference video)");
            if (isPublished("h3R2v")) {
                failures.add("h3R2v: skipped because h3T2v failed to produce reference video");
            }
        }

        assertThat(failures).as("MiniMax H3 live failures").isEmpty();
    }

    private boolean shouldRun(String targetGroup) {
        return "all".equals(group) || targetGroup.equals(group);
    }

    private boolean isPublished(String modelId) {
        return Boolean.TRUE.equals(publishedByModel.get(modelId));
    }

    private String runAndVerifyTask(String modelId, Map<String, Object> payload, String expectedKind) throws Exception {
        long startNs = System.nanoTime();
        var submitResp = creator.request("POST", "/api/ai/media/tasks", payload);
        if (submitResp.status() != 200) {
            System.out.printf("[LIVE-ACCEPTANCE] FAIL-SUBMIT %-18s status=%d body=%s%n",
                    modelId, submitResp.status(), submitResp.body());
        }
        assertThat(submitResp.status()).as("submit task for %s", modelId).isEqualTo(200);
        String taskId = submitResp.data().path("id").asText();
        assertThat(taskId).isNotBlank();

        JsonNode terminal = waitForTaskTerminal(taskId, modelId);
        double elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0;
        String status = terminal.path("status").asText();
        if (!"completed".equals(status)) {
            System.out.printf("[LIVE-ACCEPTANCE] FAIL-EXEC   %-18s status=%s elapsed=%.1fs error=%s%n",
                    modelId, status, elapsedSec, terminal.path("errorMessage").asText());
        }
        assertThat(status).as("task %s (%s) terminal status: %s", taskId, modelId, terminal.toString())
                .isEqualTo("completed");

        JsonNode resultFiles = terminal.path("resultFiles");
        assertThat(resultFiles.isArray() && !resultFiles.isEmpty()).isTrue();
        String relativePath = resultFiles.get(0).asText();

        // 产物只通过 RustFS 逻辑工作区接口读取，旧本地目录不再产生双写文件。
        byte[] bytes = getBinaryBytes("/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + URLEncoder.encode(relativePath, StandardCharsets.UTF_8));
        assertThat(bytes.length).as("saved file non-empty for %s", modelId).isGreaterThan(0);
        Path legacyMirror = dataDirectory.resolve("workspaces").resolve(projectDir).resolve(relativePath);
        assertThat(Files.exists(legacyMirror)).as("no legacy local mirror for %s", modelId).isFalse();

        String detectedMime = switch (expectedKind) {
            case "image" -> ComfyUiReferenceAssetUploader.detectImageMime(bytes);
            case "audio" -> ComfyUiReferenceAssetUploader.detectAudioMime(bytes);
            case "video" -> ComfyUiReferenceAssetUploader.detectVideoMime(bytes);
            default -> null;
        };
        assertThat(detectedMime).as("valid magic bytes for %s (%s)", modelId, relativePath).isNotNull();

        String assetId = findCapturedAssetId(taskId, expectedKind, modelId);
        byte[] assetRawBytes = getBinaryBytes("/api/asset-library/assets/" + assetId + "/raw");
        assertThat(assetRawBytes.length).as("captured asset raw bytes for %s", modelId)
                .isGreaterThan(0)
                .isEqualTo(bytes.length);

        System.out.printf("[LIVE-ACCEPTANCE] PASS        %-18s elapsed=%.1fs mime=%s bytes=%d file=%s assetId=%s%n",
                modelId, elapsedSec, detectedMime, bytes.length, relativePath, assetId);
        return relativePath;
    }

    private JsonNode waitForTaskTerminal(String taskId, String modelId) throws Exception {
        long deadline = System.currentTimeMillis() + taskTimeoutMs;
        int lastProgress = -1;
        while (System.currentTimeMillis() < deadline) {
            var poll = creator.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(poll.status()).isEqualTo(200);
            JsonNode data = poll.data();
            String status = data.path("status").asText();
            int progress = data.path("progress").asInt(-1);
            if (progress != lastProgress) {
                lastProgress = progress;
                System.out.printf("[LIVE-ACCEPTANCE]   ... %-18s taskId=%s status=%s progress=%d%%%n",
                        modelId, taskId, status, progress);
            }
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return data;
            }
            Thread.sleep(1000L);
        }
        throw new AssertionError("Timed out waiting for task " + taskId + " (" + modelId + ")");
    }

    /** 读取二进制接口（逻辑工作区文件 / 素材库原件），显式携带创作者会话 Cookie。 */
    private byte[] getBinaryBytes(String path) throws IOException, InterruptedException {
        String cookie = creator.cookie();
        assertThat(cookie).as("creator session cookie").isNotBlank();
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(60))
                .header("Cookie", "takeOneSession=" + cookie)
                .GET()
                .build();
        HttpResponse<byte[]> response = BINARY_HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).as("GET %s", path).isEqualTo(200);
        return response.body();
    }

    /** 生成产物自动收录为素材库候选稿，按 generationTaskId 定位并校验状态与媒体类型。 */
    private String findCapturedAssetId(String taskId, String expectedKind, String modelId) throws IOException {
        var listResp = creator.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=artifacts&size=100", null);
        assertThat(listResp.status()).as("list captured assets for %s: %s", modelId, listResp.raw()).isEqualTo(200);
        for (JsonNode item : listResp.data().path("items")) {
            if (taskId.equals(item.path("generationTaskId").asText())) {
                assertThat(item.path("status").asText()).as("captured asset status for %s", modelId)
                        .isEqualTo("ready");
                assertThat(item.path("mediaType").asText()).as("captured asset mediaType for %s", modelId)
                        .isEqualTo(expectedKind);
                String assetId = item.path("id").asText();
                assertThat(assetId).as("captured asset id for %s", modelId).isNotBlank();
                return assetId;
            }
        }
        throw new AssertionError("No captured asset for task " + taskId + " (" + modelId + "): " + listResp.data());
    }

    private void writeReferenceAsset(String relativePath, byte[] bytes) throws IOException {
        var writeResp = creator.putBytes("/api/workspaces/files/write?projectId=" + projectId
                + "&path=" + URLEncoder.encode(relativePath, StandardCharsets.UTF_8), bytes);
        assertThat(writeResp.status()).as("write reference asset %s: %s", relativePath, writeResp.raw())
                .isEqualTo(200);
    }

    private static byte[] syntheticPngBytes(int width, int height, Color start, Color end) throws IOException {
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setPaint(new GradientPaint(0, 0, start, width, height, end));
            g.fillRect(0, 0, width, height);
            g.setColor(Color.WHITE);
            g.fillOval(width / 4, height / 4, width / 2, height / 2);
        } finally {
            g.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static byte[] syntheticWavBytes(int sampleRate, double durationSeconds) {
        int totalSamples = (int) Math.round(sampleRate * durationSeconds);
        int dataBytes = totalSamples * 2;
        byte[] wav = new byte[44 + dataBytes];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, wav, 0, 4);
        writeLeInt(wav, 4, 36 + dataBytes);
        System.arraycopy("WAVE".getBytes(StandardCharsets.US_ASCII), 0, wav, 8, 4);
        System.arraycopy("fmt ".getBytes(StandardCharsets.US_ASCII), 0, wav, 12, 4);
        writeLeInt(wav, 16, 16);
        writeLeShort(wav, 20, 1); // PCM
        writeLeShort(wav, 22, 1); // mono
        writeLeInt(wav, 24, sampleRate);
        writeLeInt(wav, 28, sampleRate * 2);
        writeLeShort(wav, 32, 2);
        writeLeShort(wav, 34, 16);
        System.arraycopy("data".getBytes(StandardCharsets.US_ASCII), 0, wav, 36, 4);
        writeLeInt(wav, 40, dataBytes);
        for (int i = 0; i < totalSamples; i++) {
            short sample = (short) (Math.sin(2.0 * Math.PI * 440.0 * i / sampleRate) * 6000);
            int idx = 44 + i * 2;
            wav[idx] = (byte) (sample & 0xFF);
            wav[idx + 1] = (byte) ((sample >>> 8) & 0xFF);
        }
        return wav;
    }

    private static void writeLeInt(byte[] buf, int offset, int val) {
        buf[offset] = (byte) (val & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[offset + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[offset + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void writeLeShort(byte[] buf, int offset, int val) {
        buf[offset] = (byte) (val & 0xFF);
        buf[offset + 1] = (byte) ((val >>> 8) & 0xFF);
    }
}
