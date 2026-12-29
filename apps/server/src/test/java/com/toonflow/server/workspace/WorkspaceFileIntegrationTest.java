package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.ToonflowServerApplication;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.WorkspaceImageImporter;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.CanvasFiles;
import com.toonflow.server.composition.MediaTestTools;
import com.toonflow.server.composition.TimelineMedia;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URLEncoder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 工单 #19 逻辑工作区文件层集成测试：真实远程 PostgreSQL（独占 Schema）+ 真实 RustFS（隔离前缀 tests/&lt;schema&gt;/）。
 *
 * <p>覆盖：内存对象存储保存内容与重开读取、不可变对象键与版本历史、同版本并发保存一成一败、
 * 存储/数据库失败保持旧版本可读且无半成品、成员/角色/管理员/跨项目隔离、路径校验与非法移动、
 * 画布类型识别与项目改名后的稳定身份。</p>
 */
class WorkspaceFileIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Workspace-Pass-123🎬";
    private TestHttp admin;

    @BeforeAll
    void seedAdmin() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
        admin = register("wfile_admin", PASSWORD);
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
    }

    @Test
    void onlyActualCanvasesAndMediaCanBeWrittenFromTheWorkbench() throws Exception {
        long pid = createProject(admin, "只保存画布和媒体");
        for (String path : List.of("plan.md", "assets/n/content.md", "progress.txt", "work.json",
                "fake.png", "fake.mp4", "fake.wav", "draft.bin")) {
            var response = put(admin, pid, path, "内部进度");
            assertThat(response.status()).as(path).isEqualTo(415);
            assertThat(stat(admin, pid, path).status()).isEqualTo(404);
        }
        var created = put(admin, pid, "book/story.json", textCanvas("序"));
        assertThat(created.status()).isEqualTo(200);
        assertThat(writeWithRevision(admin, pid, "book/story.json", "{}", "1").status()).isEqualTo(415);
        assertThat(readSnapshot(admin, pid, "book/story.json").dataText("text")).isEqualTo(textCanvas("序"));
    }

    @Test
    void importingAnImageCannotPlaceFilesInHiddenOrHeldNamespaces() throws Exception {
        long pid = createProject(admin, "图片导入边界");
        String url = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII=";
        String endpoint = "/api/workspaces/files/importImage";
        var accepted = admin.request("POST", endpoint, Map.of("projectId", pid, "url", url));
        assertThat(accepted.status()).as(accepted.raw()).isEqualTo(200);
        assertThat(stat(admin, pid, accepted.dataText("path")).dataText("kind")).isEqualTo("image");
        assertThat(admin.request("POST", endpoint, Map.of("projectId", pid, "url", url,
                "basePath", ".agent/internal")).status()).isEqualTo(403);
        for (String path : List.of(".agent/sessions/" + userId(admin), "assets/canvas-media", "assets/canvas-media/nested")) {
            var rejected = admin.request("POST", endpoint, Map.of("projectId", pid, "url", url, "basePath", path));
            assertThat(rejected.status()).as(path).isEqualTo(400);
        }
    }

    @Test
    void nestedCanvasDiscoveryExposesNeitherRetiredFilesNorUnboundText() throws Exception {
        long pid = createProject(admin, "嵌套画布");
        var files = bean(WorkspaceFileService.class);
        var bytes = "未交付".getBytes(StandardCharsets.UTF_8);
        for (var path : List.of("work/plan.md", "assets/text-1/content.md", "book/notes.json")) {
            files.write(pid, path, userId(admin), new ByteArrayInputStream(bytes), bytes.length, true, null, null);
        }
        var created = put(admin, pid, "book/series/main.json", textCanvas("第一季"));
        assertThat(created.status()).isEqualTo(200);
        var list = "/api/workspaces/files/list?projectId=" + pid;
        assertThat(entryNames(admin.request("GET", list, null))).containsExactly("book");
        assertThat(entryNames(admin.request("GET", list + "&path=book", null))).containsExactly("series");
        assertThat(entryNames(admin.request("GET", list + "&path=book/series", null))).containsExactly("main.json");
        assertThat(entryNames(admin.request("GET", list + "&recursive=true", null)))
                .containsExactlyInAnyOrder("book", "series", "main.json");
        for (var path : List.of("work/plan.md", "assets/text-1/content.md", "book/notes.json")) {
            assertThat(stat(admin, pid, path).status()).isEqualTo(404);
            assertThat(readSnapshot(admin, pid, path).status()).isEqualTo(404);
            assertThat(admin.request("GET", "/api/workspaces/files/read?projectId=" + pid + "&path=" + path, null)
                    .status()).isEqualTo(404);
        }
        var forged = textCanvas("第一季").replace("\"label\":", "\"textPath\":\"assets/text-1/content.md\",\"label\":");
        assertThat(writeWithRevision(admin, pid, "book/series/main.json", forged, "1").status()).isEqualTo(409);
        assertThat(readSnapshot(admin, pid, "assets/text-1/content.md").status()).isEqualTo(404);
    }

    @Test
    void documentManagementRoutesAreGoneAndDeleteNeedsOneExactCanvasOrMediaVersion() throws Exception {
        long pid = createProject(admin, "退役文件管理");
        var created = put(admin, pid, "season/main.json", textCanvas("序幕"));
        String base = "/api/workspaces/files/";
        for (var url : List.of("stats?", "search?q=season&", "revisions?path=season/main.json&")) {
            assertThat(admin.request("GET", base + url + "projectId=" + pid, null).status()).isEqualTo(404);
        }
        var canvas = Map.of("projectId", pid, "path", "season/main.json", "fileId", created.dataText("id"), "revision", "1");
        for (var method : List.of("mkdir", "rename", "copy", "script")) {
            assertThat(admin.request("POST", base + method, Map.of("projectId", pid, "path", "season",
                    "target", "new")).status()).isEqualTo(404);
        }
        var body = admin.request("POST", "/api/workspaces/text/save",
                Map.of("canvas", canvas, "nodeId", "text-1", "text", "保留"));
        assertThat(body.status()).as(body.raw()).isEqualTo(200);
        assertThat(admin.request("DELETE", base + "remove", Map.of("projectId", pid, "path", "season",
                "recursive", true)).status()).isEqualTo(400);
        assertThat(admin.request("DELETE", base + "remove", Map.of("projectId", pid,
                "path", "assets/text-1/content.md", "expectedFileId", body.dataText("fileId"),
                "expectedRevision", body.dataText("revision"))).status()).isEqualTo(404);
        assertThat(admin.request("DELETE", base + "remove", Map.of("projectId", pid, "path", "season/main.json",
                "expectedFileId", created.dataText("id"), "expectedRevision", "1")).status()).isEqualTo(409);
        assertThat(readSnapshot(admin, pid, "assets/text-1/content.md").dataText("text")).isEqualTo("保留");
        var remove = Map.of("projectId", pid, "path", "season/main.json",
                "expectedFileId", created.dataText("id"), "expectedRevision", "2");
        assertThat(admin.request("DELETE", base + "remove", remove).status()).isEqualTo(200);
        assertThat(stat(admin, pid, "assets/text-1/content.md").status()).isEqualTo(404);
        assertThat(put(admin, pid, "season/main.json", textCanvas("重建")).status()).isEqualTo(200);
        assertThat(admin.request("DELETE", base + "remove", remove).status()).isEqualTo(409);
        assertThat(readSnapshot(admin, pid, "season/main.json").dataText("text")).isEqualTo(textCanvas("重建"));
    }

    @Test
    void revokeWhileReadingUploadPreventsCanvasCommit() throws Exception {
        var account = registerNamed("upload_editor", PASSWORD);
        var editor = (TestHttp) account[0];
        long user = userId(editor);
        long pid = createProject(admin, "撤权时的保存");
        var projects = bean(ProjectAccessService.class);
        long owner = userId(admin);
        var files = bean(WorkspaceFileService.class);
        assertThat(put(admin, pid, "a.json", textCanvas("原文")).status()).isEqualTo(200);
        for (String path : List.of("a.json", "b.json")) {
            addMember(admin, pid, (String) account[1], "editor");
            byte[] bytes = textCanvas("修改").getBytes(StandardCharsets.UTF_8);
            var body = new ByteArrayInputStream(bytes) {
                @Override public void close() throws IOException {
                    projects.removeMember(pid, user, owner);
                }
            };
            assertThatThrownBy(() -> files.write(pid, path, user, body, bytes.length, false, null, null))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("成员");
        }
        assertThat(readSnapshot(admin, pid, "a.json").dataText("text")).isEqualTo(textCanvas("原文"));
        assertThat(stat(admin, pid, "b.json").status()).isEqualTo(404);
    }

    @Test
    void invalidCanvasCannotReplaceOpenableRevision() throws Exception {
        long pid = createProject(admin, "校验画布结构");
        String original = textCanvas("原文");
        assertThat(put(admin, pid, "a.json", original).status()).isEqualTo(200);
        String edge = "{\"id\":\"e\",\"source\":\"text-1\",\"target\":\"text-1\"}";
        for (String invalid : List.of("{\"toonflowCanvas\":true}", original.replace("viewport", "view"),
                original.replace("[]", "[" + edge + "," + edge + "]"),
                original.replace("[]", "[" + edge.replace("text-1", "missing") + "]"))) {
            assertThat(put(admin, pid, "bad.json", invalid).status()).isEqualTo(400);
            assertThat(writeWithRevision(admin, pid, "a.json", invalid, "1").status()).isEqualTo(400);
            assertThat(readSnapshot(admin, pid, "a.json").dataText("text")).isEqualTo(original);
        }
        assertThat(stat(admin, pid, "bad.json").status()).isEqualTo(404);
    }

    @Test
    void firstScriptDeliveryIsAtomicAndRetryableAfterOtherEdits() throws Exception {
        long pid = createProject(admin, "正文原子挂接");
        String path = "assets/text-1/content.md";
        String endpoint = "/api/workspaces/text/save";
        var canvas = put(admin, pid, "a.json", textCanvas("原稿"));
        var ref = new LinkedHashMap<>(Map.of("projectId", (Object) pid, "path", "a.json",
                "fileId", canvas.dataText("id"), "revision", "1"));
        var create = new LinkedHashMap<String, Object>(Map.of("canvas", ref, "nodeId", "text-1", "text", "雨中"));
        assertThat(writeWithRevision(admin, pid, "a.json", textCanvas("已改名"), "1").status()).isEqualTo(200);
        assertThat(admin.request("POST", endpoint, create).status()).isEqualTo(409);
        assertThat(stat(admin, pid, path).status()).isEqualTo(404);
        ref.put("revision", "2");
        var result = admin.request("POST", endpoint, create);
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        assertThat(readSnapshot(admin, pid, "a.json").dataText("text")).contains("已改名", path);
        assertThat(readSnapshot(admin, pid, path).dataText("text")).isEqualTo("雨中");
        ref.put("revision", result.data().at("/canvas/revision").asText());
        create.put("text", "替换");
        assertThat(admin.request("POST", endpoint, create).status()).isEqualTo(409);
        assertThat(readSnapshot(admin, pid, path).dataText("text")).isEqualTo("雨中");
    }

    @Test
    void copiesAcrossDirectoriesHaveTheirOwnScriptAndBindings() throws Exception {
        long pid = createProject(admin, "副本剧本");
        String original = "assets/text-1/content.md";
        String doc = """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                {"id":"text-1","type":"textNode","position":{"x":0,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"剧本"}},
                {"id":"v","type":"videoNode","position":{"x":0,"y":0},"width":300,"height":200,
                "data":{"label":"视频","parameters":{},"prompt":"@剧本","mentions":[{"sourceId":"text-1","start":0,"end":3}]}}],
                "edges":[{"id":"edge","source":"text-1","target":"v"}]}
                """;
        var created = put(admin, pid, "a/scene.json", doc);
        assertThat(created.status()).isEqualTo(200);
        var first = saveText(admin, pid, "a/scene.json", "text-1", "原稿", null);
        var paths = new ArrayList<String>();
        for (String target : List.of("b.json", "b/scene.json")) {
            var copy = admin.request("POST", "/api/workspaces/text/duplicate",
                    Map.of("canvas", first.data().get("canvas"), "target", target));
            assertThat(copy.status()).as(copy.raw()).isEqualTo(200);
            var canvas = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                    readSnapshot(admin, pid, target).dataText("text"));
            String id = canvas.at("/nodes/0/id").textValue();
            String body = canvas.at("/nodes/0/data/textPath").textValue();
            assertThat(body).isNotEqualTo(original).isEqualTo("assets/" + id + "/content.md");
            assertThat(canvas.at("/edges/0/source").textValue()).isEqualTo(id);
            assertThat(canvas.at("/nodes/1/data/mentions/0/sourceId").textValue()).isEqualTo(id);
            assertThat(readSnapshot(admin, pid, body).dataText("text")).isEqualTo("原稿");
            assertThat(saveText(admin, pid, target, id, target, body).status()).isEqualTo(200);
            assertThat(readSnapshot(admin, pid, original).dataText("text")).isEqualTo("原稿");
            paths.add(body);
        }
        assertThat(saveText(admin, pid, "a/scene.json", "text-1", "修改", original).status()).isEqualTo(200);
        assertThat(readSnapshot(admin, pid, paths.getFirst()).dataText("text")).isEqualTo("b.json");
        assertThat(readSnapshot(admin, pid, paths.getLast()).dataText("text")).isEqualTo("b/scene.json");
    }

    @Test
    void unboundInputsMustBeRemovedBeforeSavingNewMentions() throws Exception {
        long pid = createProject(admin, "核对旧连线");
        String original = """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                {"id":"story","type":"textNode","position":{"x":0,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"开场"}},
                {"id":"still","type":"imageNode","position":{"x":1,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"夕阳"}},
                {"id":"shot","type":"imageNode","position":{"x":2,"y":0},"width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"车站"}}],
                "edges":[{"id":"e","source":"story","target":"shot"}]}
                """;
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var doc = mapper.readTree(original);
        var data = (com.fasterxml.jackson.databind.node.ObjectNode) doc.at("/nodes/2/data");
        data.put("prompt", "@夕阳").putArray("mentions").addObject().put("sourceId", "still").put("start", 0).put("end", 3);
        var edges = (com.fasterxml.jackson.databind.node.ArrayNode) doc.get("edges");
        edges.addObject().put("id", "new").put("source", "still").put("target", "shot");
        assertThat(put(admin, pid, "scene.json", original).errorCode()).isEqualTo("INVALID_REFERENCE");
        assertThat(put(admin, pid, "scene.json", doc.toString()).errorCode()).isEqualTo("INVALID_REFERENCE");
        edges.remove(0);
        assertThat(put(admin, pid, "scene.json", doc.toString()).status()).isEqualTo(200);
        assertThat(readSnapshot(admin, pid, "scene.json").dataText("text")).isEqualTo(doc.toString());
        edges.removeAll();
        assertThat(writeWithRevision(admin, pid, "scene.json", doc.toString(), "1").errorCode()).isEqualTo("INVALID_REFERENCE");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private long createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response created = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        return created.data().path("id").asLong();
    }

    private void addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response added = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
    }

    private TestHttp login(String username) throws Exception {
        TestHttp http = client();
        TestHttp.Response res = http.request("POST", "/api/auth/login",
                Map.of("username", username, "password", PASSWORD));
        assertThat(res.status()).as(res.raw()).isEqualTo(200);
        return http;
    }

    private TestHttp.Response saveText(TestHttp actor, long pid, String path, String node, String text, String body)
            throws Exception {
        var current = stat(actor, pid, path);
        var save = new LinkedHashMap<String, Object>();
        save.put("canvas", Map.of("projectId", pid, "path", path, "fileId", current.dataText("id"),
                "revision", current.dataText("revision")));
        save.put("nodeId", node);
        save.put("text", text);
        if (body != null) {
            var source = stat(actor, pid, body);
            save.put("fileId", source.dataText("id"));
            save.put("revision", source.dataText("revision"));
        }
        var result = actor.request("POST", "/api/workspaces/text/save", save);
        assertThat(result.status()).as(result.raw()).isEqualTo(200);
        return result;
    }

    private TestHttp.Response put(TestHttp actor, long projectId, String path, String content) throws Exception {
        return putBytes(actor, projectId, path, content.getBytes(StandardCharsets.UTF_8), "");
    }

    private TestHttp.Response putBytes(TestHttp actor, long projectId, String path, byte[] bytes, String extraQuery)
            throws Exception {
        return actor.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=" + enc(path)
                + extraQuery, bytes);
    }

    private TestHttp.Response writeWithRevision(TestHttp actor, long projectId, String path, String content,
            String expected) throws Exception {
        return putBytes(actor, projectId, path, content.getBytes(StandardCharsets.UTF_8),
                "&expectedRevision=" + enc(expected) + "&expectedFileId=" + enc(stat(actor, projectId, path).dataText("id")));
    }

    private TestHttp.Response readSnapshot(TestHttp actor, long projectId, String path) throws Exception {
        return actor.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc(path)
                + "&snapshot=true", null);
    }

    private TestHttp.Response stat(TestHttp actor, long projectId, String path) throws Exception {
        return actor.request("GET", "/api/workspaces/files/stat?projectId=" + projectId + "&path=" + enc(path), null);
    }

    private String queryString(String sqlText) throws Exception {
        try (var connection = remoteInstance().open(); var statement = connection.createStatement()) {
            statement.execute("SET search_path TO " + schema);
            try (var rs = statement.executeQuery(sqlText)) {
                assertThat(rs.next()).as("查询应有结果: " + sqlText).isTrue();
                return rs.getString(1);
            }
        }
    }

    private static List<String> entryNames(TestHttp.Response listing) {
        List<String> names = new ArrayList<>();
        for (JsonNode entry : listing.data().path("entries")) {
            names.add(entry.path("name").asText());
        }
        return names;
    }

    private void cleanupLocalAssertions(long projectId) {
        Path local = dataDirectory.resolve("workspaces").resolve(Long.toString(projectId));
        // 兼容壳层可能为空目录做占位；业务文件本身绝不落入本地持久化目录。
        if (Files.exists(local)) {
            try (Stream<Path> walk = Files.walk(local)) {
                List<Path> files = walk.filter(Files::isRegularFile).toList();
                assertThat(files).as("业务文件不得依赖本地持久化目录").isEmpty();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }
    }

    // ------------------------------------------------------------------ 生命周期 + 重启

    @Test
    void logicalFileLifecycleStoresObjectsInObjectStorageAndSurvivesRestart() throws Exception {
        Object[] reg = registerNamed("wfile_life", PASSWORD);
        TestHttp owner = (TestHttp) reg[0];
        String ownerName = (String) reg[1];
        long ownerId = userId(owner);
        long projectId = createProject(owner, "逻辑文件生命周期");

        String v1 = textCanvas("hello-v1");
        TestHttp.Response created = put(owner, projectId, "notes/hello.json", v1);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        assertThat(created.dataText("path")).isEqualTo("notes/hello.json");
        assertThat(created.dataText("name")).isEqualTo("hello.json");
        assertThat(created.dataText("kind")).isEqualTo("canvas");
        assertThat(created.dataText("mimeType")).isEqualTo("application/json");
        assertThat(created.dataText("revision")).isEqualTo("1");
        assertThat(created.dataText("sha256")).hasSize(64);
        String fileId = created.dataText("id");
        assertThat(fileId).isNotBlank();

        // 内容只进 RustFS 与数据库，不写本地持久化目录。
        cleanupLocalAssertions(projectId);
        ObjectStorage storage = bean(ObjectStorage.class);
        String objectKey1 = queryString("SELECT object_key FROM workspace_file WHERE id = '" + fileId + "'");
        assertThat(objectKey1).startsWith("projects/" + projectId + "/files/" + fileId + "/").endsWith("/content");
        assertThat(storage.exists(objectKey1)).isTrue();
        assertThat(storage.readAll(objectKey1, 1024)).isEqualTo(v1.getBytes(StandardCharsets.UTF_8));

        // 读取快照：正文 + revision + 元数据。
        TestHttp.Response snap = readSnapshot(owner, projectId, "notes/hello.json");
        assertThat(snap.status()).as(snap.raw()).isEqualTo(200);
        assertThat(snap.dataText("text")).isEqualTo(v1);
        assertThat(snap.dataText("revision")).isEqualTo("1");
        assertThat(snap.dataText("encoding")).isEqualTo("utf-8");

        TestHttp.Response info = stat(owner, projectId, "notes/hello.json");
        assertThat(info.status()).as(info.raw()).isEqualTo(200);
        assertThat(info.dataText("type")).isEqualTo("file");
        assertThat(info.dataText("sizeBytes")).isEqualTo(Integer.toString(v1.getBytes(StandardCharsets.UTF_8).length));
        assertThat(info.dataText("updatedBy")).isEqualTo(Long.toString(ownerId));
        assertThat(info.dataText("revision")).isEqualTo("1");

        // 更新：新 revision 使用全新不可变对象，旧对象保持可读。
        String v2 = textCanvas("hello-v2-longer-text");
        TestHttp.Response updated = writeWithRevision(owner, projectId, "notes/hello.json", v2, "1");
        assertThat(updated.status()).as(updated.raw()).isEqualTo(200);
        assertThat(updated.dataText("revision")).isEqualTo("2");
        assertThat(updated.dataText("id")).isEqualTo(fileId);
        assertThat(readSnapshot(owner, projectId, "notes/hello.json").dataText("text")).isEqualTo(v2);
        String objectKey2 = queryString("SELECT object_key FROM workspace_file WHERE id = '" + fileId + "'");
        assertThat(objectKey2).isNotEqualTo(objectKey1);
        assertThat(storage.exists(objectKey1)).isTrue();
        assertThat(storage.readAll(objectKey1, 1024)).isEqualTo(v1.getBytes(StandardCharsets.UTF_8));
        var revisions = bean(WorkspaceFileRepository.class).revisions(fileId);
        assertThat(revisions).hasSize(2);
        assertThat(revisions.getFirst().revision()).isEqualTo(2);
        assertThat(revisions.getFirst().objectKey()).isEqualTo(objectKey2);
        assertThat(revisions.getLast().objectKey()).isEqualTo(objectKey1);

        // 过期的 expectedRevision：409 FILE_VERSION_CONFLICT，并带当前版本与更新者，创作者可见冲突。
        TestHttp.Response conflict = writeWithRevision(owner, projectId, "notes/hello.json", textCanvas("stale-data"), "1");
        assertThat(conflict.status()).isEqualTo(409);
        assertThat(conflict.errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(conflict.dataText("currentRevision")).isEqualTo("2");
        assertThat(conflict.dataText("updatedBy")).isEqualTo(Long.toString(ownerId));
        assertThat(conflict.dataText("currentSha256")).isEqualTo(updated.dataText("sha256"));
        assertThat(readSnapshot(owner, projectId, "notes/hello.json").dataText("text")).isEqualTo(v2);

        // 同名 exclusive 创建冲突。
        TestHttp.Response duplicate = putBytes(owner, projectId, "notes/hello.json", v2.getBytes(StandardCharsets.UTF_8),
                "&exclusive=true");
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(duplicate.errorCode()).isEqualTo("EEXIST");

        assertThat(put(owner, projectId, "docs/main.json", textCanvas("归档")).status()).isEqualTo(200);
        TestHttp.Response rootList = owner.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId, null);
        assertThat(rootList.status()).as(rootList.raw()).isEqualTo(200);
        assertThat(rootList.dataText("projectId")).isEqualTo(Long.toString(projectId));
        assertThat(entryNames(rootList)).containsExactlyInAnyOrder("notes", "docs");
        TestHttp.Response notesList = owner.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId + "&path=" + enc("notes"), null);
        assertThat(notesList.status()).as(notesList.raw()).isEqualTo(200);
        assertThat(notesList.dataText("projectId")).isEqualTo(Long.toString(projectId));
        assertThat(entryNames(notesList)).containsExactly("hello.json");
        assertThat(notesList.data().path("entries").get(0).path("revision").asText()).isEqualTo("2");
        TestHttp.Response flat = owner.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId + "&recursive=true", null);
        assertThat(flat.data().path("entries").findValuesAsText("path"))
                .contains("notes/hello.json", "notes", "docs");

        var rename = owner.request("POST", "/api/workspaces/files/rename",
                Map.of("projectId", projectId, "path", "notes/hello.json", "target", "docs/renamed.json"));
        assertThat(rename.status()).isEqualTo(404);
        assertThat(stat(owner, projectId, "docs/renamed.json").status()).isEqualTo(404);
        assertThat(stat(owner, projectId, "notes/hello.json").dataText("id")).isEqualTo(fileId);
        assertThat(readSnapshot(owner, projectId, "notes/hello.json").dataText("text")).isEqualTo(v2);
        var copied = owner.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas",
                Map.of("projectId", projectId, "path", "notes/hello.json", "fileId", fileId, "revision", "2"),
                "target", "docs/copied.json"));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        var copyInfo = stat(owner, projectId, "docs/copied.json");
        assertThat(copyInfo.dataText("id")).isNotEqualTo(fileId);
        assertThat(copyInfo.dataText("revision")).isEqualTo("1");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var copyDoc = mapper.readTree(readSnapshot(owner, projectId, "docs/copied.json").dataText("text"));
        var copyNode = (com.fasterxml.jackson.databind.node.ObjectNode) copyDoc.at("/nodes/0");
        assertThat(copyNode.path("id").asText()).isNotBlank().isNotEqualTo("text-1");
        copyNode.put("id", "text-1");
        assertThat(copyDoc).isEqualTo(mapper.readTree(v2));
        assertThat(owner.request("GET", "/api/workspaces/files/search?projectId=" + projectId + "&q=hello", null)
                .status()).isEqualTo(404);
        assertThat(owner.request("GET", "/api/workspaces/files/stats?projectId=" + projectId, null).status()).isEqualTo(404);
        assertThat(entryNames(owner.request("GET", "/api/workspaces/files/list?projectId=" + projectId
                + "&path=docs", null))).containsExactly("copied.json", "main.json");
        for (boolean recursive : List.of(false, true)) {
            assertThat(owner.request("DELETE", "/api/workspaces/files/remove",
                    Map.of("projectId", projectId, "path", "docs", "recursive", recursive)).status()).isEqualTo(400);
        }
        var removed = owner.request("DELETE", "/api/workspaces/files/remove",
                Map.of("projectId", projectId, "path", "docs/copied.json", "expectedFileId", copyInfo.dataText("id"),
                        "expectedRevision", "1"));
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertThat(stat(owner, projectId, "docs/copied.json").status()).isEqualTo(404);
        assertThat(readSnapshot(owner, projectId, "notes/hello.json").dataText("text")).isEqualTo(v2);

        // 重启：新 Spring 上下文 + 新端口 + 新会话，仍可读取同一画布内容。
        String canvas = textCanvas("重启后仍在");
        TestHttp.Response canvasWritten = put(owner, projectId, "canvases/episode-1.json", canvas);
        assertThat(canvasWritten.status()).as(canvasWritten.raw()).isEqualTo(200);
        assertThat(canvasWritten.dataText("kind")).isEqualTo("canvas");
        cleanupLocalAssertions(projectId);

        ConfigurableApplicationContext secondary = bootSecondaryContext();
        try {
            int secondPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp fresh = new TestHttp(secondPort);
            TestHttp.Response login = fresh.request("POST", "/api/auth/login",
                    Map.of("username", ownerName, "password", PASSWORD));
            assertThat(login.status()).as(login.raw()).isEqualTo(200);
            TestHttp.Response reopened = fresh.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                    + "&path=" + enc("canvases/episode-1.json") + "&snapshot=true", null);
            assertThat(reopened.status()).as(reopened.raw()).isEqualTo(200);
            assertThat(reopened.dataText("text")).isEqualTo(canvas);
            assertThat(reopened.dataText("revision")).isEqualTo("1");
            TestHttp.Response reopenedList = fresh.request("GET",
                    "/api/workspaces/files/list?projectId=" + projectId + "&recursive=true", null);
            assertThat(reopenedList.status()).as(reopenedList.raw()).isEqualTo(200);
            assertThat(reopenedList.data().path("entries").findValuesAsText("path"))
                    .contains("canvases", "canvases/episode-1.json");
            cleanupLocalAssertions(projectId);
        } finally {
            secondary.close();
        }
    }

    // ------------------------------------------------------------------ 同版本并发保存

    @Test
    void concurrentSavesOnSameRevisionAllowOneWinnerAndReportVisibleConflict() throws Exception {
        Object[] reg = registerNamed("wfile_race", PASSWORD);
        TestHttp owner = (TestHttp) reg[0];
        String ownerName = (String) reg[1];
        long ownerId = userId(owner);
        long projectId = createProject(owner, "并发保存项目");

        TestHttp.Response base = put(owner, projectId, "story.json", textCanvas("base-content"));
        assertThat(base.status()).as(base.raw()).isEqualTo(200);
        assertThat(base.dataText("revision")).isEqualTo("1");

        TestHttp c1 = login(ownerName);
        TestHttp c2 = login(ownerName);
        String url = "/api/workspaces/files/write?projectId=" + projectId + "&path=" + enc("story.json")
                + "&expectedRevision=1&expectedFileId=" + base.dataText("id");
        byte[] bytesA = textCanvas("concurrent-writer-A").getBytes(StandardCharsets.UTF_8);
        byte[] bytesB = textCanvas("concurrent-writer-B-longer").getBytes(StandardCharsets.UTF_8);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        Callable<TestHttp.Response> task1 = () -> {
            ready.countDown();
            go.await();
            return c1.putBytes(url, bytesA);
        };
        Callable<TestHttp.Response> task2 = () -> {
            ready.countDown();
            go.await();
            return c2.putBytes(url, bytesB);
        };
        Future<TestHttp.Response> f1 = pool.submit(task1);
        Future<TestHttp.Response> f2 = pool.submit(task2);
        try {
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            TestHttp.Response r1 = f1.get(60, TimeUnit.SECONDS);
            TestHttp.Response r2 = f2.get(60, TimeUnit.SECONDS);
            assertThat(List.of(r1.status(), r2.status())).containsExactlyInAnyOrder(200, 409);
            TestHttp.Response winner = r1.status() == 200 ? r1 : r2;
            TestHttp.Response loser = r1.status() == 409 ? r1 : r2;
            assertThat(winner.dataText("revision")).isEqualTo("2");
            assertThat(loser.errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
            assertThat(loser.dataText("currentRevision")).isEqualTo("2");
            assertThat(loser.dataText("updatedBy")).isEqualTo(Long.toString(ownerId));
            assertThat(loser.dataText("currentSha256")).isEqualTo(winner.dataText("sha256"));
            assertThat(loser.dataText("updatedAt")).isNotBlank();

            String expectedText = winner == r1 ? textCanvas("concurrent-writer-A") : textCanvas("concurrent-writer-B-longer");
            TestHttp.Response snap = readSnapshot(owner, projectId, "story.json");
            assertThat(snap.dataText("text")).isEqualTo(expectedText);
            assertThat(snap.dataText("revision")).isEqualTo("2");
            assertThat(snap.dataText("sha256")).isEqualTo(winner.dataText("sha256"));
        } finally {
            go.countDown();
            pool.shutdownNow();
        }
    }

    // ------------------------------------------------------------------ 存储 / 数据库失败

    @Test
    void storageAndDatabaseFailuresKeepPreviousRevisionReadableWithoutHalfWrittenState() throws Exception {
        Object[] reg = registerNamed("wfile_fail", PASSWORD);
        TestHttp owner = (TestHttp) reg[0];
        long ownerId = userId(owner);
        long projectId = createProject(owner, "失败恢复项目");

        String v1 = textCanvas("stable-version-one");
        TestHttp.Response created = put(owner, projectId, "story.json", v1);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String fileId = created.dataText("id");
        String objectKey1 = queryString("SELECT object_key FROM workspace_file WHERE id = '" + fileId + "'");

        // 1) 对象存储 PUT 失败（在真实 Spring 上下文内用抛出异常的存储替身调用服务）：502，旧对象与旧版本保持可读。
        ObjectStorage failingStorage = (ObjectStorage) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[]{ObjectStorage.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "putBytes", "put" -> throw new IllegalStateException("simulated storage outage");
                    case "delete" -> null;
                    case "deletePrefix" -> 0;
                    case "toString" -> "failingStorage";
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        WorkspaceFileService failingService = new WorkspaceFileService(failingStorage,
                bean(WorkspaceFileRepository.class), bean(ProjectAccessService.class),
                bean(WorkspaceImageImporter.class), bean(PlatformTransactionManager.class), bean(CanvasMedia.class));
        assertThatThrownBy(() -> failingService.write(projectId, "story.json", ownerId,
                new ByteArrayInputStream(textCanvas("uncommitted-new-content").getBytes(StandardCharsets.UTF_8)),
                -1L, false, "1", null, fileId, null))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getStatus()).isEqualTo(502);
                    assertThat(ex.getData()).isInstanceOfSatisfying(Map.class,
                            data -> assertThat(data.get("code")).isEqualTo("STORAGE_UNAVAILABLE"));
                });
        // 同一替身服务创建新文件失败：不发生数据库切换。
        assertThatThrownBy(() -> failingService.write(projectId, "never-created.txt", ownerId,
                new ByteArrayInputStream("x".getBytes(StandardCharsets.UTF_8)), 1L, true, null, null))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getStatus()).isEqualTo(502));
        assertThat(stat(owner, projectId, "never-created.txt").status()).isEqualTo(404);
        TestHttp.Response afterStorageFailure = readSnapshot(owner, projectId, "story.json");
        assertThat(afterStorageFailure.status()).as(afterStorageFailure.raw()).isEqualTo(200);
        assertThat(afterStorageFailure.dataText("text")).isEqualTo(v1);
        assertThat(afterStorageFailure.dataText("revision")).isEqualTo("1");

        // 2) 数据库写入中断（触发器模拟 revision 插入失败）：通过真实 HTTP 入口更新，PUT 的新对象被清理，
        // 旧 revision 仍可读，不出现指向半成品的门面；新建文件同样不留下可见条目或孤儿对象。
        String fnSql = "CREATE OR REPLACE FUNCTION it_fail_revision_insert() RETURNS trigger AS $$ "
                + "BEGIN IF NEW.revision = 2 OR NEW.file_id <> '" + fileId + "' THEN "
                + "RAISE EXCEPTION 'simulated workspace revision db failure'; END IF; RETURN NEW; END; $$ "
                + "LANGUAGE plpgsql";
        exec(fnSql);
        exec("CREATE TRIGGER it_fail_revision_insert BEFORE INSERT ON workspace_file_revision "
                + "FOR EACH ROW EXECUTE FUNCTION it_fail_revision_insert()");
        StorageInventory before;
        try {
            before = inventory(projectId);
            TestHttp.Response dbFailure = writeWithRevision(owner, projectId, "story.json", textCanvas("version-two-db-fails"), "1");
            assertThat(dbFailure.status()).as(dbFailure.raw()).isEqualTo(500);
            assertThat(dbFailure.errorCode()).isEqualTo("FILE_WRITE_FAILED");

            TestHttp.Response createFailure = put(owner, projectId, "new-file.json", textCanvas("new-file-db-fails"));
            assertThat(createFailure.status()).as(createFailure.raw()).isEqualTo(500);
            assertThat(createFailure.errorCode()).isEqualTo("FILE_WRITE_FAILED");

            TestHttp.Response afterDbFailure = readSnapshot(owner, projectId, "story.json");
            assertThat(afterDbFailure.status()).as(afterDbFailure.raw()).isEqualTo(200);
            assertThat(afterDbFailure.dataText("text")).isEqualTo(v1);
            assertThat(afterDbFailure.dataText("revision")).isEqualTo("1");
            assertThat(afterDbFailure.dataText("sha256")).isEqualTo(created.dataText("sha256"));
            assertThat(stat(owner, projectId, "new-file.json").status()).isEqualTo(404);
            assertThat(queryString("SELECT revision::text FROM workspace_file WHERE id = '" + fileId + "'"))
                    .isEqualTo("1");
            assertThat(queryString("SELECT count(*)::text FROM workspace_file_revision WHERE file_id = '"
                    + fileId + "'")).isEqualTo("1");
            // 遗留对象已尽力清理：对象存储中的清单与失败前一致（没有半成品对象残留）。
            assertThat(inventory(projectId)).isEqualTo(before);
        } finally {
            exec("DROP TRIGGER IF EXISTS it_fail_revision_insert ON workspace_file_revision");
            exec("DROP FUNCTION IF EXISTS it_fail_revision_insert()");
        }

        // 故障解除后可正常写入下一版本，对象键不可变且旧对象仍在。
        TestHttp.Response recovered = writeWithRevision(owner, projectId, "story.json", textCanvas("version-two"), "1");
        assertThat(recovered.status()).as(recovered.raw()).isEqualTo(200);
        assertThat(recovered.dataText("revision")).isEqualTo("2");
        assertThat(readSnapshot(owner, projectId, "story.json").dataText("text")).isEqualTo(textCanvas("version-two"));
        String objectKey2 = queryString("SELECT object_key FROM workspace_file WHERE id = '" + fileId + "'");
        assertThat(objectKey2).isNotEqualTo(objectKey1);
        ObjectStorage storage = bean(ObjectStorage.class);
        assertThat(storage.exists(objectKey1)).isTrue();
        assertThat(storage.exists(objectKey2)).isTrue();
    }

    /** 对象存储中该项目文件对象键的清单（用于断言失败后无孤儿残留）。 */
    private StorageInventory inventory(long projectId) {
        ObjectStorage storage = bean(ObjectStorage.class);
        List<String> keys = storage.list("projects/" + projectId + "/files/").stream()
                .map(ObjectStorage.StoredObjectEntry::key).sorted().toList();
        return new StorageInventory(keys);
    }

    /** 在当前测试 Schema 内执行一条 DDL/DML（受检 SQLException 转为测试失败）。 */
    private void exec(String sqlText) {
        try {
            sql(st -> {
                try {
                    st.execute(sqlText);
                } catch (java.sql.SQLException failure) {
                    throw new IllegalStateException("SQL 执行失败: " + failure.getMessage(), failure);
                }
            });
        } catch (Exception failure) {
            throw new IllegalStateException("SQL 执行失败: " + sqlText, failure);
        }
    }

    private record StorageInventory(List<String> keys) {
    }

    // ------------------------------------------------------------------ 权限与隔离

    @Test
    void memberRolesAdminAndCrossProjectRequestsAreEnforced() throws Exception {
        Object[] o1 = registerNamed("wfile_owner", PASSWORD);
        TestHttp owner = (TestHttp) o1[0];
        Object[] ed = registerNamed("wfile_editor", PASSWORD);
        TestHttp editor = (TestHttp) ed[0];
        String editorName = (String) ed[1];
        Object[] out = registerNamed("wfile_outsider", PASSWORD);
        TestHttp outsider = (TestHttp) out[0];
        Object[] o2 = registerNamed("wfile_owner2", PASSWORD);
        TestHttp owner2 = (TestHttp) o2[0];

        long projectId = createProject(owner, "权限项目");
        long otherProjectId = createProject(owner2, "另一个项目");
        addMember(owner, projectId, editorName, "editor");
        addMember(owner2, otherProjectId, editorName, "editor");

        TestHttp.Response shared = put(owner, projectId, "canvases/shared.json", textCanvas("first"));
        assertThat(shared.status()).as(shared.raw()).isEqualTo(200);
        TestHttp.Response other = put(owner2, otherProjectId, "canvases/shared.json",
                textCanvas("other"));
        assertThat(other.status()).as(other.raw()).isEqualTo(200);

        // 成员（editor）可读同一画布，也可写入（编辑器可写）。
        TestHttp.Response editorRead = readSnapshot(editor, projectId, "canvases/shared.json");
        assertThat(editorRead.status()).as(editorRead.raw()).isEqualTo(200);
        assertThat(editorRead.dataText("text")).isEqualTo(textCanvas("first"));
        assertThat(editorRead.dataText("revision")).isEqualTo("1");
        TestHttp.Response editorWrite = writeWithRevision(editor, projectId, "canvases/shared.json",
                textCanvas("second"), "1");
        assertThat(editorWrite.status()).as(editorWrite.raw()).isEqualTo(200);
        assertThat(editorWrite.dataText("revision")).isEqualTo("2");
        assertThat(stat(editor, projectId, "canvases/shared.json").dataText("updatedBy"))
                .isEqualTo(Long.toString(userId(editor)));

        // 非成员：读/写/列举/元数据/删除一律 403。
        assertThat(readSnapshot(outsider, projectId, "canvases/shared.json").status()).isEqualTo(403);
        assertThat(stat(outsider, projectId, "canvases/shared.json").status()).isEqualTo(403);
        assertThat(outsider.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(put(outsider, projectId, "canvases/shared.json", "hijack").status()).isEqualTo(403);
        assertThat(outsider.request("DELETE", "/api/workspaces/files/remove",
                Map.of("projectId", projectId, "path", "canvases/shared.json")).status()).isEqualTo(403);

        // 无成员身份的 system admin 无内容特权。
        assertThat(admin.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(readSnapshot(admin, projectId, "canvases/shared.json").status()).isEqualTo(403);
        assertThat(put(admin, projectId, "canvases/shared.json", "admin-write").status()).isEqualTo(403);

        // 跨项目：参数里塞入另一项目 directory 应拒绝。
        assertThat(readSnapshot(editor, otherProjectId, "canvases/shared.json").dataText("text")).contains("\"other\"");
        TestHttp.Response confusion = editor.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&directory=" + otherProjectId + "&path=" + enc("canvases/shared.json") + "&snapshot=true", null);
        assertThat(confusion.status()).as(confusion.raw()).isEqualTo(400);
        // 非法路径尝试穿越到别的项目/主机目录：拒绝且不影响任何项目内容。
        for (String bad : List.of("../other/canvases/shared.json", "/etc/passwd", "canvases/../../secret",
                "C:/Windows/win.ini", "canvases\\shared.json", "canvases//shared.json")) {
            TestHttp.Response res = put(owner, projectId, bad, "escape-attempt");
            assertThat(res.status()).as(bad + " -> " + res.raw()).isEqualTo(400);
            assertThat(res.errorCode()).isEqualTo("INVALID_PATH");
        }
        assertThat(readSnapshot(owner, projectId, "canvases/shared.json").dataText("text")).contains("\"second\"");
        assertThat(stat(owner2, otherProjectId, "canvases/shared.json").status()).isEqualTo(200);

        // 移除成员后立即失去读写权限。
        long editorId = userId(editor);
        TestHttp.Response removed = owner.request("DELETE",
                "/api/workspaces/projects/" + projectId + "/members/" + editorId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertThat(readSnapshot(editor, projectId, "canvases/shared.json").status()).isEqualTo(403);
        assertThat(put(editor, projectId, "canvases/shared.json", "after-removal").status()).isEqualTo(403);
        assertThat(readSnapshot(owner, projectId, "canvases/shared.json").dataText("text")).contains("\"second\"");
        cleanupLocalAssertions(projectId);
    }

    // ------------------------------------------------------------------ 路径约束与非法移动

    @Test
    void invalidPathsAndIllegalMovesAreRejectedWithoutSideEffects() throws Exception {
        TestHttp owner = register("wfile_paths", PASSWORD);
        long projectId = createProject(owner, "路径校验项目");

        // 非法路径（写入 / 建目录 / 改名目标）一律 400 INVALID_PATH。
        List<String> badPaths = List.of(
                "", " ", "/leading.txt", "trailing/", "a//b.txt", "a/./b.txt", "a/../b.txt", "../escape.txt",
                "dir\\file.txt", "C:/drive.txt", "a:b.txt", "file?.txt", "con.txt", ".git/config", "dotted./x.txt");
        for (String bad : badPaths) {
            TestHttp.Response res = put(owner, projectId, bad, "x");
            assertThat(res.status()).as("write [" + bad + "] -> " + res.raw()).isEqualTo(400);
            assertThat(res.errorCode()).as("write [" + bad + "]").isEqualTo("INVALID_PATH");
            TestHttp.Response mkdir = owner.request("POST", "/api/workspaces/files/mkdir",
                    Map.of("projectId", projectId, "path", bad));
            assertThat(mkdir.status()).as("mkdir [" + bad + "] -> " + mkdir.raw()).isIn(400, 404);
        }
        // 超长路径/超深路径拒绝。
        String longName = "a".repeat(256) + ".txt";
        assertThat(put(owner, projectId, longName, "x").status()).isEqualTo(400);
        String deep = String.join("/", java.util.Collections.nCopies(40, "d")) + "/leaf.txt";
        assertThat(put(owner, projectId, deep, "x").status()).isEqualTo(400);
        // 非法请求未在项目内留下任何条目。
        TestHttp.Response rootList = owner.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null);
        assertThat(rootList.status()).as(rootList.raw()).isEqualTo(200);
        assertThat(entryNames(rootList)).isEmpty();
        cleanupLocalAssertions(projectId);

        var a = put(owner, projectId, "docs/sub/a.json", textCanvas("A"));
        assertThat(a.status()).isEqualTo(200);
        assertThat(put(owner, projectId, "docs/sub/b.json", textCanvas("B")).status()).isEqualTo(200);
        var source = Map.of("projectId", projectId, "path", "docs/sub/a.json", "fileId", a.dataText("id"),
                "revision", a.dataText("revision"));
        for (String target : List.of("docs/sub/a.json", "docs/sub/b.json")) {
            var collision = owner.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas", source,
                    "target", target));
            assertThat(collision.status()).isEqualTo(409);
            assertThat(collision.errorCode()).isEqualTo("EEXIST");
        }
        for (String target : List.of("docs/sub/a.json/c.json", "docs/../x.json")) {
            assertThat(owner.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas", source,
                    "target", target)).status()).isEqualTo(400);
        }
        assertThat(put(owner, projectId, "docs/sub/a.json/child.json", textCanvas("X")).status()).isEqualTo(400);
        for (String target : List.of("docs/sub/child", "docs/sub/b.json", "missing/a.json", "docs/moved")) {
            var move = owner.request("POST", "/api/workspaces/files/rename",
                    Map.of("projectId", projectId, "path", "docs/sub", "target", target));
            assertThat(move.status()).isEqualTo(404);
        }
        assertThat(stat(owner, projectId, "docs/sub/a.json").dataText("revision")).isEqualTo("1");
        assertThat(readSnapshot(owner, projectId, "docs/sub/a.json").dataText("text")).isEqualTo(textCanvas("A"));
        assertThat(readSnapshot(owner, projectId, "docs/sub/b.json").dataText("text")).isEqualTo(textCanvas("B"));
        assertThat(stat(owner, projectId, "docs/moved/a.json").status()).isEqualTo(404);
    }

    // ------------------------------------------------------------------ 画布 + 改名

    private static JsonNode canvasCases() throws IOException {
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(
                Path.of("../../docs/api/122/canvas.json").toFile());
    }

    @Test
    void pairedCanvasRejectsRetiredInputsWithTheExactFieldPath() throws Exception {
        long project = createProject(admin, "拒绝退役输入");
        var cases = canvasCases();
        var file = put(admin, project, "book.json", cases.at("/stale/request/body").asText());
        assertThat(file.status()).as(file.raw()).isEqualTo(200);
        for (String key : List.of("candidate", "subject")) {
            var sample = cases.path(key);
            var url = sample.at("/request/url").asText().replace("projectId=8", "projectId=" + project)
                    .replace("canvas-id", file.dataText("id")).replace("Revision=8", "Revision=1");
            var reply = admin.putBytes(url, sample.at("/request/body").asText().getBytes(StandardCharsets.UTF_8));
            assertThat(reply.status()).as(key).isEqualTo(sample.at("/response/status").asInt());
            assertThat(reply.data()).as(key).isEqualTo(sample.at("/response/body/data"));
        }
    }

    @Test
    void pairedCanvasSavesEmptySourcesAndPreservesBindingsThroughUndo() throws Exception {
        long project = createProject(admin, "预连与撤销");
        var cases = canvasCases();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var canvas = mapper.readTree(cases.at("/save/request/body").textValue());
        for (JsonNode node : canvas.path("nodes")) {
            var data = (com.fasterxml.jackson.databind.node.ObjectNode) node.path("data");
            data.remove(List.of("outputs", "textPath"));
        }
        String original = canvas.toString();
        var first = put(admin, project, "book.json", original);
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        String read = cases.at("/reload/request/url").asText().replace("projectId=8", "projectId=" + project);
        var opened = admin.request("GET", read, null);
        assertThat(opened.dataText("fileId")).isEqualTo(first.dataText("id"));
        assertThat(opened.dataText("text")).isEqualTo(original);
        var image = (com.fasterxml.jackson.databind.node.ObjectNode) canvas.at("/nodes/1/data");
        image.put("label", "改名");
        var saved = writeWithRevision(admin, project, "book.json", canvas.toString(), "1");
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        var edges = (com.fasterxml.jackson.databind.node.ArrayNode) canvas.path("edges");
        edges.add((JsonNode) edges.get(0).deepCopy());
        assertThat(writeWithRevision(admin, project, "book.json", canvas.toString(), "2").errorCode())
                .isEqualTo("INVALID_REFERENCE");
        edges.removeAll();
        assertThat(writeWithRevision(admin, project, "book.json", canvas.toString(), "2").errorCode())
                .isEqualTo("INVALID_REFERENCE");
        var target = (com.fasterxml.jackson.databind.node.ObjectNode) canvas.at("/nodes/3/data");
        target.putArray("mentions");
        target.put("prompt", "  回望 ");
        assertThat(writeWithRevision(admin, project, "book.json", canvas.toString(), "2").status()).isEqualTo(200);
        assertThat(writeWithRevision(admin, project, "book.json", original, "3").status()).isEqualTo(200);
        assertThat(admin.request("GET", read, null).dataText("text")).isEqualTo(original);
        for (String invalid : List.of(original.replace("海 回望", "🌊 回望"), original.replace("\"end\":4", "\"end\":9"),
                original.replace("\"source\":\"img\"", "\"source\":\"v1\""))) {
            assertThat(writeWithRevision(admin, project, "book.json", invalid, "4").errorCode())
                    .isEqualTo("INVALID_REFERENCE");
        }
    }

    @Test
    void pairedCanvasRejectsInvalidSettingsAndForeignGenerationMarkers() throws Exception {
        long project = createProject(admin, "核对设置");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var doc = mapper.readTree(canvasCases().at("/candidate/request/body").textValue());
        var node = (com.fasterxml.jackson.databind.node.ObjectNode) doc.at("/nodes/0");
        var data = node.withObjectProperty("data");
        data.remove("candidates");
        for (String field : List.of("n", "batch", "selectedCandidateIndex", "draft")) {
            data.withObjectProperty("parameters").put(field, 1);
            var result = put(admin, project, "check.json", doc.toString());
            assertThat(result.errorCode()).isEqualTo("UNSUPPORTED_FIELD");
            assertThat(result.dataText("field")).isEqualTo("nodes[0].data.parameters." + field);
            data.withObjectProperty("parameters").remove(field);
        }
        node.put("height", 0);
        assertThat(put(admin, project, "check.json", doc.toString()).status()).isEqualTo(400);
        node.put("height", 100);
        data.put("providerId", "studio");
        assertThat(put(admin, project, "check.json", doc.toString()).status()).isEqualTo(400);
        data.put("modelId", "photo");
        data.putObject("generation").put("owner", userId(admin) + 1).put("key", "foreign");
        assertThat(put(admin, project, "check.json", doc.toString()).status()).isIn(400, 403);
        data.remove("generation");
        data.withObjectProperty("parameters").putObject("other").put("custom", 5);
        assertThat(put(admin, project, "check.json", doc.toString()).status()).isEqualTo(200);
    }

    private static String textCanvas(String label) {
        return """
                {"toonflowCanvas":true,"nodes":[{"id":"text-1","type":"textNode","position":{"x":30,"y":-20},
                "width":300,"height":200,"data":{"prompt":"","mentions":[],"parameters":{},"label":"%s"}}],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """.formatted(label);
    }

    @Test
    void projectRenameKeepsCanvasIdentityAndMembersShareSameCanvas() throws Exception {
        Object[] ow = registerNamed("wfile_rename_owner", PASSWORD);
        TestHttp owner = (TestHttp) ow[0];
        Object[] ed = registerNamed("wfile_rename_editor", PASSWORD);
        TestHttp editor = (TestHttp) ed[0];
        String editorName = (String) ed[1];
        long projectId = createProject(owner, "改名前的项目");
        addMember(owner, projectId, editorName, "editor");

        String canvasJson = textCanvas("第一幕文本");
        TestHttp.Response written = put(owner, projectId, "canvases/主线画布.json", canvasJson);
        assertThat(written.status()).as(written.raw()).isEqualTo(200);
        assertThat(written.dataText("kind")).isEqualTo("canvas");
        assertThat(written.dataText("revision")).isEqualTo("1");
        String fileId = written.dataText("id");
        String sha = written.dataText("sha256");
        // 拒绝非画布 JSON。
        TestHttp.Response plain = put(owner, projectId, "notes/plan.json", "{\"title\":\"不是画布\"}");
        assertThat(plain.status()).isEqualTo(415);
        // 旧标记、嵌套标记、字符串不能被当作现行画布。
        for (String invalid : List.of("{\"__toonflowCanvas__\":true}", "{\"data\":{\"toonflowCanvas\":true}}",
                "{\"toonflowCanvas\":\"true\"}", "{\"label\":\"toonflowCanvas\"}")) {
            assertThat(put(owner, projectId, "notes/other.json", invalid).status()).isEqualTo(415);
        }
        assertThat(entryNames(owner.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null)))
                .containsExactly("canvases");

        // 项目改名：projectId、逻辑路径、文件 id、revision、节点文本与画布内容全部稳定。
        TestHttp.Response renamed = owner.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "改名后的项目"));
        assertThat(renamed.status()).as(renamed.raw()).isEqualTo(200);
        TestHttp.Response afterRename = stat(editor, projectId, "canvases/主线画布.json");
        assertThat(afterRename.status()).as(afterRename.raw()).isEqualTo(200);
        assertThat(afterRename.dataText("id")).isEqualTo(fileId);
        assertThat(afterRename.dataText("kind")).isEqualTo("canvas");
        assertThat(afterRename.dataText("revision")).isEqualTo("1");
        assertThat(afterRename.dataText("sha256")).isEqualTo(sha);
        TestHttp.Response reopened = readSnapshot(editor, projectId, "canvases/主线画布.json");
        assertThat(reopened.status()).as(reopened.raw()).isEqualTo(200);
        assertThat(reopened.dataText("text")).isEqualTo(canvasJson);
        assertThat(reopened.dataText("revision")).isEqualTo("1");

        // 多画布：再建第二张画布，成员可列举全部画布并各自读取；保存其中一张不影响另一张。
        String secondCanvas = textCanvas("第二幕文本");
        TestHttp.Response second = put(editor, projectId, "canvases/第二张画布.json", secondCanvas);
        assertThat(second.status()).as(second.raw()).isEqualTo(200);
        TestHttp.Response listing = owner.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId + "&path=" + enc("canvases"), null);
        assertThat(listing.status()).as(listing.raw()).isEqualTo(200);
        assertThat(entryNames(listing)).containsExactlyInAnyOrder("主线画布.json", "第二张画布.json");
        TestHttp.Response search = owner.request("GET",
                "/api/workspaces/files/search?projectId=" + projectId + "&q=" + enc("画布") + "&kind=canvas", null);
        assertThat(search.status()).isEqualTo(404);
        assertThat(listing.raw()).contains("主线画布.json").contains("第二张画布.json").doesNotContain("plan.json");

        TestHttp.Response editFirst = writeWithRevision(owner, projectId, "canvases/主线画布.json",
                canvasJson.replace("第一幕文本", "已编辑文本"), "1");
        assertThat(editFirst.status()).as(editFirst.raw()).isEqualTo(200);
        assertThat(editFirst.dataText("revision")).isEqualTo("2");
        assertThat(readSnapshot(owner, projectId, "canvases/主线画布.json").dataText("text"))
                .contains("已编辑文本");
        assertThat(readSnapshot(owner, projectId, "canvases/第二张画布.json").dataText("text"))
                .isEqualTo(secondCanvas);
        assertThat(readSnapshot(editor, projectId, "canvases/第二张画布.json").dataText("revision")).isEqualTo("1");
        cleanupLocalAssertions(projectId);
    }

    // ------------------------------------------------------------------ 画布节点文本 / 媒体 / 越权引用

    @Test
    void canvasRestoresTextAndMediaFromObjectStorageAfterRestartAndRejectsForeignReferences(
            @org.junit.jupiter.api.io.TempDir Path directory) throws Exception {
        Object[] ow = registerNamed("wfile_media_owner", PASSWORD);
        TestHttp owner = (TestHttp) ow[0];
        String ownerName = (String) ow[1];
        Object[] ed = registerNamed("wfile_media_editor", PASSWORD);
        TestHttp editor = (TestHttp) ed[0];
        String editorName = (String) ed[1];
        Object[] ot = registerNamed("wfile_media_other", PASSWORD);
        TestHttp other = (TestHttp) ot[0];
        long editorId = userId(editor);

        long projectId = createProject(owner, "画布素材项目");
        long otherProjectId = createProject(other, "外部项目");
        addMember(owner, projectId, editorName, "editor");

        byte[] png = concat(new byte[] {(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A},
                "storyboard-frame-001".getBytes(StandardCharsets.UTF_8));
        byte[] mp4 = concat(new byte[] {0, 0, 0, 0x18, 'f', 't', 'y', 'p', 'i', 's', 'o', 'm'},
                "video-clip-payload".getBytes(StandardCharsets.UTF_8));
        byte[] mp3 = concat(new byte[] {'I', 'D', '3', 3, 0, 0, 0, 0, 0, 0},
                "audio-voice-payload".getBytes(StandardCharsets.UTF_8));
        String nodeText = "# 第一幕旁白\n\n夜深了，工作室的灯还亮着。\n";

        String canvasPath = "canvases/第一集.json";
        String imagePath = "assets/image-1/storyboard.png";
        String videoPath = "assets/video-1/clip.mp4";
        String audioPath = "assets/audio-1/voice.mp3";
        String textPath = "assets/story/content.md";

        // 1) 节点媒体与文本按工作区相对路径写入 RustFS，stat 返回媒体类型且不泄露对象地址。
        assertThat(putBytes(owner, projectId, imagePath, png, "").status()).isEqualTo(200);
        assertThat(putBytes(owner, projectId, videoPath, mp4, "").status()).isEqualTo(200);
        assertThat(putBytes(owner, projectId, audioPath, mp3, "").status()).isEqualTo(200);
        TestHttp.Response imageStat = stat(owner, projectId, imagePath);
        assertThat(imageStat.status()).as(imageStat.raw()).isEqualTo(200);
        assertThat(imageStat.dataText("kind")).isEqualTo("image");
        assertThat(imageStat.dataText("mimeType")).isEqualTo("image/png");
        assertThat(stat(owner, projectId, videoPath).dataText("kind")).isEqualTo("video");
        assertThat(stat(owner, projectId, audioPath).dataText("kind")).isEqualTo("audio");

        MediaTestTools.install(bean(FfmpegCatalog.class));
        var media = new TimelineMedia(bean(FfmpegExecuteService.class).requireTools().ffmpeg(), directory);
        var cases = canvasCases();
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var history = mapper.readTree(Path.of("../../docs/api/122/history.json").toFile());
        var initial = mapper.readTree(cases.at("/save/request/body").textValue());
        for (var node : initial.path("nodes")) ((ObjectNode) node.path("data")).remove(List.of("outputs", "textPath"));
        var created = put(owner, projectId, canvasPath, initial.toString());
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        var textWritten = saveText(owner, projectId, canvasPath, "story", nodeText, null);
        ((ObjectNode) initial.at("/nodes/0/data")).put("textPath", textPath);
        var image = TimelineMedia.upload(owner, projectId, "海.png", "image/png", png);
        var audio = TimelineMedia.upload(owner, projectId, "旁白.wav", "audio/wav", media.audio(6, 460));
        var film = media.video("red", 6, 0);
        var video = TimelineMedia.upload(owner, projectId, "镜头.mp4", "video/mp4", film);
        for (int i = 1; i < 6; i++) {
            var node = initial.at("/nodes/" + i);
            String id = node.path("id").textValue();
            var source = switch (i) {
                case 1 -> image;
                case 2 -> audio;
                default -> video;
            };
            var added = CanvasFiles.place(owner, projectId, canvasPath, id, source);
            assertThat(added.data().at("/nodeIds/0").textValue()).isEqualTo(id);
            var saved = mapper.readTree(readSnapshot(owner, projectId, canvasPath).dataText("text"));
            var kind = node.path("type").textValue().replace("Node", "");
            var outputs = saved.at("/nodes/" + i + "/data/outputs");
            var value = outputs.at("/" + kind + "/value");
            assertThat(value.path("version").asLong()).isPositive();
            assertThat(value.path("resultId").textValue()).isNotBlank();
            assertThat(value.path("url").textValue()).isEqualTo("assets/canvas-media/" + value.path("resultId").textValue());
            if (i != 1) assertThat(value.path("durationMs").asLong()).isEqualTo(6000);
            ((ObjectNode) node.path("data")).set("outputs", outputs);
        }
        var stage = writeWithRevision(owner, projectId, canvasPath, initial.toString(), "7");
        assertThat(stage.dataText("revision")).isEqualTo("8");
        var sample = cases.path("save");
        var url = sample.at("/request/url").textValue().replace("projectId=8", "projectId=" + projectId)
                .replace("book.json", enc(canvasPath)).replace("canvas-id", created.dataText("id"));
        var canvasWritten = owner.putBytes(url, mapper.writeValueAsBytes(initial));
        assertThat(canvasWritten.status()).as(canvasWritten.raw()).isEqualTo(sample.at("/response/status").asInt());
        assertThat(canvasWritten.dataText("id")).isEqualTo(created.dataText("id"));
        assertThat(canvasWritten.dataText("revision")).isEqualTo(sample.at("/response/body/data/revision").textValue());
        var tide = media.video("blue", 4, 0);
        var replacement = TimelineMedia.upload(owner, projectId, "潮汐.mp4", "video/mp4", tide);
        var prepare = history.at("/targetPrepare/request");
        var params = (ObjectNode) prepare.path("body");
        params.put("projectId", projectId).put("expectedFileId", created.dataText("id")).put("path", canvasPath);
        params.putArray("sources").add(replacement);
        var plan = owner.request("POST", prepare.path("url").textValue(), params);
        assertThat(plan.status()).as(plan.raw()).isEqualTo(history.at("/targetPrepare/response/status").asInt());
        assertThat(plan.data().path("sharing").asBoolean()).isTrue();
        var commit = history.at("/targetConfirm/request");
        var confirmed = owner.request("POST", commit.path("url").textValue(),
                ((ObjectNode) commit.path("body")).put("token", plan.dataText("token")));
        assertThat(confirmed.status()).as(confirmed.raw()).isEqualTo(history.at("/targetConfirm/response/status").asInt());
        assertThat(confirmed.data().path("nodeIds")).isEqualTo(history.at("/targetConfirm/response/body/data/nodeIds"));
        var fresh = mapper.readTree(readSnapshot(owner, projectId, canvasPath).dataText("text"));
        var current = fresh.at("/nodes/3/data/outputs/video/value");
        assertThat(current.path("resultId")).isNotEqualTo(initial.at("/nodes/3/data/outputs/video/value/resultId"));
        assertThat(current.path("durationMs").asLong()).isEqualTo(4000);
        ((ObjectNode) initial.at("/nodes/3/data")).set("outputs", fresh.at("/nodes/3/data/outputs"));
        assertThat(fresh).isEqualTo(initial);
        var canvasV1 = initial.toString();
        assertThat(canvasV1).doesNotContain("X-Amz", "Signature=", "http://", "https://", "192.168.1.102");
        TestHttp.Response canvasStat = stat(owner, projectId, canvasPath);
        assertThat(canvasStat.status()).as(canvasStat.raw()).isEqualTo(200);
        assertThat(canvasStat.raw()).doesNotContain("X-Amz", "Signature=", "192.168.1.102", "objectKey",
                "projects/" + projectId + "/files/");

        // 2) 成员读取同一画布（稳定 projectId，不依赖本地目录），并可在乐观锁保护下继续保存。
        TestHttp.Response editorRead = readSnapshot(editor, projectId, canvasPath);
        assertThat(editorRead.status()).as(editorRead.raw()).isEqualTo(200);
        assertThat(editorRead.dataText("text")).isEqualTo(canvasV1);
        assertThat(editorRead.dataText("revision")).isEqualTo("10");
        assertThat(editorRead.dataText("sha256")).isEqualTo(canvasStat.dataText("sha256"));

        String canvasV2 = canvasV1.replace("\"label\":\"剧本\"", "\"label\":\"剧本（修订）\"");
        TestHttp.Response editorSave = writeWithRevision(editor, projectId, canvasPath, canvasV2, "10");
        assertThat(editorSave.status()).as(editorSave.raw()).isEqualTo(200);
        assertThat(editorSave.dataText("revision")).isEqualTo("11");
        assertThat(editorSave.dataText("sha256")).isNotEqualTo(canvasStat.dataText("sha256"));
        // 旧版本保存被拒且不静默覆盖；冲突携带当前版本与更新者，供前端向创作者展示。
        TestHttp.Response staleOwnerSave = writeWithRevision(owner, projectId, canvasPath,
                canvasV1.replace("剧本", "旧版覆盖"), "10");
        assertThat(staleOwnerSave.status()).isEqualTo(409);
        assertThat(staleOwnerSave.errorCode()).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(staleOwnerSave.dataText("currentRevision")).isEqualTo("11");
        assertThat(staleOwnerSave.dataText("updatedBy")).isEqualTo(Long.toString(editorId));
        TestHttp.Response ownerAfterConflict = readSnapshot(owner, projectId, canvasPath);
        assertThat(ownerAfterConflict.dataText("text")).isEqualTo(canvasV2);
        assertThat(ownerAfterConflict.dataText("revision")).isEqualTo("11");

        // 节点文本经文本快照保存：成员编辑后 revision 递增，旧内容被替换。
        String textV2 = nodeText + "\n第二行：剪映室还亮着灯。\n";
        TestHttp.Response textSaved = saveText(editor, projectId, canvasPath, "story", textV2, textPath);
        assertThat(textSaved.dataText("kind")).isEqualTo("canvasText");
        assertThat(textSaved.dataText("fileId")).isEqualTo(textWritten.dataText("fileId"));
        assertThat(textSaved.dataText("revision")).isEqualTo("2");

        // 3) 重启：新 Spring 上下文、新端口、新会话，画布、节点文本与媒体仍可从 RustFS 恢复。
        cleanupLocalAssertions(projectId);
        ConfigurableApplicationContext secondary = bootSecondaryContext();
        try {
            int secondPort = ((ServletWebServerApplicationContext) secondary).getWebServer().getPort();
            TestHttp freshOwner = new TestHttp(secondPort);
            assertThat(freshOwner.request("POST", "/api/auth/login",
                    Map.of("username", ownerName, "password", PASSWORD)).status()).isEqualTo(200);
            TestHttp freshEditor = new TestHttp(secondPort);
            assertThat(freshEditor.request("POST", "/api/auth/login",
                    Map.of("username", editorName, "password", PASSWORD)).status()).isEqualTo(200);

            TestHttp.Response reopenedCanvas = freshEditor.request("GET",
                    "/api/workspaces/files/read?projectId=" + projectId + "&path=" + enc(canvasPath)
                            + "&snapshot=true", null);
            assertThat(reopenedCanvas.status()).as(reopenedCanvas.raw()).isEqualTo(200);
            assertThat(reopenedCanvas.dataText("text")).isEqualTo(canvasV2);
            assertThat(reopenedCanvas.dataText("revision")).isEqualTo("11");
            assertThat(getBinary(secondPort, freshEditor, projectId, current.path("url").textValue(), Map.of())
                    .body()).isEqualTo(tide);
            assertThat(reopenedCanvas.dataText("sha256")).isEqualTo(editorSave.dataText("sha256"));

            TestHttp.Response reopenedText = readSnapshot(freshEditor, projectId, textPath);
            assertThat(reopenedText.status()).as(reopenedText.raw()).isEqualTo(200);
            assertThat(reopenedText.dataText("text")).isEqualTo(textV2);
            assertThat(reopenedText.dataText("revision")).isEqualTo("2");

            RawBinary imageBytes = getBinary(secondPort, freshEditor, projectId, imagePath, Map.of());
            assertThat(imageBytes.status()).as(new String(imageBytes.body(), StandardCharsets.UTF_8)).isEqualTo(200);
            assertThat(imageBytes.body()).isEqualTo(png);
            assertThat(imageBytes.headers().firstValue("content-type").orElse("")).isEqualTo("image/png");
            assertThat(imageBytes.headers().firstValue("accept-ranges").orElse("")).isEqualTo("bytes");
            assertThat(imageBytes.headers().firstValue("x-content-type-options").orElse("")).isEqualTo("nosniff");
            RawBinary videoBytes = getBinary(secondPort, freshEditor, projectId, videoPath, Map.of());
            assertThat(videoBytes.status()).isEqualTo(200);
            assertThat(videoBytes.body()).isEqualTo(mp4);
            assertThat(videoBytes.headers().firstValue("content-type").orElse("")).isEqualTo("video/mp4");
            RawBinary audioBytes = getBinary(secondPort, freshOwner, projectId, audioPath, Map.of());
            assertThat(audioBytes.status()).isEqualTo(200);
            assertThat(audioBytes.body()).isEqualTo(mp3);
            assertThat(audioBytes.headers().firstValue("content-type").orElse("")).isEqualTo("audio/mpeg");
            RawBinary partial = getBinary(secondPort, freshEditor, projectId, imagePath, Map.of("Range", "bytes=0-7"));
            assertThat(partial.status()).isEqualTo(206);
            assertThat(partial.body()).isEqualTo(Arrays.copyOf(png, 8));
            assertThat(partial.headers().firstValue("content-range").orElse(""))
                    .isEqualTo("bytes 0-7/" + png.length);

            TestHttp.Response recursiveList = freshEditor.request("GET",
                    "/api/workspaces/files/list?projectId=" + projectId + "&recursive=true", null);
            assertThat(recursiveList.status()).as(recursiveList.raw()).isEqualTo(200);
            assertThat(recursiveList.data().path("entries").findValuesAsText("path"))
                    .contains(canvasPath).doesNotContain(imagePath, videoPath, audioPath, textPath);

            // 画布与媒体的内容确实存放在对象存储（隔离前缀内），而非本地持久化目录。
            ObjectStorage storage = bean(ObjectStorage.class);
            String imageObjectKey = queryString("SELECT object_key FROM workspace_file WHERE project_id = "
                    + projectId + " AND logical_path = '" + imagePath + "' AND deleted_at IS NULL");
            assertThat(imageObjectKey).startsWith("projects/" + projectId + "/files/").contains("/v1/")
                    .endsWith("/content");
            assertThat(storage.exists(imageObjectKey)).isTrue();
            assertThat(storage.readAll(imageObjectKey, 1024)).isEqualTo(png);
            TestHttp.Response mediaStat = stat(freshEditor, projectId, imagePath);
            assertThat(mediaStat.status()).as(mediaStat.raw()).isEqualTo(200);
            assertThat(mediaStat.dataText("kind")).isEqualTo("image");
            assertThat(mediaStat.dataText("revision")).isEqualTo("1");
            cleanupLocalAssertions(projectId);
        } finally {
            secondary.close();
        }

        // 4) 越权引用：项目外用户改写引用路径或参数都拿不到授权项目的内容。
        TestHttp.Response otherReadCanvas = readSnapshot(other, projectId, canvasPath);
        assertThat(otherReadCanvas.status()).isEqualTo(403);
        assertThat(otherReadCanvas.raw()).doesNotContain("toonflowCanvas");
        RawBinary otherReadImage = getBinary(port, other, projectId, imagePath, Map.of());
        assertThat(otherReadImage.status()).isEqualTo(403);
        assertThat(otherReadImage.body()).isNotEqualTo(png);
        assertThat(new String(otherReadImage.body(), StandardCharsets.UTF_8))
                .doesNotContain("storyboard-frame-001");
        assertThat(stat(other, projectId, imagePath).status()).isEqualTo(403);
        assertThat(other.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(other.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + enc(imagePath), null).status()).isEqualTo(403);
        assertThat(other.anonymous("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + enc(imagePath), null).status()).isEqualTo(401);

        // 目标项目没有该文件时，不能保存指向其他项目同名素材的引用，也不能读取其字节。
        var foreign = initial.deepCopy();
        ((ObjectNode) foreign.at("/nodes/0/data")).remove("textPath");
        String foreignCanvas = foreign.toString();
        String foreignPath = "canvases/引用他人素材.json";
        TestHttp.Response refused = put(other, otherProjectId, foreignPath, foreignCanvas);
        assertThat(refused.status()).as(refused.raw()).isEqualTo(409);
        assertThat(refused.errorCode()).isEqualTo("RESULT_VERSION_CONFLICT");
        assertThat(stat(other, otherProjectId, foreignPath).status()).isEqualTo(404);
        assertThat(getBinary(port, other, otherProjectId, imagePath, Map.of()).status()).isEqualTo(404);
        // 路径穿越 / 绝对路径 / 反斜杠一律 400 INVALID_PATH，不能借此跨项目或读主机文件。
        for (String bad : List.of("../assets/image-1/storyboard.png", "../../etc/passwd", "/etc/passwd",
                "assets\\image-1\\storyboard.png", "assets/../../" + projectId + "/" + imagePath)) {
            RawBinary res = getBinary(port, other, otherProjectId, bad, Map.of());
            assertThat(res.status()).as(bad + " -> " + new String(res.body(), StandardCharsets.UTF_8))
                    .isEqualTo(400);
            assertThat(new String(res.body(), StandardCharsets.UTF_8)).as(bad).contains("INVALID_PATH");
        }
        // 同一相对路径在两个项目各自独立：other 在自己项目写入同名路径只影响自己的内容。
        byte[] otherPng = concat(png, "other".getBytes(StandardCharsets.UTF_8));
        assertThat(putBytes(other, otherProjectId, imagePath, otherPng, "").status()).isEqualTo(200);
        TestHttp.Response foreignWritten = put(other, otherProjectId, foreignPath, foreignCanvas);
        assertThat(foreignWritten.errorCode()).isEqualTo("RESULT_VERSION_CONFLICT");
        RawBinary otherOwn = getBinary(port, other, otherProjectId, imagePath, Map.of());
        assertThat(otherOwn.status()).isEqualTo(200);
        assertThat(otherOwn.body()).isEqualTo(otherPng);
        RawBinary ownerStillOriginal = getBinary(port, owner, projectId, imagePath, Map.of());
        assertThat(ownerStillOriginal.status()).isEqualTo(200);
        assertThat(ownerStillOriginal.body()).isEqualTo(png);

        // 被移出项目后立即失去画布与媒体读取权限。
        TestHttp.Response removed = owner.request("DELETE",
                "/api/workspaces/projects/" + projectId + "/members/" + editorId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        var denied = editor.putBytes(url, cases.at("/denied/request/body").textValue().getBytes(StandardCharsets.UTF_8));
        assertThat(denied.status()).isEqualTo(cases.at("/denied/response/status").asInt());
        assertThat(denied.errorCode()).isEqualTo(cases.at("/denied/response/body/data/code").textValue());
        assertThat(readSnapshot(editor, projectId, canvasPath).status()).isEqualTo(403);
        assertThat(getBinary(port, editor, projectId, imagePath, Map.of()).status()).isEqualTo(403);
        assertThat(readSnapshot(owner, projectId, canvasPath).dataText("text")).isEqualTo(canvasV2);
        cleanupLocalAssertions(projectId);
        cleanupLocalAssertions(otherProjectId);
    }

    // ------------------------------------------------------------------ 重启辅助

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private record RawBinary(int status, byte[] body, HttpHeaders headers) {
    }

    /** 直接经 HTTP 读取二进制内容端点（带会话 Cookie），用于校验字节与 Range/安全响应头。 */
    private RawBinary getBinary(int targetPort, TestHttp actor, long projectId, String path,
            Map<String, String> extraHeaders) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + targetPort + "/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + enc(path));
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
        if (actor != null && actor.cookie() != null) {
            builder.header("Cookie", "takeOneSession=" + actor.cookie());
        }
        extraHeaders.forEach(builder::header);
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(builder.build(),
                HttpResponse.BodyHandlers.ofByteArray());
        return new RawBinary(response.statusCode(), response.body(), response.headers());
    }

    private ConfigurableApplicationContext bootSecondaryContext() {
        com.toonflow.server.support.TestDatabase.Remote db = remoteInstance();
        SpringApplication application = new SpringApplication(ToonflowServerApplication.class);
        application.setWebApplicationType(WebApplicationType.SERVLET);
        TestStorage.Config config = storageConfig();
        Map<String, Object> overrides = new LinkedHashMap<>();
        overrides.put("toonflow.storage.key-prefix", storageKeyPrefix());
        overrides.put("toonflow.storage.endpoint", config.endpoint());
        overrides.put("toonflow.storage.access-key", config.accessKey());
        overrides.put("toonflow.storage.secret-key", config.secretKey());
        overrides.put("toonflow.storage.bucket", storageBucket());
        overrides.put("toonflow.storage.manage-bucket", "false");
        if (config.region() != null && !config.region().isBlank()) {
            overrides.put("toonflow.storage.region", config.region());
        }
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("workspaceFileSecondary", overrides)));
        String jdbcUrl = db.urlWithSchema(schema) + "&options=-c%20search_path%3D" + schema;
        String[] args = new String[] {
                "--server.port=0",
                "--server.address=127.0.0.1",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + db.username(),
                "--spring.datasource.password=" + db.password(),
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.create-schemas=false",
                "--toonflow.data-dir=" + dataDirectory,
                "--spring.web.resources.static-locations=" + staticDirectory().toUri()
        };
        return application.run(args);
    }
}
