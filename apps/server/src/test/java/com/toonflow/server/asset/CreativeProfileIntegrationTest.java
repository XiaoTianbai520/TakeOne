package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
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
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * 工单 #30 创作资产档案与关联检索：真实 HTTP + 远程 PostgreSQL 隔离 Schema + 真实 RustFS。
 * 覆盖预设/自定义类型字段持久化、输入校验与跨空间防破坏、多对多关联/反查/无损解绑/撤权、
 * 按档案名组合检索、分组计数与去重总体、分页及解绑后的计数准确性。
 */
class CreativeProfileIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Creative-Profile-12345abc";
    private static final String TYPES = "/api/asset-library/creative-asset-types";
    private static final String PROFILES = "/api/asset-library/creative-profiles";
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String aliceName;
    private String bobName;
    private long bobId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        Object[] al = registerNamed("profile_alice", PASSWORD);
        alice = (TestHttp) al[0];
        aliceName = (String) al[1];
        Object[] bo = registerNamed("profile_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        bobName = (String) bo[1];
        bobId = userId(bob);
        carol = (TestHttp) registerNamed("profile_carol", PASSWORD)[0];
    }

    // ------------------------------------------------------------------ helpers

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private JsonNode ok(TestHttp.Response response) {
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private void error(TestHttp.Response response, int status, String code) {
        assertThat(response.status()).as(response.raw()).isEqualTo(status);
        assertThat(response.data().path("code").asText()).as(response.raw()).isEqualTo(code);
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        return ok(actor.request("POST", "/api/workspaces/projects", Map.of("name", name))).path("id").asLong();
    }

    private void addMember(TestHttp actor, long pid, String username, String role) throws IOException {
        ok(actor.request("POST", "/api/workspaces/projects/" + pid + "/members",
                Map.of("username", username, "role", role)));
    }

    private void removeMember(TestHttp actor, long pid, long userId) throws IOException {
        ok(actor.request("DELETE", "/api/workspaces/projects/" + pid + "/members/" + userId, null));
    }

    private static byte[] textBytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private JsonNode upload(TestHttp actor, String scope, Long pid, String folderId, String fileName, String mime,
            byte[] bytes) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) body.put("projectId", pid);
        if (folderId != null) body.put("folderId", folderId);
        body.put("fileName", fileName);
        body.put("mimeType", mime);
        body.put("sizeBytes", bytes.length);
        JsonNode session = ok(actor.request("POST", "/api/asset-library/uploads", body));
        HttpRequest put = HttpRequest.newBuilder(URI.create(session.path("uploadUrl").asText()))
                .timeout(Duration.ofSeconds(60)).header("Content-Type", mime)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        HttpResponse<byte[]> uploaded = RAW.send(put, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(uploaded.statusCode()).as(new String(uploaded.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        return ok(actor.request("POST", "/api/asset-library/uploads/" + session.path("uploadId").asText()
                + "/complete", null));
    }

    private JsonNode uploadText(TestHttp actor, String scope, Long pid, String folderId, String name, String text)
            throws Exception {
        return upload(actor, scope, pid, folderId, name, "text/plain", textBytes(text));
    }

    private static byte[] png() throws IOException {
        BufferedImage image = new BufferedImage(24, 24, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(Color.BLUE);
            graphics.fillRect(0, 0, 24, 24);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", out)).isTrue();
        return out.toByteArray();
    }

    private JsonNode uploadImage(TestHttp actor, String scope, Long pid, String folderId, String fileName)
            throws Exception {
        return upload(actor, scope, pid, folderId, fileName, "image/png", png());
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private JsonNode patchAsset(TestHttp actor, String assetId, Map<String, Object> fields) throws IOException {
        JsonNode current = ok(actor.request("GET", "/api/asset-library/assets/" + assetId, null));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", current.path("version").asLong());
        body.putAll(fields);
        return ok(actor.request("PATCH", "/api/asset-library/assets/" + assetId, body));
    }

    private Map<String, Object> field(String key, String label, String type, List<String> options) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("key", key);
        f.put("label", label);
        f.put("type", type);
        if (options != null) f.put("options", options);
        return f;
    }

    private List<Map<String, Object>> customFields() {
        Map<String, Object> height = field("height", "身高", "number", null);
        height.put("required", true);
        Map<String, Object> mood = field("mood", "气质", "select", List.of("冷峻", "温和"));
        Map<String, Object> bio = field("bio", "简介", "textarea", null);
        return List.of(height, mood, bio);
    }

    private TestHttp.Response createTypeRaw(TestHttp actor, String scope, Long pid, String name,
            List<Map<String, Object>> fields) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) body.put("projectId", pid);
        body.put("name", name);
        body.put("fields", fields);
        return actor.request("POST", TYPES, body);
    }

    private JsonNode createType(TestHttp actor, String scope, Long pid, String name, List<Map<String, Object>> fields)
            throws IOException {
        return ok(createTypeRaw(actor, scope, pid, name, fields));
    }

    private TestHttp.Response createProfileRaw(TestHttp actor, String scope, Long pid, String typeId, String name,
            Map<String, Object> values) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) body.put("projectId", pid);
        body.put("typeId", typeId);
        body.put("name", name);
        body.put("values", values);
        return actor.request("POST", PROFILES, body);
    }

    private JsonNode createProfile(TestHttp actor, String scope, Long pid, String typeId, String name,
            Map<String, Object> values) throws IOException {
        return ok(createProfileRaw(actor, scope, pid, typeId, name, values));
    }

    private TestHttp.Response patchProfileRaw(TestHttp actor, String id, Long expectedVersion, String name,
            Object values) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        if (expectedVersion != null) body.put("expectedVersion", expectedVersion);
        if (name != null) body.put("name", name);
        if (values != null) body.put("values", values);
        return actor.request("PATCH", PROFILES + "/" + id, body);
    }

    private JsonNode listProfiles(TestHttp actor, String scope, Long pid, String extra) throws IOException {
        return ok(actor.request("GET", PROFILES + "?scope=" + scope
                + (pid == null ? "" : "&projectId=" + pid) + (extra == null ? "" : "&" + extra), null));
    }

    private static List<String> texts(JsonNode array) {
        List<String> result = new ArrayList<>();
        for (JsonNode node : array) result.add(node.asText());
        return result;
    }

    private static List<String> assetIds(JsonNode items) {
        List<String> result = new ArrayList<>();
        for (JsonNode item : items) result.add(item.path("id").asText());
        return result;
    }

    private JsonNode findProfile(JsonNode items, String name) {
        for (JsonNode item : items) if (name.equals(item.path("name").asText())) return item;
        throw new AssertionError("缺少档案 " + name);
    }

    private JsonNode findAsset(JsonNode items, String id) {
        for (JsonNode item : items) if (id.equals(item.path("id").asText())) return item;
        return null;
    }

    private TestHttp.Response link(TestHttp actor, String profileId, String assetId) throws IOException {
        return actor.request("POST", PROFILES + "/" + profileId + "/assets", Map.of("assetId", assetId));
    }

    private TestHttp.Response unlink(TestHttp actor, String profileId, String assetId) throws IOException {
        return actor.request("DELETE", PROFILES + "/" + profileId + "/assets/" + assetId, null);
    }

    private JsonNode profileAssets(TestHttp actor, String profileId, String query) throws IOException {
        return ok(actor.request("GET", PROFILES + "/" + profileId + "/assets" + (query == null ? "" : "?" + query),
                null));
    }

    private JsonNode reverseProfiles(TestHttp actor, String assetId) throws IOException {
        return ok(actor.request("GET", "/api/asset-library/assets/" + assetId + "/creative-profiles", null));
    }

    private TestHttp.Response listAssetsRaw(TestHttp actor, String query) throws IOException {
        return actor.request("GET", "/api/asset-library/assets?" + query, null);
    }

    private JsonNode listAssets(TestHttp actor, String query) throws IOException {
        return ok(listAssetsRaw(actor, query));
    }

    // ------------------------------------------------------------------ types + profiles

    @Test
    void presetsAndCustomTypesProfilesPersistValidateAndRejectCrossSpaceWrites() throws Exception {
        String m = marker();
        long p1 = createProject(alice, "profile-types-p1-" + m);
        long p2 = createProject(alice, "profile-types-p2-" + m);
        addMember(alice, p1, bobName, "editor");

        JsonNode personalTypes = ok(alice.request("GET", TYPES + "?scope=personal", null));
        assertThat(texts(presetKeys(personalTypes.path("items")))).containsExactly("role", "scene", "prop", "style");
        for (JsonNode type : personalTypes.path("items")) {
            assertThat(type.path("preset").asBoolean()).isTrue();
            assertThat(type.path("fields").size()).isGreaterThan(0);
        }
        assertThat(ok(bob.request("GET", TYPES + "?scope=project&projectId=" + p1, null)).path("items").size())
                .isEqualTo(4);
        error(carol.request("GET", TYPES + "?scope=project&projectId=" + p1, null), 403, "FORBIDDEN_ROLE");

        // 项目 editor 可定义类型与字段；预设不可改删
        JsonNode custom = createType(bob, "project", p1, "原创角色", customFields());
        String typeId = custom.path("id").asText();
        assertThat(custom.path("preset").asBoolean()).isFalse();
        assertThat(custom.path("key").asText()).isNotBlank();
        assertThat(custom.path("fields").size()).isEqualTo(3);
        JsonNode role = findType(personalTypes.path("items"), "preset-role");
        List<Map<String, Object>> presetFields = new ArrayList<>();
        presetFields.add(field("appearance", "外观", "text", null));
        error(alice.request("PATCH", TYPES + "/preset-role",
                Map.of("expectedVersion", role.path("version").asLong(), "name", "改名", "fields", presetFields)),
                403, "PRESET_IMMUTABLE");
        error(alice.request("DELETE", TYPES + "/preset-role", null), 403, "PRESET_IMMUTABLE");

        // 无效类型定义整拒，且不留下脏数据
        error(createTypeRaw(alice, "personal", null, "坏类型", List.of(field("dup", "一", "text", null),
                field("dup", "二", "text", null))), 400, "INVALID_FIELDS");
        error(createTypeRaw(alice, "personal", null, "坏类型", List.of(field("bad-key", "一", "text", null))),
                400, "INVALID_FIELDS");
        error(createTypeRaw(alice, "personal", null, "坏类型", List.of(field("choice", "一", "select", List.of()))),
                400, "INVALID_FIELDS");
        assertThat(ok(alice.request("GET", TYPES + "?scope=personal", null)).path("items").size()).isEqualTo(4);
        error(createTypeRaw(alice, "personal", null, "角色", List.of(field("a", "A", "text", null))),
                409, "TYPE_NAME_CONFLICT");
        error(createTypeRaw(bob, "project", p1, "原创角色", customFields()),
                409, "TYPE_NAME_CONFLICT");

        // 创建档案并按字段定义校验；错误写入不破坏已存档案
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("height", 175);
        values.put("mood", "冷峻");
        values.put("bio", "来自北境的剑客");
        JsonNode profile = createProfile(bob, "project", p1, typeId, "阿青", values);
        String profileId = profile.path("id").asText();
        assertThat(profile.path("typeId").asText()).isEqualTo(typeId);
        assertThat(profile.path("typeName").asText()).isEqualTo("原创角色");
        assertThat(profile.path("values").path("height").isNumber()).isTrue();
        assertThat(profile.path("values").path("height").asInt()).isEqualTo(175);
        assertThat(profile.path("assetCount").asLong()).isZero();
        assertThat(profile.path("fields").size()).isEqualTo(3);

        // 错误类型 / 未知字段 / 缺少必填 / 非法枚举
        Map<String, Object> wrongType = new LinkedHashMap<>(values);
        wrongType.put("height", "很高");
        error(patchProfileRaw(bob, profileId, profile.path("version").asLong(), null, wrongType),
                400, "INVALID_FIELD_TYPE");
        Map<String, Object> unknown = new LinkedHashMap<>(values);
        unknown.put("unknown", "x");
        error(patchProfileRaw(bob, profileId, profile.path("version").asLong(), null, unknown), 400, "INVALID_FIELD");
        Map<String, Object> missing = new LinkedHashMap<>(values);
        missing.remove("height");
        error(patchProfileRaw(bob, profileId, profile.path("version").asLong(), null, missing),
                400, "INVALID_FIELD_REQUIRED");
        Map<String, Object> badSelect = new LinkedHashMap<>(values);
        badSelect.put("mood", "狂暴");
        error(patchProfileRaw(bob, profileId, profile.path("version").asLong(), null, badSelect),
                400, "INVALID_FIELD");
        error(patchProfileRaw(bob, profileId, null, "改名", values), 400, "INVALID_ARGUMENT");
        error(patchProfileRaw(bob, profileId, profile.path("version").asLong() + 99, "改名", values),
                409, "VERSION_CONFLICT");

        JsonNode unchanged = ok(bob.request("GET", PROFILES + "/" + profileId, null));
        assertThat(unchanged.path("name").asText()).isEqualTo("阿青");
        assertThat(unchanged.path("version").asLong()).isEqualTo(profile.path("version").asLong());
        assertThat(unchanged.path("values").path("height").asInt()).isEqualTo(175);
        assertThat(unchanged.path("values").path("mood").asText()).isEqualTo("冷峻");

        // 跨会话/重登保持类型、字段与档案值
        TestHttp aliceFresh = login(aliceName);
        JsonNode typesAfter = ok(aliceFresh.request("GET", TYPES + "?scope=project&projectId=" + p1, null));
        JsonNode customAfter = findType(typesAfter.path("items"), typeId);
        assertThat(customAfter.path("fields").size()).isEqualTo(3);
        assertThat(customAfter.path("fields").get(0).path("key").asText()).isEqualTo("height");
        JsonNode profilesAfter = listProfiles(aliceFresh, "project", p1, null);
        JsonNode profileAfter = findProfile(profilesAfter.path("items"), "阿青");
        assertThat(profileAfter.path("values").path("bio").asText()).isEqualTo("来自北境的剑客");
        assertThat(profileAfter.path("typeId").asText()).isEqualTo(typeId);
        // 预设在本空间仍可用
        JsonNode presetProfile = createProfile(aliceFresh, "project", p1, "preset-role", "主角甲",
                Map.of("appearance", "红发", "personality", "果敢"));
        assertThat(presetProfile.path("typeKey").asText()).isEqualTo("role");
        error(createProfileRaw(aliceFresh, "project", p1, "preset-role", "主角甲",
                Map.of("appearance", "重复名")), 409, "PROFILE_NAME_CONFLICT");

        // 跨空间类型不可用（另一项目自定义类型不能用于本项目/个人）
        JsonNode p2Type = createType(alice, "project", p2, "二项目类型", customFields());
        int before = listProfiles(alice, "project", p1, null).path("items").size();
        error(createProfileRaw(alice, "project", p1, p2Type.path("id").asText(), "越界档案",
                Map.of("height", 1)), 404, "TYPE_NOT_FOUND");
        error(createProfileRaw(alice, "personal", null, typeId, "越界个人档案",
                Map.of("height", 1)), 404, "TYPE_NOT_FOUND");
        assertThat(listProfiles(alice, "project", p1, null).path("items").size()).isEqualTo(before);

        // 非成员/撤权后不可读写档案；未授权不泄露且不能破坏
        error(carol.request("GET", PROFILES + "/" + profileId, null), 403, "FORBIDDEN_ROLE");
        error(carol.request("PATCH", PROFILES + "/" + profileId,
                Map.of("expectedVersion", unchanged.path("version").asLong(), "name", "被篡改")),
                403, "FORBIDDEN_ROLE");
        assertThat(ok(alice.request("GET", PROFILES + "/" + profileId, null)).path("name").asText())
                .isEqualTo("阿青");
        removeMember(alice, p1, bobId);
        error(bob.request("GET", PROFILES + "/" + profileId, null), 403, "FORBIDDEN_ROLE");
        error(bob.request("PATCH", PROFILES + "/" + profileId,
                Map.of("expectedVersion", unchanged.path("version").asLong(), "name", "撤权后篡改")),
                403, "FORBIDDEN_ROLE");
        error(bob.request("DELETE", TYPES + "/" + typeId, null), 403, "FORBIDDEN_ROLE");
        assertThat(ok(alice.request("GET", PROFILES + "/" + profileId, null)).path("name").asText())
                .isEqualTo("阿青");

        // 合法更新递增版本；类型更新保护已有档案；被引用类型不可删
        Map<String, Object> updated = new LinkedHashMap<>(values);
        updated.put("height", 176.5);
        updated.put("mood", "温和");
        JsonNode afterPatch = ok(patchProfileRaw(alice, profileId, unchanged.path("version").asLong(), "阿青·改",
                updated));
        assertThat(afterPatch.path("version").asLong()).isEqualTo(unchanged.path("version").asLong() + 1);
        assertThat(afterPatch.path("values").path("mood").asText()).isEqualTo("温和");
        assertThat(afterPatch.path("values").path("height").asDouble()).isEqualTo(176.5);

        List<Map<String, Object>> changedFields = new ArrayList<>();
        changedFields.add(field("height", "身高", "text", null));
        changedFields.add(field("mood", "气质", "select", List.of("温和")));
        changedFields.add(field("bio", "简介", "textarea", null));
        error(alice.request("PATCH", TYPES + "/" + typeId,
                Map.of("expectedVersion", customAfter.path("version").asLong(), "name", "原创角色", "fields",
                        changedFields)), 409, "TYPE_UPDATE_CONFLICT");
        List<Map<String, Object>> narrowed = new ArrayList<>();
        narrowed.add(field("height", "身高", "number", null));
        narrowed.add(field("mood", "气质", "select", List.of("冷峻")));
        narrowed.add(field("bio", "简介", "textarea", null));
        error(alice.request("PATCH", TYPES + "/" + typeId,
                Map.of("expectedVersion", customAfter.path("version").asLong(), "name", "原创角色", "fields",
                        narrowed)), 409, "TYPE_UPDATE_CONFLICT");
        JsonNode typeStill = ok(alice.request("GET", PROFILES + "/" + profileId, null));
        assertThat(typeStill.path("fields").get(0).path("type").asText()).isEqualTo("number");
        assertThat(typeStill.path("values").path("height").asDouble()).isEqualTo(176.5);

        List<Map<String, Object>> extended = new ArrayList<>(customFields());
        extended.add(field("weapon", "惯用武器", "text", null));
        JsonNode typeUpdated = ok(alice.request("PATCH", TYPES + "/" + typeId,
                Map.of("expectedVersion", customAfter.path("version").asLong(), "name", "原创角色", "fields", extended)));
        assertThat(typeUpdated.path("version").asLong()).isEqualTo(customAfter.path("version").asLong() + 1);
        assertThat(typeUpdated.path("fields").size()).isEqualTo(4);
        assertThat(ok(alice.request("GET", PROFILES + "/" + profileId, null)).path("values").path("height").asDouble())
                .isEqualTo(176.5);
        error(alice.request("DELETE", TYPES + "/" + typeId, null), 409, "TYPE_IN_USE");

        // 删除档案不删素材（此处无素材）且释放类型引用
        ok(alice.request("DELETE", PROFILES + "/" + profileId, null));
        error(alice.request("GET", PROFILES + "/" + profileId, null), 404, "PROFILE_NOT_FOUND");
        ok(alice.request("DELETE", TYPES + "/" + typeId, null));
        error(alice.request("GET", PROFILES + "/" + profileId, null), 404, "PROFILE_NOT_FOUND");
    }

    private static JsonNode findType(JsonNode items, String id) {
        for (JsonNode item : items) if (id.equals(item.path("id").asText())) return item;
        throw new AssertionError("缺少类型 " + id);
    }

    private static JsonNode presetKeys(JsonNode items) {
        com.fasterxml.jackson.databind.node.ArrayNode keys = new com.fasterxml.jackson.databind.ObjectMapper()
                .createArrayNode();
        for (JsonNode item : items) keys.add(item.path("key").asText());
        return keys;
    }

    private TestHttp login(String username) throws IOException {
        TestHttp fresh = client();
        ok(fresh.request("POST", "/api/auth/login", Map.of("username", username, "password", PASSWORD)));
        return fresh;
    }

    // ------------------------------------------------------------------ associations

    @Test
    void associationsAreMultivaluedAuthorizedLosslessAndScoped() throws Exception {
        String m = marker();
        long p1 = createProject(alice, "profile-assoc-p1-" + m);
        long p2 = createProject(alice, "profile-assoc-p2-" + m);
        addMember(alice, p1, bobName, "editor");
        JsonNode hero = createProfile(bob, "project", p1, "preset-role", "主角甲", Map.of("appearance", "红发"));
        JsonNode scene = createProfile(alice, "project", p1, "preset-scene", "雨夜", Map.of("location", "旧城"));
        JsonNode other = createProfile(alice, "project", p2, "preset-role", "主角甲", Map.of("appearance", "蓝发"));
        JsonNode mine = createProfile(alice, "personal", null, "preset-role", "个人主角", Map.of("appearance", "银发"));
        String heroId = hero.path("id").asText();
        String sceneId = scene.path("id").asText();
        String mineId = mine.path("id").asText();

        JsonNode p1Asset = uploadImage(alice, "project", p1, null, "项目一素材-" + m + ".png");
        JsonNode p2Asset = uploadImage(alice, "project", p2, null, "项目二素材-" + m + ".png");
        JsonNode personalAsset = uploadImage(alice, "personal", null, null, "个人素材-" + m + ".png");
        String p1Id = p1Asset.path("id").asText();
        String p2Id = p2Asset.path("id").asText();
        String personalId = personalAsset.path("id").asText();

        // editor 可向同项目多个档案关联同一素材；重复关联幂等
        ok(link(bob, heroId, p1Id));
        ok(link(bob, sceneId, p1Id));
        ok(link(bob, heroId, p1Id));
        JsonNode reverse = reverseProfiles(bob, p1Id);
        assertThat(reverse.path("items").size()).isEqualTo(2);
        assertThat(texts(profileNames(reverse.path("items")))).containsExactlyInAnyOrder("主角甲", "雨夜");
        for (JsonNode item : reverse.path("items")) {
            assertThat(item.path("assetCount").asLong()).isEqualTo(1);
        }

        // 非成员/未授权不可关联、解绑、反查、查看分组
        error(link(carol, heroId, p1Id), 403, "FORBIDDEN_ROLE");
        error(unlink(carol, heroId, p1Id), 403, "FORBIDDEN_ROLE");
        error(carol.request("GET", PROFILES + "/" + heroId, null), 403, "FORBIDDEN_ROLE");
        error(carol.request("GET", PROFILES + "/" + heroId + "/assets", null), 403, "FORBIDDEN_ROLE");
        error(carol.request("GET", "/api/asset-library/assets/" + p1Id + "/creative-profiles", null),
                403, "FORBIDDEN_ROLE");
        ok(alice.request("GET", "/api/asset-library/assets/" + p1Id + "/creative-profiles", null));

        // 跨空间写入（即便调用者同时拥有两端空间）整拒，原有关联与素材不受影响
        error(link(alice, heroId, p2Id), 409, "SCOPE_MISMATCH");
        error(link(alice, heroId, personalId), 409, "SCOPE_MISMATCH");
        error(link(alice, mineId, p1Id), 409, "SCOPE_MISMATCH");
        error(link(bob, mineId, personalId), 404, "PROFILE_NOT_FOUND");
        error(link(alice, heroId, "00000000-0000-0000-0000-000000000000"), 404, "ASSET_NOT_FOUND");
        error(link(alice, "00000000-0000-0000-0000-000000000000", p1Id), 404, "PROFILE_NOT_FOUND");
        error(alice.request("POST", PROFILES + "/" + heroId + "/assets", Map.of("assetId", "")),
                400, "INVALID_ARGUMENT");
        assertThat(reverseProfiles(alice, p1Id).path("items").size()).isEqualTo(2);
        assertThat(reverseProfiles(alice, p2Id).path("items").size()).isZero();
        assertThat(ok(alice.request("GET", PROFILES + "/" + heroId, null)).path("assetCount").asLong())
                .isEqualTo(1);
        assertThat(ok(alice.request("GET", PROFILES + "/" + mineId, null)).path("assetCount").asLong())
                .isZero();

        // 独立项目空间中的同名档案互不可见
        assertThat(ok(alice.request("GET", PROFILES + "/" + other.path("id").asText(), null))
                .path("assetCount").asLong()).isZero();

        // 撤权后已有关联的读取/写入/解绑全部拒绝，但数据未丢
        removeMember(alice, p1, bobId);
        error(bob.request("GET", PROFILES + "/" + heroId, null), 403, "FORBIDDEN_ROLE");
        error(bob.request("GET", PROFILES + "/" + heroId + "/assets", null), 403, "FORBIDDEN_ROLE");
        error(link(bob, heroId, p1Id), 403, "FORBIDDEN_ROLE");
        error(unlink(bob, heroId, p1Id), 403, "FORBIDDEN_ROLE");
        assertThat(reverseProfiles(alice, p1Id).path("items").size()).isEqualTo(2);

        // 解绑只删除关联且幂等，素材本体保留；删除仍被关联的档案也不损素材
        ok(unlink(alice, heroId, p1Id));
        ok(unlink(alice, heroId, p1Id));
        JsonNode assetAfter = ok(alice.request("GET", "/api/asset-library/assets/" + p1Id, null));
        assertThat(assetAfter.path("status").asText()).isEqualTo("ready");
        assertThat(assetAfter.path("name").asText()).isEqualTo("项目一素材-" + m + ".png");
        JsonNode reverseAfter = reverseProfiles(alice, p1Id);
        assertThat(reverseAfter.path("items").size()).isEqualTo(1);
        assertThat(reverseAfter.path("items").get(0).path("id").asText()).isEqualTo(sceneId);
        assertThat(ok(alice.request("GET", PROFILES + "/" + heroId, null)).path("assetCount").asLong()).isZero();

        ok(alice.request("DELETE", PROFILES + "/" + sceneId, null));
        assertThat(reverseProfiles(alice, p1Id).path("items").size()).isZero();
        assertThat(ok(alice.request("GET", "/api/asset-library/assets/" + p1Id, null)).path("status").asText())
                .isEqualTo("ready");
        error(alice.request("GET", PROFILES + "/" + sceneId, null), 404, "PROFILE_NOT_FOUND");
        ok(alice.request("DELETE", PROFILES + "/" + mineId, null));
    }

    private static JsonNode profileNames(JsonNode items) {
        com.fasterxml.jackson.databind.node.ArrayNode names = new com.fasterxml.jackson.databind.ObjectMapper()
                .createArrayNode();
        for (JsonNode item : items) names.add(item.path("name").asText());
        return names;
    }

    // ------------------------------------------------------------------ search / groups / counts

    @Test
    void searchByProfileNameCombinesFiltersAndGroupCountsStayAccurate() throws Exception {
        String m = marker();
        TestHttp alice = (TestHttp) registerNamed("search_" + m, PASSWORD)[0];
        String folderId = ok(alice.request("POST", "/api/asset-library/folders",
                Map.of("scope", "personal", "name", "主角色文件夹-" + m))).path("id").asText();
        JsonNode a1 = uploadImage(alice, "personal", null, folderId, "红发少女立绘-" + m + ".png");
        JsonNode a2 = uploadImage(alice, "personal", null, null, "少女夜景-" + m + ".png");
        JsonNode a3 = uploadText(alice, "personal", null, null, "道具刀说明-" + m + ".txt", "一把长刀");
        JsonNode a4 = uploadImage(alice, "personal", null, null, "风格参考-" + m + ".png");
        String id1 = a1.path("id").asText();
        String id2 = a2.path("id").asText();
        String id3 = a3.path("id").asText();
        String id4 = a4.path("id").asText();
        patchAsset(alice, id1, Map.of("tags", List.of("角色参考"), "favorite", true));
        patchAsset(alice, id2, Map.of("tags", List.of("场景")));
        patchAsset(alice, id3, Map.of("tags", List.of("道具")));

        JsonNode hero = createProfile(alice, "personal", null, "preset-role", "林夏", Map.of("appearance", "红发"));
        JsonNode scene = createProfile(alice, "personal", null, "preset-scene", "雨夜街道", Map.of("location", "旧城"));
        JsonNode style = createProfile(alice, "personal", null, "preset-style", "赛璐璐", Map.of("description", "平涂"));
        String heroId = hero.path("id").asText();
        String sceneId = scene.path("id").asText();
        String styleId = style.path("id").asText();
        ok(link(alice, heroId, id1));
        ok(link(alice, heroId, id2));
        ok(link(alice, sceneId, id2));
        ok(link(alice, sceneId, id3));
        ok(link(alice, styleId, id1));

        // 每组计数允许重叠；总体为去重素材数（a4 未关联因此为 3）
        JsonNode overview = listProfiles(alice, "personal", null, null);
        assertThat(overview.path("total").asLong()).isEqualTo(3);
        assertThat(overview.path("linkedAssetCount").asLong()).isEqualTo(3);
        assertThat(findProfile(overview.path("items"), "林夏").path("assetCount").asLong()).isEqualTo(2);
        assertThat(findProfile(overview.path("items"), "雨夜街道").path("assetCount").asLong()).isEqualTo(2);
        assertThat(findProfile(overview.path("items"), "赛璐璐").path("assetCount").asLong()).isEqualTo(1);

        // 可按创作资产名称/关联档案名检索，并与标签/媒体类型/文件夹/收藏/视图组合
        JsonNode byProfileName = listAssets(alice, "scope=personal&q=" + enc("林夏"));
        assertThat(assetIds(byProfileName.path("items"))).containsExactlyInAnyOrder(id1, id2);
        assertThat(byProfileName.path("total").asLong()).isEqualTo(2);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("赛璐璐")).path("items")))
                .containsExactly(id1);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("红发少女")).path("items")))
                .containsExactly(id1);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("雨夜") + "&mediaTypes=text").path("items")))
                .containsExactly(id3);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("林夏") + "&tags=" + enc("角色参考"))
                .path("items"))).containsExactly(id1);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("林夏") + "&folderId=" + folderId)
                .path("items"))).containsExactly(id1);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("林夏") + "&view=favorites")
                .path("items"))).containsExactly(id1);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("林夏") + "&view=library"
                + "&mediaTypes=image&mediaTypes=text").path("items"))).containsExactlyInAnyOrder(id1, id2);

        // profileId 分组过滤与去重/组合
        JsonNode sceneAssets = listAssets(alice, "scope=personal&profileId=" + sceneId);
        assertThat(assetIds(sceneAssets.path("items"))).containsExactlyInAnyOrder(id2, id3);
        assertThat(sceneAssets.path("total").asLong()).isEqualTo(2);
        JsonNode sceneImage = listAssets(alice, "scope=personal&profileId=" + sceneId
                + "&mediaTypes=image&q=" + enc("少女"));
        assertThat(assetIds(sceneImage.path("items"))).containsExactly(id2);
        assertThat(sceneImage.path("total").asLong()).isEqualTo(1);
        JsonNode sceneText = listAssets(alice, "scope=personal&profileId=" + sceneId
                + "&mediaTypes=text&q=" + enc("雨夜"));
        assertThat(assetIds(sceneText.path("items"))).containsExactly(id3);
        assertThat(listAssets(alice, "scope=personal").path("total").asLong()).isEqualTo(4);
        error(listAssetsRaw(alice, "scope=personal&profileId=00000000-0000-0000-0000-000000000000"),
                404, "PROFILE_NOT_FOUND");

        // 分组接口同样支持组合筛选
        JsonNode dedicatedScene = profileAssets(alice, sceneId, "mediaTypes=text&q=" + enc("雨夜"));
        assertThat(assetIds(dedicatedScene.path("items"))).containsExactly(id3);
        assertThat(dedicatedScene.path("total").asLong()).isEqualTo(1);

        // 分组稳定分页（page + cursor 两种方式），每页无重复
        JsonNode page0 = profileAssets(alice, heroId, "page=0&size=1");
        assertThat(page0.path("items").size()).isEqualTo(1);
        assertThat(page0.path("total").asLong()).isEqualTo(2);
        assertThat(page0.path("nextCursor").isTextual()).isTrue();
        JsonNode page1 = profileAssets(alice, heroId, "page=1&size=1");
        assertThat(page1.path("items").size()).isEqualTo(1);
        assertThat(List.of(page0.path("items").get(0).path("id").asText(), page1.path("items").get(0).path("id").asText()))
                .containsExactlyInAnyOrder(id1, id2);
        JsonNode cursorPage = profileAssets(alice, heroId, "cursor=" + enc(page0.path("nextCursor").asText()));
        assertThat(cursorPage.path("items").size()).isEqualTo(1);
        assertThat(cursorPage.path("items").get(0).path("id").asText())
                .isNotEqualTo(page0.path("items").get(0).path("id").asText());
        assertThat(cursorPage.path("total").asLong()).isEqualTo(2);
        error(profileAssetsRaw(carol, heroId, null), 404, "PROFILE_NOT_FOUND");

        // 项目空间同名档案与素材不会串入个人检索
        long projectId = createProject(alice, "profile-search-p-" + m);
        JsonNode projectHero = createProfile(alice, "project", projectId, "preset-role", "林夏",
                Map.of("appearance", "蓝发"));
        JsonNode projectAsset = uploadText(alice, "project", projectId, null, "项目秘密素材-" + m + ".txt", "秘密");
        ok(link(alice, projectHero.path("id").asText(), projectAsset.path("id").asText()));
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("林夏")).path("items")))
                .containsExactlyInAnyOrder(id1, id2);
        error(listAssetsRaw(alice, "scope=personal&profileId=" + projectHero.path("id").asText()),
                404, "PROFILE_NOT_FOUND");
        error(listAssetsRaw(alice, "scope=project&projectId=" + projectId + "&profileId=" + heroId),
                404, "PROFILE_NOT_FOUND");
        assertThat(assetIds(listAssets(alice, "scope=project&projectId=" + projectId + "&profileId="
                + projectHero.path("id").asText()).path("items"))).containsExactly(projectAsset.path("id").asText());

        // 多重关联反查与解绑后的计数/检索即时准确
        assertThat(reverseProfiles(alice, id2).path("items").size()).isEqualTo(2);
        ok(unlink(alice, heroId, id2));
        overview = listProfiles(alice, "personal", null, null);
        assertThat(findProfile(overview.path("items"), "林夏").path("assetCount").asLong()).isEqualTo(1);
        assertThat(findProfile(overview.path("items"), "雨夜街道").path("assetCount").asLong()).isEqualTo(2);
        assertThat(overview.path("linkedAssetCount").asLong()).isEqualTo(3);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("林夏")).path("items")))
                .containsExactly(id1);
        assertThat(reverseProfiles(alice, id2).path("items").size()).isEqualTo(1);

        ok(unlink(alice, sceneId, id2));
        overview = listProfiles(alice, "personal", null, null);
        assertThat(findProfile(overview.path("items"), "雨夜街道").path("assetCount").asLong()).isEqualTo(1);
        assertThat(overview.path("linkedAssetCount").asLong()).isEqualTo(2);
        assertThat(assetIds(listAssets(alice, "scope=personal&profileId=" + sceneId).path("items")))
                .containsExactly(id3);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("雨夜")).path("items")))
                .containsExactly(id3);
        assertThat(profileAssets(alice, heroId, null).path("total").asLong()).isEqualTo(1);

        // 软删除素材后分组计数、总体去重计数均即时更新
        JsonNode a3Full = ok(alice.request("GET", "/api/asset-library/assets/" + id3, null));
        // #39：删除必须先预检领取一次性令牌，再带令牌 + 预检版本确认。
        JsonNode impact = ok(alice.request("POST",
                "/api/asset-library/assets/" + id3 + "/delete-confirmation", null));
        assertThat(impact.path("expectedVersion").asLong()).isEqualTo(a3Full.path("version").asLong());
        ok(alice.request("DELETE", "/api/asset-library/assets/" + id3 + "?expectedVersion="
                + impact.path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                + enc(impact.path("token").asText()), null));
        overview = listProfiles(alice, "personal", null, null);
        assertThat(findProfile(overview.path("items"), "雨夜街道").path("assetCount").asLong()).isZero();
        assertThat(overview.path("linkedAssetCount").asLong()).isEqualTo(1);
        assertThat(assetIds(listAssets(alice, "scope=personal&q=" + enc("雨夜")).path("items"))).isEmpty();
        assertThat(assetIds(listAssets(alice, "scope=personal&profileId=" + sceneId).path("items"))).isEmpty();
    }

    private TestHttp.Response profileAssetsRaw(TestHttp actor, String profileId, String query) throws IOException {
        return actor.request("GET", PROFILES + "/" + profileId + "/assets" + (query == null ? "" : "?" + query),
                null);
    }
}
