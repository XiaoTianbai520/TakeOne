package com.toonflow.server.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #39 删除确认与引用保护：真实 HTTP + 远程 PostgreSQL 隔离 schema + 真实对象存储。
 */
class AssetDeleteConfirmationIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Delete-Confirm-12345abc";
    private static final String ASSETS = "/api/asset-library/assets";
    private static final String PROFILES = "/api/asset-library/creative-profiles";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String aliceName;
    private String bobName;
    private String carolName;
    private long aliceId;
    private long bobId;
    private long carolId;

    private record HttpResult(int status, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        Object[] al = registerNamed("del_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];
        aliceId = userId(alice);

        Object[] bo = registerNamed("del_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
        bobId = userId(bob);

        Object[] ca = registerNamed("del_carol", PASSWORD);
        carol = (TestHttp) ca[0];
        carolName = (String) ca[1];
        carolId = userId(carol);
    }

    @Test
    void retiredCurationAndProfileRoutesCannotReadOrChangeStoredAssociations() throws Exception {
        long project = createProject(alice, "停用关联-" + marker());
        String name = "同名主图-" + marker();
        String profile = seedExistingProfile(project, name);
        String id = uploadPng(alice, "project", project, name + ".png").path("id").asText();
        var db = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        assertThat(db.queryForObject("SELECT count(*) FROM creative_profile_asset WHERE asset_id = ?", Long.class, id)).isZero();
        assertThat(db.queryForObject("SELECT count(*) FROM curation_suggestion WHERE asset_id = ?", Long.class, id)).isZero();
        seedExistingLink(profile, id);
        String base = "/api/asset-library/";
        for (var actor : List.of(alice, bob)) {
            for (String route : List.of("creative-profiles", "creative-asset-types", "creative-profiles/" + profile,
                    "creative-profiles/" + profile + "/assets", "assets/" + id + "/creative-profiles",
                    "curation/models", "curation/suggestions", "curation/analyses", "curation/assets/" + id + "/decisions")) {
                var result = actor.request("GET", base + route + "?scope=project&projectId=" + project, null);
                assertThat(result.status()).as(route).isEqualTo(404);
                assertThat(result.raw()).doesNotContain(name);
            }
            for (String route : List.of("creative-asset-types", "creative-profiles", "creative-profiles/" + profile + "/assets",
                    "curation/run", "curation/analyses", "curation/analyses/" + id + "/authorize",
                    "curation/suggestions/" + id + "/confirm")) {
                var result = actor.request("POST", base + route, Map.of("projectId", project, "scope", "project", "assetId", id));
                assertThat(result.status()).as(route).isEqualTo(404);
            }
        }
        assertThat(preflight(alice, id).data().at("/associations/creativeProfiles/count").asLong()).isOne();
        assertThat(contentFetchStatus(alice, id)).isEqualTo(200);
        assertThat(bob.request("GET", ASSETS + "/" + id, null).status()).isEqualTo(403);
    }

    // ------------------------------------------------------------------ helpers

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static String q(String value) {
        return value == null ? null : value.replace("'", "''");
    }

    /** 内容端点返回 302 预签名地址并从中真实对象存储取回字节，返回最终状态（与浏览器跟随重定向一致）。 */
    private int contentFetchStatus(TestHttp actor, String assetId) throws Exception {
        HttpRequest redirectRequest = HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + ASSETS + "/" + assetId + "/content"))
                .header("Cookie", "takeOneSession=" + actor.cookie())
                .GET().build();
        HttpResponse<byte[]> redirect = RAW.send(redirectRequest, HttpResponse.BodyHandlers.ofByteArray());
        if (redirect.statusCode() != 302) {
            return redirect.statusCode();
        }
        String location = redirect.headers().firstValue("Location").orElseThrow();
        HttpResponse<byte[]> fetched = RAW.send(
                HttpRequest.newBuilder(URI.create(location)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return fetched.statusCode();
    }

    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.execute(sqlText);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private String queryString(String sqlText) throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> holder = new java.util.concurrent.atomic.AtomicReference<>();
        sql(statement -> {
            try (var result = statement.executeQuery(sqlText)) {
                if (result.next()) {
                    holder.set(result.getString(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    private long queryLong(String sqlText) throws Exception {
        String value = queryString(sqlText);
        return value == null ? 0L : Long.parseLong(value);
    }

    private void addMember(TestHttp actor, long pid, String username, String role) throws IOException {
        TestHttp.Response member = actor.request("POST", "/api/workspaces/projects/" + pid + "/members",
                Map.of("username", username, "role", role));
        assertThat(member.status()).as(member.raw()).isEqualTo(200);
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        TestHttp.Response project = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
    }

    private static byte[] png(int width, int height, Color color) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", out)).isTrue();
        return out.toByteArray();
    }

    private HttpResult send(TestHttp actor, String method, String url, byte[] body, String contentType)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(120));
        if (actor != null && actor.cookie() != null) {
            builder.header("Cookie", "takeOneSession=" + actor.cookie());
        }
        if (body != null) {
            if (contentType != null) {
                builder.header("Content-Type", contentType);
            }
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        HttpResponse<byte[]> response;
        try {
            response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("请求被中断", exception);
        }
        return new HttpResult(response.statusCode(), response.body());
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Map<String, Object> uploadBody(String scope, Long pid, String folderId, String fileName, String mimeType) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        if (folderId != null) {
            body.put("folderId", folderId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", 1);
        return body;
    }

    private JsonNode uploadBytes(TestHttp actor, Map<String, Object> createBody, byte[] bytes, String contentType)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(createBody);
        body.put("sizeBytes", bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, contentType);
        assertThat(put.status()).as(put.text()).isEqualTo(200);
        TestHttp.Response done = actor.request("POST",
                "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete", null);
        assertThat(done.status()).as(done.raw()).isEqualTo(200);
        return done.data();
    }

    private JsonNode uploadText(TestHttp actor, String scope, Long pid, String fileName, String text) throws Exception {
        return uploadBytes(actor, uploadBody(scope, pid, null, fileName, "text/plain"),
                text.getBytes(StandardCharsets.UTF_8), "text/plain");
    }

    private JsonNode uploadPng(TestHttp actor, String scope, Long pid, String fileName) throws Exception {
        byte[] bytes = png(24, 24, Color.BLUE);
        return uploadBytes(actor, uploadBody(scope, pid, null, fileName, "image/png"), bytes, "image/png");
    }

    private TestHttp.Response preflight(TestHttp actor, String assetId) throws IOException {
        return actor.request("POST", ASSETS + "/" + assetId + "/delete-confirmation", null);
    }

    private TestHttp.Response cancel(TestHttp actor, String assetId, String token) throws IOException {
        return actor.request("POST", ASSETS + "/" + assetId + "/delete-confirmation/" + enc(token) + "/cancel", null);
    }

    private TestHttp.Response delete(TestHttp actor, String assetId, Long expectedVersion, Boolean confirm,
            String token) throws IOException {
        StringBuilder url = new StringBuilder(ASSETS).append("/").append(assetId).append("?");
        if (expectedVersion != null) {
            url.append("expectedVersion=").append(expectedVersion).append("&");
        }
        if (confirm != null) {
            url.append("confirm=").append(confirm).append("&");
        }
        if (token != null) {
            url.append("confirmationToken=").append(enc(token)).append("&");
        }
        return actor.request("DELETE", url.toString(), null);
    }

    private TestHttp.Response batch(TestHttp actor, String action, String scope, Long projectId,
            List<?> assetIds, Map<String, Object> payload) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("action", action);
        if (scope != null) {
            body.put("scope", scope);
        }
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("assetIds", assetIds);
        if (payload != null) {
            body.put("payload", payload);
        }
        return actor.request("POST", ASSETS + "/batch", body);
    }

    private Map<String, Object> deleteItem(String assetId, long expectedVersion, String token) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", assetId);
        item.put("expectedVersion", expectedVersion);
        item.put("confirmationToken", token);
        return item;
    }

    private Map<String, Object> deletePayload(List<Map<String, Object>> items) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("confirm", true);
        payload.put("items", items);
        return payload;
    }

    private JsonNode batchResult(TestHttp.Response response, String assetId) {
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        for (JsonNode item : response.data().path("results")) {
            if (assetId.equals(item.path("id").asText())) {
                return item;
            }
        }
        throw new AssertionError("批量结果缺少素材 " + assetId + "：" + response.raw());
    }

    private TestHttp.Response patch(TestHttp actor, String assetId, Map<String, Object> fields) throws IOException {
        JsonNode asset = actor.request("GET", ASSETS + "/" + assetId, null).data();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", asset.path("version").asLong());
        body.putAll(fields);
        return actor.request("PATCH", ASSETS + "/" + assetId, body);
    }

    private void putCanvas(TestHttp actor, long pid, String path, String content) throws Exception {
        TestHttp.Response response = actor.putBytes(
                "/api/workspaces/files/write?projectId=" + pid + "&path=" + enc(path),
                content.getBytes(StandardCharsets.UTF_8));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private TestHttp.Response readFile(TestHttp actor, long pid, String path) throws IOException {
        return actor.request("GET", "/api/workspaces/files/read?projectId=" + pid + "&path=" + enc(path)
                + "&snapshot=true", null);
    }

    private String seedExistingProfile(long projectId, String name) {
        String id = java.util.UUID.randomUUID().toString();
        bean(org.springframework.jdbc.core.JdbcTemplate.class).update("""
                INSERT INTO creative_profile (id, type_id, scope, project_id, name, created_by)
                VALUES (?, 'preset-role', 'project', ?, ?, ?)
                """, id, projectId, name, aliceId);
        return id;
    }

    private void seedExistingLink(String profileId, String assetId) {
        bean(org.springframework.jdbc.core.JdbcTemplate.class).update("""
                INSERT INTO creative_profile_asset (profile_id, asset_id, created_by) VALUES (?, ?, ?)
                """, profileId, assetId, aliceId);
    }

    private void insertSession(String sid, long uid, long pid, String name) throws Exception {
        exec("INSERT INTO agent_session (id, user_id, project_id, workspace_dir, name) VALUES ('" + q(sid) + "', "
                + uid + ", " + pid + ", '/tmp/" + q(sid) + "', '" + q(name) + "')");
    }

    private void insertMention(String mid, String sid, long uid, long pid, int seq, String role, String content,
            String label, String assetId) throws Exception {
        String mentions = "[{\"id\":\"" + assetId + "\",\"label\":\"" + q(label)
                + "\",\"source\":{\"kind\":\"asset\",\"assetId\":\"" + assetId
                + "\",\"scope\":\"project\"},\"dataType\":\"IMAGE\",\"value\":\"x\"}]";
        exec("INSERT INTO agent_message (id, session_id, user_id, project_id, seq, role, content, mentions) VALUES ('"
                + q(mid) + "', '" + q(sid) + "', " + uid + ", " + pid + ", " + seq + ", '" + role + "', '"
                + q(content) + "', CAST('" + q(mentions) + "' AS jsonb))");
    }

    private void insertReuse(long uid, String key, String assetId, String workflowId) throws Exception {
        exec("INSERT INTO asset_workflow_reuse (user_id, idempotency_key, asset_id, workflow_id) VALUES (" + uid
                + ", '" + q(key) + "', '" + assetId + "', '" + q(workflowId) + "')");
    }

    private void insertCompositionJob(String jobId, long pid, long uid, String assetId, String status)
            throws Exception {
        exec("INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status, request_json, created_at, updated_at) VALUES ('"
                + q(jobId) + "', " + pid + ", " + uid + ", 'idem-" + q(jobId) + "', '" + "0".repeat(64)
                + "', '" + status + "', '{}'::jsonb, now(), now())");
        exec("INSERT INTO composition_input (job_id, role, position, asset_id, scope, owner_user_id, project_id, origin, asset_version, object_key, created_at) VALUES ('"
                + q(jobId) + "', 'video', 0, '" + assetId + "', 'project', NULL, " + pid
                + ", 'upload', 1, 'fixture/input.bin', now())");
    }

    private void insertPendingSuggestion(String id, String assetId, long pid, String profileId, String dedupeKey)
            throws Exception {
        exec("INSERT INTO curation_suggestion (id, asset_id, scope, project_id, kind, source, status, profile_id, field_key, proposed_value, confidence, reason, evidence, conflict, dedupe_key) VALUES ('"
                + q(id) + "', '" + assetId + "', 'project', " + pid + ", 'field', 'rule', 'pending', '" + profileId
                + "', 'appearance', '\"x\"'::jsonb, 0.5, 'rule reason', '{}'::jsonb, FALSE, '" + q(dedupeKey) + "')");
    }

    private void insertHumanDecision(String id, String assetId, long pid, String profileId, long actorId)
            throws Exception {
        exec("INSERT INTO curation_human_decision (id, asset_id, scope, project_id, action, profile_id, actor_user_id) VALUES ('"
                + q(id) + "', '" + assetId + "', 'project', " + pid + ", 'linked', '" + profileId + "', " + actorId + ")");
    }

    private void insertAnalysis(String id, String assetId, long pid, long actorId, String status) throws Exception {
        exec("INSERT INTO curation_analysis_request (id, scope, project_id, created_by, provider_id, model_id, protocol, model_label, asset_ids, items, asset_count, scope_hash, status, estimate, estimate_total_tokens, estimate_note, cost_basis, expires_at) VALUES ('"
                + q(id) + "', 'project', " + pid + ", " + actorId + ", 'prov', 'model', 'openai', 'label', '[\""
                + assetId + "\"]'::jsonb, '[]'::jsonb, 1, 'hash', '" + status
                + "', '{}'::jsonb, 0, 'note', 'unknown', now() + interval '1 hour')");
    }

    private void deleteCompositionJob(String jobId) throws Exception {
        exec("DELETE FROM composition_job WHERE id = '" + q(jobId) + "'");
    }

    private String canvasJson(String assetId) {
        return "{\"toonflowCanvas\":true,\"nodes\":["
                + "{\"id\":\"node-ref-1\",\"type\":\"imageNode\",\"position\":{\"x\":0,\"y\":0},\"data\":{\"label\":\"主视觉节点\",\"provenance\":{\"kind\":\"asset-library\",\"assetId\":\""
                + assetId + "\",\"scope\":\"project\"}}},"
                + "{\"id\":\"node-ref-2\",\"type\":\"imageNode\",\"position\":{\"x\":10,\"y\":0},\"data\":{\"label\":\"引用节点\",\"source\":{\"assetId\":\""
                + assetId + "\"}}},"
                + "{\"id\":\"node-plain-1\",\"type\":\"textNode\",\"position\":{\"x\":20,\"y\":0},\"data\":{\"label\":\"无引用节点\"}}"
                + "],\"edges\":[],\"viewport\":{\"x\":0,\"y\":0,\"zoom\":1}}";
    }

    // ------------------------------------------------------------------ tests

    @Test
    void preflightListsTargetAssociationsAndReferencesWithoutLeakingOtherUsersDetails() throws Exception {
        String m = marker();
        long p1 = createProject(alice, "删除确认项目-" + m);
        long p2 = createProject(alice, "删除确认副本项目-" + m);
        addMember(alice, p1, bobName, "editor");

        JsonNode asset = uploadPng(alice, "project", p1, "主视觉-" + m + ".png");
        String aid = asset.path("id").asText();
        long version = asset.path("version").asLong();

        TestHttp.Response copied = alice.request("POST", ASSETS + "/" + aid + "/copy", alice.confirmedCopy(aid, p2));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.data().path("id").asText();

        String canvasName = "分镜-" + m + ".json";
        putCanvas(alice, p1, "canvases/" + canvasName, canvasJson(aid));

        String profileId = seedExistingProfile(p1, "私密角色档案-" + m);
        seedExistingLink(profileId, aid);

        String aliceSession = "sess-alice-" + m;
        String bobSession = "sess-bob-" + m;
        insertSession(aliceSession, aliceId, p1, "alice 的会话-" + m);
        insertSession(bobSession, bobId, p1, "bob-私密会话-" + m);
        insertMention("msg-alice-" + m, aliceSession, aliceId, p1, 1, "assistant", "alice 的回复", "主视觉", aid);
        insertMention("msg-bob-" + m, bobSession, bobId, p1, 1, "assistant", "bob-私密备注-" + m, "bob-私密标签-" + m,
                aid);
        insertReuse(aliceId, "wf-a-" + m, aid, "workflow-a-" + m);
        insertReuse(bobId, "wf-b-" + m, aid, "workflow-b-" + m);

        // 另一个正在被进行中合成与 curation 分析使用的素材：阻塞删除
        JsonNode inUse = uploadPng(alice, "project", p1, "使用中-" + m + ".png");
        String inUseId = inUse.path("id").asText();
        String jobId = "job-run-" + m;
        insertCompositionJob(jobId, p1, aliceId, inUseId, "running");
        insertPendingSuggestion("cs-" + m, inUseId, p1, profileId, "dk-" + m);
        insertHumanDecision("cd-" + m, inUseId, p1, profileId, aliceId);
        insertAnalysis("car-" + m, inUseId, p1, aliceId, "running");

        assertThat(bob.request("GET", ASSETS + "/" + aid, null).data()
                .at("/capabilities/canDelete").asBoolean(true)).isFalse();
        assertThat(preflight(bob, aid).status()).isIn(403, 404);
        assertThat(bob.request("POST", ASSETS + "/" + aid + "/content-updates", Map.of("expectedVersion", version,
                "fileName", "替换.png", "mimeType", "image/png", "sizeBytes", 80)).status()).isEqualTo(403);
        TestHttp.Response pre = preflight(alice, aid);
        assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
        JsonNode data = pre.data();
        assertThat(data.path("assetId").asText()).isEqualTo(aid);
        assertThat(data.path("token").asText()).isNotBlank();
        assertThat(data.path("expectedVersion").asLong()).isEqualTo(version);
        assertThat(data.path("expiresAt").asText()).isNotBlank();
        assertThat(data.path("canDelete").asBoolean()).isTrue();
        assertThat(data.path("blocking")).isEmpty();
        assertThat(data.path("target").path("id").asText()).isEqualTo(aid);
        assertThat(data.path("target").path("name").asText()).isEqualTo("主视觉-" + m + ".png");
        assertThat(data.path("target").path("scope").asText()).isEqualTo("project");
        assertThat(data.path("target").path("projectId").asLong()).isEqualTo(p1);
        assertThat(data.path("target").path("version").asLong()).isEqualTo(version);
        assertThat(data.path("associations").path("copies").path("count").asLong()).isEqualTo(1L);
        assertThat(data.path("associations").path("creativeProfiles").path("count").asLong()).isEqualTo(1L);
        assertThat(data.path("associations").path("savedWorkflows").path("count").asLong()).isEqualTo(2L);
        JsonNode canvases = data.path("references").path("canvases");
        assertThat(canvases.path("count").asLong()).isEqualTo(1L);
        assertThat(canvases.path("items")).hasSize(1);
        assertThat(canvases.path("items").get(0).path("canvasName").asText()).isEqualTo(canvasName);
        assertThat(canvases.path("items").get(0).path("nodeCount").asLong()).isEqualTo(2L);
        List<String> nodeIds = new ArrayList<>();
        canvases.path("items").get(0).path("nodeIds").forEach(node -> nodeIds.add(node.asText()));
        assertThat(nodeIds).containsExactlyInAnyOrder("node-ref-1", "node-ref-2");
        JsonNode conversations = data.path("references").path("conversations");
        assertThat(conversations.path("sessionCount").asLong()).isEqualTo(2L);
        assertThat(conversations.path("messageCount").asLong()).isEqualTo(2L);
        assertThat(conversations.path("ownMessageCount").asLong()).isEqualTo(1L);
        assertThat(data.path("references").path("compositions").path("activeCount").asLong()).isEqualTo(0L);
        assertThat(data.path("references").path("curationAnalysis").path("pendingCount").asLong()).isEqualTo(0L);

        // 不泄露他人的私有引用详情：会话标题/备注/标签、档案名称、其他项目名称、工作流标识都不应出现
        assertThat(pre.raw())
                .doesNotContain("bob-私密会话-" + m)
                .doesNotContain("bob-私密备注-" + m)
                .doesNotContain("bob-私密标签-" + m)
                .doesNotContain("私密角色档案-" + m)
                .doesNotContain("删除确认副本项目-" + m)
                .doesNotContain("workflow-a-" + m)
                .doesNotContain("workflow-b-" + m);

        // 使用中素材的影响与阻塞
        TestHttp.Response preInUse = preflight(alice, inUseId);
        assertThat(preInUse.status()).as(preInUse.raw()).isEqualTo(200);
        JsonNode inUseData = preInUse.data();
        assertThat(inUseData.path("canDelete").asBoolean()).isFalse();
        List<String> blockingCodes = new ArrayList<>();
        inUseData.path("blocking").forEach(item -> blockingCodes.add(item.path("code").asText()));
        assertThat(blockingCodes).contains("ACTIVE_COMPOSITION", "RUNNING_CURATION_ANALYSIS");
        assertThat(inUseData.path("references").path("compositions").path("activeCount").asLong()).isEqualTo(1L);
        assertThat(inUseData.path("references").path("compositions").path("totalCount").asLong()).isEqualTo(1L);
        assertThat(inUseData.path("references").path("curationAnalysis").path("runningCount").asLong()).isEqualTo(1L);
        assertThat(inUseData.path("associations").path("curation").path("pendingSuggestions").asLong()).isEqualTo(1L);
        assertThat(inUseData.path("associations").path("curation").path("decisions").asLong()).isEqualTo(1L);

        // 被阻塞时即使带确认也不能删除
        String inUseToken = inUseData.path("token").asText();
        TestHttp.Response blocked = delete(alice, inUseId, inUseData.path("expectedVersion").asLong(), true,
                inUseToken);
        assertThat(blocked.status()).as(blocked.raw()).isEqualTo(409);
        assertThat(blocked.errorCode()).isEqualTo("ASSET_IN_USE");
        assertThat(alice.request("GET", ASSETS + "/" + inUseId, null).status()).isEqualTo(200);

        // 任务结束后阻塞解除
        exec("UPDATE composition_job SET status = 'succeeded' WHERE id = '" + jobId + "'");
        exec("UPDATE curation_analysis_request SET status = 'completed' WHERE id = 'car-" + m + "'");
        TestHttp.Response after = preflight(alice, inUseId);
        assertThat(after.status()).as(after.raw()).isEqualTo(200);
        assertThat(after.data().path("canDelete").asBoolean()).isTrue();
        assertThat(after.data().path("blocking")).isEmpty();

        deleteCompositionJob(jobId);
    }

    @Test
    void cancelKeepsAllContentAndCancelledTokenCannotDelete() throws Exception {
        String m = marker();
        long p = createProject(alice, "取消删除项目-" + m);
        long p2 = createProject(alice, "取消删除副本项目-" + m);
        JsonNode asset = uploadPng(alice, "project", p, "取消保留-" + m + ".png");
        String aid = asset.path("id").asText();
        String path = "canvases/取消画布-" + m + ".json";
        putCanvas(alice, p, path, canvasJson(aid));
        TestHttp.Response copied = alice.request("POST", ASSETS + "/" + aid + "/copy", alice.confirmedCopy(aid, p2));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.data().path("id").asText();

        TestHttp.Response pre = preflight(alice, aid);
        assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
        String token = pre.data().path("token").asText();
        long version = pre.data().path("expectedVersion").asLong();

        TestHttp.Response cancelled = cancel(alice, aid, token);
        assertThat(cancelled.status()).as(cancelled.raw()).isEqualTo(200);
        assertThat(cancelled.data().path("assetId").asText()).isEqualTo(aid);
        assertThat(cancelled.data().path("cancelled").asBoolean()).isTrue();
        assertThat(cancelled.data().path("alreadyCancelled").asBoolean()).isFalse();

        // 取消是幂等的
        TestHttp.Response again = cancel(alice, aid, token);
        assertThat(again.status()).as(again.raw()).isEqualTo(200);
        assertThat(again.data().path("alreadyCancelled").asBoolean()).isTrue();

        // 取消后一切保留：素材、副本、画布
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + copyId, null).status()).isEqualTo(200);
        TestHttp.Response canvas = readFile(alice, p, path);
        assertThat(canvas.status()).as(canvas.raw()).isEqualTo(200);
        assertThat(canvas.raw()).contains(aid);

        // 已取消的 token 不能再删除
        TestHttp.Response stale = delete(alice, aid, version, true, token);
        assertThat(stale.status()).as(stale.raw()).isEqualTo(409);
        assertThat(stale.errorCode()).isEqualTo("DELETE_CONFIRMATION_CANCELLED");
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        // 重新发起后可以正常删除
        TestHttp.Response fresh = preflight(alice, aid);
        assertThat(fresh.status()).as(fresh.raw()).isEqualTo(200);
        String freshToken = fresh.data().path("token").asText();
        assertThat(freshToken).isNotEqualTo(token);
        TestHttp.Response deleted = delete(alice, aid, fresh.data().path("expectedVersion").asLong(), true, freshToken);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        assertThat(deleted.data().path("deleted").asBoolean()).isTrue();
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(404);
        assertThat(alice.request("GET", ASSETS + "/" + copyId, null).status()).isEqualTo(200);
    }

    @Test
    void originalDeletionKeepsIndependentProjectCopyCanvasAndBlocksSourceRestore() throws Exception {
        String m = marker();
        JsonNode personal = uploadPng(alice, "personal", null, "个人原件-" + m + ".png");
        String sourceId = personal.path("id").asText();
        long p = createProject(alice, "原件删除后项目-" + m);
        TestHttp.Response copied = alice.request("POST", ASSETS + "/" + sourceId + "/copy", alice.confirmedCopy(sourceId, p));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.data().path("id").asText();
        assertThat(copied.data().path("sourceAssetId").asText()).isEqualTo(sourceId);
        String canvasPath = "canvases/原件副本画布-" + m + ".json";
        putCanvas(alice, p, canvasPath, canvasJson(copyId));

        TestHttp.Response pre = preflight(alice, sourceId);
        assertThat(pre.status()).as(pre.raw()).isEqualTo(200);
        assertThat(pre.data().path("target").path("scope").asText()).isEqualTo("personal");
        assertThat(pre.data().path("associations").path("copies").path("count").asLong()).isEqualTo(1L);
        TestHttp.Response deleted = delete(alice, sourceId, pre.data().path("expectedVersion").asLong(), true,
                pre.data().path("token").asText());
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        assertThat(deleted.data().path("deleted").asBoolean()).isTrue();

        // 原件已不可访问
        assertThat(alice.request("GET", ASSETS + "/" + sourceId, null).status()).isEqualTo(404);
        assertThat(preflight(alice, sourceId).status()).isEqualTo(404);
        // 副本仍可读、内容仍可取
        TestHttp.Response copyAfter = alice.request("GET", ASSETS + "/" + copyId, null);
        assertThat(copyAfter.status()).as(copyAfter.raw()).isEqualTo(200);
        assertThat(copyAfter.data().path("sourceAssetId").asText()).isEqualTo(sourceId);
        assertThat(contentFetchStatus(alice, copyId)).as("副本内容仍可从对象存储取回").isEqualTo(200);
        // 画布仍可用
        TestHttp.Response canvas = readFile(alice, p, canvasPath);
        assertThat(canvas.status()).as(canvas.raw()).isEqualTo(200);
        assertThat(canvas.raw()).contains(copyId);
        // 重开项目（重新登录 + 读取项目与画布清单）仍可用
        TestHttp reopened = client();
        TestHttp.Response login = reopened.request("POST", "/api/auth/login",
                Map.of("username", aliceName, "password", PASSWORD));
        assertThat(login.status()).as(login.raw()).isEqualTo(200);
        TestHttp.Response projects = reopened.request("GET", "/api/workspaces/projects", null);
        assertThat(projects.status()).as(projects.raw()).isEqualTo(200);
        assertThat(projects.raw()).contains("\"id\":" + p);
        assertThat(readFile(reopened, p, canvasPath).status()).isEqualTo(200);
        assertThat(reopened.request("GET", ASSETS + "/" + copyId, null).status()).isEqualTo(200);

        // 不能凭来源恢复已删除的私人内容
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("expectedVersion", copyAfter.data().path("version").asLong());
        update.put("idempotencyKey", "restore-" + m);
        TestHttp.Response restore = alice.request("POST", ASSETS + "/" + copyId + "/update-from-source", update);
        assertThat(restore.status()).as(restore.raw()).isEqualTo(409);
        assertThat(restore.errorCode()).isEqualTo("SOURCE_UNAVAILABLE");
    }

    @Test
    void staleVersionAndConcurrentChangesNeverCauseMistakenDeletion() throws Exception {
        String m = marker();
        long p = createProject(alice, "版本冲突项目-" + m);

        // (a) preflight 之后素材被修改 → expectedVersion 过期 → 不删
        JsonNode a = uploadText(alice, "project", p, "过期版本-" + m + ".txt", "v1");
        String aid = a.path("id").asText();
        JsonNode pre = preflight(alice, aid).data();
        String staleToken = pre.path("token").asText();
        long staleVersion = pre.path("expectedVersion").asLong();
        TestHttp.Response patched = patch(alice, aid, Map.of("name", "过期版本改名-" + m + ".txt"));
        assertThat(patched.status()).as(patched.raw()).isEqualTo(200);
        long newVersion = patched.data().path("version").asLong();
        assertThat(newVersion).isGreaterThan(staleVersion);

        TestHttp.Response conflicted = delete(alice, aid, staleVersion, true, staleToken);
        assertThat(conflicted.status()).as(conflicted.raw()).isEqualTo(409);
        assertThat(conflicted.errorCode()).isEqualTo("VERSION_CONFLICT");
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        // 用旧 token 但传入新版本也不接受（token 绑定的版本已过期）
        TestHttp.Response tokenStale = delete(alice, aid, newVersion, true, staleToken);
        assertThat(tokenStale.status()).as(tokenStale.raw()).isEqualTo(409);
        assertThat(tokenStale.errorCode()).isEqualTo("VERSION_CONFLICT");
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        // 另一个已预检请求在删除提交后才读取素材，应返回版本冲突。
        JsonNode other = preflight(alice, aid).data();
        // 重新发起 → 新版本/新 token → 成功
        JsonNode fresh = preflight(alice, aid).data();
        assertThat(fresh.path("expectedVersion").asLong()).isEqualTo(newVersion);
        TestHttp.Response ok = delete(alice, aid, newVersion, true, fresh.path("token").asText());
        assertThat(ok.status()).as(ok.raw()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(404);

        assertThat(delete(alice, aid, newVersion, true, other.path("token").asText()).status()).isEqualTo(409);

        // 已过期 token → 409，不删除
        JsonNode exp = uploadText(alice, "project", p, "过期令牌-" + m + ".txt", "expire");
        String expId = exp.path("id").asText();
        JsonNode expPre = preflight(alice, expId).data();
        exec("UPDATE asset_delete_confirmation SET expires_at = now() - interval '1 minute' WHERE token = '"
                + q(expPre.path("token").asText()) + "'");
        TestHttp.Response expired = delete(alice, expId, expPre.path("expectedVersion").asLong(), true,
                expPre.path("token").asText());
        assertThat(expired.status()).as(expired.raw()).isEqualTo(409);
        assertThat(expired.errorCode()).isEqualTo("DELETE_CONFIRMATION_EXPIRED");
        assertThat(alice.request("GET", ASSETS + "/" + expId, null).status()).isEqualTo(200);

        // (b) 同一 token 并发确认：两次都成功，只有一次真正删除，无二次删除
        JsonNode c = uploadText(alice, "project", p, "并发同令牌-" + m + ".txt", "same");
        String cid = c.path("id").asText();
        JsonNode cPre = preflight(alice, cid).data();
        String cToken = cPre.path("token").asText();
        long cVersion = cPre.path("expectedVersion").asLong();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            List<Callable<TestHttp.Response>> tasks = List.of(
                    () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        return delete(alice, cid, cVersion, true, cToken);
                    },
                    () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        return delete(alice, cid, cVersion, true, cToken);
                    });
            List<Future<TestHttp.Response>> futures = new ArrayList<>();
            for (Callable<TestHttp.Response> task : tasks) {
                futures.add(pool.submit(task));
            }
            gate.countDown();
            List<TestHttp.Response> responses = new ArrayList<>();
            for (Future<TestHttp.Response> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            for (TestHttp.Response response : responses) {
                assertThat(response.status()).as(response.raw()).isEqualTo(200);
                assertThat(response.data().path("deleted").asBoolean()).isTrue();
            }
            boolean replayFlags = responses.stream().map(r -> r.data().path("replayed").asBoolean()).toList()
                    .containsAll(List.of(true, false));
            assertThat(replayFlags).as("同一 token 的并发确认应恰好一次真正删除、一次幂等重放").isTrue();
            assertThat(alice.request("GET", ASSETS + "/" + cid, null).status()).isEqualTo(404);
        } finally {
            pool.shutdownNow();
        }

        // (c) 两个不同 token 并发确认：只有一个成功，另一个 409，不产生二次删除
        JsonNode d = uploadText(alice, "project", p, "并发异令牌-" + m + ".txt", "diff");
        String did = d.path("id").asText();
        JsonNode dPre1 = preflight(alice, did).data();
        JsonNode dPre2 = preflight(alice, did).data();
        String t1 = dPre1.path("token").asText();
        String t2 = dPre2.path("token").asText();
        assertThat(t1).isNotEqualTo(t2);
        long dVersion = dPre1.path("expectedVersion").asLong();
        ExecutorService pool2 = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch gate = new CountDownLatch(1);
            List<Callable<TestHttp.Response>> tasks = List.of(
                    () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        return delete(alice, did, dVersion, true, t1);
                    },
                    () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        return delete(alice, did, dVersion, true, t2);
                    });
            List<Future<TestHttp.Response>> futures = new ArrayList<>();
            for (Callable<TestHttp.Response> task : tasks) {
                futures.add(pool2.submit(task));
            }
            gate.countDown();
            List<TestHttp.Response> responses = new ArrayList<>();
            for (Future<TestHttp.Response> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            List<Integer> statuses = responses.stream().map(TestHttp.Response::status).sorted().toList();
            assertThat(statuses).as(responses.stream().map(TestHttp.Response::raw).toList().toString())
                    .containsExactly(200, 409);
            TestHttp.Response failed = responses.stream().filter(r -> r.status() == 409).findFirst().orElseThrow();
            assertThat(failed.errorCode()).isIn("VERSION_CONFLICT", "DELETE_CONFIRMATION_CANCELLED",
                    "DELETE_CONFIRMATION_EXPIRED", "ASSET_NOT_FOUND");
            assertThat(alice.request("GET", ASSETS + "/" + did, null).status()).isEqualTo(404);
        } finally {
            pool2.shutdownNow();
        }
    }

    @Test
    void unauthorizedRequestsAreRejectedWithoutLeaksAndCannotDelete() throws Exception {
        String m = marker();
        // bob 的私人素材：alice（系统管理员）与 carol 都不可见、不可删除
        JsonNode privateAsset = uploadPng(bob, "personal", null, "bob 私人原件-" + m + ".png");
        String privateId = privateAsset.path("id").asText();
        for (TestHttp outsider : List.of(alice, carol)) {
            TestHttp.Response pre = preflight(outsider, privateId);
            assertThat(pre.status()).as(pre.raw()).isEqualTo(404);
            assertThat(pre.errorCode()).isEqualTo("ASSET_NOT_FOUND");
            assertThat(pre.raw()).doesNotContain("bob 私人原件-" + m);
        }
        // 无令牌直删一律要求先走删除确认（不再存在 tokenless 旁路）
        TestHttp.Response direct = delete(carol, privateId, privateAsset.path("version").asLong(), true, null);
        assertThat(direct.status()).as(direct.raw()).isEqualTo(400);
        assertThat(direct.errorCode()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
        // 越权者即使伪造令牌也不能删除他人私有素材，且响应不泄露素材名称
        TestHttp.Response directForged = delete(carol, privateId, privateAsset.path("version").asLong(), true,
                "forged-" + m);
        assertThat(directForged.status()).as(directForged.raw()).isIn(403, 404);
        assertThat(directForged.raw()).doesNotContain("bob 私人原件-" + m);
        assertThat(bob.request("GET", ASSETS + "/" + privateId, null).status()).isEqualTo(200);

        // bob 的项目（alice 是系统管理员但不是成员，carol 非成员）
        long bp = createProject(bob, "bob 私有项目-" + m);
        JsonNode pa = uploadPng(bob, "project", bp, "bob 项目素材-" + m + ".png");
        String paid = pa.path("id").asText();
        for (TestHttp outsider : List.of(alice, carol)) {
            TestHttp.Response pre = preflight(outsider, paid);
            assertThat(pre.status()).as(pre.raw()).isIn(403, 404);
            assertThat(pre.raw()).doesNotContain("bob 项目素材-" + m);
        }
        assertThat(alice.request("GET", ASSETS + "/" + paid, null).status()).isIn(403, 404);

        // bob 取得 token；carol 不能拿别人的 token 删除
        TestHttp.Response bobPre = preflight(bob, paid);
        assertThat(bobPre.status()).as(bobPre.raw()).isEqualTo(200);
        String bobToken = bobPre.data().path("token").asText();
        long bobVersion = bobPre.data().path("expectedVersion").asLong();
        TestHttp.Response stolen = delete(carol, paid, bobVersion, true, bobToken);
        assertThat(stolen.status()).as(stolen.raw()).isEqualTo(404);
        assertThat(stolen.errorCode()).isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(bob.request("GET", ASSETS + "/" + paid, null).status()).isEqualTo(200);

        // 未知 token
        TestHttp.Response unknown = delete(bob, paid, bobVersion, true, "not-a-real-token-" + m);
        assertThat(unknown.status()).as(unknown.raw()).isEqualTo(404);
        assertThat(unknown.errorCode()).isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(bob.request("GET", ASSETS + "/" + paid, null).status()).isEqualTo(200);

        // 加入后又移除的成员：preflight 拿到的 token 在移除后确认 → 403，不删除
        addMember(bob, bp, carolName, "editor");
        String own = uploadPng(carol, "project", bp, "本人上传-" + m + ".png").path("id").asText();
        assertThat(preflight(bob, own).status()).isIn(403, 404);
        TestHttp.Response carolPre = preflight(carol, own);
        assertThat(carolPre.status()).as(carolPre.raw()).isEqualTo(200);
        String carolToken = carolPre.data().path("token").asText();
        long carolVersion = carolPre.data().path("expectedVersion").asLong();
        assertThat(bob.request("DELETE", "/api/workspaces/projects/" + bp + "/members/" + carolId, null).status())
                .isEqualTo(200);
        TestHttp.Response removed = delete(carol, own, carolVersion, true, carolToken);
        assertThat(removed.status()).as(removed.raw()).isIn(403, 404);
        assertThat(bob.request("GET", ASSETS + "/" + own, null).status()).isEqualTo(200);

        // 跨素材使用 token：另一素材的 token 不能删除本素材
        JsonNode another = uploadPng(bob, "project", bp, "bob 另一素材-" + m + ".png");
        String anotherId = another.path("id").asText();
        TestHttp.Response cross = delete(bob, anotherId, another.path("version").asLong(), true, bobToken);
        assertThat(cross.status()).as(cross.raw()).isEqualTo(404);
        assertThat(cross.errorCode()).isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(bob.request("GET", ASSETS + "/" + anotherId, null).status()).isEqualTo(200);

        // 所有者 bob 正常确认仍可删除
        TestHttp.Response bobDelete = delete(bob, paid, bobVersion, true, bobToken);
        assertThat(bobDelete.status()).as(bobDelete.raw()).isEqualTo(200);
        assertThat(bob.request("GET", ASSETS + "/" + paid, null).status()).isEqualTo(404);
    }

    @Test
    void enforcedDeleteConfirmationAndBatchDeleteRespectBlockingAndCurationCleanup() throws Exception {
        String m = marker();
        long p = createProject(alice, "强制确认项目-" + m);

        // 旧的无令牌删除路径已移除（#39 验收：删除前必须说明影响并二次确认）：缺令牌一律 400 且素材原样保留
        JsonNode guardedAsset = uploadText(alice, "project", p, "无令牌-" + m + ".txt", "guarded");
        String guardedId = guardedAsset.path("id").asText();
        long guardedVersion = guardedAsset.path("version").asLong();
        TestHttp.Response tokenless = delete(alice, guardedId, guardedVersion, true, null);
        assertThat(tokenless.status()).as(tokenless.raw()).isEqualTo(400);
        assertThat(tokenless.errorCode()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
        TestHttp.Response tokenlessNoVersion = delete(alice, guardedId, null, true, null);
        assertThat(tokenlessNoVersion.status()).as(tokenlessNoVersion.raw()).isEqualTo(400);
        assertThat(tokenlessNoVersion.errorCode()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
        assertThat(alice.request("GET", ASSETS + "/" + guardedId, null).status()).isEqualTo(200);

        // 预检签发令牌后：未 confirm / 版本不符 / 伪造令牌均不删除；正确确认才删除，同令牌重放幂等
        TestHttp.Response preGuarded = preflight(alice, guardedId);
        assertThat(preGuarded.status()).as(preGuarded.raw()).isEqualTo(200);
        String guardedToken = preGuarded.data().path("token").asText();
        long preVersion = preGuarded.data().path("expectedVersion").asLong();
        TestHttp.Response noConfirm = delete(alice, guardedId, preVersion, null, guardedToken);
        assertThat(noConfirm.status()).as(noConfirm.raw()).isEqualTo(400);
        assertThat(noConfirm.errorCode()).isEqualTo("DELETE_CONFIRM_REQUIRED");
        TestHttp.Response wrongVersion = delete(alice, guardedId, preVersion + 5, true, guardedToken);
        assertThat(wrongVersion.status()).as(wrongVersion.raw()).isEqualTo(409);
        assertThat(wrongVersion.errorCode()).isEqualTo("VERSION_CONFLICT");
        assertThat(alice.request("GET", ASSETS + "/" + guardedId, null).status()).isEqualTo(200);
        TestHttp.Response forged = delete(alice, guardedId, preVersion, true, "forged-" + m);
        assertThat(forged.status()).as(forged.raw()).isEqualTo(404);
        assertThat(forged.errorCode()).isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(alice.request("GET", ASSETS + "/" + guardedId, null).status()).isEqualTo(200);
        TestHttp.Response confirmed = delete(alice, guardedId, preVersion, true, guardedToken);
        assertThat(confirmed.status()).as(confirmed.raw()).isEqualTo(200);
        assertThat(confirmed.data().path("id").asText()).isEqualTo(guardedId);
        assertThat(confirmed.data().path("deleted").asBoolean()).isTrue();
        assertThat(alice.request("GET", ASSETS + "/" + guardedId, null).status()).isEqualTo(404);
        TestHttp.Response replay = delete(alice, guardedId, preVersion, true, guardedToken);
        assertThat(replay.status()).as(replay.raw()).isEqualTo(200);
        assertThat(replay.data().path("deleted").asBoolean()).isTrue();
        assertThat(replay.data().path("replayed").asBoolean()).isTrue();

        // curation 清理：pending 建议 → superseded；pending 授权 → expired；人工决定台账保留
        String profileId = seedExistingProfile(p, "台账档案-" + m);
        JsonNode cur = uploadPng(alice, "project", p, "整理素材-" + m + ".png");
        String curId = cur.path("id").asText();
        insertPendingSuggestion("cs-p-" + m, curId, p, profileId, "dk-p-" + m);
        insertHumanDecision("cd-p-" + m, curId, p, profileId, aliceId);
        insertAnalysis("car-p-" + m, curId, p, aliceId, "pending_authorization");
        TestHttp.Response preCur = preflight(alice, curId);
        assertThat(preCur.status()).as(preCur.raw()).isEqualTo(200);
        JsonNode curData = preCur.data();
        assertThat(curData.path("associations").path("curation").path("pendingSuggestions").asLong()).isEqualTo(1L);
        assertThat(curData.path("associations").path("curation").path("decisions").asLong()).isEqualTo(1L);
        assertThat(curData.path("references").path("curationAnalysis").path("pendingCount").asLong()).isEqualTo(1L);
        TestHttp.Response curDeleted = delete(alice, curId, curData.path("expectedVersion").asLong(), true,
                curData.path("token").asText());
        assertThat(curDeleted.status()).as(curDeleted.raw()).isEqualTo(200);

        assertThat(queryString("SELECT status FROM curation_suggestion WHERE id = 'cs-p-" + m + "'"))
                .isEqualTo("superseded");
        assertThat(queryLong("SELECT decided_by FROM curation_suggestion WHERE id = 'cs-p-" + m + "'"))
                .isEqualTo(aliceId);
        assertThat(queryString("SELECT status FROM curation_analysis_request WHERE id = 'car-p-" + m + "'"))
                .isEqualTo("expired");
        assertThat(queryString("SELECT error_code FROM curation_analysis_request WHERE id = 'car-p-" + m + "'"))
                .isEqualTo("ASSET_DELETED");
        assertThat(queryLong("SELECT count(*) FROM curation_human_decision WHERE id = 'cd-p-" + m + "'"))
                .isEqualTo(1L);

        // 进行中的合成阻塞删除：预检说明阻塞项但仍签发令牌，确认时返回 ASSET_IN_USE 且不删除
        JsonNode blockedAsset = uploadPng(alice, "project", p, "合成输入-" + m + ".png");
        String blockedId = blockedAsset.path("id").asText();
        String jobId = "job-legacy-" + m;
        insertCompositionJob(jobId, p, aliceId, blockedId, "queued");
        TestHttp.Response blockedPre = preflight(alice, blockedId);
        assertThat(blockedPre.status()).as(blockedPre.raw()).isEqualTo(200);
        assertThat(blockedPre.data().path("blocking").isArray()).isTrue();
        assertThat(blockedPre.data().path("blocking").size()).isGreaterThan(0);
        assertThat(blockedPre.data().path("canDelete").asBoolean()).isFalse();
        String blockedToken = blockedPre.data().path("token").asText();
        long blockedVersion = blockedPre.data().path("expectedVersion").asLong();
        TestHttp.Response blockedDelete = delete(alice, blockedId, blockedVersion, true, blockedToken);
        assertThat(blockedDelete.status()).as(blockedDelete.raw()).isEqualTo(409);
        assertThat(blockedDelete.errorCode()).isEqualTo("ASSET_IN_USE");
        assertThat(alice.request("GET", ASSETS + "/" + blockedId, null).status()).isEqualTo(200);

        // 批量删除不存在 confirm=true 旁路：缺逐项令牌整单 400 且不删除
        Map<String, Object> batchBase = new LinkedHashMap<>();
        batchBase.put("action", "delete");
        batchBase.put("scope", "project");
        batchBase.put("projectId", p);
        batchBase.put("assetIds", List.of(blockedId));
        Map<String, Object> tokenlessPayload = new LinkedHashMap<>();
        tokenlessPayload.put("confirm", true);
        Map<String, Object> batchTokenlessBody = new LinkedHashMap<>(batchBase);
        batchTokenlessBody.put("payload", tokenlessPayload);
        TestHttp.Response batchNoTokens = alice.request("POST", ASSETS + "/batch", batchTokenlessBody);
        assertThat(batchNoTokens.status()).as(batchNoTokens.raw()).isEqualTo(400);
        assertThat(batchNoTokens.errorCode()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
        assertThat(alice.request("GET", ASSETS + "/" + blockedId, null).status()).isEqualTo(200);

        // items 必须与 assetIds 一一对应：伪造/缺 ID/重复 ID 均在请求级拒绝
        Map<String, Object> mismatchBody = new LinkedHashMap<>(batchBase);
        mismatchBody.put("payload", Map.of("confirm", true, "items",
                List.of(Map.of("id", guardedId, "expectedVersion", 1, "confirmationToken", "x"))));
        assertThat(alice.request("POST", ASSETS + "/batch", mismatchBody).status()).isEqualTo(400);
        Map<String, Object> duplicateItems = new LinkedHashMap<>(batchBase);
        Map<String, Object> oneItem = new LinkedHashMap<>();
        oneItem.put("id", blockedId);
        oneItem.put("expectedVersion", blockedVersion);
        oneItem.put("confirmationToken", blockedToken);
        duplicateItems.put("payload", Map.of("confirm", true, "items", List.of(oneItem, oneItem)));
        assertThat(alice.request("POST", ASSETS + "/batch", duplicateItems).status()).isEqualTo(400);

        // 被阻塞素材即使持合法逐项令牌，批量删除仍逐项返回 ASSET_IN_USE 且不删除
        Map<String, Object> blockedItemPayload = new LinkedHashMap<>();
        blockedItemPayload.put("confirm", true);
        blockedItemPayload.put("items", List.of(oneItem));
        Map<String, Object> batchBlockedBody = new LinkedHashMap<>(batchBase);
        batchBlockedBody.put("payload", blockedItemPayload);
        TestHttp.Response batchBlocked = alice.request("POST", ASSETS + "/batch", batchBlockedBody);
        assertThat(batchBlocked.status()).as(batchBlocked.raw()).isEqualTo(200);
        JsonNode blockedItem = batchBlocked.data().path("results").get(0);
        assertThat(blockedItem.path("ok").asBoolean()).isFalse();
        assertThat(blockedItem.path("error").path("code").asText()).isEqualTo("ASSET_IN_USE");
        assertThat(alice.request("GET", ASSETS + "/" + blockedId, null).status()).isEqualTo(200);

        // 任务结束后：伪造令牌项逐项失败（DELETE_CONFIRMATION_INVALID）且不删除；无令牌项逐项失败（DELETE_CONFIRMATION_REQUIRED）
        exec("UPDATE composition_job SET status = 'failed' WHERE id = '" + jobId + "'");
        Map<String, Object> forgedItem = new LinkedHashMap<>();
        forgedItem.put("id", blockedId);
        forgedItem.put("expectedVersion", blockedVersion);
        forgedItem.put("confirmationToken", "forged-item-" + m);
        Map<String, Object> batchForgedBody = new LinkedHashMap<>(batchBase);
        batchForgedBody.put("payload", Map.of("confirm", true, "items", List.of(forgedItem)));
        TestHttp.Response batchForged = alice.request("POST", ASSETS + "/batch", batchForgedBody);
        assertThat(batchForged.status()).as(batchForged.raw()).isEqualTo(200);
        JsonNode forgedResult = batchForged.data().path("results").get(0);
        assertThat(forgedResult.path("ok").asBoolean()).isFalse();
        assertThat(forgedResult.path("error").path("code").asText()).isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(alice.request("GET", ASSETS + "/" + blockedId, null).status()).isEqualTo(200);

        // 混合批次：缺令牌项逐项失败且保留，持合法逐项令牌项成功删除
        JsonNode mixNoToken = uploadPng(alice, "project", p, "批量缺令牌-" + m + ".png");
        String mixNoTokenId = mixNoToken.path("id").asText();
        JsonNode mixValid = uploadPng(alice, "project", p, "批量合法-" + m + ".png");
        String mixValidId = mixValid.path("id").asText();
        TestHttp.Response preMixValid = preflight(alice, mixValidId);
        assertThat(preMixValid.status()).as(preMixValid.raw()).isEqualTo(200);
        Map<String, Object> mixture = new LinkedHashMap<>();
        mixture.put("action", "delete");
        mixture.put("scope", "project");
        mixture.put("projectId", p);
        mixture.put("assetIds", List.of(mixNoTokenId, mixValidId));
        Map<String, Object> missingTokenItem = new LinkedHashMap<>();
        missingTokenItem.put("id", mixNoTokenId);
        missingTokenItem.put("expectedVersion", mixNoToken.path("version").asLong());
        Map<String, Object> validItem = new LinkedHashMap<>();
        validItem.put("id", mixValidId);
        validItem.put("expectedVersion", preMixValid.data().path("expectedVersion").asLong());
        validItem.put("confirmationToken", preMixValid.data().path("token").asText());
        mixture.put("payload", Map.of("confirm", true, "items", List.of(missingTokenItem, validItem)));
        TestHttp.Response mixed = alice.request("POST", ASSETS + "/batch", mixture);
        assertThat(mixed.status()).as(mixed.raw()).isEqualTo(200);
        JsonNode mixedResults = mixed.data().path("results");
        assertThat(mixedResults).hasSize(2);
        for (JsonNode result : mixedResults) {
            if (mixNoTokenId.equals(result.path("id").asText())) {
                assertThat(result.path("ok").asBoolean()).isFalse();
                assertThat(result.path("error").path("code").asText()).isEqualTo("DELETE_CONFIRMATION_REQUIRED");
            } else {
                assertThat(mixValidId).isEqualTo(result.path("id").asText());
                assertThat(result.path("ok").asBoolean()).isTrue();
            }
        }
        assertThat(alice.request("GET", ASSETS + "/" + mixNoTokenId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + mixValidId, null).status()).isEqualTo(404);

        // 任务结束后，阻塞素材用此前预检签发的有效逐项令牌即可删除
        TestHttp.Response batchOk = alice.request("POST", ASSETS + "/batch", batchBlockedBody);
        assertThat(batchOk.status()).as(batchOk.raw()).isEqualTo(200);
        assertThat(batchOk.data().path("results").get(0).path("ok").asBoolean()).isTrue();
        assertThat(alice.request("GET", ASSETS + "/" + blockedId, null).status()).isEqualTo(404);
    }
    @Test
    void unlinkAndLifecycleOperationsDoNotDeleteUnrelatedAssets() throws Exception {
        String m = marker();
        // 关联管理已停用，存量关联与素材仍可通过删除预检核对
        long p = createProject(alice, "解除关联项目-" + m);
        JsonNode asset = uploadPng(alice, "project", p, "解除关联素材-" + m + ".png");
        String aid = asset.path("id").asText();
        String profileId = seedExistingProfile(p, "解除关联档案-" + m);
        seedExistingLink(profileId, aid);
        assertThat(preflight(alice, aid).data().path("associations").path("creativeProfiles").path("count").asLong())
                .isEqualTo(1L);
        TestHttp.Response unlinked = alice.request("DELETE", PROFILES + "/" + profileId + "/assets/" + aid, null);
        assertThat(unlinked.status()).as(unlinked.raw()).isEqualTo(404);
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);
        assertThat(preflight(alice, aid).data().path("associations").path("creativeProfiles").path("count").asLong())
                .isEqualTo(1L);
        assertThat(contentFetchStatus(alice, aid)).isEqualTo(200);

        // 项目生命周期：删除 bob 的项目，不误删 alice 的项目素材 / bob 的个人素材 / 其他项目副本
        long bobsProject = createProject(bob, "bob 生命周期项目-" + m);
        JsonNode bobAsset = uploadPng(bob, "project", bobsProject, "bob 项目素材-" + m + ".png");
        String bobAssetId = bobAsset.path("id").asText();
        JsonNode bobPersonal = uploadPng(bob, "personal", null, "bob 个人素材-" + m + ".png");
        String bobPersonalId = bobPersonal.path("id").asText();
        JsonNode alicePersonal = uploadPng(alice, "personal", null, "alice 个人素材-" + m + ".png");
        String alicePersonalId = alicePersonal.path("id").asText();
        TestHttp.Response copied = bob.request("POST", ASSETS + "/" + bobPersonalId + "/copy",
                bob.confirmedCopy(bobPersonalId, bobsProject));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String bobCopyId = copied.data().path("id").asText();

        TestHttp.Response projectDeleted = bob.request("DELETE", "/api/workspaces/projects/" + bobsProject, null);
        assertThat(projectDeleted.status()).as(projectDeleted.raw()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + bobAssetId, null).status()).isEqualTo(404);
        assertThat(alice.request("GET", ASSETS + "/" + bobCopyId, null).status()).isEqualTo(404);
        assertThat(bob.request("GET", ASSETS + "/" + bobPersonalId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + alicePersonalId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        // 账号生命周期：管理员删除一次性账号 dave 的数据，不误删 alice 与其他人的素材
        Object[] di = registerNamed("del_dave", PASSWORD);
        TestHttp dave = (TestHttp) di[0];
        String daveName = (String) di[1];
        long daveId = userId(dave);
        long daveProject = createProject(dave, "dave 账号生命周期项目-" + m);
        JsonNode daveProjectAsset = uploadPng(dave, "project", daveProject, "dave 项目素材-" + m + ".png");
        String daveProjectAssetId = daveProjectAsset.path("id").asText();
        JsonNode davePersonal = uploadPng(dave, "personal", null, "dave 个人素材-" + m + ".png");
        String davePersonalId = davePersonal.path("id").asText();
        TestHttp.Response daveCopy = dave.request("POST", ASSETS + "/" + davePersonalId + "/copy",
                dave.confirmedCopy(davePersonalId, daveProject));
        assertThat(daveCopy.status()).as(daveCopy.raw()).isEqualTo(200);
        String daveCopyId = daveCopy.data().path("id").asText();

        TestHttp.Response userDeleted = alice.request("DELETE", "/api/admin/users/" + daveId,
                Map.of("confirmUsername", daveName));
        assertThat(userDeleted.status()).as(userDeleted.raw()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + alicePersonalId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);
        assertThat(bob.request("GET", ASSETS + "/" + bobPersonalId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + davePersonalId, null).status()).isIn(403, 404);
        assertThat(alice.request("GET", ASSETS + "/" + davePersonalId + "/content", null).status()).isIn(403, 404);
        assertThat(alice.request("GET", ASSETS + "/" + daveProjectAssetId, null).status()).isIn(403, 404);
        assertThat(alice.request("GET", ASSETS + "/" + daveCopyId, null).status()).isIn(403, 404);
    }

    @Test
    void batchDeleteRequiresOneToOneTokensAndRejectsForgedExpiredCrossAccountAndCrossTargetTokens()
            throws Exception {
        String m = marker();
        long p = createProject(alice, "批量令牌项目-" + m);
        addMember(alice, p, bobName, "editor");
        JsonNode a = uploadText(alice, "project", p, "批量令牌A-" + m + ".txt", "a");
        JsonNode b = uploadText(alice, "project", p, "批量令牌B-" + m + ".txt", "b");
        JsonNode c = uploadText(alice, "project", p, "批量令牌C-" + m + ".txt", "c");
        String aid = a.path("id").asText();
        String bid = b.path("id").asText();
        String cid = c.path("id").asText();
        long av = a.path("version").asLong();
        long bv = b.path("version").asLong();
        long cv = c.path("version").asLong();

        TestHttp.Response preA = preflight(alice, aid);
        assertThat(preA.status()).as(preA.raw()).isEqualTo(200);
        String tokenA = preA.data().path("token").asText();
        TestHttp.Response preC = preflight(alice, cid);
        assertThat(preC.status()).as(preC.raw()).isEqualTo(200);
        String tokenC = preC.data().path("token").asText();

        // items 数量少于 assetIds：请求级 400 INVALID_REQUEST，整单不删除
        TestHttp.Response fewerItems = batch(alice, "delete", "project", p, List.of(aid, bid),
                deletePayload(List.of(deleteItem(aid, av, tokenA))));
        assertThat(fewerItems.status()).as(fewerItems.raw()).isEqualTo(400);
        assertThat(fewerItems.errorCode()).isEqualTo("INVALID_REQUEST");
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + bid, null).status()).isEqualTo(200);

        // 跨账号令牌：bob 不能使用 alice 的令牌批量删除
        TestHttp.Response crossAccount = batch(bob, "delete", "project", p, List.of(aid),
                deletePayload(List.of(deleteItem(aid, av, tokenA))));
        assertThat(batchResult(crossAccount, aid).path("error").path("code").asText())
                .isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(batchResult(crossAccount, aid).path("error").path("status").asInt()).isEqualTo(404);
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        // 跨目标令牌：A 的令牌不能用于删除 B
        TestHttp.Response crossTarget = batch(alice, "delete", "project", p, List.of(bid),
                deletePayload(List.of(deleteItem(bid, bv, tokenA))));
        assertThat(batchResult(crossTarget, bid).path("error").path("code").asText())
                .isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(alice.request("GET", ASSETS + "/" + bid, null).status()).isEqualTo(200);

        // 伪造令牌：逐项拒绝
        TestHttp.Response forged = batch(alice, "delete", "project", p, List.of(bid),
                deletePayload(List.of(deleteItem(bid, bv, "forged-batch-" + m))));
        assertThat(batchResult(forged, bid).path("error").path("code").asText())
                .isEqualTo("DELETE_CONFIRMATION_INVALID");
        assertThat(alice.request("GET", ASSETS + "/" + bid, null).status()).isEqualTo(200);

        // 过期令牌：逐项拒绝并标记过期，不删除
        exec("UPDATE asset_delete_confirmation SET expires_at = now() - interval '1 minute' WHERE token = '"
                + q(tokenC) + "'");
        TestHttp.Response expired = batch(alice, "delete", "project", p, List.of(cid),
                deletePayload(List.of(deleteItem(cid, cv, tokenC))));
        assertThat(batchResult(expired, cid).path("error").path("code").asText())
                .isEqualTo("DELETE_CONFIRMATION_EXPIRED");
        assertThat(alice.request("GET", ASSETS + "/" + cid, null).status()).isEqualTo(200);

        // 取消后的令牌：逐项拒绝
        TestHttp.Response preACancel = preflight(alice, aid);
        assertThat(preACancel.status()).as(preACancel.raw()).isEqualTo(200);
        String tokenACancel = preACancel.data().path("token").asText();
        assertThat(cancel(alice, aid, tokenACancel).status()).isEqualTo(200);
        TestHttp.Response cancelledToken = batch(alice, "delete", "project", p, List.of(aid),
                deletePayload(List.of(deleteItem(aid, av, tokenACancel))));
        assertThat(batchResult(cancelledToken, aid).path("error").path("code").asText())
                .isEqualTo("DELETE_CONFIRMATION_CANCELLED");
        assertThat(alice.request("GET", ASSETS + "/" + aid, null).status()).isEqualTo(200);

        // 合法逐项令牌：删除成功；同请求重放不会二次删除或复活已删素材
        TestHttp.Response preB = preflight(alice, bid);
        assertThat(preB.status()).as(preB.raw()).isEqualTo(200);
        String tokenB = preB.data().path("token").asText();
        Map<String, Object> validPayload = deletePayload(List.of(deleteItem(bid, bv, tokenB)));
        TestHttp.Response deleted = batch(alice, "delete", "project", p, List.of(bid), validPayload);
        assertThat(batchResult(deleted, bid).path("ok").asBoolean()).isTrue();
        assertThat(alice.request("GET", ASSETS + "/" + bid, null).status()).isEqualTo(404);
        TestHttp.Response replay = batch(alice, "delete", "project", p, List.of(bid), validPayload);
        JsonNode replayItem = batchResult(replay, bid);
        assertThat(replayItem.path("ok").asBoolean()).isFalse();
        assertThat(replayItem.path("error").path("code").asText())
                .isIn("ASSET_NOT_FOUND", "DELETE_CONFIRMATION_CONSUMED");
        assertThat(alice.request("GET", ASSETS + "/" + bid, null).status()).isEqualTo(404);

        // 被移出成员后：即使已持有合法逐项令牌，整批在作用域校验阶段拒绝且不删除
        String own = uploadText(bob, "project", p, "上传者撤权-" + m + ".txt", "d").path("id").asText();
        TestHttp.Response bobPre = preflight(bob, own);
        assertThat(bobPre.status()).as(bobPre.raw()).isEqualTo(200);
        String bobToken = bobPre.data().path("token").asText();
        TestHttp.Response removed = alice.request("DELETE",
                "/api/workspaces/projects/" + p + "/members/" + bobId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        TestHttp.Response revoked = batch(bob, "delete", "project", p, List.of(own),
                deletePayload(List.of(deleteItem(own, bobPre.data().path("expectedVersion").asLong(), bobToken))));
        assertThat(revoked.status()).as(revoked.raw()).isIn(403, 404);
        assertThat(alice.request("GET", ASSETS + "/" + own, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + cid, null).status()).isEqualTo(200);
    }
}
