package com.toonflow.server.asset;

import com.toonflow.server.support.CanvasFiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.tools.CanvasPlacementToolkit;
import com.toonflow.server.agent.tools.ConversationPolicy;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AssetLibraryToolkit;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #17 项目素材库与空间切换：项目作用域素材的成员共享、个人/项目隔离、跨项目 ID 隔离、
 * 非成员/系统管理员越权拒绝，以及改名、转让、撤权后的即时授权行为（真实 HTTP 入口 + 真实 PG/对象存储）。
 */
class ProjectAssetScopeIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Scope-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp admin;
    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private TestHttp dave;
    private String aliceName;
    private String bobName;
    private String carolName;
    private String daveName;
    private long aliceId;
    private long bobId;
    private long carolId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] adminPair = registerNamed("scope_admin", PASSWORD);
        admin = (TestHttp) adminPair[0];
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        TestHttp.Response anonymousMe = client().anonymous("GET", "/api/auth/me", null);
        assertThat(anonymousMe.status()).isIn(200, 401);

        Object[] alicePair = registerNamed("scope_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceName = (String) alicePair[1];
        Object[] bobPair = registerNamed("scope_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = (String) bobPair[1];
        Object[] carolPair = registerNamed("scope_carol", PASSWORD);
        carol = (TestHttp) carolPair[0];
        carolName = (String) carolPair[1];
        Object[] davePair = registerNamed("scope_dave", PASSWORD);
        dave = (TestHttp) davePair[0];
        daveName = (String) davePair[1];

        aliceId = userId(alice);
        bobId = userId(bob);
        carolId = userId(carol);
        assertThat(aliceId).isNotEqualTo(bobId);
    }

    @Test
    void newUploadsStayPrivateAcrossGenericLibraryRoutes() throws Exception {
        long project = createProject(alice, "上传隐私");
        addMember(alice, project, bobName, "manager");
        byte[] bytes = png(36, 20, Color.BLACK);
        String original = "我上传的-" + marker() + ".png";
        String id = privateUpload(alice, project, original, bytes).path("id").asText();
        String root = "/api/asset-library/assets";
        String item = root + "/" + id;
        assertThat(bob.request("GET", root + "?scope=project&projectId=" + project, null)
                .data().path("total").asInt()).isZero();
        for (String suffix : List.of("", "/content", "/raw", "/thumbnail", "/preview")) {
            assertThat(api(bob, "GET", item + suffix, null, null).status()).isEqualTo(404);
        }
        assertThat(bob.request("POST", item + "/delete-confirmation", null).status()).isEqualTo(404);
        assertThat(bob.request("POST", item + "/copy", Map.of("targetProjectId", project)).status()).isEqualTo(404);
        assertThat(bob.request("PATCH", item, Map.of("name", "改名.png", "expectedVersion", 1)).status()).isEqualTo(404);
        assertThat(alice.request("POST", item + "/copy", Map.of("targetProjectId", project)).status()).isEqualTo(409);
        var assistant = new AssetLibraryToolkit(
                AgentToolContext.builder(bobId, "/tmp/toonflow-agent-test").projectId(project).build(),
                bean(AssetLibraryService.class), bean(AssistantAssetSearch.class), MAPPER);
        var query = bean(AssistantAssetSearch.class);
        var task = new AssistantAssetSearch.Task(bobId, project, null, null,
                new AssetSearchScope(false, AssetSearchScope.Range.ASK, AssetSearchScope.Range.ALL, false));
        assertThat(query.search(task, "uploads", project, null, null, 0, 50).items()).isEmpty();
        assertThatThrownBy(() -> assistant.copyLibraryAssetToProject(id, project))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getStatus()).isEqualTo(404));
        assertBytesEqual(api(alice, "GET", item + "/raw", null, null).body(), bytes);
        assertThat(privateUpload(bob, project, original, bytes).path("id").asText())
                .isNotEqualTo(id);
    }

    @Test
    void assistantSearchIntersectsLivePreferencesWithMembershipBeforePaging() throws Exception {
        var pair = registerNamed("search", PASSWORD);
        var member = (TestHttp) pair[0];
        long user = userId(member);
        long here = createProject(alice, "选材项目");
        long other = createProject(alice, "其他选材项目");
        addMember(alice, here, (String) pair[1], "editor");
        addMember(alice, other, (String) pair[1], "editor");
        byte[] image = png(22, 18, Color.BLUE);
        String first = privateUpload(member, here, "月台甲.png", image).path("id").asText();
        String second = privateUpload(member, other, "月台乙.png", image).path("id").asText();
        String hidden = privateUpload(alice, here, "月台丙.png", image).path("id").asText();
        var search = bean(AssistantAssetSearch.class);
        var context = AgentToolContext.builder(user, "logical://project/" + here + "/workspace").projectId(here).build();
        var task = context.searchTask();
        var tools = new AssetLibraryToolkit(context, bean(AssetLibraryService.class), search, MAPPER);
        assertThatThrownBy(() -> search.search(task, "uploads", here, null, null, 0, 10))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(tools::listLibraryFolders).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tools.copyLibraryAssetToProject(first, here)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tools.organizeLibraryAsset("rename", first, 1L, "新名称", null, null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tools.deleteLibraryAsset(first, null)).isInstanceOf(BusinessException.class);
        var settings = Map.of("canvas", "ask", "history", "ask", "uploads", "project", "saved", "ask");
        var body = Map.of("settings", Map.of("personalization", Map.of("assetSearch", settings)));
        assertThat(member.request("PUT", "/api/settings/save", body).status()).isEqualTo(200);
        assertThatThrownBy(() -> search.requireCanvas(task)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search.search(task, "history", null, null, null, 0, 10))
                .isInstanceOf(BusinessException.class);
        assertThat(search.search(task, "uploads", null, "月台", "image", 0, 1).items())
                .extracting(AssistantAssetSearch.Item::assetId).containsExactly(first);
        assertThatThrownBy(() -> search.search(task, "uploads", other, null, null, 0, 1))
                .isInstanceOf(BusinessException.class);
        var grant = AssetSearchScope.grant(MAPPER.createObjectNode().put("uploads", "all"));
        var once = new AssistantAssetSearch.Task(user, here, null, null, grant);
        assertThat(search.search(once, "uploads", null, null, null, 0, 1).items())
                .extracting(AssistantAssetSearch.Item::assetId).containsExactly(second);
        assertThat(search.search(once, "uploads", null, null, null, 1, 1).items())
                .extracting(AssistantAssetSearch.Item::assetId).containsExactly(first);
        assertThatThrownBy(() -> search.requireItem(once, hidden)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search.requireItem(task, second)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> tools.copyLibraryAssetToProject(first, here))
                .isInstanceOfSatisfying(BusinessException.class, error -> assertThat(error.getStatus()).isEqualTo(409));
        var invalid = Map.of("settings", Map.of("personalization", Map.of("assetSearch",
                Map.of("canvas", "all", "history", "project", "uploads", "all", "saved", "allow"))));
        assertThat(member.request("PUT", "/api/settings/save", invalid).status()).isEqualTo(400);
        assertThat(member.request("GET", "/api/settings/get", null).data().at("/personalization/assetSearch"))
                .isEqualTo(MAPPER.valueToTree(settings));
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + other + "/members/" + user, null).status())
                .isEqualTo(200);
        assertThat(search.search(once, "uploads", null, null, null, 0, 1).items())
                .extracting(AssistantAssetSearch.Item::assetId).containsExactly(first);
        assertThatThrownBy(() -> search.requireItem(once, second)).isInstanceOf(BusinessException.class);
        assertThat(alice.request("GET", "/api/asset-library/assets?scope=project&projectId=" + here, null)
                .data().path("total").asLong(-1)).isZero();
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + here + "/members/" + user, null).status())
                .isEqualTo(200);
        assertThatThrownBy(() -> search.search(once, "uploads", null, null, null, 0, 1))
                .isInstanceOf(BusinessException.class);
    }

    @Test
    void mineFiltersBeforePaginationAndRevocationHidesListDetailsAndFiles() throws Exception {
        long project = createProject(alice, "第一集");
        long second = createProject(alice, "第二集");
        addMember(alice, project, carolName, "editor");
        addMember(alice, second, carolName, "editor");
        byte[] image = png(57, 38, Color.BLUE);
        String name = "窗前.png";
        String firstId = privateUpload(carol, project, name, image).path("id").asText();
        String secondId = privateUpload(carol, second, name, image).path("id").asText();
        privateUpload(alice, second, name, image);
        String url = "/api/asset-library/my-uploads";
        TestHttp.Response first = carol.request("GET", url + "?mediaType=image&size=1", null);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        assertThat(first.data().path("items").get(0).path("id").asText()).isEqualTo(secondId);
        assertThat(carol.request("GET", url + "?size=1&page=1", null).data().path("items").get(0)
                .path("id").asText()).isEqualTo(firstId);
        assertThat(carol.request("GET", url + "?projectId=" + project + "&mediaType=audio", null).data()
                .path("total").asLong()).isZero();
        assertThat(carol.request("GET", url + "?mediaType=text", null).status()).isEqualTo(400);
        assertThat(carol.request("GET", url + "?size=0", null).status()).isEqualTo(400);
        assertThat(alice.request("GET", url + "/" + secondId, null).status()).isEqualTo(404);
        JsonNode detail = carol.request("GET", url + "/" + secondId, null).data();
        assertThat(detail.path("fileName").asText()).isEqualTo(name);
        assertThat(detail.path("projectName").asText()).startsWith("第二集");
        assertThat(detail.path("uploader").asText()).isEqualTo(carolName);
        assertThat(detail.path("uploadedAt").asText()).isNotEmpty();
        assertThat(detail.path("width").asInt()).isEqualTo(57);
        assertThat(detail.path("height").asInt()).isEqualTo(38);
        assertThat(detail.path("sizeBytes").asLong()).isEqualTo(image.length);
        assertThat(detail.path("mimeType").asText()).isEqualTo("image/png");
        assertThat(detail.toString()).doesNotContain("generation", "objectKey", "prompt", "model", "taskId");
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + second + "/members/" + carolId,
                null).status()).isEqualTo(200);
        JsonNode remaining = carol.request("GET", url + "?size=1", null).data();
        assertThat(remaining.path("items").get(0).path("id").asText()).isEqualTo(firstId);
        assertThat(remaining.path("total").asLong()).isEqualTo(first.data().path("total").asLong() - 1);
        assertThat(carol.request("GET", url + "/" + secondId, null).status()).isEqualTo(404);
        assertThat(carol.request("GET", url + "?projectId=" + second, null).status()).isEqualTo(403);
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + secondId + "/raw", null, null));
    }

    @Test
    void audioDetailsIncludeMeasuredDurationAndSampleRate() throws Exception {
        long project = createProject(dave, "收音");
        byte[] audio = java.nio.ByteBuffer.allocate(8044).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes()).putInt(8036).put("WAVEfmt ".getBytes()).putInt(16)
                .putShort((short) 1).putShort((short) 1).putInt(8000).putInt(8000)
                .putShort((short) 1).putShort((short) 8).put("data".getBytes()).putInt(8000).array();
        var request = Map.of("scope", "project", "projectId", project, "fileName", "采样.wav",
                "mimeType", "audio/wav", "sizeBytes", audio.length);
        var session = dave.request("POST", "/api/asset-library/my-uploads", request);
        assertThat(session.status()).as(session.raw()).isEqualTo(200);
        assertOk(send(null, "PUT", session.dataText("uploadUrl"), audio, "audio/wav"));
        var completed = dave.request("POST", "/api/asset-library/uploads/" + session.dataText("uploadId")
                + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        var detail = dave.request("GET", "/api/asset-library/my-uploads/" + completed.dataText("id"), null);
        assertThat(detail.data().path("durationMs").asInt()).isEqualTo(1000);
        assertThat(detail.data().path("sampleRateHz").asInt()).isEqualTo(8000);
    }

    private static final String SAVED = "/api/asset-library/saved";

    @Test
    void personalMediaSurvivesRevocationAndDeletionOfOriginals() throws Exception {
        long first = createProject(alice, "来源甲");
        long second = createProject(alice, "来源乙");
        addMember(alice, first, carolName, "editor");
        addMember(alice, second, carolName, "editor");
        byte[] image = png(50, 30, Color.GREEN);
        var one = privateUpload(carol, first, "海岸.png", image);
        var two = privateUpload(carol, second, "海岸.png", image);
        String folder = createFolder(carol, "personal", null, "外景-" + marker());
        String list = SAVED + "?folderId=" + folder;
        var before = carol.request("GET", list, null);
        assertThat(before.status()).as(before.raw()).isEqualTo(200);
        assertThat(before.data().path("total").asLong()).isZero();
        var batch = Map.of("folderId", folder, "idempotencyKey", marker(), "sources", List.of(
                Map.of("id", one.get("id"), "version", one.get("version"), "name", "海岸.png"),
                Map.of("id", two.get("id"), "version", two.get("version"), "name", "夕阳.png")));
        var saved = carol.request("POST", SAVED, batch);
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        String id = saved.data().get(0).path("id").asText();
        String sunset = saved.data().get(1).path("id").asText();
        assertThat(id).isNotEqualTo(one.get("id").asText());
        assertThat(carol.request("POST", SAVED, batch).data()).isEqualTo(saved.data());
        assertThat(carol.request("GET", list, null).data().path("total").asLong()).isEqualTo(2);
        assertOk(confirmedDelete(carol, one.get("id").asText()));
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + second + "/members/" + carolId,
                null).status()).isEqualTo(200);
        for (String copy : List.of(id, sunset)) {
            var detail = carol.request("GET", SAVED + "/" + copy, null).data();
            assertThat(detail.path("fileName").asText()).isEqualTo("海岸.png");
            assertThat(detail.path("folderId").asText()).isEqualTo(folder);
            assertThat(detail.path("savedAt").asText()).isNotBlank();
            assertThat(detail.path("width").asInt()).isEqualTo(50);
            assertThat(detail.path("height").asInt()).isEqualTo(30);
            assertThat(detail.path("sizeBytes").asLong()).isEqualTo(image.length);
            assertThat(detail.toString()).doesNotContain("objectKey", "projectId", "sourceAssetId");
            String item = "/api/asset-library/assets/" + copy;
            assertBytesEqual(api(carol, "GET", item + "/raw", null, null).body(), image);
            assertThat(alice.request("GET", SAVED + "/" + copy, null).status()).isEqualTo(404);
            assertThat(api(alice, "GET", item + "/raw", null, null).status()).isEqualTo(404);
            assertThat(alice.request("POST", item + "/delete-confirmation", null).status()).isEqualTo(404);
            assertThat(alice.request("PATCH", item, Map.of("name", "覆盖", "expectedVersion", 1)).status()).isEqualTo(404);
        }
        String path = "/api/asset-library/assets/" + sunset;
        assertThat(carol.request("PATCH", path, Map.of("expectedVersion", 1, "name", "海岸.png")).status())
                .isEqualTo(409);
        var move = Map.of("expectedVersion", 1, "name", "傍晚.png", "folderId", "root");
        assertThat(carol.request("PATCH", path, move).status()).isEqualTo(200);
        assertThat(carol.request("PATCH", path, move).status()).isEqualTo(409);
        assertThat(carol.request("GET", list, null).data().path("total").asLong()).isOne();
        var moved = carol.request("GET", SAVED + "/" + sunset, null).data();
        assertThat(moved.path("displayName").asText()).isEqualTo("傍晚.png");
        assertThat(moved.path("fileName").asText()).isEqualTo("海岸.png");
        assertThat(moved.get("savedAt")).isEqualTo(saved.data().get(1).get("savedAt"));
    }

    @Test
    void personalSaveRejectsForgedReferencesAndRollsBackTheWholeBatch() throws Exception {
        long project = createProject(alice, "个人批量保存");
        addMember(alice, project, bobName, "manager");
        byte[] bytes = png(12, 12, Color.GRAY);
        var mine = privateUpload(bob, project, "窗.png", bytes);
        var other = privateUpload(alice, project, "海.png", bytes);
        String folder = createFolder(bob, "personal", null, "待选-" + marker());
        var source = Map.of("id", mine.get("id"), "version", mine.get("version"), "name", "窗.png");
        var forbidden = Map.of("id", other.get("id"), "version", other.get("version"), "name", "海.png");
        String key = java.util.UUID.randomUUID().toString();
        assertThat(alice.request("GET", SAVED + "?folderId=" + folder, null).status()).isEqualTo(404);
        assertThat(alice.request("POST", SAVED, Map.of("idempotencyKey", key, "folderId", folder,
                "sources", List.of(forbidden))).status()).isEqualTo(404);
        assertThat(bob.request("POST", SAVED, Map.of("idempotencyKey", key, "folderId", folder,
                "sources", List.of(source, forbidden))).status()).isEqualTo(404);
        assertThat(bob.request("POST", SAVED, Map.of("idempotencyKey", key, "folderId", folder,
                "sources", List.of(Map.of("id", mine.get("id"), "version", 42, "name", "窗.png")))).status())
                .isEqualTo(409);
        assertThat(bob.request("POST", SAVED, Map.of("idempotencyKey", key, "folderId", folder,
                "sources", List.of(Map.of("id", mine.get("id"), "version", mine.get("version"), "name", "窗.png",
                        "objectKey", "other/file")))).status()).isEqualTo(400);
        assertThat(bob.request("GET", SAVED + "?folderId=" + folder, null).data().path("total").asInt()).isZero();
        var request = Map.of("idempotencyKey", key, "folderId", folder, "sources", List.of(source));
        var response = bob.request("POST", SAVED, request);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        String id = response.data().get(0).path("id").asText();
        assertThat(alice.request("POST", "/api/asset-library/assets/" + id + "/content-updates",
                Map.of("expectedVersion", 1, "fileName", "窗.png", "mimeType", "image/png", "sizeBytes", bytes.length))
                .status()).isEqualTo(404);
        assertThat(bob.request("POST", SAVED, Map.of("idempotencyKey", key, "sources", List.of(source)))
                .status()).isEqualTo(409);
        assertOk(confirmedDelete(bob, id));
        assertThat(bob.request("POST", SAVED, request).status()).isNotEqualTo(200);
        assertThat(bob.request("GET", SAVED + "?folderId=" + folder, null).data().path("total").asInt()).isZero();
        assertBytesEqual(api(bob, "GET", "/api/asset-library/assets/" + mine.get("id").asText() + "/raw", null, null)
                .body(), bytes);
    }

    private static final String PLACEMENTS = "/api/asset-library/placements";

    @Test
    void retiredPlacementInputsAndSubjectSelectorsAreRejectedWithoutCreatingFiles() throws Exception {
        long project = createProject(alice, "拒绝退役选材");
        var params = new LinkedHashMap<String, Object>(Map.of("create", true, "projectId", project,
                "path", "retired.json", "idempotencyKey", marker(), "sources", List.of()));
        for (String key : List.of("subjectEdit", "savedSubject", "editorId", "draft")) {
            params.put(key, Map.of("id", java.util.UUID.randomUUID().toString(), "version", 1));
            var rejected = alice.request("POST", PLACEMENTS + "/prepare", params);
            assertThat(rejected.status()).as(key).isEqualTo(400);
            assertThat(rejected.errorCode()).isEqualTo("UNSUPPORTED_FIELD");
            assertThat(rejected.dataText("field")).isEqualTo(key);
            params.remove(key);
        }
        assertThat(alice.request("GET", "/api/asset-library/generation-history?subjectId=s", null).errorCode())
                .isEqualTo("UNSUPPORTED_FIELD");
        assertThat(alice.request("GET", "/api/workspaces/files/stat?projectId=" + project + "&path=retired.json", null)
                .status()).isEqualTo(404);
    }

    private JsonNode projectCard(TestHttp actor, long project) throws Exception {
        var response = actor.request("GET", "/api/workspaces/projects", null);
        assertThat(response.status()).isEqualTo(200);
        for (var item : response.data()) {
            if (item.path("id").asLong() == project) return item;
        }
        return null;
    }

    @Test
    void assistantPlacesOnlyTheNamedMediaOrAnApprovedProposal() throws Exception {
        long project = createProject(alice, "代放");
        String workspace = "logical://project/" + project + "/workspace";
        String user = Long.toString(aliceId);
        var one = privateUpload(alice, project, "代放月台.png", png(20, 18, Color.BLUE));
        var two = privateUpload(alice, project, "代放灯塔.png", png(21, 18, Color.RED));
        var doc = Map.of("toonflowCanvas", true, "nodes", List.of(), "edges", List.of(),
                "viewport", Map.of("x", 0, "y", 0, "zoom", 1));
        var created = alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(doc));
        assertThat(created.status()).isEqualTo(200);
        var bridge = new CanvasCallBridge(Duration.ofSeconds(5));
        var questions = new UserQuestionBridge(Duration.ofSeconds(5));
        var revision = new java.util.concurrent.atomic.AtomicReference<>("1");
        var answers = new java.util.ArrayDeque<>(List.of("取消", "确认分享并添加"));
        try (var canvas = bridge.openSession(user, workspace, event -> {
            Object response = switch (event.name()) {
                case "prepareComposition" -> Map.of("fileId", created.dataText("id"), "revision", revision.get());
                case "canvasCommitted" -> {
                    assertThat(event.args().get("expected")).isEqualTo(revision.get());
                    revision.set(event.args().get("committed").toString());
                    yield revision.get();
                }
                default -> throw new AssertionError(event.name());
            };
            bridge.finishCall(user, workspace, event.callId(), response, null);
        }); var dialog = questions.openSession(user, workspace, event -> {
            if (event.question().contains("请选择要放入")) {
                var selected = event.options().stream().filter(option -> option.contains("重名来源")).findFirst().orElseThrow();
                questions.answerQuestion(user, workspace, event.callId(), new QuestionAnswerInput(selected, null, false, false));
                return;
            }
            assertThat(event.question()).contains("我上传的", "代放灯塔", "book.json", "项目全体成员");
            if ("4".equals(revision.get())) assertThat(event.question()).contains("代放月台", "替换当前结果");
            questions.answerQuestion(user, workspace, event.callId(), new QuestionAnswerInput(answers.remove(), null, false, false));
        })) {
            java.util.function.Function<String, CanvasPlacementToolkit> tool = text -> {
                var policy = ConversationPolicy.forMessage(() -> "autonomous", null, text,
                        new java.util.concurrent.CompletableFuture<>(), () -> {});
                var ctx = AgentToolContext.builder(aliceId, workspace).projectId(project).policy(policy)
                        .initialCanvasId("book.json").canvasSession(canvas).questionSession(dialog)
                        .activeToolCallIdSupplier(() -> "place").searchGrant(new AssetSearchScope(true,
                                AssetSearchScope.Range.ASK, AssetSearchScope.Range.PROJECT, false)).build();
                return new CanvasPlacementToolkit(ctx, bean(WorkspaceFileService.class), bean(AssistantAssetSearch.class),
                        bean(CanvasPlacementService.class), MAPPER);
            };
            var direct = tool.apply("把我上传的代放月台这张图片放到当前画布");
            String other = two.path("id").asText();
            assertThatThrownBy(() -> direct.place(other, 1L)).isInstanceOf(IllegalArgumentException.class);
            assertThat(direct.place(null, null)).containsEntry("revision", "2");
            assertThatThrownBy(() -> direct.place(null, null)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> tool.apply("找一下我上传的代放月台").place(other, 1L))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(answers).hasSize(2);
            assertThat(tool.apply("挑张图片放入画布").place(other, 1L)).containsEntry("cancelled", true);
            assertThat(revision.get()).isEqualTo("2");
            assertThat(tool.apply("挑张图片放入画布").place(other, 1L)).containsEntry("revision", "3");
            assertThat(answers).isEmpty();
            var saved = api(alice, "GET", "/api/workspaces/files/read?projectId=" + project + "&path=book.json", null, null).json();
            assertThat(saved.path("nodes")).hasSize(2);
            assertThat(saved.at("/nodes/0/data/label").asText()).isEqualTo("代放月台");
            assertThat(saved.at("/nodes/1/data/label").asText()).isEqualTo("代放灯塔");
            assertThat(saved.toString()).doesNotContain(one.path("id").asText(), other);
            var copy = alice.request("POST", SAVED, Map.of("idempotencyKey", marker(), "folderId", "root", "sources",
                    List.of(Map.of("id", two.get("id"), "version", two.get("version"), "name", "夏禾.png"))));
            assertThat(copy.status()).as(copy.raw()).isEqualTo(200);
            assertThat(tool.apply("用我保存的夏禾替换当前画布的「代放月台」节点").place(null, null))
                    .containsEntry("revision", "4")
                    .containsEntry("nodeIds", List.of(saved.at("/nodes/0/id").asText()));
            var another = createProject(alice, "重名来源");
            privateUpload(alice, another, "代放月台.png", png(22, 18, Color.GREEN));
            answers.add("确认分享并添加");
            assertThat(tool.apply("帮我挑张合适的女主图放到当前画布的「代放月台」节点").place(other, 1L))
                    .containsEntry("revision", "5")
                    .containsEntry("nodeIds", List.of(saved.at("/nodes/0/id").asText()));
            assertThat(tool.apply("把我上传的代放月台放到当前画布").place(null, null))
                    .containsEntry("revision", "6");
        }
    }

    @Test
    void placementFillsOnlyTheChosenNodeWithABoundResult() throws Exception {
        long project = createProject(alice, "绑定上传结果");
        var upload = privateUpload(alice, project, "海.png", png(17, 18, Color.GREEN));
        var cases = MAPPER.readTree(java.nio.file.Path.of("../../docs/api/122/canvas.json").toFile());
        var document = MAPPER.readTree(cases.at("/save/request/body").asText());
        for (var node : document.path("nodes")) ((ObjectNode) node.path("data")).remove(List.of("outputs", "textPath"));
        ((ObjectNode) document.at("/nodes/1/data")).put("prompt", "海面日出").putObject("parameters").put("seed", 17);
        var created = alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(document));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        var prepare = new LinkedHashMap<String, Object>(Map.of("projectId", project, "path", "book.json", "create", false,
                "idempotencyKey", marker(), "sources", List.of(Map.of("id", upload.path("id").textValue(), "version", 1)),
                "expectedFileId", created.dataText("id"), "expectedRevision", "1", "targetNodeId", "img"));
        var plan = alice.request("POST", PLACEMENTS + "/prepare", prepare);
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        assertThat(plan.data().path("sharing").asBoolean()).isTrue();
        var result = alice.request("POST", PLACEMENTS, Map.of("token", plan.dataText("token"), "confirm", true));
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        assertThat(result.data().path("nodeIds")).isEqualTo(MAPPER.createArrayNode().add("img"));
        String read = "/api/workspaces/files/read?projectId=" + project + "&path=book.json";
        var placed = api(alice, "GET", read, null, null).json();
        var output = placed.at("/nodes/1/data/outputs/image/value");
        assertThat(output.path("resultId").textValue()).isNotBlank().isNotEqualTo(upload.path("id").textValue());
        assertThat(output.path("version").asLong()).isPositive();
        assertThat(output.path("url").textValue()).isEqualTo("assets/canvas-media/" + output.path("resultId").textValue());
        ((ObjectNode) document.at("/nodes/1/data")).set("outputs", placed.at("/nodes/1/data/outputs"));
        assertThat(placed).isEqualTo(document);
        String write = CanvasFiles.writeUrl(alice, project, "book.json");
        for (String key : List.of("version", "mimeType", "resultId", "url")) {
            JsonNode forged = placed.deepCopy();
            var value = (ObjectNode) forged.at("/nodes/1/data/outputs/image/value");
            if ("version".equals(key)) value.put(key, 7);
            else value.put(key, "image/gif");
            assertThat(alice.putBytes(write, MAPPER.writeValueAsBytes(forged)).status()).as(key).isIn(400, 409);
        }
        var foreign = CanvasFiles.writeUrl(alice, project, "bad.json");
        assertThat(alice.putBytes(foreign, MAPPER.writeValueAsBytes(document)).status()).isIn(400, 409);
        prepare.put("expectedRevision", result.dataText("revision"));
        prepare.put("targetNodeId", "song");
        prepare.put("idempotencyKey", marker());
        assertThat(alice.request("POST", PLACEMENTS + "/prepare", prepare).errorCode()).isEqualTo("INVALID_TARGET");
        prepare.put("targetNodeId", "img");
        prepare.remove("create");
        assertThat(alice.request("POST", PLACEMENTS + "/prepare", prepare).errorCode()).isEqualTo("INVALID_TARGET");
        prepare.put("create", false);
        prepare.put("sources", List.of(Map.of("id", upload.path("id").textValue(), "version", 1.1)));
        assertThat(alice.request("POST", PLACEMENTS + "/prepare", prepare).status()).isEqualTo(400);
        assertThat(api(alice, "GET", read, null, null).json()).isEqualTo(placed);

        // 同一素材主动再次放入也要使旧任务失效。旧令牌不能把删除的目标变成新节点。
        ((ObjectNode) placed.at("/nodes/1/data")).putObject("generation").put("owner", aliceId).put("key", "prior");
        var marked = alice.putBytes(write, MAPPER.writeValueAsBytes(placed));
        assertThat(marked.status()).as(marked.raw()).isEqualTo(200);
        var again = CanvasFiles.place(alice, project, "book.json", "img", upload);
        var reloaded = api(alice, "GET", read, null, null).json();
        assertThat(reloaded.at("/nodes/1/data").has("generation")).isFalse();
        assertThat(reloaded.at("/nodes/1/data/outputs/image/value/resultId")).isNotEqualTo(output.path("resultId"));
        // 替换已有结果后，保留本节点的设置、下游两次提及和共用连线。
        ((ObjectNode) document.at("/nodes/1/data")).set("outputs", reloaded.at("/nodes/1/data/outputs"));
        assertThat(reloaded).isEqualTo(document);
        prepare.put("sources", List.of(Map.of("id", upload.path("id").textValue(), "version", 1)));
        prepare.put("expectedRevision", again.dataText("revision"));
        prepare.put("idempotencyKey", marker());
        var pending = alice.request("POST", PLACEMENTS + "/prepare", prepare);
        assertThat(pending.status()).as(pending.raw()).isEqualTo(200);
        ((ArrayNode) reloaded.path("nodes")).removeAll();
        ((ArrayNode) reloaded.path("edges")).removeAll();
        var cleared = alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(reloaded));
        assertThat(cleared.status()).as(cleared.raw()).isEqualTo(200);
        var missing = alice.request("POST", PLACEMENTS, Map.of("token", pending.dataText("token"), "confirm", true));
        var expected = MAPPER.readTree(java.nio.file.Path.of("../../docs/api/122/history.json").toFile());
        assertThat(missing.status()).isEqualTo(expected.at("/targetMissing/response/status").asInt());
        assertThat(missing.errorCode()).isEqualTo(expected.at("/targetMissing/response/body/data/code").textValue());
        assertThat(api(alice, "GET", read, null, null).json()).isEqualTo(reloaded);
    }

    @Test
    void placementResultCanBeSavedPrivatelyOnlyByCurrentMembers() throws Exception {
        long project = createProject(alice, "保存画布作品");
        addMember(alice, project, bobName, "editor");
        byte[] bytes = png(19, 22, Color.RED);
        var upload = privateUpload(alice, project, "红花.png", bytes);
        var history = MAPPER.readTree(java.nio.file.Path.of("../../docs/api/122/history.json").toFile());
        var prepare = history.at("/prepare/request");
        var request = (ObjectNode) prepare.path("body");
        request.remove(List.of("expectedFileId", "expectedRevision"));
        request.put("projectId", project).put("create", true);
        ((ObjectNode) request.at("/sources/0")).put("id", upload.path("id").textValue());
        var plan = alice.request("POST", prepare.path("url").textValue(), request);
        var commit = history.at("/confirm/request");
        var result = alice.request("POST", commit.path("url").textValue(),
                ((ObjectNode) commit.path("body")).put("token", plan.dataText("token")));
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        var file = bob.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=book.json&snapshot=true", null);
        var node = MAPPER.readTree(file.dataText("text")).at("/nodes/0");
        var output = node.at("/data/outputs/image/value");
        var sample = history.at("/saveFromCanvas/request");
        var body = (ObjectNode) sample.path("body");
        ((ObjectNode) body.path("canvas")).put("projectId", project).put("fileId", file.dataText("fileId"))
                .put("revision", result.dataText("revision"));
        body.put("nodeId", node.path("id").textValue()).put("resultId", output.path("resultId").textValue());
        String url = sample.path("url").textValue();
        assertThat(bob.request("POST", url, body.deepCopy().put("version", 1.5)).status()).isEqualTo(400);
        assertThat(bob.request("POST", url, body.deepCopy().put("url", "untrusted")).errorCode())
                .isEqualTo("UNSUPPORTED_FIELD");
        var saved = bob.request("POST", url, body);
        assertThat(saved.status()).as(saved.raw()).isEqualTo(history.at("/saveFromCanvas/response/status").asInt());
        assertThat(saved.dataText("displayName")).isEqualTo("红花");
        assertThat(saved.data().path("folderId").isNull()).isTrue();
        assertThat(saved.data().path("width").asInt()).isEqualTo(19);
        assertThat(bob.request("POST", url, body).data()).isEqualTo(saved.data());
        var forged = body.deepCopy().put("version", 7).put("idempotencyKey", marker());
        assertThat(bob.request("POST", url, forged).errorCode()).isEqualTo("RESULT_VERSION_CONFLICT");
        String raw = "/api/asset-library/assets/" + saved.dataText("id") + "/raw";
        assertThat(api(alice, "GET", raw, null, null).status()).isEqualTo(404);
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + project + "/members/" + bobId, null)
                .status()).isEqualTo(200);
        assertThat(bob.request("POST", url, body).status()).isEqualTo(403);
        assertThat(CanvasFiles.remove(alice, project, "book.json").status()).isEqualTo(200);
        assertOk(confirmedDelete(alice, upload.path("id").textValue()));
        assertBytesEqual(api(bob, "GET", raw, null, null).body(), bytes);
    }

    @Test
    void placementMayBeCopiedOnlyFromACurrentNodeAndUndoKeepsOtherCopies() throws Exception {
        long project = createProject(alice, "独立复制");
        byte[] original = png(19, 11, Color.ORANGE);
        var upload = privateUpload(alice, project, "落日.png", original);
        var plan = alice.request("POST", PLACEMENTS + "/prepare", Map.of("create", true, "path", "book.json",
                "projectId", project, "idempotencyKey", marker(),
                "sources", List.of(Map.of("id", upload.path("id").textValue(), "version", 1))));
        var placed = alice.request("POST", PLACEMENTS, Map.of("token", plan.dataText("token"), "confirm", true));
        assertThat(placed.status()).as(placed.raw()).isEqualTo(200);
        var history = MAPPER.readTree(java.nio.file.Path.of("../../docs/api/122/history.json").toFile());
        var copy = history.at("/copyMedia/request");
        var snapshot = alice.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=book.json&snapshot=true", null);
        String write = copy.path("url").asText().replace("projectId=8", "projectId=" + project)
                .replace("canvas-id", snapshot.dataText("fileId")).replace("Revision=11", "Revision=" + placed.dataText("revision"));
        var doc = MAPPER.readTree(snapshot.dataText("text"));
        var nodes = (ArrayNode) doc.path("nodes");
        var first = (ObjectNode) nodes.get(0);
        var clone = first.deepCopy().put("id", "copy");
        clone.withObjectProperty("data").put("label", "落日副本");
        nodes.add(clone);
        clone.withObjectProperty("data").putObject("generation").put("owner", aliceId).put("key", "fake-1");
        assertThat(alice.putBytes(write, MAPPER.writeValueAsBytes(doc)).status()).isIn(400, 409);
        clone.withObjectProperty("data").remove("generation");
        var copied = alice.putBytes(write, MAPPER.writeValueAsBytes(doc));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(history.at("/copyMedia/response/status").asInt());
        nodes.remove(0);
        var removed = alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(doc));
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertOk(confirmedDelete(alice, upload.path("id").textValue()));
        var url = first.at("/data/outputs/image/value/url").textValue();
        assertBytesEqual(api(alice, "GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + url, null, null)
                .body(), original);
        nodes.add(first);
        assertThat(alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(doc))
                .status()).isEqualTo(200);
        nodes.removeAll();
        assertThat(alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(doc))
                .status()).isEqualTo(200);
        nodes.add(clone.deepCopy().put("id", "unbound"));
        assertThat(alice.putBytes(CanvasFiles.writeUrl(alice, project, "book.json"), MAPPER.writeValueAsBytes(doc))
                .status()).isIn(400, 409);
    }

    @Test
    void placementRequiresConfirmationAndRetainsIndependentContent() throws Exception {
        long source = createProject(alice, "个人素材");
        long target = createProject(alice, "第二集");
        addMember(alice, target, bobName, "editor");
        byte[] bytes = png(27, 18, Color.GREEN);
        JsonNode upload = privateUpload(alice, source, "夏禾.png", bytes);
        JsonNode empty = projectCard(alice, source);
        assertThat(empty.path("canvasCount").asLong(-1)).isZero();
        assertThat(empty.hasNonNull("cover")).isFalse();
        String id = upload.path("id").asText();
        Map<String, Object> request = Map.of("projectId", target, "path", "new.json", "create", true,
                "idempotencyKey", marker(), "sources", List.of(Map.of("id", id, "version", 1)));
        assertThat(bob.request("POST", PLACEMENTS + "/prepare", request).status()).isEqualTo(404);
        var plan = alice.request("POST", PLACEMENTS + "/prepare", request);
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        assertThat(plan.data().path("projectName").asText()).startsWith("第二集");
        assertThat(plan.data().path("memberCount").asLong()).isEqualTo(2);
        assertThat(plan.data().path("sharing").asBoolean()).isTrue();
        Map<String, Object> commit = Map.of("token", plan.dataText("token"), "confirm", true);
        assertThat(bob.request("POST", PLACEMENTS, commit).status()).isEqualTo(404);
        assertThat(alice.request("POST", PLACEMENTS, Map.of("token", plan.dataText("token"))).status()).isEqualTo(400);
        String path = "/api/workspaces/files/read?projectId=" + target + "&path=";
        assertThat(api(alice, "GET", path + "new.json", null, null).status()).isEqualTo(404);
        var result = alice.request("POST", PLACEMENTS, commit);
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        assertThat(alice.request("POST", PLACEMENTS, commit).data()).isEqualTo(result.data());
        JsonNode canvas = api(bob, "GET", path + "new.json", null, null).json();
        assertThat(canvas.path("nodes")).hasSize(1);
        assertThat(canvas.toString()).doesNotContain(id, "objectKey");
        JsonNode node = canvas.path("nodes").get(0);
        assertThat(node.at("/data/label").asText()).isEqualTo("夏禾");
        String url = node.at("/data/outputs/image/value/url").asText();
        JsonNode card = projectCard(bob, target);
        assertThat(card.path("canvasCount").asInt()).isOne();
        assertThat(card.at("/cover/kind").asText()).isEqualTo("canvas");
        assertThat("assets/canvas-media/" + card.at("/cover/id").asText()).isEqualTo(url);
        assertThat(card.toString()).doesNotContain(id, "objectKey");
        assertThat(projectCard(admin, target)).isNull();
        assertOk(confirmedDelete(alice, id));
        String coverUrl = path + url + "&expectedFileId=" + card.at("/cover/id").asText() + "&expectedRevision=1";
        assertBytesEqual(api(bob, "GET", coverUrl, null, null).body(), bytes);
        assertForbidden(api(admin, "GET", coverUrl, null, null));
        assertBytesEqual(api(bob, "GET", path + url, null, null).body(), bytes);
        assertForbidden(api(admin, "GET", path + url, null, null));
    }

    @Test
    void newCanvasPlacementRollsBackBothVersionsAndCanRetryTheSamePlan() throws Exception {
        long project = createProject(alice, "新建画布回滚");
        var upload = privateUpload(alice, project, "海.png", png(17, 18, Color.GREEN));
        var plan = alice.request("POST", PLACEMENTS + "/prepare", Map.of(
                "projectId", project, "path", "retry.json", "create", true, "idempotencyKey", marker(),
                "sources", List.of(Map.of("id", upload.path("id").asText(), "version", 1))));
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        var token = java.util.UUID.fromString(plan.dataText("token"));
        var confirmation = new CanvasPlacementService.Confirmation(token, true);
        var storage = bean(ObjectStorage.class);
        String prefix = "projects/" + project + "/files/";
        var before = storage.list(prefix);
        String stat = "/api/workspaces/files/stat?projectId=" + project + "&path=retry.json";

        // 只在本测试的隔离 Schema 拒绝第二版入库，第一版与两次对象上传均已发生。
        var db = bean(JdbcTemplate.class);
        db.execute("ALTER TABLE workspace_file_revision ADD CONSTRAINT reject_second_revision CHECK (revision <> 2) NOT VALID");
        try {
            var failure = alice.request("POST", PLACEMENTS, confirmation);
            assertThat(failure.errorCode()).as(failure.raw()).isEqualTo("FILE_WRITE_FAILED");
        } finally {
            db.execute("ALTER TABLE workspace_file_revision DROP CONSTRAINT reject_second_revision");
        }
        assertThat(alice.request("GET", stat, null).status()).isEqualTo(404);
        assertThat(storage.list(prefix)).containsExactlyInAnyOrderElementsOf(before);

        // 外层撤销必须同时撤销已写入的媒体、画布和幂等回执。
        var placements = bean(CanvasPlacementService.class);
        var rolledBack = new TransactionTemplate(bean(PlatformTransactionManager.class)).execute(status -> {
            try {
                var result = placements.commit(aliceId, confirmation);
                status.setRollbackOnly();
                return result;
            } catch (java.io.IOException ex) {
                throw new java.io.UncheckedIOException(ex);
            }
        });
        assertThat(alice.request("GET", stat, null).status()).isEqualTo(404);
        assertThat(storage.list(prefix)).containsExactlyInAnyOrderElementsOf(before);
        var saved = placements.commit(aliceId, confirmation);
        assertThat(saved.revision()).isEqualTo("2");
        assertThat(saved.nodeIds()).hasSize(1).doesNotContainAnyElementsOf(rolledBack.nodeIds());
        assertThat(placements.commit(aliceId, confirmation)).isEqualTo(saved);
        assertThat(alice.request("GET", stat, null).dataText("revision")).isEqualTo("2");
        assertThat(storage.list(prefix)).hasSize(before.size() + 2);
    }

    @Test
    void placementRejectsSameRevisionReplacementAndExpiryDuringCommit() throws Exception {
        long pid = createProject(alice, "放入身份和有效期");
        String id = privateUpload(alice, pid, "图.png", png(12, 12, Color.BLUE)).path("id").asText();
        String write = "/api/workspaces/files/write?projectId=" + pid + "&path=target.json";
        byte[] canvas = MAPPER.writeValueAsBytes(Map.of("toonflowCanvas", true, "nodes", List.of(), "edges", List.of(),
                "viewport", Map.of("x", 0, "y", 0, "zoom", 1)));
        var original = alice.putBytes(write, canvas);
        assertThat(CanvasFiles.remove(alice, pid, "target.json").status()).isEqualTo(200);
        var second = alice.putBytes(write, canvas);
        assertThat(second.dataText("id")).isNotEqualTo(original.dataText("id"));
        var request = new LinkedHashMap<String, Object>(Map.of("projectId", pid, "path", "target.json",
                "expectedRevision", original.dataText("revision"), "expectedFileId", original.dataText("id"),
                "idempotencyKey", marker(), "sources", List.of(Map.of("id", id, "version", 1))));
        assertThat(alice.request("POST", PLACEMENTS + "/prepare", request).status()).isEqualTo(409);
        request.put("expectedFileId", second.dataText("id"));
        var prepared = alice.request("POST", PLACEMENTS + "/prepare", request);
        assertThat(prepared.status()).as(prepared.raw()).isEqualTo(200);
        var token = java.util.UUID.fromString(prepared.dataText("token"));
        var jdbc = bean(org.springframework.jdbc.core.JdbcTemplate.class);
        jdbc.update("UPDATE canvas_placement SET expires_at=clock_timestamp()+interval '1 second' WHERE token=?", token);
        try (var lock = remoteInstance().open();
             var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            lock.setAutoCommit(false);
            try (var set = lock.createStatement()) {
                set.execute("SET LOCAL search_path TO " + schema);
            }
            try (var ps = lock.prepareStatement("SELECT 1 FROM workspace_project WHERE id=? FOR UPDATE")) {
                ps.setLong(1, pid);
                ps.execute();
            }
            var commit = executor.submit(() -> alice.request("POST", PLACEMENTS, Map.of("token", token, "confirm", true)));
            Thread.sleep(1300);
            lock.rollback();
            assertThat(commit.get().status()).isEqualTo(409);
        }
        assertThat(alice.request("GET", write.replace("/write?", "/stat?"), null).dataText("revision")).isEqualTo("1");
    }

    @Test
    void placementSerializesConcurrentNamesAndProtectsExistingEdits() throws Exception {
        long project = createProject(alice, "并发放入");
        byte[] bytes = png(37, 28, Color.MAGENTA);
        String id = privateUpload(alice, project, "夏禾.png", bytes).path("id").asText();
        var source = Map.of("id", id, "version", 1);
        String read = "/api/workspaces/files/read?projectId=" + project + "&path=scene.json";

        var initial = Map.of("projectId", project, "path", "scene.json", "create", true,
                "idempotencyKey", marker(), "sources", List.of(source));
        var prepared = alice.request("POST", PLACEMENTS + "/prepare", initial);
        assertThat(prepared.status()).as(prepared.raw()).isEqualTo(200);
        assertThat(alice.request("POST", PLACEMENTS + "/prepare", initial).data()).isEqualTo(prepared.data());
        var changed = new LinkedHashMap<String, Object>(initial);
        changed.put("path", "other.json");
        assertThat(alice.request("POST", PLACEMENTS + "/prepare", changed).status()).isEqualTo(409);
        var first = alice.request("POST", PLACEMENTS, Map.of("token", prepared.dataText("token"), "confirm", true));
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        var next = new LinkedHashMap<String, Object>(initial);
        next.put("create", false);
        next.put("idempotencyKey", marker());
        next.put("expectedFileId", alice.request("GET", read.replace("/read?", "/stat?"), null).dataText("id"));
        next.put("expectedRevision", first.dataText("revision"));
        var stale = alice.request("POST", PLACEMENTS + "/prepare", next);
        assertThat(stale.status()).isEqualTo(200);
        next.put("idempotencyKey", marker());
        var second = alice.request("POST", PLACEMENTS + "/prepare", next);
        next.put("idempotencyKey", marker());
        var third = alice.request("POST", PLACEMENTS + "/prepare", next);
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = List.of(second, third, second).stream().map(plan -> executor.submit(() ->
                    alice.request("POST", PLACEMENTS, Map.of("token", plan.dataText("token"), "confirm", true)))).toList();
            var a = futures.get(0).get();
            var b = futures.get(1).get();
            assertThat(List.of(a.status(), b.status())).containsExactlyInAnyOrder(200, 409);
            assertThat(futures.get(2).get().status()).isEqualTo(a.status());
            assertThat(futures.get(2).get().data()).isEqualTo(a.data());
            next.put("expectedRevision", (a.status() == 200 ? a : b).dataText("revision"));
        }
        next.put("idempotencyKey", marker());
        var retry = alice.request("POST", PLACEMENTS + "/prepare", next);
        assertThat(alice.request("POST", PLACEMENTS, Map.of("token", retry.dataText("token"), "confirm", true))
                .status()).isEqualTo(200);
        assertThat(alice.request("POST", PLACEMENTS, Map.of("token", stale.dataText("token"), "confirm", true))
                .status()).isEqualTo(409);
        JsonNode document = api(alice, "GET", read, null, null).json();
        assertThat(document.path("nodes")).hasSize(3);
        assertThat(document.at("/nodes/0/data/label").asText()).isEqualTo("夏禾");
        assertThat(document.at("/nodes/1/data/label").asText()).isEqualTo("夏禾 1");
        assertThat(document.at("/nodes/2/data/label").asText()).isEqualTo("夏禾 2");
        String media = document.at("/nodes/0/data/outputs/image/value/url").asText();
        assertThat(document.at("/nodes/1/data/outputs/image/value/url").asText()).isNotEqualTo(media);
        String write = CanvasFiles.writeUrl(alice, project, "scene.json");
        var duplicate = document.toString().replace("夏禾 1", "夏禾").replaceFirst("imageNode", "textNode");
        assertThat(api(alice, "PUT", write, duplicate.getBytes(StandardCharsets.UTF_8), "application/octet-stream")
                .status()).isEqualTo(400);
        var forged = document.toString().replace(media, "assets/canvas-media/" + java.util.UUID.randomUUID());
        assertThat(api(alice, "PUT", write, forged.getBytes(StandardCharsets.UTF_8), "application/octet-stream")
                .status()).isEqualTo(400);
        assertThat(api(alice, "GET", read, null, null).json()).isEqualTo(document);
        assertThat(CanvasFiles.duplicate(alice, project, "scene.json", "copy.json").status()).isEqualTo(200);
        assertThat(CanvasFiles.remove(alice, project, "scene.json").status()).isEqualTo(200);
        assertOk(confirmedDelete(alice, id));
        String url = "/api/workspaces/files/read?projectId=" + project + "&path=" + media;
        assertBytesEqual(api(alice, "GET", url, null, null).body(), bytes);
        assertThat(CanvasFiles.remove(alice, project, "copy.json").status()).isEqualTo(200);
        assertThat(api(alice, "GET", url, null, null).status()).isEqualTo(404);
    }

    @Test
    void placementRejectsChangedAudienceOrRevokedSourceAccess() throws Exception {
        long source = createProject(alice, "素材来源");
        addMember(alice, source, bobName, "editor");
        long target = createProject(bob, "故事板");
        String id = privateUpload(bob, source, "林川.png", png(40, 23, Color.BLUE)).path("id").asText();
        var request = new LinkedHashMap<String, Object>();
        request.put("projectId", target);
        request.put("path", "test.json");
        request.put("create", true);
        request.put("idempotencyKey", marker());
        request.put("sources", List.of(Map.of("id", id, "version", 2)));
        assertThat(bob.request("POST", PLACEMENTS + "/prepare", request).status()).isEqualTo(409);
        request.put("sources", List.of(Map.of("id", id, "version", 1)));
        var plan = bob.request("POST", PLACEMENTS + "/prepare", request);
        addMember(bob, target, carolName, "manager");
        assertThat(bob.request("POST", PLACEMENTS, Map.of("token", plan.dataText("token"), "confirm", true))
                .status()).isEqualTo(409);
        request.put("idempotencyKey", marker());
        var next = bob.request("POST", PLACEMENTS + "/prepare", request);
        assertThat(alice.request("DELETE", "/api/workspaces/projects/" + source + "/members/" + bobId,
                null).status()).isEqualTo(200);
        assertThat(bob.request("POST", PLACEMENTS, Map.of("token", next.dataText("token"), "confirm", true))
                .status()).isEqualTo(403);
        assertThat(bob.request("GET", "/api/workspaces/files/stat?projectId=" + target + "&path=test.json",
                null).status()).isEqualTo(404);
    }

    private JsonNode privateUpload(TestHttp actor, long projectId, String name, byte[] bytes) throws Exception {
        var request = Map.of("scope", "project", "projectId", projectId, "fileName", name, "mimeType", "image/png",
                "sizeBytes", bytes.length, "idempotencyKey", java.util.UUID.randomUUID().toString());
        TestHttp.Response response = actor.request("POST", "/api/asset-library/my-uploads", request);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        JsonNode session = response.data();
        String path = "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete";
        assertThat(actor.request("POST", path, null).status()).isEqualTo(409);
        assertThat(actor.request("POST", "/api/asset-library/my-uploads", request).dataText("uploadId"))
                .isEqualTo(session.path("uploadId").asText());
        assertThat(actor.request("POST", "/api/asset-library/uploads", request).status()).isEqualTo(409);
        assertOk(send(null, "PUT", session.path("uploadUrl").asText(), bytes, "image/png"));
        TestHttp.Response completed = actor.request("POST", path, null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        assertThat(actor.request("POST", path, null).dataText("id")).isEqualTo(completed.dataText("id"));
        return completed.data();
    }

    // ------------------------------------------------------------------ 用例 1：成员共享与个人/项目隔离

    @Test
    void projectImagesAreSharedBetweenMembersAndNeverLeakIntoPersonalOrOtherScopes() throws Exception {
        long p1 = createProject(alice, "共享项目一");
        long p2 = createProject(alice, "共享项目二");
        addMember(alice, p1, bobName, "editor");
        addMember(alice, p2, carolName, "editor");

        byte[] imageA = png(64, 48, new Color(30, 120, 220));
        JsonNode assetA = upload(alice, "project", p1, "共享主视觉-" + marker() + ".png", "image/png", imageA, "image/png");
        String assetAId = assetA.path("id").asText();
        JsonNode shared = projectCard(bob, p1);
        assertThat(shared.at("/cover/kind").asText()).isEqualTo("asset");
        assertThat(shared.at("/cover/id").asText()).isEqualTo(assetAId);
        assertThat(projectCard(carol, p1)).isNull();
        assertThat(assetA.path("scope").asText()).isEqualTo("project");
        assertThat(assetA.path("projectId").asLong()).isEqualTo(p1);
        assertThat(assetA.path("mediaType").asText()).isEqualTo("image");
        assertThat(assetA.path("hasThumbnail").asBoolean()).isTrue();
        assertThat(assetA.path("hasPreview").asBoolean()).isTrue();

        // 成员 B 能列出、检索、看详情
        HttpResult bobList = api(bob, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p1 + "&view=library&size=100", null, null);
        assertOk(bobList);
        assertThat(bobList.json().path("data").path("items").toString()).contains(assetAId);
        assertThat(bobList.json().path("data").path("total").asLong()).isGreaterThanOrEqualTo(1);

        HttpResult bobSearch = api(bob, "GET", "/api/asset-library/assets?scope=project&projectId=" + p1
                + "&view=library&size=100&q=" + q("共享主视觉-" + lastMarker), null, null);
        assertOk(bobSearch);
        assertThat(bobSearch.json().path("data").path("items").toString()).contains(assetAId);
        HttpResult bobMiss = api(bob, "GET", "/api/asset-library/assets?scope=project&projectId=" + p1
                + "&view=library&size=100&q=" + q("绝对不存在的关键词-zzz"), null, null);
        assertOk(bobMiss);
        assertThat(bobMiss.json().path("data").path("total").asLong()).isZero();

        HttpResult bobDetail = api(bob, "GET", "/api/asset-library/assets/" + assetAId, null, null);
        assertOk(bobDetail);
        assertThat(bobDetail.json().path("data").path("scope").asText()).isEqualTo("project");
        assertThat(bobDetail.json().path("data").path("projectId").asLong()).isEqualTo(p1);
        assertThat(bobDetail.json().path("data").path("origin").asText()).isEqualTo("upload");

        // 成员 B 取内容：302 预签名 + 同源 raw 中转；字节与上传内容一致
        assertBytesEqual(fetchSameOrigin(bob, "/api/asset-library/assets/" + assetAId + "/content"), imageA);
        HttpResult bobRaw = api(bob, "GET", "/api/asset-library/assets/" + assetAId + "/raw", null, null);
        assertOk(bobRaw);
        assertThat(bobRaw.body()).isEqualTo(imageA);
        assertThat(bobRaw.header("Content-Type")).startsWith("image/png");
        assertThat(bobRaw.header("Cache-Control")).contains("no-store");
        assertThat(bobRaw.header("X-Content-Type-Options")).isEqualTo("nosniff");

        // 成员 B 取缩略图与预览（302 → 预签名对象，真实为正图缩放产物）
        HttpResult thumb = followPresigned(bob, "/api/asset-library/assets/" + assetAId + "/thumbnail");
        assertThat(thumb.status()).isEqualTo(200);
        assertThat(isPng(thumb.body())).isTrue();
        HttpResult preview = followPresigned(bob, "/api/asset-library/assets/" + assetAId + "/preview");
        assertThat(preview.status()).isEqualTo(200);
        assertThat(isPng(preview.body())).isTrue();

        // 文本素材：成员 B 能取文本与 raw 字节
        String script = "项目共享剧本-" + marker() + "\n第二行台词";
        JsonNode textAsset = upload(alice, "project", p1, "共享剧本-" + marker() + ".txt", "text/plain",
                script.getBytes(StandardCharsets.UTF_8), "text/plain");
        String textId = textAsset.path("id").asText();
        assertThat(textAsset.path("mediaType").asText()).isEqualTo("text");
        HttpResult bobText = api(bob, "GET", "/api/asset-library/assets/" + textId + "/text", null, null);
        assertOk(bobText);
        assertThat(bobText.json().path("data").path("text").asText()).isEqualTo(script);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + textId + "/raw", null, null).body())
                .isEqualTo(script.getBytes(StandardCharsets.UTF_8));

        // 成员 B 上传项目图片 → 所有者 A 可查阅且字节一致
        byte[] imageB = png(40, 30, new Color(220, 150, 30));
        String imageBName = "成员B补充-" + marker() + ".png";
        JsonNode assetB = upload(bob, "project", p1, imageBName, "image/png", imageB, "image/png");
        String assetBId = assetB.path("id").asText();
        assertThat(assetB.path("projectId").asLong()).isEqualTo(p1);
        HttpResult aliceFindB = api(alice, "GET", "/api/asset-library/assets?scope=project&projectId=" + p1
                + "&view=library&size=100&q=" + q("成员B补充-" + lastMarker), null, null);
        assertOk(aliceFindB);
        assertThat(aliceFindB.json().path("data").path("items").toString()).contains(assetBId);
        assertBytesEqual(fetchSameOrigin(alice, "/api/asset-library/assets/" + assetBId + "/content"), imageB);
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + assetBId + "/raw", null, null).body())
                .isEqualTo(imageB);

        // 个人素材不会自动出现在项目；项目素材不会出现在个人
        byte[] bobPrivate = png(24, 24, new Color(90, 200, 90));
        String bobPrivateName = "B个人私藏-" + marker() + ".png";
        String bobPrivateId = upload(bob, "personal", null, bobPrivateName, "image/png", bobPrivate, "image/png")
                .path("id").asText();
        HttpResult aliceListP1 = api(alice, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p1 + "&view=library&size=100", null, null);
        assertOk(aliceListP1);
        assertThat(aliceListP1.json().path("data").path("items").toString())
                .contains(assetAId).contains(assetBId).doesNotContain(bobPrivateId);
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + bobPrivateId, null, null).status()).isEqualTo(404);
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + bobPrivateId + "/raw", null, null).status())
                .isEqualTo(404);
        assertThat(api(alice, "GET", "/api/asset-library/assets/" + bobPrivateId + "/content", null, null).status())
                .isEqualTo(404);
        assertThat(api(alice, "GET",
                "/api/asset-library/assets?scope=personal&view=library&size=100&q=" + q(bobPrivateName), null, null)
                .json().path("data").path("total").asLong()).isZero();

        HttpResult bobPersonal = api(bob, "GET",
                "/api/asset-library/assets?scope=personal&view=library&size=100", null, null);
        assertOk(bobPersonal);
        String bobPersonalItems = bobPersonal.json().path("data").path("items").toString();
        assertThat(bobPersonalItems).contains(bobPrivateId).doesNotContain(assetAId).doesNotContain(assetBId)
                .doesNotContain(textId);
        // 个人作用域带 projectId 被服务端拒绝（400 INVALID_SCOPE），项目素材不会混入个人作用域
        HttpResult bobPersonalWithProjectParam = api(bob, "GET",
                "/api/asset-library/assets?scope=personal&projectId=" + p1 + "&view=library&size=100", null, null);
        assertInvalidScope(bobPersonalWithProjectParam);

        // 项目 B（成员为 carol）看不到项目 A 的素材与 bob 的个人素材
        HttpResult carolP2 = api(carol, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p2 + "&view=library&size=100", null, null);
        assertOk(carolP2);
        assertThat(carolP2.json().path("data").path("items").toString())
                .doesNotContain(assetAId).doesNotContain(assetBId).doesNotContain(bobPrivateId);
        assertForbidden(api(carol, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p1 + "&view=library&size=100", null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetAId, null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetAId + "/raw", null, null));

        // 个人素材：他人不可见、不可改、不可删
        String alicePrivateName = "A个人私藏-" + marker() + ".png";
        String alicePrivateId = upload(alice, "personal", null, alicePrivateName, "image/png",
                png(20, 20, new Color(180, 40, 180)), "image/png").path("id").asText();
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + alicePrivateId, null, null).status()).isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + alicePrivateId + "/raw", null, null).status())
                .isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + alicePrivateId + "/content", null, null).status())
                .isEqualTo(404);
        assertThat(api(bob, "GET", "/api/asset-library/assets/" + alicePrivateId + "/thumbnail", null, null).status())
                .isEqualTo(404);
        assertThat(api(bob, "GET",
                "/api/asset-library/assets?scope=personal&view=library&size=100&q=" + q(alicePrivateName), null, null)
                .json().path("data").path("total").asLong()).isZero();
        assertThat(api(bob, "PATCH", "/api/asset-library/assets/" + alicePrivateId,
                jsonBytes(Map.of("expectedVersion", 1, "name", "被他人改名.png")), "application/json").status())
                .isEqualTo(404);
        // #39 删除必须带删除确认端点签发的令牌；他人拿不到令牌，即使伪造令牌也不得删除（按不存在处理，不泄露名称）。
        assertThat(api(bob, "DELETE", "/api/asset-library/assets/" + alicePrivateId
                + "?expectedVersion=1&confirm=true&confirmationToken=forged-delete-token", null, null)
                .status()).isEqualTo(404);
        assertOk(api(alice, "GET", "/api/asset-library/assets/" + alicePrivateId, null, null));

        // 文件夹与标签：项目内成员可见，个人作用域不混入
        String folderA = createFolder(alice, "project", p1, "共享文件夹-" + marker());
        assertThat(createFolder(bob, "project", p1, "成员B文件夹-" + marker())).isNotBlank();
        HttpResult bobFolders = api(bob, "GET",
                "/api/asset-library/folders?scope=project&projectId=" + p1, null, null);
        assertOk(bobFolders);
        assertThat(bobFolders.json().path("data").path("items").toString()).contains(folderA);
        HttpResult bobTree = api(bob, "GET",
                "/api/asset-library/folders/tree?scope=project&projectId=" + p1, null, null);
        assertOk(bobTree);
        assertThat(bobTree.json().path("data").path("items").toString()).contains(folderA);
        assertInvalidScope(api(bob, "GET",
                "/api/asset-library/folders?scope=personal&projectId=" + p1, null, null));

        // 成员 B 编辑项目素材基础字段与标签；所有者 A 的标签聚合与非成员隔离
        HttpResult bobPatch = api(bob, "PATCH", "/api/asset-library/assets/" + assetAId,
                jsonBytes(Map.of("expectedVersion", 1, "name", "共享主视觉改名-" + marker() + ".png",
                        "tags", List.of("共享标签"))), "application/json");
        assertOk(bobPatch);
        assertThat(bobPatch.json().path("data").path("name").asText()).startsWith("共享主视觉改名-");
        assertThat(bobPatch.json().path("data").path("tags").toString()).contains("共享标签");
        assertThat(bobPatch.json().path("data").path("version").asLong()).isEqualTo(2);
        HttpResult aliceTags = api(alice, "GET",
                "/api/asset-library/tags?scope=project&projectId=" + p1, null, null);
        assertOk(aliceTags);
        assertThat(aliceTags.json().path("data").toString()).contains("共享标签");
        assertInvalidScope(api(bob, "GET", "/api/asset-library/tags?scope=personal&projectId=" + p1, null, null));
        // 成员 B 可删除自己上传的项目素材；删除后列表不再出现
        // #39：删除必须先预检领取一次性令牌，再带令牌 + 预检版本 + confirm=true 确认。
        assertOk(confirmedDelete(bob, assetBId));
        HttpResult afterDelete = api(alice, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p1 + "&view=library&size=100", null, null);
        assertOk(afterDelete);
        assertThat(afterDelete.json().path("data").path("items").toString()).doesNotContain(assetBId);
        // 所有者 A 仍可读取 B 删除后残留以外的共享素材
        assertOk(api(alice, "GET", "/api/asset-library/assets/" + assetAId + "/raw", null, null));
    }

    // ------------------------------------------------------------------ 用例 2：跨项目 ID 隔离 / 非成员 / 管理员

    @Test
    void crossProjectIdsNonMembersAndSystemAdminWithoutMembershipAreDeniedEverywhere() throws Exception {
        long p1 = createProject(alice, "隔离项目A");
        long p2 = createProject(dave, "隔离项目B");
        addMember(alice, p1, bobName, "editor");
        addMember(dave, p2, carolName, "editor");

        byte[] imageA = png(56, 40, Color.BLUE);
        String assetA = upload(alice, "project", p1, "A项目图-" + marker() + ".png", "image/png", imageA, "image/png")
                .path("id").asText();
        String textA = upload(alice, "project", p1, "A项目剧本-" + marker() + ".txt", "text/plain",
                "只属于A项目的秘密台词".getBytes(StandardCharsets.UTF_8), "text/plain").path("id").asText();
        String assetB = upload(dave, "project", p2, "B项目图-" + marker() + ".png", "image/png",
                png(56, 40, Color.RED), "image/png").path("id").asText();
        String folderA = createFolder(alice, "project", p1, "A项目文件夹-" + marker());
        // 个人素材：alice 与 dave 各自一份
        String privateA = upload(alice, "personal", null, "A个人素材-" + marker() + ".png", "image/png",
                png(20, 20, Color.GREEN), "image/png").path("id").asText();

        // 项目 B 的成员（dave 所有者、carol 编辑）在自己的项目里只看到 B 的素材
        for (TestHttp memberOfB : List.of(dave, carol)) {
            HttpResult ownList = api(memberOfB, "GET",
                    "/api/asset-library/assets?scope=project&projectId=" + p2 + "&view=library&size=100", null, null);
            assertOk(ownList);
            String items = ownList.json().path("data").path("items").toString();
            assertThat(items).contains(assetB).doesNotContain(assetA).doesNotContain(textA).doesNotContain(privateA);
            HttpResult ownSearch = api(memberOfB, "GET", "/api/asset-library/assets?scope=project&projectId=" + p2
                    + "&view=library&size=100&q=" + q("A项目"), null, null);
            assertOk(ownSearch);
            assertThat(ownSearch.json().path("data").path("items").toString()).doesNotContain(assetA)
                    .doesNotContain(textA);
            // B 项目作用域加 projectId=p1 不能串项目
            assertForbidden(api(memberOfB, "GET",
                    "/api/asset-library/assets?scope=project&projectId=" + p1 + "&view=library&size=100", null, null));
        }

        // 待完成上传会话（属于 P1 的 alice），供跨用户/跨项目 complete/abort/renew/parts 拒绝验证
        JsonNode pendingA = createPendingUpload(alice, "project", p1, "A待上传-" + marker() + ".png",
                "image/png", png(32, 32, Color.CYAN).length);
        String pendingUploadId = pendingA.path("uploadId").asText();
        assertThat(pendingUploadId).isNotBlank();
        // dave 在 P2 创建待完成会话
        String pendingB = createPendingUpload(dave, "project", p2, "B待上传-" + marker() + ".png",
                "image/png", png(32, 32, Color.YELLOW).length).path("uploadId").asText();

        // 对 P1 无任何成员身份的账号：P2 成员 dave/carol、自身即系统管理员的 admin
        for (TestHttp outsider : List.of(dave, carol, admin)) {
            assertForbidden(api(outsider, "GET",
                    "/api/asset-library/assets?scope=project&projectId=" + p1 + "&view=library&size=100", null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + assetA, null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + assetA + "/content", null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + assetA + "/raw", null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + assetA + "/thumbnail", null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + assetA + "/preview", null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + textA + "/text", null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/assets/" + textA + "/raw", null, null));
            // 伪造请求体中的 projectId/scope 也不能改到 P1 的素材或文件夹
            assertThat(api(outsider, "PATCH", "/api/asset-library/assets/" + assetA,
                    jsonBytes(Map.of("projectId", p2, "scope", "project", "expectedVersion", 1, "name", "越权改名.png")),
                    "application/json").status()).isEqualTo(400);
            assertForbidden(api(outsider, "PATCH", "/api/asset-library/assets/" + assetA,
                    jsonBytes(Map.of("expectedVersion", 1, "name", "越权改名.png")), "application/json"));
            // #39 删除确认令牌绑定用户与素材；越权者拿不到有效令牌，伪造令牌同样不能删除（403/404 均不泄露存在性）。
            assertDeleteDenied(api(outsider, "DELETE", "/api/asset-library/assets/" + assetA
                    + "?expectedVersion=1&confirm=true&projectId=" + p2 + "&confirmationToken=forged-delete-token",
                    null, null));
            assertForbidden(api(outsider, "PATCH", "/api/asset-library/folders/" + folderA,
                    jsonBytes(Map.of("projectId", p2, "name", "越权文件夹")), "application/json"));
            assertForbidden(api(outsider, "DELETE", "/api/asset-library/folders/" + folderA, null, null));
            assertForbidden(api(outsider, "GET", "/api/asset-library/folders?scope=project&projectId=" + p1, null, null));
            assertForbidden(api(outsider, "GET",
                    "/api/asset-library/folders/tree?scope=project&projectId=" + p1, null, null));
            assertForbidden(api(outsider, "POST", "/api/asset-library/folders",
                    jsonBytes(Map.of("scope", "project", "projectId", p1, "name", "越权新建文件夹")), "application/json"));
            assertForbidden(api(outsider, "GET", "/api/asset-library/tags?scope=project&projectId=" + p1, null, null));
            // 上传：不能在 P1 创建会话，也不能碰 P1 的待上传会话
            assertForbidden(api(outsider, "POST", "/api/asset-library/uploads",
                    jsonBytes(Map.of("scope", "project", "projectId", p1, "fileName", "越权上传.png",
                            "mimeType", "image/png", "sizeBytes", 10)), "application/json"));
            // 非上传者访问他人上传会话：按「会话不存在」404（不泄露他人会话存在性），且可续/可完成/可中止全部拒绝
            assertUploadNotOwned(api(outsider, "POST", "/api/asset-library/uploads/" + pendingUploadId + "/complete",
                    jsonBytes(Map.of("parts", List.of())), "application/json"));
            assertUploadNotOwned(api(outsider, "POST", "/api/asset-library/uploads/" + pendingUploadId + "/abort", null, null));
            assertUploadNotOwned(api(outsider, "POST", "/api/asset-library/uploads/" + pendingUploadId + "/renew", null, null));
            assertUploadNotOwned(api(outsider, "POST", "/api/asset-library/uploads/" + pendingUploadId + "/parts",
                    jsonBytes(Map.of("partNumbers", List.of(1))), "application/json"));
            assertUploadNotOwned(api(outsider, "DELETE", "/api/asset-library/uploads/" + pendingUploadId, null, null));
            // 个人素材：他人不可见（404），不会因带 projectId 进入项目
            HttpResult privRead = api(outsider, "GET", "/api/asset-library/assets/" + privateA, null, null);
            assertThat(privRead.status()).as(privRead.text()).isEqualTo(404);
            assertThat(api(outsider, "GET", "/api/asset-library/assets/" + privateA + "/raw", null, null).status())
                    .isEqualTo(404);
        }
        // 越权尝试未产生任何副作用：P1 素材版本与名称、文件夹名称保持原样
        HttpResult detailA = api(alice, "GET", "/api/asset-library/assets/" + assetA, null, null);
        assertOk(detailA);
        assertThat(detailA.json().path("data").path("version").asLong()).isEqualTo(1);
        assertThat(detailA.json().path("data").path("name").asText()).startsWith("A项目图-");
        HttpResult foldersA = api(alice, "GET", "/api/asset-library/folders?scope=project&projectId=" + p1, null, null);
        assertOk(foldersA);
        assertThat(foldersA.json().path("data").path("items").toString()).contains("A项目文件夹-").doesNotContain("越权文件夹");

        // 跨项目会话：dave（P2 所有者）不能对 P1 会话 complete；alice/bob（P1 成员）也不能动 P2 的会话
        assertUploadNotOwned(api(dave, "POST", "/api/asset-library/uploads/" + pendingUploadId + "/complete",
                jsonBytes(Map.of("parts", List.of())), "application/json"));
        assertUploadNotOwned(api(alice, "POST", "/api/asset-library/uploads/" + pendingB + "/complete",
                jsonBytes(Map.of("parts", List.of())), "application/json"));
        assertUploadNotOwned(api(bob, "POST", "/api/asset-library/uploads/" + pendingB + "/abort", null, null));
        // 所有者本人可 abort 自己的待上传会话（确认外人不具备修改能力）
        assertOk(api(alice, "POST", "/api/asset-library/uploads/" + pendingUploadId + "/abort", null, null));
        assertOk(api(dave, "POST", "/api/asset-library/uploads/" + pendingB + "/abort", null, null));

        // 系统管理员（无成员身份）在 P2 同样被拒：管理员身份不绕过项目成员校验
        assertForbidden(api(admin, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p2 + "&view=library&size=100", null, null));
        assertForbidden(api(admin, "GET", "/api/asset-library/assets/" + assetB + "/raw", null, null));

        // 匿名用户未登录：401
        assertThat(client().anonymous("GET",
                "/api/asset-library/assets?scope=project&projectId=" + p1, null).status()).isEqualTo(401);
        assertThat(client().anonymous("GET", "/api/asset-library/assets/" + assetA + "/raw", null).status())
                .isEqualTo(401);
        assertThat(client().anonymous("GET", "/api/asset-library/assets/" + assetA + "/content", null).status())
                .isEqualTo(401);

        // 参数边界：scope=project 缺 projectId → 400；未知 scope → 400；不存在的项目 → 404
        assertThat(api(alice, "GET", "/api/asset-library/assets?scope=project", null, null).status()).isEqualTo(400);
        assertThat(api(alice, "GET", "/api/asset-library/assets?scope=universe", null, null).status()).isEqualTo(400);
        assertThat(api(alice, "GET", "/api/asset-library/assets?scope=project&projectId=2147480000", null, null).status())
                .isEqualTo(404);
    }

    // ------------------------------------------------------------------ 用例 3：改名 / 转让 / 撤权

    @Test
    void renameKeepsScopeTransferReassignsRolesAndRevocationIsImmediate() throws Exception {
        long p = createProject(alice, "改名转让项目");
        addMember(alice, p, bobName, "editor");
        addMember(alice, p, carolName, "editor");

        byte[] image = png(52, 36, new Color(120, 60, 200));
        String assetId = upload(alice, "project", p, "转让目标-" + marker() + ".png", "image/png", image, "image/png")
                .path("id").asText();
        // carol 在撤权前创建的待完成会话：撤权后应立即失效
        String carolPending = createPendingUpload(carol, "project", p, "carol待上传-" + marker() + ".png",
                "image/png", png(30, 30, Color.ORANGE).length).path("uploadId").asText();

        // 1. 改名：projectId 作用域不变，成员继续可读
        String newName = "改名后的项目-" + marker();
        HttpResult rename = api(alice, "PATCH", "/api/workspaces/projects/" + p,
                jsonBytes(Map.of("name", newName)), "application/json");
        assertOk(rename);
        HttpResult bobAfterRename = api(bob, "GET", "/api/asset-library/assets/" + assetId, null, null);
        assertOk(bobAfterRename);
        assertThat(bobAfterRename.json().path("data").path("projectId").asLong()).isEqualTo(p);
        assertBytesEqual(api(bob, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null).body(), image);
        HttpResult bobListAfterRename = api(bob, "GET",
                "/api/asset-library/assets?scope=project&projectId=" + p + "&view=library&size=100", null, null);
        assertOk(bobListAfterRename);
        assertThat(bobListAfterRename.json().path("data").path("items").toString()).contains(assetId);
        assertThat(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null).body())
                .isEqualTo(image);

        // 2. 转让给 bob：bob 成为 owner 可管理（新建文件夹/上传/策展），alice 降为 manager 仍可读写
        HttpResult transfer = api(alice, "POST", "/api/workspaces/projects/" + p + "/transfer",
                jsonBytes(Map.of("targetUserId", bobId)), "application/json");
        assertOk(transfer);
        String bobFolder = createFolder(bob, "project", p, "新owner文件夹-" + marker());
        assertThat(bobFolder).isNotBlank();
        String bobUpload = upload(bob, "project", p, "新owner上传-" + marker() + ".png", "image/png",
                png(28, 28, Color.MAGENTA), "image/png").path("id").asText();
        assertThat(bobUpload).isNotBlank();
        HttpResult bobEdit = api(bob, "PATCH", "/api/asset-library/assets/" + assetId,
                jsonBytes(Map.of("expectedVersion", 1, "tags", List.of("owner"))), "application/json");
        assertOk(bobEdit);
        assertThat(bobEdit.json().path("data").path("tags").get(0).asText()).isEqualTo("owner");
        // 原所有者 alice 仍是成员（manager）：可读、可建文件夹（curate 权限）
        assertOk(api(alice, "GET", "/api/asset-library/assets/" + assetId, null, null));
        assertBytesEqual(api(alice, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null).body(), image);
        assertThat(createFolder(alice, "project", p, "原owner文件夹-" + marker())).isNotBlank();
        // bob 已具备所有者能力：移除 alice 成员成功
        HttpResult removeAlice = api(bob, "DELETE", "/api/workspaces/projects/" + p + "/members/" + aliceId, null, null);
        assertOk(removeAlice);
        // alice 不再具备成员身份：立即全面拒绝
        assertForbidden(api(alice, "GET", "/api/asset-library/assets?scope=project&projectId=" + p, null, null));
        assertForbidden(api(alice, "GET", "/api/asset-library/assets/" + assetId, null, null));
        assertForbidden(api(alice, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null));
        assertForbidden(api(alice, "GET", "/api/asset-library/assets/" + assetId + "/content", null, null));
        assertForbidden(api(alice, "POST", "/api/asset-library/uploads",
                jsonBytes(Map.of("scope", "project", "projectId", p, "fileName", "前owner上传.png",
                        "mimeType", "image/png", "sizeBytes", 10)), "application/json"));
        // 原所有者撤权不影响新所有者 bob 的访问
        assertBytesEqual(api(bob, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null).body(), image);

        // 3. 撤权 carol：撤权前可读可上传；撤权后立即拒绝（含待完成会话、文件夹、标签、PATCH、DELETE）
        assertOk(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null));
        assertOk(api(carol, "POST", "/api/asset-library/uploads",
                jsonBytes(Map.of("scope", "project", "projectId", p, "fileName", "carol撤权前上传-" + marker() + ".png",
                        "mimeType", "image/png", "sizeBytes", 10)), "application/json"));
        HttpResult removeCarol = api(bob, "DELETE", "/api/workspaces/projects/" + p + "/members/" + carolId, null, null);
        assertOk(removeCarol);
        assertForbidden(api(carol, "GET", "/api/asset-library/assets?scope=project&projectId=" + p, null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetId, null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/content", null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/thumbnail", null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/preview", null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/folders?scope=project&projectId=" + p, null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/folders/tree?scope=project&projectId=" + p, null, null));
        assertForbidden(api(carol, "GET", "/api/asset-library/tags?scope=project&projectId=" + p, null, null));
        assertForbidden(api(carol, "POST", "/api/asset-library/folders",
                jsonBytes(Map.of("scope", "project", "projectId", p, "name", "撤权后文件夹")), "application/json"));
        assertForbidden(api(carol, "PATCH", "/api/asset-library/assets/" + assetId,
                jsonBytes(Map.of("expectedVersion", 2, "name", "撤权后改名.png")), "application/json"));
        // #39 撤权后删除也必须带令牌；旧令牌绑定用户且会随权限校验失败，伪造令牌不生效（403/404 均不泄露存在性）。
        assertDeleteDenied(api(carol, "DELETE", "/api/asset-library/assets/" + assetId
                + "?expectedVersion=2&confirm=true&confirmationToken=forged-delete-token", null, null));
        assertForbidden(api(carol, "POST", "/api/asset-library/uploads",
                jsonBytes(Map.of("scope", "project", "projectId", p, "fileName", "撤权后上传.png",
                        "mimeType", "image/png", "sizeBytes", 10)), "application/json"));
        assertForbidden(api(carol, "POST", "/api/asset-library/uploads/" + carolPending + "/complete",
                jsonBytes(Map.of("parts", List.of())), "application/json"));
        assertForbidden(api(carol, "POST", "/api/asset-library/uploads/" + carolPending + "/abort", null, null));
        assertForbidden(api(carol, "POST", "/api/asset-library/uploads/" + carolPending + "/renew", null, null));
        assertForbidden(api(carol, "POST", "/api/asset-library/uploads/" + carolPending + "/parts",
                jsonBytes(Map.of("partNumbers", List.of(1))), "application/json"));
        assertForbidden(api(carol, "DELETE", "/api/asset-library/uploads/" + carolPending, null, null));

        // 4. 重新加入后权限即时恢复；被移除者（alice）重新加入后同样立即恢复读权限
        addMember(bob, p, carolName, "editor");
        assertBytesEqual(api(carol, "GET", "/api/asset-library/assets/" + assetId + "/raw", null, null).body(), image);
        addMember(bob, p, aliceName, "editor");
        assertOk(api(alice, "GET", "/api/asset-library/assets/" + assetId, null, null));

        // 转让/撤权不影响改名后项目下的素材内容：新所有者读取到的字节仍与上传时一致
        assertBytesEqual(fetchSameOrigin(bob, "/api/asset-library/assets/" + assetId + "/content"), image);
    }

    // ------------------------------------------------------------------ HTTP helpers

    private record HttpResult(int status, HttpHeaders headers, byte[] body) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        JsonNode json() {
            try {
                return MAPPER.readTree(body);
            } catch (Exception exception) {
                throw new AssertionError("响应不是合法 JSON: " + text(), exception);
            }
        }

        String header(String name) {
            return headers.firstValue(name).orElse("");
        }
    }

    private static void assertOk(HttpResult result) {
        assertThat(result.status()).as("期望 200，实际 %d：%s", result.status(), result.text()).isEqualTo(200);
    }

    private static void assertForbidden(HttpResult result) {
        assertThat(result.status()).as("期望 403，实际 %d：%s", result.status(), result.text()).isEqualTo(403);
    }

    /** 越权删除：无令牌时 400 DELETE_CONFIRMATION_REQUIRED，伪造令牌按 403/404 拒绝（不泄露素材名称或存在性）。 */
    private static void assertDeleteDenied(HttpResult result) {
        assertThat(result.status()).as("期望 403 或 404，实际 %d：%s", result.status(), result.text())
                .isIn(403, 404);
    }

    /** 个人作用域携带 projectId 被服务端拒绝：400 INVALID_SCOPE。 */
    private static void assertInvalidScope(HttpResult result) {
        assertThat(result.status()).as("期望 400 INVALID_SCOPE，实际 %d：%s", result.status(), result.text())
                .isEqualTo(400);
        assertThat(result.json().path("data").path("code").asText()).isEqualTo("INVALID_SCOPE");
    }

    /** 非上传者访问他人上传会话按现有规范返回 404 UPLOAD_NOT_FOUND（不泄露会话存在性）。 */
    private static void assertUploadNotOwned(HttpResult result) {
        assertThat(result.status()).as("期望 404 UPLOAD_NOT_FOUND，实际 %d：%s", result.status(), result.text())
                .isEqualTo(404);
        assertThat(result.json().path("data").path("code").asText()).isEqualTo("UPLOAD_NOT_FOUND");
    }

    private static void assertBytesEqual(byte[] actual, byte[] expected) {
        assertThat(actual).as("素材内容字节应与上传完全一致").isEqualTo(expected);
    }

    private static String q(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String lastMarker = "";

    private static String marker() {
        String value = Long.toHexString(System.nanoTime() & 0xffffffL);
        lastMarker = value;
        return value;
    }

    private static byte[] jsonBytes(Object value) {
        try {
            return MAPPER.writeValueAsBytes(value);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private HttpResult send(TestHttp actor, String method, String url, byte[] body, String contentType) throws Exception {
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
        HttpResponse<byte[]> response = RAW.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        return new HttpResult(response.statusCode(), response.headers(), response.body());
    }

    private HttpResult api(TestHttp actor, String method, String path, byte[] body, String contentType) throws Exception {
        return send(actor, method, "http://127.0.0.1:" + port + path, body, contentType);
    }

    /** #39：删除必须先预检领取一次性令牌，再带令牌 + 预检版本 + confirm=true 确认。 */
    private HttpResult confirmedDelete(TestHttp actor, String assetId) throws Exception {
        HttpResult preflight = api(actor, "POST",
                "/api/asset-library/assets/" + assetId + "/delete-confirmation", null, null);
        assertOk(preflight);
        JsonNode impact = preflight.json().path("data");
        return api(actor, "DELETE", "/api/asset-library/assets/" + assetId + "?expectedVersion="
                + impact.path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                + URLEncoder.encode(impact.path("token").asText(), StandardCharsets.UTF_8), null, null);
    }

    /** 跟随一次 302 预签名地址直接向对象存储取内容（模拟浏览器跟随重定向，不带会话 Cookie）。 */
    private HttpResult followPresigned(TestHttp actor, String path) throws Exception {
        HttpResult redirect = api(actor, "GET", path, null, null);
        assertThat(redirect.status()).as("期望 302，实际 %d：%s", redirect.status(), redirect.text()).isEqualTo(302);
        String location = redirect.header("Location");
        assertThat(location).isNotBlank();
        assertThat(redirect.header("Cache-Control")).contains("no-store");
        HttpResult fetched = send(null, "GET", location, null, null);
        assertThat(fetched.status()).as("预签名地址取内容应 200，实际 %d：%s", fetched.status(), fetched.text())
                .isEqualTo(200);
        return fetched;
    }

    private byte[] fetchSameOrigin(TestHttp actor, String path) throws Exception {
        return followPresigned(actor, path).body();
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
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }

    private static boolean isPng(byte[] bytes) {
        if (bytes == null || bytes.length < 8) {
            return false;
        }
        int[] signature = {0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ workspace & asset helpers

    private long createProject(TestHttp owner, String name) throws Exception {
        TestHttp.Response response = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + marker()));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        long id = response.data().path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private void addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response response = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private JsonNode upload(TestHttp actor, String scope, Long projectId, String fileName, String mimeType,
            byte[] bytes, String contentType) throws Exception {
        JsonNode session = createPendingUpload(actor, scope, projectId, fileName, mimeType, bytes.length);
        String uploadId = session.path("uploadId").asText();
        HttpResult put = send(actor, "PUT", session.path("uploadUrl").asText(), bytes, contentType);
        assertThat(put.status()).as("预签名 PUT 上传失败：%s", put.text()).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete",
                null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed.data();
    }

    private JsonNode createPendingUpload(TestHttp actor, String scope, Long projectId, String fileName,
            String mimeType, long sizeBytes) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", sizeBytes);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        assertThat(session.path("uploadId").asText()).isNotBlank();
        assertThat(session.path("uploadUrl").asText()).startsWith("http");
        return session;
    }

    private String createFolder(TestHttp actor, String scope, Long projectId, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("name", name);
        TestHttp.Response response = actor.request("POST", "/api/asset-library/folders", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        String id = response.data().path("id").asText();
        assertThat(id).isNotBlank();
        return id;
    }
}
