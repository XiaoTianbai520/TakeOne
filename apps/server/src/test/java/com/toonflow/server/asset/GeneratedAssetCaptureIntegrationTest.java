package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.media.service.MediaTaskService;
import com.toonflow.server.media.service.GenerationInputs;
import com.toonflow.server.service.asset.GenerationReferences;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.ByteArrayInputStream;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CaptureRequest;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CapturedAsset;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.Output;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * #33 生成产物自动收录与精选：真实 PG + RustFS，走真实素材库 HTTP 入口验证。
 * 直接调用捕获服务模拟“媒体任务成功收尾”，覆盖：多输出入库、脱敏元数据、幂等、归属校验、失败清理与原地精选。
 */
class GeneratedAssetCaptureIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Capture-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TestHttp admin;
    private TestHttp owner;
    private TestHttp editor;
    private TestHttp manager;
    private TestHttp outsider;
    private String editorName;
    private String managerName;
    private long ownerId;
    private long editorId;
    private long outsiderId;
    private GeneratedAssetCaptureService captureService;
    private MediaGenerationTaskMapper taskMapper;
    private ObjectStorage storage;

    @BeforeAll
    void setUp() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        // 首个注册账号为系统管理员，用于验证非项目成员的平台管理员没有内容特权。
        admin = (TestHttp) registerNamed("cap_admin", PASSWORD)[0];
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        Object[] ownerPair = registerNamed("cap_owner", PASSWORD);
        owner = (TestHttp) ownerPair[0];
        Object[] editorPair = registerNamed("cap_editor", PASSWORD);
        editor = (TestHttp) editorPair[0];
        editorName = (String) editorPair[1];
        Object[] managerPair = registerNamed("cap_manager", PASSWORD);
        manager = (TestHttp) managerPair[0];
        managerName = (String) managerPair[1];
        Object[] outsiderPair = registerNamed("cap_outsider", PASSWORD);
        outsider = (TestHttp) outsiderPair[0];
        ownerId = userId(owner);
        editorId = userId(editor);
        outsiderId = userId(outsider);
        captureService = bean(GeneratedAssetCaptureService.class);
        taskMapper = bean(MediaGenerationTaskMapper.class);
        storage = bean(ObjectStorage.class);
    }

    @Test
    void deletingHistoryRequiresCurrentCreatorOrProjectManagementEvenAfterConfirmation() throws Exception {
        long project = createProject(owner, "删除项目历史");
        addMember(owner, project, editorName, "editor");
        addMember(owner, project, managerName, "manager");
        String id = captureFor(ownerId, project, "海滩.png", Color.BLUE).assetId();
        String detail = "/api/asset-library/generation-history/" + id;
        String url = "/api/asset-library/assets/" + id;
        String prepare = url + "/delete-confirmation";
        for (TestHttp other : List.of(admin, editor)) {
            assertThat(other.request("POST", prepare, null).status()).isIn(403, 404);
        }
        // 公开的内容更新不能被用来绕过删除确认，抹去整份历史的原件和快照。
        var overwrite = editor.request("POST", url + "/content-updates", Map.of("expectedVersion", 1,
                "fileName", "海滩.png", "mimeType", "image/png", "sizeBytes", 80));
        assertThat(overwrite.status()).isEqualTo(400);
        assertThat(overwrite.errorCode()).isEqualTo("IMMUTABLE_HISTORY");
        assertThat(editor.request("GET", url, null).data().at("/capabilities/canDelete").asBoolean(true)).isFalse();
        assertThat(manager.request("GET", url, null).data().at("/capabilities/canDelete").asBoolean()).isTrue();
        assertThat(editor.request("GET", detail, null).data().path("canDelete").asBoolean(true)).isFalse();
        assertThat(manager.request("GET", detail, null).data().path("canDelete").asBoolean()).isTrue();
        var plan = manager.request("POST", prepare, null).data();
        assertThat(plan.path("notice").asText()).contains("所有成员");
        String remove = url + "?confirm=true&expectedVersion=1&confirmationToken=" + plan.path("token").asText();
        String member = "/api/workspaces/projects/" + project + "/members/" + userId(manager);
        assertThat(owner.request("PATCH", member, Map.of("role", "editor")).status()).isEqualTo(200);
        assertThat(manager.request("DELETE", remove, null).status()).isIn(403, 404);
        assertThat(owner.request("GET", detail, null).status()).isEqualTo(200);
        assertThat(owner.request("PATCH", member, Map.of("role", "manager")).status()).isEqualTo(200);
        assertThat(manager.request("DELETE", remove, null).status()).isEqualTo(200);
        assertThat(owner.request("GET", detail, null).status()).isEqualTo(404);

        for (var actor : List.of(owner, editor)) {
            String work = captureFor(editorId, project, "海岸.png", Color.CYAN).assetId();
            String path = "/api/asset-library/assets/" + work;
            String token = actor.request("POST", path + "/delete-confirmation", null).dataText("token");
            assertThat(actor.request("DELETE", path + "?confirm=true&expectedVersion=1&confirmationToken=" + token,
                    null).status()).isEqualTo(200);
            assertThat(manager.request("GET", path + "/raw", null).status()).isEqualTo(404);
        }
    }

    @Test
    void historyOnlyPublishesCompletedOutputsWithFrozenOriginalAndCurrentMembership() throws Exception {
        long project = createProject(owner, "原文");
        addMember(owner, project, editorName, "editor");
        String id = UUID.randomUUID().toString();
        String original = "  @夏禾  ↗，<图片 1> #45\n".repeat(350) + "  ";
        ObjectNode payload = MAPPER.createObjectNode().put("prompt", "已解析内容").put("chat", "私聊")
                .put("apiKey", "isolated-key");
        insertTask(id, ownerId, project, "image", "running", payload, null, null, null, "agent");
        Output png = new Output("fox.png", "image/png", png(16, 16, Color.RED));
        CaptureRequest request = new CaptureRequest(ownerId, project, id, "image",
                List.of(png, png, png, png));
        assertThatThrownBy(() -> captureService.capture(request)).isInstanceOf(BusinessException.class);

        String url = "/api/asset-library/generation-history";
        assertThat(editor.request("GET", url + "?projectId=" + project, null).data().path("total").asLong(-1)).isZero();
        MediaGenerationTask task = taskMapper.selectById(id);
        ObjectNode snapshot = MAPPER.createObjectNode().put("originalPrompt", original).put("modelLabel", "创作模型");
        snapshot.putObject("parameters").put("ratio", "1:1").put("n", 4);
        task.setGenerationSnapshot(snapshot);
        task.setStatus("completed");
        taskMapper.updateById(task);
        List<CapturedAsset> results = captureService.capture(request);
        assertThat(results).hasSize(4);
        assertThat(captureService.capture(request)).isEqualTo(results);
        taskMapper.deleteById(id);
        String filter = "?projectId=" + project + "&mediaType=image&size=2&page=";
        JsonNode page = editor.request("GET", url + filter + "0", null).data();
        assertThat(page.path("total").asInt()).isEqualTo(4);
        assertThat(page.path("items").size()).isEqualTo(2);
        assertThat(page.toString()).doesNotContain("originalPrompt", "provider-x", "私聊", "已解析内容", id);
        JsonNode next = editor.request("GET", url + filter + "1", null).data();
        assertThat(next.path("items").size()).isEqualTo(2);
        for (JsonNode item : next.path("items")) {
            assertThat(page.toString()).doesNotContain(item.path("id").asText());
        }
        var search = bean(AssistantAssetSearch.class);
        var selection = new AssistantAssetSearch.Task(editorId, project, null, null, AssetSearchScope.NONE);
        var matches = search.search(selection, "history", null, null, null, 0, 20);
        assertThat(matches.items()).extracting(AssistantAssetSearch.Item::assetId)
                .containsExactlyInAnyOrderElementsOf(results.stream().map(CapturedAsset::assetId).toList());
        assertThat(matches.toString()).doesNotContain("isolated-key", "私聊", "已解析内容", "provider-x", id);
        String detail = url + "/" + results.getFirst().assetId();
        JsonNode result = editor.request("GET", detail, null).data();
        assertThat(result.path("originalPrompt").asText()).isEqualTo(original);
        assertThat(result.path("modelLabel").asText()).isEqualTo("创作模型");
        assertThat(result.path("parameters").path("ratio").asText()).isEqualTo("1:1");
        assertThat(result.path("assistant").asBoolean()).isTrue();
        assertThat(result.path("creator").asText()).isNotBlank();
        assertThat(result.toString()).doesNotContain("isolated-key", "私聊", "已解析内容", "provider-x", id);
        String saved = "/api/asset-library/saved";
        var sources = List.of(Map.of("id", results.getFirst().assetId(), "version", 1, "name", "第一帧"),
                Map.of("id", results.getLast().assetId(), "version", 1, "name", "尾帧"));
        var body = Map.of("idempotencyKey", UUID.randomUUID().toString(), "sources", sources);
        assertThat(outsider.request("POST", saved, body).status()).isEqualTo(404);
        var copies = editor.request("POST", saved, body);
        assertThat(copies.status()).as(copies.raw()).isEqualTo(200);
        assertThat(copies.data().size()).isEqualTo(2);
        String copy = saved + "/" + copies.data().get(0).path("id").asText();
        assertThat(editor.request("POST", saved, body).data()).isEqualTo(copies.data());
        assertThat(owner.request("GET", copy, null).status()).isEqualTo(404);
        assertThat(admin.request("GET", detail, null).status()).isEqualTo(404);
        assertThat(admin.request("GET", url + "?size=1", null).data().path("total").asLong(-1)).isZero();
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + project + "/members/" + editorId,
                null).status()).isEqualTo(200);
        assertThat(editor.request("GET", detail, null).status()).isEqualTo(404);
        var personal = editor.request("GET", copy, null).data();
        assertThat(personal.path("originalPrompt").asText()).isEqualTo(original);
        assertThat(personal.path("parameters").path("ratio").asText()).isEqualTo("1:1");
        assertThat(personal.toString()).doesNotContain("isolated-key", "私聊", "已解析内容", "providerId", "projectId", id);
        assertThat(editor.request("GET", saved, null).data().path("total").asInt()).isEqualTo(2);
        assertThat(editor.request("POST", saved, Map.of("idempotencyKey", UUID.randomUUID().toString(),
                "sources", sources)).status()).isEqualTo(404);
        assertThat(editor.request("GET", url + filter + "0", null).status()).isEqualTo(403);
        assertThatThrownBy(() -> search.search(selection, "history", null, null, null, 0, 1))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void restoreRequiresFrozenSnapshotAndBindingsButNeverTreatsPlainTextAsAMention() throws Exception {
        long project = createProject(owner, "还原");
        var original = "  @夏禾 ↗ <图片 1>\n  ";
        var payload = MAPPER.createObjectNode().put("prompt", original).put("apiKey", "never-share").put("n", 4);
        var placements = "/api/asset-library/placements";
        for (var kind : List.of("missing", "broken", "plain")) {
            var id = UUID.randomUUID().toString();
            var task = fixtureTask(id, ownerId, project, "image", "completed", payload, null, null, null, "canvas");
            if ("missing".equals(kind)) task.setGenerationSnapshot(null);
            if ("broken".equals(kind)) ((ObjectNode) task.getGenerationSnapshot()).putArray("mentions")
                    .addObject().put("start", 2).put("end", 5).put("sourceId", "xia");
            taskMapper.insert(task);
            var output = new Output("shot.png", "image/png", png(16, 16, Color.RED));
            var work = captureService.capture(new CaptureRequest(ownerId, project, id, "image", List.of(output))).getFirst();
            taskMapper.deleteById(id);
            var path = kind + ".json";
            var read = "/api/workspaces/files/read?projectId=" + project + "&path=" + path + "&snapshot=true";
            var plan = owner.request("POST", placements + "/prepare", Map.of(
                    "projectId", project, "path", path, "create", true, "sources", List.of(),
                    "idempotencyKey", UUID.randomUUID().toString(), "draft", Map.of("id", work.assetId(), "version", 1)));
            if ("missing".equals(kind)) {
                // 存量作品可查阅。执行请求中的提示词和 n 不能冒充创作者提交的原文与参数。
                var history = owner.request("GET", "/api/asset-library/generation-history/" + work.assetId(), null);
                assertThat(history.status()).isEqualTo(200);
                assertThat(history.data().hasNonNull("originalPrompt")).isFalse();
                assertThat(history.data().hasNonNull("mentions")).isFalse();
                assertThat(history.data().path("references").isEmpty()).isTrue();
                assertThat(history.data().path("parameters").isEmpty()).isTrue();
                assertThat(history.data().path("canRestore").asBoolean(true)).isFalse();
                assertThat(history.raw()).doesNotContain("夏禾", "never-share");
                assertThat(plan.errorCode()).isEqualTo("INVALID_GENERATION_SNAPSHOT");
                continue;
            }
            assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
            var commit = owner.request("POST", placements, Map.of("token", plan.data().get("token"), "confirm", true));
            if ("broken".equals(kind)) {
                assertThat(commit.errorCode()).isEqualTo("INVALID_GENERATION_SNAPSHOT");
                assertThat(owner.request("GET", read, null).status()).isEqualTo(404);
                continue;
            }
            assertThat(commit.status()).as(commit.raw()).isEqualTo(200);
            var canvas = MAPPER.readTree(owner.request("GET", read, null).data().get("text").textValue());
            assertThat(canvas.path("nodes").size()).isOne();
            assertThat(canvas.path("edges").size()).isZero();
            var data = canvas.at("/nodes/0/data");
            assertThat(data.path("prompt").textValue()).isEqualTo(original);
            assertThat(data.path("mentions").size()).isZero();
            assertThat(data.path("n").intValue()).isEqualTo(4);
            assertThat(data.toString()).doesNotContain("never-share", "apiKey", "taskId", "outputs");
        }
        assertThat(count("SELECT count(*) FROM media_generation_task WHERE project_id=?", project)).isZero();
    }

    @Test
    void referenceOwnershipSurvivesSourceAndTaskDeletionUntilLastOutputOrUnsuccessfulTerminal() throws Exception {
        var files = bean(WorkspaceFileService.class);
        var inputs = bean(GenerationInputs.class);
        var references = bean(GenerationReferences.class);
        var cleanup = bean(CompositionInputGuard.class);
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        byte[] doc = MAPPER.writeValueAsBytes(Map.of("toonflowCanvas", true, "nodes", List.of(), "edges", List.of()));
        byte[] original = png(16, 16, Color.YELLOW);
        for (String end : List.of("completed", "cancelled", "failed")) {
            long project = createProject(owner, "引用寿命-" + end);
            var file = files.write(project, "scene.json", ownerId, new ByteArrayInputStream(doc), doc.length, true, null, null);
            String key = StorageObjectKeys.original("project", null, project, UUID.randomUUID(), 1);
            storage.putBytes(key, original, "image/png");
            String path = tx.execute(s -> bean(CanvasMedia.class).hold(file.id(), key, "image/png",
                    original.length, com.toonflow.server.common.RevisionUtils.sha256(original), null));
            String id = UUID.randomUUID().toString();
            var payload = MAPPER.createObjectNode().put("prompt", "第二幕");
            payload.putArray("images").addObject().put("path", path);
            MediaGenerationTask task = fixtureTask(id, ownerId, project, "image", "running", payload, null, null, null, "canvas");
            inputs.submit(task, null, null);
            files.remove(project, file.path(), false, ownerId);
            cleanup.cleanupEligibleObjects();
            assertThat(storage.readAll(key, 65536)).isEqualTo(original);
            if ("cancelled".equals(end)) {
                bean(MediaTaskService.class).cancelTask(ownerId, id);
            } else {
                task.setStatus(end);
                taskMapper.updateById(task);
            }
            if ("completed".equals(end)) {
                Output out = new Output("two.png", "image/png", png(16, 16, Color.RED));
                var capture = new CaptureRequest(ownerId, project, id, "image", List.of(out, out));
                var results = captureService.capture(capture);
                assertThat(results).hasSize(2);
                assertThat(captureService.capture(capture)).isEqualTo(results);
                taskMapper.deleteById(id);
                for (var result : results) {
                    cleanup.cleanupEligibleObjects();
                    var parts = references.list(ownerId, result.assetId(), 1);
                    assertThat(parts).hasSize(1);
                    assertThat(parts.getFirst().parts()).hasSize(1);
                    try (var stream = references.preview(ownerId, result.assetId(), 1, 0, 0, null).stream()) {
                        assertThat(stream.readAllBytes()).isEqualTo(original);
                    }
                    String url = "/api/asset-library/assets/" + result.assetId();
                    var token = owner.request("POST", url + "/delete-confirmation", null).dataText("token");
                    var deleted = owner.request("DELETE", url + "?expectedVersion=1&confirm=true&confirmationToken=" + token, null);
                    assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
                }
            }
            cleanup.cleanupEligibleObjects();
            assertThat(storage.exists(key)).as(end).isFalse();
        }
    }

    @Test
    void personalWorkAllowsSeparateMediaOnlyAfterExplicitSelection() throws Exception {
        long project = createProject(owner, "直接参考");
        var files = bean(WorkspaceFileService.class);
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        byte[] doc = MAPPER.writeValueAsBytes(Map.of("toonflowCanvas", true, "nodes", List.of(), "edges", List.of()));
        byte[] original = png(16, 16, Color.YELLOW);
        var file = files.write(project, "shot.json", ownerId, new ByteArrayInputStream(doc), doc.length, true, null, null);
        String key = StorageObjectKeys.original("project", null, project, UUID.randomUUID(), 1);
        storage.putBytes(key, original, "image/png");
        String path = tx.execute(s -> bean(CanvasMedia.class).hold(file.id(), key, "image/png",
                original.length, com.toonflow.server.common.RevisionUtils.sha256(original), null));
        String taskId = UUID.randomUUID().toString();
        var payload = MAPPER.createObjectNode().put("prompt", "海边");
        payload.putArray("images").addObject().put("path", path);
        MediaGenerationTask task = fixtureTask(taskId, ownerId, project, "image", "running", payload, null, null, null, "canvas");
        bean(GenerationInputs.class).submit(task, null, null);
        task.setStatus("completed");
        taskMapper.updateById(task);
        var out = new Output("blue.png", "image/png", png(16, 16, Color.BLUE));
        var work = captureService.capture(new CaptureRequest(ownerId, project, taskId, "image", List.of(out))).getFirst();
        String saved = "/api/asset-library/saved";
        var response = owner.request("POST", saved, Map.of("idempotencyKey", UUID.randomUUID().toString(),
                "sources", List.of(Map.of("id", work.assetId(), "version", 1, "name", "蓝色海洋"))));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        String id = response.data().get(0).path("id").asText();
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + project, null).status()).isEqualTo(200);
        assertThat(owner.request("GET", saved + "/" + id, null).data().path("references").size()).isOne();
        var selection = Map.of("id", id, "version", 1, "ordinal", 0);
        var body = Map.of("reference", selection, "name", "金色海岸");
        assertThat(outsider.request("POST", saved + "/from-reference", body).status()).isEqualTo(404);
        var media = owner.request("POST", saved + "/from-reference", body);
        assertThat(media.status()).as(media.raw()).isEqualTo(200);
        assertThat(media.dataText("id")).isNotEqualTo(id);
        assertThat(media.dataText("displayName")).isEqualTo("金色海岸");
        assertThat(media.dataText("mediaType")).isEqualTo("image");
        String placement = "/api/asset-library/placements";
        long destination = createProject(owner, "新分镜");
        var plan = owner.request("POST", placement + "/prepare", Map.of("projectId", destination, "path", "sea.json",
                "create", true, "sources", List.of(), "reference", selection, "idempotencyKey", UUID.randomUUID().toString()));
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        assertThat(plan.data().path("sharing").asBoolean()).isTrue();
        var confirm = Map.of("token", plan.dataText("token"), "confirm", true);
        var added = owner.request("POST", placement, confirm);
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
        assertThat(owner.request("POST", placement, confirm).data()).isEqualTo(added.data());
        try (var stream = files.open(destination, "sea.json", ownerId).stream()) {
            String url = MAPPER.readTree(stream).at("/nodes/0/data/outputs/image/value/url").asText();
            try (var image = files.open(destination, url, ownerId).stream()) {
                assertThat(image.readAllBytes()).isEqualTo(original);
            }
        }
    }

    @Test
    void failedDeliveryAndCancellationBeforePublicationDoNotLeaveHistory() throws Exception {
        long project = createProject(owner, "交付失败");
        String taskId = UUID.randomUUID().toString();
        insertTask(taskId, ownerId, project, "image", "running", MAPPER.createObjectNode(), null, null, null, "canvas");
        CaptureRequest request = new CaptureRequest(ownerId, project, taskId, "image",
                List.of(new Output("candidate.png", "image/png", png(16, 16, Color.BLUE))));
        assertThatThrownBy(() -> captureService.capture(request, assets -> {
            throw new IllegalStateException("工作区写入失败");
        }, () -> { throw new AssertionError("不能进入完成步骤"); })).hasMessage("工作区写入失败");

        assertThatThrownBy(() -> captureService.capture(request, assets -> {
            bean(com.toonflow.server.media.service.MediaTaskService.class).cancelTask(ownerId, taskId);
        }, () -> {})).isInstanceOf(BusinessException.class);
        assertThat(owner.request("GET", "/api/asset-library/generation-history?projectId=" + project, null)
                .data().path("total").asInt(-1)).isZero();
        assertThat(storage.list("assets/projects/" + project + "/")).isEmpty();
    }

    // ------------------------------------------------------------------ 用例 1：多输出入库 + 脱敏元数据 + 原地精选

    @Test
    void captureRegistersAllOutputsAsPrivateCandidatesAndCuratesInPlace() throws Exception {
        long projectId = createProject(owner, "产物收录项目");
        addMember(owner, projectId, editorName, "editor");

        byte[] first = png(64, 48, Color.RED);
        byte[] second = png(32, 32, Color.BLUE);
        String taskId = UUID.randomUUID().toString();
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "一只在雪地里的狐狸");
        payload.put("negativePrompt", "blurry, lowres");
        payload.put("seed", 12345);
        payload.put("steps", 20);
        payload.put("apiKey", "sk-live-secret");
        payload.put("authorization", "Bearer top-secret");
        payload.put("callbackUrl", "https://temp.example.com/cb?X-Amz-Signature=abc");
        payload.put("cost", 1.25);
        payload.put("longSigned", "x".repeat(2100) + " X-Amz-Signature=fixture");
        payload.put("longAllowed", "a".repeat(2100));
        payload.put("privatePath", " C:\\Users\\fixture\\private.png");
        ObjectNode advanced = payload.putObject("advanced");
        advanced.put("token", "session-token");
        advanced.put("temperature", 0.7);
        advanced.put("imageUrl", "https://cdn.example.com/tmp.png");
        advanced.putArray("references").add("uploads/ref-a.png").add("/Users/c1338/private/ref.png");
        insertTask(taskId, ownerId, projectId, "image", "completed", payload, null, null, null, "canvas");

        List<CapturedAsset> captured = captureService.capture(new CaptureRequest(ownerId, projectId, taskId,
                "image",
                List.of(new Output("image-a.png", "image/png", first), new Output("image-b.png", "image/jpeg", second))));
        assertThat(captured).hasSize(2);
        CapturedAsset firstAsset = captured.get(0);
        CapturedAsset secondAsset = captured.get(1);
        assertThat(firstAsset.mediaType()).isEqualTo("image");
        assertThat(firstAsset.mimeType()).isEqualTo("image/png");
        assertThat(firstAsset.fileName()).isEqualTo("image-a.png");
        assertThat(firstAsset.sizeBytes()).isEqualTo(first.length);
        assertThat(firstAsset.contentPath()).isEqualTo("/api/asset-library/assets/" + firstAsset.assetId() + "/content");
        // 第二份输出声明 image/jpeg 但实际字节是 PNG：以嗅探结果为准
        assertThat(secondAsset.mimeType()).isEqualTo("image/png");
        assertThat(secondAsset.fileName()).isEqualTo("image-b.png");
        assertThat(firstAsset.assetId()).isNotEqualTo(secondAsset.assetId());

        // 私有对象：规范键 + 内容字节一致，不含临时签名 URL
        String firstKey = StorageObjectKeys.original("project", null, projectId, UUID.fromString(firstAsset.assetId()), 1L);
        String secondKey = StorageObjectKeys.original("project", null, projectId, UUID.fromString(secondAsset.assetId()), 1L);
        assertThat(storage.exists(firstKey)).isTrue();
        assertThat(storage.exists(secondKey)).isTrue();
        assertThat(storage.readAll(firstKey, 1024 * 1024)).isEqualTo(first);
        assertThat(storage.readAll(secondKey, 1024 * 1024)).isEqualTo(second);

        // 成员（editor）在“全部产物”视图可见候选稿
        TestHttp.Response artifacts = editor.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(artifacts.status()).as(artifacts.raw()).isEqualTo(200);
        JsonNode items = artifacts.data().path("items");
        assertThat(items.size()).isEqualTo(2);
        Map<String, JsonNode> byId = new HashMap<>();
        for (JsonNode item : items) {
            byId.put(item.path("id").asText(), item);
        }
        JsonNode firstItem = byId.get(firstAsset.assetId());
        JsonNode secondItem = byId.get(secondAsset.assetId());
        assertThat(firstItem).isNotNull();
        assertThat(secondItem).isNotNull();
        assertThat(firstItem.path("origin").asText()).isEqualTo("generated");
        assertThat(firstItem.path("curated").asBoolean()).isFalse();
        assertThat(firstItem.path("generationTaskId").asText()).isEqualTo(taskId);
        assertThat(firstItem.path("name").asText()).isEqualTo("image-a.png");
        assertThat(firstItem.path("sha256").asText()).hasSize(64);
        assertThat(firstItem.path("mediaType").asText()).isEqualTo("image");
        assertThat(firstItem.path("sizeBytes").asLong()).isEqualTo(first.length);

        // 生成元数据：可复用参数保留、敏感信息剔除
        JsonNode meta = firstItem.path("generationMeta");
        assertThat(meta.isObject()).isTrue();
        assertThat(meta.path("taskSource").asText()).isEqualTo("canvas");
        assertThat(meta.path("providerId").asText()).isEqualTo("provider-x");
        assertThat(meta.path("modelId").asText()).isEqualTo("model-y");
        assertThat(meta.path("outputIndex").asInt()).isEqualTo(0);
        assertThat(meta.path("outputCount").asInt()).isEqualTo(2);
        assertThat(meta.path("originalPrompt").asText()).isEqualTo("一只在雪地里的狐狸");
        assertThat(meta.path("params").path("seed").asLong()).isEqualTo(12345L);
        assertThat(meta.path("params").path("steps").asInt()).isEqualTo(20);
        assertThat(meta.path("params").has("longSigned")).isFalse();
        assertThat(meta.path("params").has("privatePath")).isFalse();
        assertThat(meta.path("params").has("longAllowed")).isFalse();
        assertThat(meta.path("params").has("advanced")).isFalse();
        String serializedMeta = meta.toString();
        assertThat(serializedMeta).doesNotContain("sk-live-secret").doesNotContain("top-secret")
                .doesNotContain("session-token").doesNotContain("X-Amz-Signature").doesNotContain("temp.example.com")
                .doesNotContain("cdn.example.com").doesNotContain("/Users/c1338").doesNotContain("apiKey")
                .doesNotContain("api_key").doesNotContain("anthropic").doesNotContain("cost").doesNotContain("authorization")
                .doesNotContain("callback");
        JsonNode secondMeta = secondItem.path("generationMeta");
        assertThat(secondMeta.path("outputIndex").asInt()).isEqualTo(1);
        assertThat(secondMeta.path("originalPrompt").asText()).isEqualTo("一只在雪地里的狐狸");

        // 未精选前不出现在“精选素材”视图
        TestHttp.Response library = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=library&size=100", null);
        assertThat(library.status()).as(library.raw()).isEqualTo(200);
        assertThat(library.data().path("items").size()).isZero();

        // 生成元数据只读：PATCH 不接受 generationMeta，且非法参数不会覆盖
        // 成员 editor 不是该产物的生成者，不能精选他人（owner）生成的产物
        Map<String, Object> editorPatch = new LinkedHashMap<>();
        editorPatch.put("expectedVersion", 1);
        editorPatch.put("curated", true);
        TestHttp.Response editorCurate = editor.request("PATCH", "/api/asset-library/assets/" + firstAsset.assetId(),
                editorPatch);
        assertThat(editorCurate.status()).as(editorCurate.raw()).isEqualTo(403);
        assertThat(editorCurate.errorCode()).isEqualTo("FORBIDDEN_ROLE");

        // 非成员不能读取/列举项目产物
        assertThat(outsider.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId
                + "&view=artifacts", null).status()).isIn(403, 404);
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + firstAsset.assetId(), null).status())
                .isIn(403, 404);

        // 项目负责人精选：沿用同一 id，版本递增，进入精选视图
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("expectedVersion", 1);
        patch.put("curated", true);
        TestHttp.Response curated = owner.request("PATCH", "/api/asset-library/assets/" + firstAsset.assetId(), patch);
        assertThat(curated.status()).as(curated.raw()).isEqualTo(200);
        assertThat(curated.data().path("id").asText()).isEqualTo(firstAsset.assetId());
        assertThat(curated.data().path("curated").asBoolean()).isTrue();
        assertThat(curated.data().path("version").asLong()).isEqualTo(2L);
        assertThat(curated.data().path("generationTaskId").asText()).isEqualTo(taskId);
        assertThat(curated.data().path("generationMeta").path("originalPrompt").asText())
                .isEqualTo("一只在雪地里的狐狸");
        assertThat(curated.data().path("capabilities").path("canCurate").asBoolean()).isTrue();

        TestHttp.Response curatedLibrary = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=library&size=100", null);
        assertThat(curatedLibrary.data().path("items").size()).isEqualTo(1);
        assertThat(curatedLibrary.data().path("items").get(0).path("id").asText()).isEqualTo(firstAsset.assetId());
        assertThat(curatedLibrary.data().path("items").get(0).path("curated").asBoolean()).isTrue();

        // 全部产物视图仍包含两份，其中已精选那份保留原 id 且版本为 2
        TestHttp.Response afterCurate = editor.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(afterCurate.data().path("items").size()).isEqualTo(2);
        Map<String, JsonNode> afterById = new HashMap<>();
        for (JsonNode item : afterCurate.data().path("items")) {
            afterById.put(item.path("id").asText(), item);
        }
        JsonNode curatedItem = afterById.get(firstAsset.assetId());
        assertThat(curatedItem.path("curated").asBoolean()).isTrue();
        assertThat(curatedItem.path("version").asLong()).isEqualTo(2L);
        assertThat(curatedItem.path("capabilities").path("canCurate").asBoolean()).isFalse();
        assertThat(afterById.get(secondAsset.assetId()).path("curated").asBoolean()).isFalse();

        // 取消精选后回到候选状态，id 不变
        Map<String, Object> unpatch = new LinkedHashMap<>();
        unpatch.put("expectedVersion", 2);
        unpatch.put("curated", false);
        TestHttp.Response uncurated = owner.request("PATCH", "/api/asset-library/assets/" + firstAsset.assetId(), unpatch);
        assertThat(uncurated.status()).as(uncurated.raw()).isEqualTo(200);
        assertThat(uncurated.data().path("id").asText()).isEqualTo(firstAsset.assetId());
        assertThat(uncurated.data().path("curated").asBoolean()).isFalse();
        assertThat(uncurated.data().path("version").asLong()).isEqualTo(3L);
        TestHttp.Response libraryAfter = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=library&size=100", null);
        assertThat(libraryAfter.data().path("items").size()).isZero();
    }

    // ------------------------------------------------------------------ 用例 2：幂等（同一任务 + 输出序号）

    @Test
    void projectEditorCanSelectOwnGeneratedAssetButNotAnotherCreators() throws Exception {
        long projectId = createProject(owner, "编辑者精选项目");
        addMember(owner, projectId, editorName, "editor");
        addMember(owner, projectId, managerName, "manager");
        CapturedAsset generated = captureFor(editorId, projectId, "editor-output.png", Color.GREEN);
        String path = "/api/asset-library/assets/" + generated.assetId();

        TestHttp.Response detail = editor.request("GET", path, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.data().path("capabilities").path("canCurate").asBoolean()).isTrue();
        assertThat(owner.request("GET", path, null).data().path("capabilities").path("canCurate").asBoolean()).isTrue();
        assertThat(manager.request("GET", path, null).data().path("capabilities").path("canCurate").asBoolean()).isTrue();
        TestHttp.Response ownList = editor.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(ownList.status()).as(ownList.raw()).isEqualTo(200);
        assertThat(itemById(ownList.data().path("items"), generated.assetId())
                .path("capabilities").path("canCurate").asBoolean()).isTrue();

        // 非成员与平台管理员（非项目成员）均不能凭猜测素材 ID 读取或精选
        for (TestHttp deniedClient : List.of(outsider, admin)) {
            assertThat(deniedClient.request("GET", path, null).status()).isIn(403, 404);
            assertThat(deniedClient.request("PATCH", path, Map.of("expectedVersion", 1, "curated", true)).status())
                    .as(deniedClient == outsider ? "outsider" : "admin").isIn(403, 404);
        }
        assertThat(owner.request("GET", path, null).data().path("curated").asBoolean()).isFalse();
        assertThat(owner.request("GET", path, null).data().path("version").asLong()).isEqualTo(1L);

        TestHttp.Response curated = editor.request("PATCH", path, Map.of("expectedVersion", 1, "curated", true));
        assertThat(curated.status()).as(curated.raw()).isEqualTo(200);
        assertThat(curated.data().path("id").asText()).isEqualTo(generated.assetId());
        assertThat(curated.data().path("curated").asBoolean()).isTrue();
        assertThat(curated.data().path("version").asLong()).isEqualTo(2L);
        assertThat(curated.data().path("capabilities").path("canCurate").asBoolean()).isTrue();
        assertThat(owner.request("GET", path, null).data().path("curated").asBoolean()).isTrue();
        TestHttp.Response curatedLibrary = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=library&size=100", null);
        assertThat(curatedLibrary.status()).as(curatedLibrary.raw()).isEqualTo(200);
        assertThat(curatedLibrary.data().path("items").size()).isEqualTo(1);
        assertThat(curatedLibrary.data().path("items").get(0).path("id").asText()).isEqualTo(generated.assetId());
        TestHttp.Response uncurated = editor.request("PATCH", path, Map.of("expectedVersion", 2, "curated", false));
        assertThat(uncurated.status()).as(uncurated.raw()).isEqualTo(200);
        assertThat(uncurated.data().path("id").asText()).isEqualTo(generated.assetId());
        assertThat(uncurated.data().path("curated").asBoolean()).isFalse();
        assertThat(uncurated.data().path("version").asLong()).isEqualTo(3L);
        assertThat(owner.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId
                + "&view=library&size=100", null).data().path("items").size()).isZero();

        CapturedAsset other = captureFor(ownerId, projectId, "owner-output.png", Color.BLUE);
        String otherPath = "/api/asset-library/assets/" + other.assetId();
        TestHttp.Response otherDetail = editor.request("GET", otherPath, null);
        assertThat(otherDetail.status()).as(otherDetail.raw()).isEqualTo(200);
        assertThat(otherDetail.data().path("capabilities").path("canCurate").asBoolean()).isFalse();
        TestHttp.Response mixedList = editor.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(itemById(mixedList.data().path("items"), generated.assetId())
                .path("capabilities").path("canCurate").asBoolean()).isTrue();
        assertThat(itemById(mixedList.data().path("items"), other.assetId())
                .path("capabilities").path("canCurate").asBoolean()).isFalse();
        TestHttp.Response editorDenied = editor.request("PATCH", otherPath,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(editorDenied.status()).as(editorDenied.raw()).isEqualTo(403);
        assertThat(editorDenied.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        assertThat(owner.request("GET", otherPath, null).data().path("curated").asBoolean()).isFalse();
        assertThat(owner.request("GET", otherPath, null).data().path("version").asLong()).isEqualTo(1L);

        // 项目管理员保留对他人生成产物的管理能力，所有者同样保留
        assertThat(manager.request("GET", otherPath, null).data().path("capabilities").path("canCurate").asBoolean())
                .isTrue();
        TestHttp.Response managerCurated = manager.request("PATCH", otherPath,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(managerCurated.status()).as(managerCurated.raw()).isEqualTo(200);
        assertThat(managerCurated.data().path("curated").asBoolean()).isTrue();
        TestHttp.Response ownerUncurated = owner.request("PATCH", otherPath,
                Map.of("expectedVersion", 2, "curated", false));
        assertThat(ownerUncurated.status()).as(ownerUncurated.raw()).isEqualTo(200);
        assertThat(ownerUncurated.data().path("curated").asBoolean()).isFalse();

        // 仅成功生成的产物适用：创作者本人上传的普通项目素材仍不对编辑者开放精选
        CapturedAsset nonGenerated = captureFor(editorId, projectId, "editor-upload.png", Color.ORANGE);
        String nonGeneratedPath = "/api/asset-library/assets/" + nonGenerated.assetId();
        setAssetOrigin(nonGenerated.assetId(), "upload");
        assertThat(editor.request("GET", nonGeneratedPath, null).data()
                .path("capabilities").path("canCurate").asBoolean()).isFalse();
        TestHttp.Response nonGeneratedDenied = editor.request("PATCH", nonGeneratedPath,
                Map.of("expectedVersion", 1, "curated", true));
        assertThat(nonGeneratedDenied.status()).as(nonGeneratedDenied.raw()).isEqualTo(403);
        assertThat(owner.request("GET", nonGeneratedPath, null).data().path("curated").asBoolean()).isFalse();
    }

    @Test
    void revokedEditorAndNonMemberAdminCannotCurateOwnGeneratedAssetByGuessingId() throws Exception {
        long projectId = createProject(owner, "编辑者撤权精选项目");
        addMember(owner, projectId, editorName, "editor");
        addMember(owner, projectId, managerName, "manager");
        CapturedAsset own = captureFor(editorId, projectId, "revoked-editor.png", Color.MAGENTA);
        String path = "/api/asset-library/assets/" + own.assetId();
        TestHttp.Response curated = editor.request("PATCH", path, Map.of("expectedVersion", 1, "curated", true));
        assertThat(curated.status()).as(curated.raw()).isEqualTo(200);
        assertThat(curated.data().path("version").asLong()).isEqualTo(2L);

        // 撤权后立即失去读取与编辑者精选权，已精选状态与版本保持不变
        TestHttp.Response removed = owner.request("DELETE",
                "/api/workspaces/projects/" + projectId + "/members/" + editorId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertThat(editor.request("GET", path, null).status()).isEqualTo(403);
        assertThat(editor.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId
                + "&view=artifacts&size=100", null).status()).isIn(403, 404);
        TestHttp.Response revokedPatch = editor.request("PATCH", path, Map.of("expectedVersion", 2, "curated", false));
        assertThat(revokedPatch.status()).as(revokedPatch.raw()).isIn(403, 404);
        JsonNode stillCurated = owner.request("GET", path, null).data();
        assertThat(stillCurated.path("curated").asBoolean()).isTrue();
        assertThat(stillCurated.path("version").asLong()).isEqualTo(2L);

        // 非成员（含平台管理员）不能凭猜测的素材 ID 读取或精选
        for (TestHttp deniedClient : List.of(outsider, admin)) {
            assertThat(deniedClient.request("GET", path, null).status()).isIn(403, 404);
            TestHttp.Response deniedPatch = deniedClient.request("PATCH", path,
                    Map.of("expectedVersion", 2, "curated", false));
            assertThat(deniedPatch.status()).as(deniedPatch.raw()).isIn(403, 404);
        }

        // 跨项目越权：其他项目生成的产物同样拒绝非成员编辑者/管理员凭 ID 修改
        long foreignProjectId = createProject(owner, "跨账号受限项目");
        CapturedAsset foreign = captureFor(ownerId, foreignProjectId, "foreign-owner.png", Color.CYAN);
        String foreignPath = "/api/asset-library/assets/" + foreign.assetId();
        for (TestHttp deniedClient : List.of(editor, manager, outsider, admin)) {
            assertThat(deniedClient.request("GET", foreignPath, null).status()).isIn(403, 404);
            TestHttp.Response foreignDenied = deniedClient.request("PATCH", foreignPath,
                    Map.of("expectedVersion", 1, "curated", true));
            assertThat(foreignDenied.status()).as(foreignDenied.raw()).isIn(403, 404);
        }
        assertThat(owner.request("GET", foreignPath, null).data().path("curated").asBoolean()).isFalse();
        assertThat(owner.request("GET", foreignPath, null).data().path("version").asLong()).isEqualTo(1L);
    }

    @Test
    void captureIsIdempotentPerTaskAndOutputIndex() throws Exception {
        long projectId = createProject(owner, "产物幂等项目");
        String taskId = UUID.randomUUID().toString();
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "海边灯塔");
        insertTask(taskId, ownerId, projectId, "image", "completed", payload, null, null, null, "agent");
        byte[] first = png(40, 30, Color.GREEN);
        byte[] second = png(24, 24, Color.ORANGE);
        CaptureRequest request = new CaptureRequest(ownerId, projectId, taskId, "image",
                List.of(new Output("frame-1.png", "image/png", first), new Output("frame-2.png", "image/png", second)));

        List<CapturedAsset> firstCapture = captureService.capture(request);
        List<CapturedAsset> replay = captureService.capture(request);
        assertThat(replay).extracting(CapturedAsset::assetId)
                .containsExactly(firstCapture.get(0).assetId(), firstCapture.get(1).assetId());
        assertThat(replay).extracting(CapturedAsset::contentPath)
                .containsExactly(firstCapture.get(0).contentPath(), firstCapture.get(1).contentPath());

        // 即使重试时上游字节不同，也不再写新对象、不改已有内容
        byte[] other = png(16, 16, Color.PINK);
        List<CapturedAsset> third = captureService.capture(new CaptureRequest(ownerId, projectId, taskId, "image",
                List.of(new Output("frame-1.png", "image/png", other), new Output("frame-2.png", "image/png", other))));
        assertThat(third).extracting(CapturedAsset::assetId)
                .containsExactly(firstCapture.get(0).assetId(), firstCapture.get(1).assetId());

        TestHttp.Response artifacts = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(artifacts.status()).as(artifacts.raw()).isEqualTo(200);
        assertThat(artifacts.data().path("total").asLong()).isEqualTo(2L);
        assertThat(artifacts.data().path("items").size()).isEqualTo(2);
        assertThat(artifacts.data().path("items").get(0).path("version").asLong()).isEqualTo(1L);

        String key = StorageObjectKeys.original("project", null, projectId,
                UUID.fromString(firstCapture.get(0).assetId()), 1L);
        assertThat(storage.readAll(key, 1024 * 1024)).isEqualTo(first);
        List<String> projectObjects = storage.list("assets/projects/" + projectId + "/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).toList();
        assertThat(projectObjects).hasSize(2);

        for (CapturedAsset output : firstCapture) {
            String path = "/api/asset-library/assets/" + output.assetId();
            JsonNode check = owner.request("POST", path + "/delete-confirmation", null).data();
            String query = "?confirm=true&expectedVersion=" + check.path("expectedVersion").asLong()
                    + "&confirmationToken=" + check.path("token").asText();
            assertThat(owner.request("DELETE", path + query, null).status()).isEqualTo(200);
        }
        assertThat(captureService.capture(request)).isEmpty();
        assertThat(owner.request("GET", "/api/asset-library/generation-history?projectId=" + projectId, null)
                .data().path("total").asLong(-1)).isZero();
    }

    // ------------------------------------------------------------------ 用例 2b：节点保存原地精选与跨空间复制（#57）

    @Test
    void saveAutoCapturedProjectAssetsPromotesInPlaceAndCopiesAcrossSpaces() throws Exception {
        long projectId = createProject(owner, "节点保存项目");
        long otherProjectId = createProject(owner, "节点保存另一项目");
        addMember(owner, projectId, editorName, "editor");
        String taskId = UUID.randomUUID().toString();
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "节点保存产物 prompt #57");
        payload.put("seed", 77);
        insertTask(taskId, ownerId, projectId, "image", "completed", payload, null, null, null, "canvas");
        byte[] first = png(48, 32, Color.MAGENTA);
        byte[] second = png(24, 24, Color.ORANGE);
        List<CapturedAsset> captured = captureService.capture(new CaptureRequest(ownerId, projectId, taskId,
                "image",
                List.of(new Output("shot-a.png", "image/png", first), new Output("shot-b.png", "image/png", second))));
        assertThat(captured).hasSize(2);
        String sourceId = captured.get(0).assetId();
        String secondId = captured.get(1).assetId();

        // 任务状态回传结果素材 ID，供节点输出关联稳定 assetId
        MediaGenerationTask loaded = bean(MediaTaskService.class).getTask(ownerId, taskId);
        assertThat(loaded.getResultAssets()).isNotNull();
        assertThat(loaded.getResultAssets()).extracting(item -> String.valueOf(item.get("assetId")))
                .containsExactly(sourceId, secondId);

        // 保存到当前项目：原地精选，沿用同一素材 ID，不新增重复素材
        TestHttp.Response promoted = owner.request("POST", "/api/asset-library/assets/" + sourceId + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(promoted.status()).as(promoted.raw()).isEqualTo(200);
        assertThat(promoted.data().path("id").asText()).isEqualTo(sourceId);
        assertThat(promoted.data().path("curated").asBoolean()).isTrue();
        assertThat(promoted.data().path("generationMeta").path("originalPrompt").asText())
                .isEqualTo("节点保存产物 prompt #57");
        TestHttp.Response artifactsAfterPromote = owner.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=artifacts&size=100", null);
        assertThat(artifactsAfterPromote.data().path("total").asLong()).isEqualTo(2L);
        TestHttp.Response libraryAfterPromote = owner.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=library&size=100", null);
        assertThat(libraryAfterPromote.data().path("total").asLong()).isEqualTo(1L);
        assertThat(libraryAfterPromote.data().path("items").get(0).path("id").asText()).isEqualTo(sourceId);

        // 重复保存同一产物幂等：仍是同一 ID 与同一精选状态
        int versionAfterPromote = promoted.data().path("version").asInt();
        TestHttp.Response promotedAgain = owner.request("POST", "/api/asset-library/assets/" + sourceId + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(promotedAgain.status()).as(promotedAgain.raw()).isEqualTo(200);
        assertThat(promotedAgain.data().path("id").asText()).isEqualTo(sourceId);
        assertThat(promotedAgain.data().path("version").asInt()).isEqualTo(versionAfterPromote);
        // 第二份输出同样可选并原地精选
        TestHttp.Response secondPromoted = owner.request("POST", "/api/asset-library/assets/" + secondId + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(secondPromoted.status()).as(secondPromoted.raw()).isEqualTo(200);
        assertThat(secondPromoted.data().path("id").asText()).isEqualTo(secondId);
        assertThat(secondPromoted.data().path("curated").asBoolean()).isTrue();
        assertThat(owner.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=artifacts&size=100", null)
                .data().path("total").asLong()).isEqualTo(2L);

        // 跨空间保存到个人：独立副本，保留脱敏生成信息，不复制未请求的上游快照
        TestHttp.Response personal = owner.request("POST", "/api/asset-library/assets/" + sourceId + "/save",
                Map.of("scope", "personal", "name", "个人收藏.png", "preserveWorkflow", false));
        assertThat(personal.status()).as(personal.raw()).isEqualTo(200);
        String personalId = personal.data().path("id").asText();
        assertThat(personalId).isNotBlank().isNotEqualTo(sourceId);
        assertThat(personal.data().path("scope").asText()).isEqualTo("personal");
        assertThat(personal.data().path("ownerUserId").asLong()).isEqualTo(ownerId);
        assertThat(personal.data().path("name").asText()).isEqualTo("个人收藏.png");
        assertThat(personal.data().path("curated").asBoolean()).isTrue();
        assertThat(personal.data().path("generationMeta").path("originalPrompt").asText())
                .isEqualTo("节点保存产物 prompt #57");
        assertThat(personal.data().path("sourceAssetId").asText()).isEqualTo(sourceId);
        assertThat(personal.data().path("hasWorkflow").asBoolean()).isFalse();
        assertThat(promoted.data().path("hasWorkflow").asBoolean()).isFalse();
        assertThat(personal.data().path("sourceProjectId").asLong()).isEqualTo(projectId);
        assertThat(storage.list("assets/users/" + ownerId + "/" + personalId + "/")).isEmpty();
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + personalId + "/raw", null).status())
                .isIn(403, 404);

        // 重复跨空间保存同一来源：复用既有个人副本，不重复建档
        TestHttp.Response personalAgain = owner.request("POST", "/api/asset-library/assets/" + sourceId + "/save",
                Map.of("scope", "personal", "name", "个人收藏.png", "preserveWorkflow", false));
        assertThat(personalAgain.status()).as(personalAgain.raw()).isEqualTo(200);
        assertThat(personalAgain.data().path("id").asText()).isEqualTo(personalId);

        // 旧保存入口不能绕过跨项目分享确认。
        TestHttp.Response otherProject = owner.request("POST", "/api/asset-library/assets/" + sourceId + "/save",
                Map.of("scope", "project", "projectId", otherProjectId, "preserveWorkflow", false));
        assertThat(otherProject.status()).as(otherProject.raw()).isEqualTo(409);
        assertThat(owner.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + otherProjectId + "&view=artifacts&size=100",
                null).data().path("total").asLong(-1)).isZero();
        String copyEndpoint = "/api/asset-library/assets/" + sourceId + "/copy";
        var prepare = owner.request("POST", copyEndpoint + "/prepare", Map.of("targetProjectId", otherProjectId));
        assertThat(prepare.status()).as(prepare.raw()).isEqualTo(200);
        assertThat(prepare.data().path("members").size()).isOne();
        assertThat(prepare.data().path("references").isArray()).isTrue();
        assertThat(prepare.data().path("references").size()).isZero();
        otherProject = owner.request("POST", copyEndpoint,
                Map.of("targetProjectId", otherProjectId, "token", prepare.dataText("token"), "confirm", true));
        assertThat(otherProject.status()).as(otherProject.raw()).isEqualTo(200);
        String otherCopyId = otherProject.data().path("id").asText();
        assertThat(otherCopyId).isNotBlank().isNotEqualTo(sourceId);
        assertThat(otherProject.data().path("projectId").asLong()).isEqualTo(otherProjectId);
        assertThat(otherProject.data().path("origin").asText()).isEqualTo("copied");
        assertThat(otherProject.data().path("generationMeta").isNull()).isTrue();
        assertThat(otherProject.data().path("sourceAssetId").asText()).isEqualTo(sourceId);
        assertThat(otherProject.data().path("sourceProjectId").asLong()).isEqualTo(projectId);
        assertThat(otherProject.data().path("hasWorkflow").asBoolean()).isFalse();
        assertThat(outsider.request("GET", "/api/asset-library/assets/" + otherCopyId, null).status())
                .isIn(403, 404);
        assertThat(owner.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + otherProjectId + "&view=library&size=100",
                null).data().path("total").asLong()).isEqualTo(1L);
        assertThat(owner.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=artifacts&size=100", null)
                .data().path("total").asLong()).isEqualTo(2L);

        // 未授权用户既不能原地保存，也不能借用复制入口读取项目产物
        assertThat(outsider.request("POST", "/api/asset-library/assets/" + sourceId + "/save",
                Map.of("scope", "personal", "preserveWorkflow", false)).status()).isIn(403, 404);
        assertThat(outsider.request("POST", "/api/asset-library/assets/" + sourceId + "/copy",
                Map.of("targetProjectId", otherProjectId)).status()).isIn(403, 404);

        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId, null).status()).isEqualTo(200);
        for (String id : List.of(personalId, otherCopyId)) {
            var download = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/api/asset-library/assets/" + id + "/raw"))
                    .header("Cookie", "takeOneSession=" + owner.cookie()).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(download.statusCode()).isEqualTo(200);
            assertThat(download.body()).isEqualTo(first);
        }
    }

    @Test
    void projectEditorCanSaveOwnGeneratedAssetInPlace() throws Exception {
        long projectId = createProject(owner, "编辑者本人精选项目");
        addMember(owner, projectId, editorName, "editor");
        String taskId = UUID.randomUUID().toString();
        ObjectNode payload = MAPPER.createObjectNode().put("prompt", "编辑者生成产物");
        insertTask(taskId, editorId, projectId, "image", "completed", payload, null, null, null, "canvas");
        CapturedAsset generated = captureService.capture(new CaptureRequest(editorId, projectId, taskId,
                "image",
                List.of(new Output("editor-output.png", "image/png", png(16, 16, Color.GREEN))))).getFirst();
        String path = "/api/asset-library/assets/" + generated.assetId();
        TestHttp.Response detail = editor.request("GET", path, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.data().path("capabilities").path("canCurate").asBoolean()).isTrue();
        TestHttp.Response saved = editor.request("POST", path + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        assertThat(saved.data().path("id").asText()).isEqualTo(generated.assetId());
        assertThat(owner.request("GET", path, null).data().path("curated").asBoolean()).isTrue();

        String ownerTaskId = UUID.randomUUID().toString();
        insertTask(ownerTaskId, ownerId, projectId, "image", "completed", payload, null, null, null, "canvas");
        CapturedAsset other = captureService.capture(new CaptureRequest(ownerId, projectId, ownerTaskId, "image",
                List.of(new Output("owner-output.png", "image/png", png(16, 16, Color.BLUE))))).getFirst();
        String otherPath = "/api/asset-library/assets/" + other.assetId();
        assertThat(editor.request("GET", otherPath, null).data().path("capabilities").path("canCurate").asBoolean())
                .isFalse();
        assertThat(editor.request("POST", otherPath + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false)).status())
                .isIn(403, 404);
        assertThat(owner.request("POST", otherPath + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false)).status())
                .isEqualTo(200);
    }

    @Test
    void saveGeneratedAssetValidatesOriginVersionIdempotencyTagsAndUsage() throws Exception {
        long projectId = createProject(owner, "保存校验项目");
        addMember(owner, projectId, editorName, "editor");

        // 普通上传素材（把已收录记录改为 upload）不能借用保存接口绕过共享确认与精选流程
        CapturedAsset plain = captureFor(ownerId, projectId, "plain-upload.png", Color.GRAY);
        setAssetOrigin(plain.assetId(), "upload");
        TestHttp.Response nonGenerated = owner.request("POST",
                "/api/asset-library/assets/" + plain.assetId() + "/save",
                Map.of("scope", "project", "projectId", projectId, "preserveWorkflow", false));
        assertThat(nonGenerated.status()).as(nonGenerated.raw()).isEqualTo(400);
        assertThat(nonGenerated.errorCode()).isEqualTo("NOT_GENERATED_ASSET");
        assertThat(owner.request("GET", "/api/asset-library/assets/" + plain.assetId(), null)
                .data().path("curated").asBoolean()).isFalse();

        CapturedAsset generated = captureFor(ownerId, projectId, "validate-target.png", Color.GREEN);
        String path = "/api/asset-library/assets/" + generated.assetId();

        // expectedVersion 与 idempotencyKey 完整输入校验
        assertSaveError(owner, path, Map.of("scope", "project", "projectId", projectId, "expectedVersion", 0),
                400, "INVALID_VERSION");
        assertSaveError(owner, path, Map.of("scope", "project", "projectId", projectId, "expectedVersion", 2),
                409, "VERSION_CONFLICT");
        assertSaveError(owner, path, Map.of("scope", "project", "projectId", projectId,
                "idempotencyKey", "k".repeat(129)), 400, "INVALID_IDEMPOTENCY_KEY");
        assertSaveError(owner, path, Map.of("scope", "project", "projectId", projectId,
                "idempotencyKey", "bad\nkey"), 400, "INVALID_IDEMPOTENCY_KEY");
        JsonNode untouched = owner.request("GET", path, null).data();
        assertThat(untouched.path("curated").asBoolean()).isFalse();
        assertThat(untouched.path("version").asLong()).isEqualTo(1L);

        // 同空间按 expectedVersion CAS 保存成功；旧版本再次提交返回 409
        TestHttp.Response saved = owner.request("POST", path + "/save",
                Map.of("scope", "project", "projectId", projectId, "expectedVersion", 1,
                        "idempotencyKey", "save-ok-" + generated.assetId()));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        assertThat(saved.data().path("id").asText()).isEqualTo(generated.assetId());
        assertThat(saved.data().path("curated").asBoolean()).isTrue();
        assertThat(saved.data().path("version").asLong()).isEqualTo(2L);
        assertSaveError(owner, path, Map.of("scope", "project", "projectId", projectId, "expectedVersion", 1),
                409, "VERSION_CONFLICT");

        // 源素材写入个人私有标签后跨空间保存：副本不继承私有标签，源素材记录真实使用时间
        TestHttp.Response tagged = owner.request("PATCH", path,
                Map.of("expectedVersion", 2, "tags", List.of("私有标签")));
        assertThat(tagged.status()).as(tagged.raw()).isEqualTo(200);
        assertThat(tagged.data().path("version").asLong()).isEqualTo(3L);
        assertThat(count("""
                SELECT count(*) FROM asset_user_state
                WHERE asset_id = ? AND user_id = ? AND last_used_at IS NOT NULL
                """, generated.assetId(), ownerId)).isZero();

        TestHttp.Response copy = owner.request("POST", path + "/save",
                Map.of("scope", "personal", "name", "保存副本.png", "preserveWorkflow", false));
        assertThat(copy.status()).as(copy.raw()).isEqualTo(200);
        String copyId = copy.data().path("id").asText();
        assertThat(copyId).isNotBlank().isNotEqualTo(generated.assetId());
        assertThat(copy.data().path("tags").size()).isZero();
        assertThat(count("SELECT count(*) FROM asset_item WHERE id = ? AND tags = '[]'::jsonb", copyId))
                .isEqualTo(1);
        assertThat(owner.request("GET", path, null).data().path("tags").toString()).contains("私有标签");
        assertThat(count("""
                SELECT count(*) FROM asset_user_state
                WHERE asset_id = ? AND user_id = ? AND last_used_at IS NOT NULL
                """, generated.assetId(), ownerId)).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 用例 3：归属与任务状态校验

    @Test
    void captureRejectsForeignTasksAndInactiveTasks() throws Exception {
        long projectId = createProject(owner, "产物归属项目");
        addMember(owner, projectId, editorName, "editor");
        long otherProjectId = createProject(owner, "产物归属另一项目");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "归属校验");
        List<Output> outputs = List.of(new Output("a.png", "image/png", png(16, 16, Color.GRAY)));

        String taskId = UUID.randomUUID().toString();
        insertTask(taskId, ownerId, projectId, "image", "completed", payload, null, null, null, "canvas");

        // 同项目的 editor 不能把 owner 的任务产物收录进项目
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(editorId, projectId, taskId, "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(404));

        // owner 不能把任务产物收录到另一个项目
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, otherProjectId, taskId, "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(404));

        // 非成员不能借捕获写入他人项目
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(outsiderId, projectId, taskId, "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(403));

        // 失败 / 取消 / 试运行任务不产出
        String failedTask = UUID.randomUUID().toString();
        insertTask(failedTask, ownerId, projectId, "image", "failed", payload, null, null, null, "canvas");
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, projectId, failedTask, "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(409));

        String cancelledTask = UUID.randomUUID().toString();
        insertTask(cancelledTask, ownerId, projectId, "image", "cancelled", payload, null, null, null, "canvas");
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, projectId, cancelledTask, "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(409));

        String dryRunTask = UUID.randomUUID().toString();
        insertTask(dryRunTask, ownerId, projectId, "image", "completed", payload, null, null, null, "dry_run");
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, projectId, dryRunTask, "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(400));

        // 不存在的任务
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, projectId,
                UUID.randomUUID().toString(), "image",
                outputs)))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(404));

        TestHttp.Response artifacts = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(artifacts.status()).as(artifacts.raw()).isEqualTo(200);
        assertThat(artifacts.data().path("total").asLong()).isZero();
        assertThat(storage.list("assets/projects/" + projectId + "/")).isEmpty();
        assertThat(storage.list("assets/projects/" + otherProjectId + "/")).isEmpty();
    }

    // ------------------------------------------------------------------ 用例 4：格式不合法或混合失败不留下素材与对象

    @Test
    void invalidOutputSetLeavesNoAssetsAndNoOrphanObjects() throws Exception {
        long projectId = createProject(owner, "产物清理项目");
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "失败清理");
        String taskId = UUID.randomUUID().toString();
        insertTask(taskId, ownerId, projectId, "image", "completed", payload, null, null, null, "canvas");
        byte[] valid = png(20, 20, Color.CYAN);
        byte[] unknown = new byte[] {0x00, 0x01, 0x02, 0x03, 0x05, 0x06};

        // 第一份合法、第二份无法识别：整体失败，第一份已上传对象被清理
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, projectId, taskId, "image",
                List.of(new Output("ok.png", "image/png", valid), new Output("bad.bin", "image/png", unknown)))))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(502));
        assertThat(storage.list("assets/projects/" + projectId + "/")).isEmpty();

        // 声明为图片但内容是文本：类型不一致，拒绝收录
        assertThatThrownBy(() -> captureService.capture(new CaptureRequest(ownerId, projectId, taskId, "image",
                List.of(new Output("fake.png", "image/png", "not really an image".getBytes(StandardCharsets.UTF_8))))))
                .isInstanceOf(BusinessException.class)
                .satisfies(error -> assertThat(((BusinessException) error).getStatus()).isEqualTo(502));
        assertThat(storage.list("assets/projects/" + projectId + "/")).isEmpty();

        TestHttp.Response artifacts = owner.request("GET", "/api/asset-library/assets?scope=project&projectId="
                + projectId + "&view=artifacts&size=100", null);
        assertThat(artifacts.data().path("total").asLong()).isZero();

        // 失败不阻塞后续成功重试：同一任务最终只留下完整且合法的一份产物
        List<CapturedAsset> captured = captureService.capture(new CaptureRequest(ownerId, projectId, taskId, "image",
                List.of(new Output("ok.png", "image/png", valid))));
        assertThat(captured).hasSize(1);
        assertThat(storage.list("assets/projects/" + projectId + "/")).hasSize(1);
        TestHttp.Response after = owner.request("GET", "/api/asset-library/assets?scope=project&projectId=" + projectId
                + "&view=artifacts&size=100", null);
        assertThat(after.data().path("total").asLong()).isEqualTo(1L);
        assertThat(after.data().path("items").get(0).path("id").asText()).isEqualTo(captured.get(0).assetId());
    }

    // ------------------------------------------------------------------ helpers

    private CapturedAsset captureFor(long actorId, long projectId, String fileName, Color color) throws Exception {
        String taskId = UUID.randomUUID().toString();
        ObjectNode payload = MAPPER.createObjectNode().put("prompt", "生成产物精选权限回归");
        insertTask(taskId, actorId, projectId, "image", "completed", payload, null, null, null, "canvas");
        List<CapturedAsset> captured = captureService.capture(new CaptureRequest(actorId, projectId, taskId, "image",
                List.of(new Output(fileName, "image/png", png(16, 16, color)))));
        assertThat(captured).hasSize(1);
        return captured.getFirst();
    }

    private static JsonNode itemById(JsonNode items, String assetId) {
        for (JsonNode item : items) {
            if (assetId.equals(item.path("id").asText())) {
                return item;
            }
        }
        throw new AssertionError("列表中缺少素材 " + assetId);
    }

    private void setAssetOrigin(String assetId, String origin) throws Exception {
        try (var connection = remoteInstance().open();
                var statement = connection.prepareStatement(
                        "UPDATE " + schema + ".asset_item SET origin = ? WHERE id = ?")) {
            statement.setString(1, origin);
            statement.setString(2, assetId);
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
    }

    private void assertSaveError(TestHttp actor, String path, Map<String, Object> body, int status, String code)
            throws Exception {
        TestHttp.Response response = actor.request("POST", path + "/save", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(status);
        assertThat(response.errorCode()).isEqualTo(code);
    }

    private long count(String sqlText, Object... args) {
        Long value = bean(JdbcTemplate.class).queryForObject(sqlText, Long.class, args);
        return value == null ? 0L : value;
    }

    private void insertTask(String taskId, long userId, long projectId, String mediaType, String status,
            JsonNode payload, String providerId, String modelId, String taskSource, String source) {
        taskMapper.insert(fixtureTask(taskId, userId, projectId, mediaType, status, payload, providerId, modelId, taskSource, source));
    }

    private MediaGenerationTask fixtureTask(String taskId, long userId, long projectId, String mediaType, String status,
            JsonNode payload, String providerId, String modelId, String taskSource, String source) {
        MediaGenerationTask task = new MediaGenerationTask();
        task.setId(taskId);
        task.setUserId(userId);
        task.setProjectId(projectId);
        task.setWorkspaceDir("./workspaces/closed-loop-test/" + projectId);
        task.setMediaType(mediaType);
        task.setProviderId(providerId == null ? "provider-x" : providerId);
        task.setModelId(modelId == null ? "model-y" : modelId);
        task.setStatus(status);
        task.setProgress(10);
        task.setRequestPayload(payload);
        var snapshot = MAPPER.createObjectNode().put("originalPrompt", payload.path("prompt").asText());
        snapshot.putObject("parameters").setAll((ObjectNode) payload);
        task.setGenerationSnapshot(snapshot);
        task.setResultFiles(MAPPER.createArrayNode());
        task.setTaskSource(taskSource == null ? source : taskSource);
        OffsetDateTime now = OffsetDateTime.now();
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        return task;
    }

    private long createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + UUID.randomUUID().toString().substring(0, 8)));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        long id = response.data().path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private void addMember(TestHttp actor, long projectId, String username, String role) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private static byte[] png(int width, int height, Color color) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }
}
