package com.toonflow.server;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CompatibilityAudit;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.FileRow;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository.RevisionRow;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageProperties;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URLEncoder;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 合成历史样本专用，无外部项目、连接串或正式提交入口。 */
class MigrationRehearsalIntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final List<String> staged = new ArrayList<>();
    private JdbcTemplate db;
    private WorkspaceFileRepository files;
    private ObjectStorage storage;
    private long project;
    private long user;
    private TestHttp owner;
    private TestHttp outsider;

    @Test
    void rehearse(@org.junit.jupiter.api.io.TempDir Path migrations) throws Exception {
        db = bean(JdbcTemplate.class);
        files = bean(WorkspaceFileRepository.class);
        storage = bean(ObjectStorage.class);
        assertTrue(schema.matches("test_v11_[a-f0-9]+"));
        assertEquals(schema, db.queryForObject("select current_schema()", String.class));
        assertTrue(storageConfigured());
        assertNotEquals(storageConfig().bucket(), storageBucket());
        assertEquals("tests/" + schema + "/", bean(StorageProperties.class).getKeyPrefix());
        owner = register("restore", UUID.randomUUID() + "a1Z");
        outsider = register("outside", UUID.randomUUID() + "a1Z");
        user = userId(owner);
        project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "隔离演练")).data().path("id").asLong();
        assertTrue(project > 0);
        var audit = new CompatibilityAudit(bean(DataSource.class), storage);
        // 非空库尚无画布时也必须能发现存量依赖缺失。仅改本次测试 Schema。
        db.execute("ALTER TABLE canvas_result_binding RENAME TO unavailable_result_binding");
        try {
            assertThrows(IllegalStateException.class, () -> audit.inspect().requirePass());
        } finally {
            db.execute("ALTER TABLE unavailable_result_binding RENAME TO canvas_result_binding");
        }
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        var samples = new ArrayList<Sample>();
        for (var input : JSON.readTree(bun(null))) samples.add(new Sample(input));
        assertFalse(samples.isEmpty());
        byte[] blank = "{\"toonflowCanvas\":true,\"viewport\":{\"x\":0,\"y\":0,\"zoom\":1},\"nodes\":[],\"edges\":[]}".getBytes(UTF_8);
        seed("blank.json", blank, "canvas", "application/json");
        int before = revisions();
        var seededCounts = counts();
        assertEquals(samples.size(), audit.inspect().failures().get("format"));
        var guard = new StartupCheck().localGuard(bean(StorageProperties.class), bean(DataSource.class));
        var flyway = bean(Flyway.class);
        assertThrows(IllegalStateException.class, () -> guard.migrate(flyway));
        for (var sample : samples) assertEquals(400, read(owner, sample.path).status());

        staged.clear();
        tx.executeWithoutResult(status -> {
            samples.forEach(Sample::apply);
            status.setRollbackOnly();
        });
        staged.forEach(storage::delete);
        assertEquals(seededCounts, counts());
        for (var sample : samples) sample.original();
        assertEquals(samples.size(), audit.inspect().failures().get("format"));

        // 回滚试写后固化结果 ID、文件身份和完整目标字节，模拟重启后重新载入同一份计划。
        byte[] plan = JSON.writeValueAsBytes(samples.stream().map(Sample::freeze).toList());
        var replaced = restore(plan);
        staged.clear();
        tx.executeWithoutResult(status -> {
            status.setRollbackOnly();
            // 同路径同内容的新文件不能继承旧文件身份。
            assertEquals(1, db.update("""
                    UPDATE workspace_file SET logical_path='moved.md' WHERE project_id=? AND logical_path='assets/story/content.md'
                    """, project));
            var sample = replaced.stream().filter(s -> s.input.at("/bodies/0/existing").asBoolean()).findFirst().orElseThrow();
            body(sample.input.at("/bodies/0"));
            assertThrows(IllegalStateException.class, sample::apply);
        });
        staged.forEach(storage::delete);
        assertEquals(seededCounts, counts());
        var first = restore(plan);
        tx.executeWithoutResult(status -> first.forEach(Sample::apply));
        var committed = counts();
        assertTrue(revisions() > before);
        var retry = restore(plan);
        tx.executeWithoutResult(status -> retry.forEach(Sample::apply));
        assertEquals(committed, counts());
        var report = audit.inspect();
        report.requirePass();
        assertEquals(1, report.projectsWithCanvas());
        assertEquals(1, report.blankCanvases());
        assertEquals(samples.size() + 1, report.canvases());
        assertArrayEquals(blank, read(owner, "blank.json").dataText("text").getBytes(UTF_8));
        guard.migrate(flyway);
        java.nio.file.Files.writeString(migrations.resolve("V999999__pending.sql"), "SELECT 1;");
        var future = Flyway.configure().dataSource(bean(DataSource.class)).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration", "filesystem:" + migrations).load();
        assertEquals(1, future.info().pending().length);
        assertThrows(IllegalStateException.class, () -> guard.migrate(future));
        assertEquals(1, future.info().pending().length);
        var opened = JSON.createArrayNode();
        for (var sample : retry) sample.verify(opened);
        bun(opened);
        audit.inspect().requirePass();
        checkLegacyMarker(audit);
        assertThrows(IllegalStateException.class, () -> tx.executeWithoutResult(s -> samples.forEach(Sample::apply)));
        assertTrue(db.update("UPDATE canvas_media SET undo_until=now()+interval '1 minute'") > 0);
        assertTrue(audit.inspect().failures().containsKey("media"));
        db.update("UPDATE canvas_media SET undo_until=NULL");
        assertTrue(db.update("DELETE FROM canvas_text_binding") > 0);
        assertTrue(audit.inspect().failures().containsKey("binding"));
        db.update("INSERT INTO sys_setting (setting_key,setting_value,updated_at,user_id) VALUES ('retiredSetting','{}',now(),?)", user);
        assertEquals(1, audit.inspect().failures().get("settings"));
        System.out.printf("rehearsal converted=%d blank=%d unavailableModels=%d rollback=ok retry=ok reopen=ok copy=ok%n",
                samples.size(), report.blankCanvases(), samples.stream().mapToInt(s -> s.input.path("unavailable").asInt()).sum());
    }

    private void checkLegacyMarker(CompatibilityAudit audit) throws Exception {
        String file = seed("pending.json", """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"edges":[],
                 "nodes":[{"id":"poster","type":"imageNode","position":{"x":0,"y":0},"width":304,"height":178,
                 "data":{"label":"海报","prompt":"","parameters":{},"mentions":[],
                 "generation":{"owner":%d,"key":"legacy"}}}]}
                """.formatted(user).getBytes(UTF_8), "canvas", "application/json");
        db.update("INSERT INTO canvas_shot_binding(file_id,node_id,marker_id) VALUES (?,'poster',?)",
                file, UUID.randomUUID().toString());
        assertEquals(Map.of("generation", 1), audit.inspect().failures());
        // 受理前不能切换，普通只读检查仍能识别有效登记。
        db.update("""
                INSERT INTO generation_request(owner_id,request_key,project_id,file_id,node_id,media_type,
                    marker_id,initial_digest,input_digest,settings_digest)
                SELECT ?,'legacy',?,file_id,node_id,'image',marker_id,repeat('a',64),repeat('b',64),repeat('c',64)
                FROM canvas_shot_binding WHERE file_id=? AND node_id='poster'
                """, user, project, file);
        audit.inspect().requirePass();
        assertEquals(Map.of("submitting", 1), audit.inspect(true).failures());
        assertEquals(1, db.update("DELETE FROM generation_request WHERE owner_id=? AND request_key='legacy'", user));
        String task = UUID.randomUUID().toString();
        db.update("""
                INSERT INTO media_generation_task(id,user_id,project_id,media_type,provider_id,model_id,
                    idempotency_key,status,generation_snapshot,created_at,updated_at)
                VALUES (?,?,?,'image','studio','picture','legacy','completed',
                    jsonb_build_object('canvasTarget',jsonb_build_object('fileId',?::text,'nodeId','poster')),now(),now())
                """, task, user, project, file);
        assertEquals(Map.of("generation", 1), audit.inspect().failures());
        // 仅在合成样本中演练离线登记。预检本身不能补写或重发任务。
        assertEquals(1, db.update("""
                INSERT INTO generation_request(owner_id,request_key,project_id,file_id,node_id,media_type,marker_id,state,task_id)
                SELECT t.user_id,t.idempotency_key,t.project_id,b.file_id,b.node_id,t.media_type,b.marker_id,'accepted',t.id
                FROM media_generation_task t JOIN canvas_shot_binding b
                  ON t.generation_snapshot #>> '{canvasTarget,fileId}'=b.file_id
                 AND t.generation_snapshot #>> '{canvasTarget,nodeId}'=b.node_id
                WHERE t.user_id=? AND t.project_id=? AND t.idempotency_key='legacy' AND b.marker_id IS NOT NULL
                """, user, project));
        audit.inspect(true).requirePass();
        String url = "/api/ai/media/requests/legacy?projectId=" + project;
        assertEquals(task, owner.request("GET", url, null).dataText("taskId"));
        assertTrue(Set.of(403, 404).contains(outsider.request("GET", url, null).status()));
        db.update("UPDATE media_generation_task SET generation_snapshot='{}' WHERE id=?", task);
        assertEquals(Map.of("generation", 1), audit.inspect().failures());
    }

    private byte[] bun(JsonNode documents) throws Exception {
        var builder = new ProcessBuilder("bun", "--no-env-file", "scripts/ops/rehearsalInput.ts",
                documents == null ? "plan" : "check").directory(Path.of("../..").toFile());
        builder.environment().keySet().removeIf(k -> k.startsWith("TOONFLOW_"));
        var process = builder.redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try (var stdin = process.getOutputStream()) {
            if (documents != null) JSON.writeValue(stdin, documents);
        }
        var result = process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor());
        return result;
    }

    private List<Sample> restore(byte[] plan) throws Exception {
        return java.util.Arrays.stream(JSON.readValue(plan, Plan[].class)).map(Sample::new).toList();
    }

    private List<Integer> counts() {
        return List.of(revisions(), storage.list("projects/" + project + "/files/").size(),
                db.queryForObject("SELECT count(*) FROM canvas_result_binding", Integer.class),
                db.queryForObject("SELECT count(*) FROM canvas_text_binding", Integer.class));
    }

    private int revisions() {
        return db.queryForObject("select count(*) from workspace_file_revision", Integer.class);
    }

    private TestHttp.Response read(TestHttp http, String path) throws Exception {
        return http.request("GET", "/api/workspaces/files/read?projectId=" + project + "&snapshot=true&path="
                + URLEncoder.encode(path, UTF_8), null);
    }

    private static String hash(byte[] bytes) {
        return RevisionUtils.sha256(bytes);
    }

    private String upload(String id, int revision, byte[] bytes, String mime) {
        var key = StorageObjectKeys.workspaceFileAttempt(project, UUID.fromString(id), revision, UUID.randomUUID());
        storage.putBytes(key, bytes, mime);
        staged.add(key);
        return key;
    }

    private String seed(String path, byte[] bytes, String kind, String mime) {
        var now = OffsetDateTime.now();
        var id = UUID.randomUUID().toString();
        var key = upload(id, 1, bytes, mime);
        assertEquals(1, files.insertFile(new FileRow(id, project, path, kind, path.substring(path.lastIndexOf('/') + 1),
                mime, key, bytes.length, 1, hash(bytes), "utf-8", user, user, now, now)));
        assertEquals(1, files.insertRevision(new RevisionRow(id, project, 1, key, bytes.length, hash(bytes),
                mime, "utf-8", user, now)));
        return id;
    }

    private String body(JsonNode item) {
        return seed("assets/" + item.path("id").asText() + "/content.md", item.path("text").asText().getBytes(UTF_8),
                "document", "text/markdown");
    }

    private record Image(String result, String key, long size, String digest) {}
    private record BodyIdentity(String id, long revision) {}
    private record Plan(String id, String path, JsonNode input, List<Image> images, Map<String, BodyIdentity> existing) {}

    private class Sample {
        final JsonNode input;
        final String path;
        final String id;
        final byte[] old;
        final ObjectNode next;
        final List<CanvasMedia.Result> images = new ArrayList<>();
        final Map<String, BodyIdentity> existing = new java.util.HashMap<>();

        Plan freeze() {
            return new Plan(id, path, input, images.stream()
                    .map(i -> new Image(i.resultId(), i.objectKey(), i.sizeBytes(), i.sha256())).toList(), Map.copyOf(existing));
        }

        Sample(Plan plan) {
            path = plan.path();
            id = plan.id();
            input = plan.input();
            existing.putAll(plan.existing());
            old = input.get("old").toString().getBytes(UTF_8);
            next = (ObjectNode) input.get("next");
            for (var i : plan.images()) {
                images.add(new CanvasMedia.Result(i.result(), 1, i.key(), "image/png", i.size(), i.digest(), null));
            }
        }

        Sample(JsonNode input) {
            path = UUID.randomUUID() + ".json";
            this.input = input;
            old = input.get("old").toString().getBytes(UTF_8);
            id = seed(path, old, "canvas", "application/json");
            next = (ObjectNode) input.get("next");
            for (var item : input.get("bodies")) {
                if (item.path("existing").asBoolean()) {
                    existing.put(item.path("id").asText(), new BodyIdentity(body(item), 1));
                }
            }
            for (var item : input.get("images")) {
                var bytes = Base64.getDecoder().decode(item.get("bytes").asText());
                assertEquals(item.get("hash").asText(), hash(bytes));
                String key = upload(UUID.randomUUID().toString(), 1, bytes, "image/png");
                images.add(new CanvasMedia.Result(UUID.randomUUID().toString(), 1, key, "image/png",
                        bytes.length, hash(bytes), null));
            }
        }

        void original() {
            var key = db.queryForObject("SELECT object_key FROM workspace_file_revision WHERE file_id=? AND revision=1",
                    String.class, id);
            assertArrayEquals(old, storage.readAll(key, old.length));
        }

        void apply() {
            var row = db.queryForMap("""
                    SELECT revision,sha256 FROM workspace_file WHERE project_id=? AND id=? AND logical_path=?
                    AND deleted_at IS NULL FOR UPDATE
                    """, project, id, path);
            long revision = (long) row.get("revision");
            if (revision == 2 && hash(next.toString().getBytes(UTF_8)).equals(row.get("sha256"))) return;
            if (revision != 1 || !hash(old).equals(row.get("sha256"))) throw new IllegalStateException("原件已变更");
            original();
            for (var item : input.get("bodies")) {
                var node = item.get("id").asText();
                String document;
                if (item.get("existing").asBoolean()) {
                    var identity = existing.get(node);
                    var text = item.get("text").asText().getBytes(UTF_8);
                    var keys = db.queryForList("""
                            SELECT object_key FROM workspace_file WHERE project_id=? AND logical_path=? AND kind='document'
                            AND id=? AND revision=? AND sha256=? AND deleted_at IS NULL FOR SHARE
                            """, String.class, project, "assets/" + node + "/content.md",
                            identity.id(), identity.revision(), hash(text));
                    if (keys.size() != 1) throw new IllegalStateException("已有正文身份、版本或内容已变更");
                    assertArrayEquals(text, storage.readAll(keys.getFirst(), text.length));
                    document = identity.id();
                } else {
                    document = body(item);
                }
                db.update("INSERT INTO canvas_text_binding(file_id,node_id,role,document_id) VALUES(?,?,'textPath',?)",
                        id, node, document);
            }
            int index = 0;
            for (var item : input.get("images")) {
                var image = images.get(index++);
                for (var node : next.get("nodes")) if (node.get("id").equals(item.get("id"))) {
                    bean(CanvasMedia.class).attach(id, (ObjectNode) node, image, null);
                }
            }
            CanvasMedia.requireDocument(next);
            var bytes = next.toString().getBytes(UTF_8);
            var key = upload(id, 2, bytes, "application/json");
            assertEquals(1, files.updateFileOnRevision(project, id, path, 1, key, 2, bytes.length, hash(bytes),
                    "canvas", "application/json", "utf-8", user));
            assertEquals(1, files.insertRevision(new RevisionRow(id, project, 2, key, bytes.length, hash(bytes),
                    "application/json", "utf-8", user, OffsetDateTime.now())));
        }

        void verify(com.fasterxml.jackson.databind.node.ArrayNode opened) throws Exception {
            original();
            var snapshot = read(owner, path);
            assertEquals(200, snapshot.status());
            assertEquals(id, snapshot.dataText("fileId"));
            assertEquals(next.toString(), snapshot.dataText("text"));
            assertTrue(Set.of(403, 404).contains(read(outsider, path).status()));
            var write = "/api/workspaces/files/write?projectId=" + project + "&path=" + path
                    + "&expectedFileId=" + id + "&expectedRevision=2";
            var bytes = next.toString().getBytes(UTF_8);
            assertEquals(200, owner.putBytes(write, bytes).status());
            assertEquals(409, owner.putBytes(write, bytes).status());
            var reopened = read(owner, path);
            assertEquals(next.toString(), reopened.dataText("text"));
            opened.add(JSON.readTree(reopened.dataText("text")));
            var ref = Map.of("projectId", project, "path", path, "fileId", id, "revision", "3");
            var target = UUID.randomUUID() + ".json";
            var copy = owner.request("POST", "/api/workspaces/text/duplicate", Map.of("canvas", ref, "target", target));
            assertEquals(200, copy.status());
            var copied = read(owner, target);
            assertNotEquals(id, copied.dataText("fileId"));
            var clone = CanvasMedia.requireDocument(JSON.readTree(copied.dataText("text")));
            opened.add(clone);
            assertEquals(next.get("viewport"), clone.get("viewport"));
            assertEquals(next.get("edges").size(), clone.get("edges").size());
            assertEquals(next.get("nodes").size(), clone.get("nodes").size());
            for (int i = 0; i < next.get("nodes").size(); i++) {
                var source = next.get("nodes").get(i);
                var dest = clone.get("nodes").get(i);
                assertNotEquals(source.get("id"), dest.get("id"));
                assertEquals(source.get("position"), dest.get("position"));
                for (var item : input.get("bodies")) if (item.get("id").equals(source.get("id"))) {
                    var a = text(ref, source);
                    var b = text(copy.data(), dest);
                    assertEquals(item.get("text").asText(), a.dataText("text"));
                    assertEquals(a.dataText("text"), b.dataText("text"));
                    assertNotEquals(a.data().at("/source/fileId"), b.data().at("/source/fileId"));
                }
                for (var item : input.get("images")) if (item.get("id").equals(source.get("id"))) {
                    var output = source.at("/data/outputs/image/value");
                    assertEquals(JSON.readTree(output.toString()), dest.at("/data/outputs/image/value"));
                    var url = output.get("url").asText();
                    assertEquals(item.get("hash").asText(), hash(logicalWorkspaceBytes(project, user, url)));
                    var held = db.queryForMap("""
                            SELECT m.object_key,m.sha256,m.size_bytes FROM canvas_result_binding b
                            JOIN canvas_media m USING(file_id,media_id)
                            WHERE b.file_id=? AND b.node_id=? AND b.media_id=? AND m.result_version=?
                              AND b.undo_until IS NULL AND m.undo_until IS NULL
                            """, copied.dataText("fileId"), dest.path("id").asText(), output.path("resultId").asText(),
                            output.path("version").asLong());
                    assertEquals(item.path("hash").asText(), held.get("sha256"));
                    byte[] expected = Base64.getDecoder().decode(item.path("bytes").asText());
                    assertEquals((long) expected.length, held.get("size_bytes"));
                    assertArrayEquals(expected, storage.readAll((String) held.get("object_key"), expected.length));
                    assertTrue(Set.of(403, 404).contains(read(outsider, url).status()));
                }
            }
        }

        TestHttp.Response text(Object ref, JsonNode node) throws Exception {
            return owner.request("POST", "/api/workspaces/text/read",
                    Map.of("kind", "canvasText", "canvas", ref, "nodeId", node.get("id").asText()));
        }
    }
}
