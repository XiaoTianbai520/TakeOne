package com.toonflow.server.composition;

import static com.toonflow.server.composition.ExportCanvas.ok;
import static com.toonflow.server.service.workspacefile.WorkspaceFileService.sha256;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.composition.CompositionInputGuard;
import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageProperties;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** #121 全链路演练。唯一可执行入口是测试，所有 ID、内容和暂存对象均由本次夹具产生。 */
class CutoverIntegrationTest extends AbstractServerIntegrationTest {
    private static final String JOBS = "/api/compositions";
    private static final String HISTORY = "/api/asset-library/generation-history";
    private static final String TEXT = "/api/workspaces/text/";
    private static final String PASSWORD = "Rehearse-121-Only!";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Map<String, Object> report = new LinkedHashMap<>();
    private TestHttp owner;
    private TestHttp member;
    private long project;
    private RetirementRehearsal rehearsal;
    private JdbcTemplate db;
    private ObjectStorage storage;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.ffmpeg.mode=auto");
    }

    @Test
    void reopensTheSameProjectWithBothEditsAndOnlyReviewedChanges(@TempDir Path dir) throws Exception {
        db = bean(JdbcTemplate.class);
        storage = bean(ObjectStorage.class);
        rehearsal = new RetirementRehearsal(schema, bean(StorageProperties.class), db, storage,
                bean(PlatformTransactionManager.class));
        var author = registerNamed("author", PASSWORD);
        var editor = registerNamed("editor", PASSWORD);
        owner = (TestHttp) author[0];
        member = (TestHttp) editor[0];
        project = ok(owner.request("POST", "/api/workspaces/projects", Map.of("name", "切换演练"))).get("id").asLong();
        String members = "/api/workspaces/projects/" + project + "/members";
        ok(owner.request("POST", members, Map.of("username", editor[1], "role", "editor")));
        report.put("project", project);
        report.put("members", List.of("owner", "editor"));

        MediaTestTools.install(bean(FfmpegCatalog.class));
        var tools = bean(FfmpegExecuteService.class).requireTools();
        var media = new TimelineMedia(tools.ffmpeg(), dir);
        var red = media.video("red", 30, 440);
        var blue = media.video("blue", 30, 0);
        var first = TimelineMedia.upload(owner, project, "红.mp4", "video/mp4", red);
        var second = TimelineMedia.upload(owner, project, "蓝.mp4", "video/mp4", blue);
        download(member, second.get("id").asText(), 403, 404);
        var canvas = ExportCanvas.create(owner, project, first, second);
        var manuscript = upload("原稿");
        manuscript.putObject("canvas").put("projectId", project).put("fileId", canvas.fileId())
                .put("path", canvas.path()).put("revision", canvas.revision());
        manuscript.putObject("position").put("x", 80).put("y", 80);
        var imported = ok(owner.request("POST", TEXT + "import", manuscript));
        var original = imported.get("original");
        var edit = ((ObjectNode) imported.get("source")).deepCopy().put("text", "成员修订");
        edit.remove("kind");
        var source = (ObjectNode) ok(member.request("POST", TEXT + "save", edit));
        var attachment = ok(owner.request("POST", TEXT + "attachments", upload("私人段落").put("projectId", project)));
        canvas = ExportCanvas.open(owner, project, canvas.path());
        canvas.draft().withObjectProperty("exportSettings").put("resolution", "720P").put("fps", 25);
        Map<Integer, String> movies = new LinkedHashMap<>();
        Map<Integer, String> hashes = new LinkedHashMap<>();
        for (int seconds : List.of(60, 45)) {
            if (seconds == 45) ((ObjectNode) canvas.draft().at("/videoClips/1")).put("trimEndSec", 15);
            canvas = canvas.save();
            var request = canvas.request();
            var job = ok(member.request("POST", JOBS, request));
            String jobId = job.get("id").asText();
            String asset = awaitSuccess(jobId).get("outputAssetId").asText();
            var retry = ok(member.request("POST", JOBS, request));
            assertThat(retry.get("replayed").asBoolean()).isTrue();
            assertThat(retry.get("id").asText()).isEqualTo(jobId);
            movies.put(seconds, asset);
            hashes.put(seconds, sha256(download(owner, asset, 200)));
            canvas = ExportCanvas.open(owner, project, canvas.path());
        }
        assertThat(movies.get(45)).isNotEqualTo(movies.get(60));
        assertThat(hashes.get(45)).isNotEqualTo(hashes.get(60));
        report.put("movies", movies);
        report.put("digests", hashes);
        String personal = ok(member.request("POST", "/api/asset-library/saved",
                Map.of("idempotencyKey", UUID.randomUUID().toString(), "sources",
                        List.of(Map.of("id", movies.get(45), "version", 1, "name", "个人副本"))))).at("/0/id").asText();
        report.put("personal", personal);
        var reference = JSON.createObjectNode().put("id", movies.get(60)).put("version", 1);
        var reuse = ExportCanvas.create(owner, project, reference);
        String url = reuse.document().at("/nodes/1/data/outputs/video/value/url").asText();
        var undo = reuse.document().deepCopy();
        reuse.document().withArray("nodes").remove(1);
        reuse.document().withArray("edges").removeAll();
        reuse.draft().withArray("videoClips").removeAll();
        reuse = reuse.save();
        assertThat(db.queryForObject("SELECT count(*) FROM canvas_media WHERE file_id=? AND undo_until>now()",
                Integer.class, reuse.fileId())).isOne();
        var waiting = ExportCanvas.create(owner, project);
        waiting.document().withArray("nodes").addObject().put("id", "source").put("type", "videoGenerationNode")
                .putObject("position").put("x", 100).put("y", 0);
        waiting.document().withArray("edges").addObject().put("id", "waiting").put("source", "source")
                .put("sourceHandle", "video").put("target", "cut").put("targetHandle", "in");
        waiting = waiting.save();
        var disconnected = ExportCanvas.create(owner, project, first);
        disconnected.draft().withArray("videoClips").removeAll();
        disconnected = disconnected.save();
        var emptyLink = disconnected.document().deepCopy();
        disconnected.document().withArray("edges").removeAll();
        disconnected = disconnected.save();
        assertThat(db.queryForObject("SELECT count(*) FROM canvas_timeline_empty_undo WHERE file_id=? AND undo_until>now()",
                Integer.class, disconnected.fileId())).isOne();
        String task = UUID.randomUUID().toString();
        var assets = bean(AssetRepository.class);
        var candidates = ExportCanvas.create(owner, project).connect(
                ExportCanvas.generated(owner, userId(owner), project, assets, storage, task, 0, red, 30000),
                ExportCanvas.generated(owner, userId(owner), project, assets, storage, task, 1, blue, 30000));

        source.withObjectProperty("canvas").put("revision", canvas.revision());
        checkTexts(source, original, attachment);
        String listing = HISTORY + "?projectId=" + project + "&origin=composed";
        assertThat(ok(member.request("GET", listing, null)).get("total").asInt()).isEqualTo(2);
        report.put("canvas", Map.of("id", canvas.fileId(), "revision", canvas.revision(),
                "edges", canvas.document().path("edges").size(), "nodes", canvas.document().path("nodes").size(),
                "text", source.path("fileId").asText(), "original", original.path("fileId").asText()));
        var existing = preserveExistingText();
        rehearse(canvas, original, source);

        owner = reopen(author[1]);
        member = reopen(editor[1]);
        checkPreservedText(existing);
        for (var saved : List.of(canvas, reuse, waiting, candidates, disconnected)) {
            var current = ExportCanvas.open(member, project, saved.path());
            assertThat(current.snapshot()).isEqualTo(saved.snapshot());
            assertThat(current.document()).isEqualTo(saved.document());
        }
        checkTexts(source, original, attachment);
        var reopened = ExportCanvas.open(member, project, candidates.path());
        var shot = (ObjectNode) reopened.document().at("/nodes/1/data");
        var adopted = shot.at("/candidates/0");
        var alternate = shot.at("/candidates/1");
        assertThat(logicalWorkspaceBytes(project, userId(member), adopted.path("url").asText())).isEqualTo(red);
        assertThat(logicalWorkspaceBytes(project, userId(member), alternate.path("url").asText())).isEqualTo(blue);
        shot.put("selectedCandidateIndex", 1).putObject("outputs").putObject("video")
                .put("dataType", "VIDEO").set("value", alternate);
        var switched = reopened.save();
        assertThat(switched.document().at("/nodes/1/data/outputs/video/value")).isEqualTo(alternate);
        var timeline = bean(CanvasMedia.class).timeline(switched.fileId(), switched.document(), "cut");
        assertThat(timeline.videos()).hasSize(1);
        assertThat(timeline.videos().getFirst().source().id()).isEqualTo(adopted.path("assetId").asText());
        assertThat(ok(member.request("GET", listing, null)).get("total").asInt()).isEqualTo(2);
        for (var pair : movies.entrySet()) {
            String id = pair.getValue();
            var detail = ok(member.request("GET", HISTORY + "/" + id, null));
            assertThat(detail.path("canLocateOnCanvas").asBoolean()).isTrue();
            var bytes = download(member, id, 200);
            assertThat(sha256(bytes)).isEqualTo(hashes.get(pair.getKey()));
            var decoded = DecodedExport.read(tools, Files.write(dir.resolve(pair.getKey() + ".mp4"), bytes), pair.getKey());
            decoded.frame(0.25, "red", false);
            decoded.frame(pair.getKey() - 0.25, "blue", false);
        }
        var restored = new ExportCanvas(member, project, reuse.path(), reuse.snapshot(), undo).save();
        assertThat(restored.draft().at("/videoClips/0/sourceDurationSec").asDouble()).isEqualTo(60);
        var reconnected = new ExportCanvas(member, project, disconnected.path(), disconnected.snapshot(), emptyLink).save();
        assertThat(reconnected.document()).isEqualTo(emptyLink);
        assertThat(reconnected.draft().path("videoClips")).isEmpty();
        assertThat(sha256(logicalWorkspaceBytes(project, userId(member), url))).isEqualTo(hashes.get(60));
        ok(owner.request("DELETE", members + "/" + userId(member), null));
        assertThat(member.request("POST", TEXT + "read", source).status()).isIn(403, 404);
        assertThat(member.request("GET", listing, null).status()).isIn(403, 404);
        assertThat(member.request("GET", "/api/workspaces/files/read?projectId=" + project + "&path=" + canvas.path(),
                null).status()).isIn(403, 404);
        download(member, movies.get(45), 403, 404);
        download(owner, personal, 403, 404);
        assertThat(sha256(download(member, personal, 200))).isEqualTo(hashes.get(45));
        report.put("verified", List.of("same-canvas", "text-and-original", "private-markdown", "undo", "candidates",
                "waiting-editor", "empty-link-undo", "candidate-switch-preserves-adoption", "preexisting-text-and-original",
                "queued-inputs", "decoded-60s", "decoded-45s", "revoked-project", "personal-copy"));
        var reports = Files.createDirectories(Path.of("target", "surefire-reports"));
        JSON.writerWithDefaultPrettyPrinter().writeValue(reports.resolve("121-cutover.json").toFile(), report);
    }

    private RetirementRehearsal.ReviewedText preserveExistingText() throws Exception {
        String body = seed("assets/retained/content.md", "已有正文");
        assertThat(seed("assets/retained/content.md", "已有正文修订")).isEqualTo(body);
        String original = seed("assets/retained/original.md", "已有原件");
        String file = rehearsal.seedExistingCanvas(bean(WorkspaceFileRepository.class), project, userId(owner),
                "retained.json", "retained", true);
        var review = new RetirementRehearsal.ReviewedText(rehearsal.inspectCanvas(project, file), "retained",
                rehearsal.inspect(project, body), rehearsal.inspect(project, original));
        var before = CutoverInventory.capture(db, storage);
        assertThat(member.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=" + review.body().path() + "&snapshot=true", null).status()).isEqualTo(404);
        rehearsal.preserve(List.of(review));
        var after = CutoverInventory.capture(db, storage);
        var rows = new java.util.TreeMap<>(after.rows());
        var bindings = new java.util.TreeMap<>(rows.get("canvas_text_binding"));
        Map.of("textPath", body, "originalPath", original).forEach((role, document) -> {
            var row = db.queryForObject("""
                    SELECT to_jsonb(b)::text FROM canvas_text_binding b
                    WHERE file_id=? AND node_id=? AND role=? AND document_id=?
                    """, String.class, file, review.node(), role, document);
            assertThat(bindings.remove(file + "/" + review.node() + "/" + role)).isEqualTo(CutoverInventory.fingerprint(row));
        });
        rows.put("canvas_text_binding", bindings);
        before.checkChanges(new CutoverInventory(rows, after.objects()), List.of(), List.of());
        report.put("preservation", Map.of("project", project, "node", review.node(), "canvas", evidence(review.canvas()),
                "body", evidence(review.body()), "original", evidence(review.original()),
                "beforeTotals", before.totals(), "afterTotals", after.totals()));
        return review;
    }

    private void checkPreservedText(RetirementRehearsal.ReviewedText review) throws Exception {
        var canvas = ExportCanvas.open(member, project, review.canvas().path());
        assertThat(canvas.fileId()).isEqualTo(review.canvas().file());
        assertThat(canvas.revision()).isEqualTo("1");
        var ref = Map.of("projectId", project, "fileId", canvas.fileId(), "path", canvas.path(), "revision", canvas.revision());
        var result = ok(member.request("POST", TEXT + "read", Map.of("kind", "canvasText", "canvas", ref,
                "nodeId", review.node(), "fileId", review.body().file(), "revision", "2")));
        assertThat(result.path("text").asText()).isEqualTo("已有正文修订");
        var original = ok(member.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=" + review.original().path() + "&expectedFileId=" + review.original().file()
                + "&expectedRevision=1&snapshot=true", null));
        assertThat(original.path("text").asText()).isEqualTo("已有原件");
        ((ObjectNode) canvas.document().at("/nodes/0/position")).put("x", 80);
        var moved = canvas.save();
        assertThat(moved.fileId()).isEqualTo(canvas.fileId());
        assertThat(moved.revision()).isEqualTo("2");
        assertThat(moved.document().at("/nodes/0/position/x").asInt()).isEqualTo(80);
    }

    private Map<String, Object> evidence(RetirementRehearsal.Approval a) {
        return Map.of("project", a.project(), "owner", memberTag(a.owner()), "file", a.file(), "revision", a.revision(),
                "creator", memberTag(a.creator()), "editor", memberTag(a.editor()), "versions", a.versions().stream().map(v -> Map.of(
                        "id", v.rowId(), "revision", v.revision(), "creator", memberTag(v.author()), "bytes", v.size(),
                        "object", CutoverInventory.fingerprint(v.key()), "sha256", v.hash())).toList());
    }

    private void rehearse(ExportCanvas canvas, JsonNode original, JsonNode source) throws Exception {
        var body = rehearsal.inspect(project, source.get("fileId").asText());
        var retained = rehearsal.inspect(project, original.get("fileId").asText());
        assertThat(body.versions()).hasSize(2);
        assertThatThrownBy(() -> rehearsal.release(List.of(body))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> rehearsal.release(List.of(retained))).isInstanceOf(IllegalStateException.class);
        var old = seed("discard/content.md", "计划");
        assertThat(seed("discard/content.md", "进度")).isEqualTo(old);
        var retired = rehearsal.inspect(project, old);
        var shared = rehearsal.seedSharedDocument(retained, "discard/original.md");
        var unknown = seed("unclassified/content.md", "归属待定");
        assertThat(retired.versions()).hasSize(2);
        assertThat(retired.file()).isNotEqualTo(body.file());
        var approved = List.of(retired, shared);
        report.put("unapproved", unknown);
        report.put("approved", approved.stream().map(this::evidence).toList());

        // 仅在本次临时库拦住下一次 queued -> running，提交和取消仍经过真实 HTTP 与工作线程。
        db.execute("""
                CREATE FUNCTION hold_job() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN
                    PERFORM pg_advisory_xact_lock(hashtextextended(current_schema()::text, 0));
                    RETURN NEW;
                END; $$
                """);
        db.execute("""
                CREATE TRIGGER hold_job BEFORE UPDATE OF status ON composition_job FOR EACH ROW
                WHEN (NEW.status='running') EXECUTE FUNCTION hold_job()
                """);
        String job;
        try (var blocker = bean(DataSource.class).getConnection()) {
            blocker.setAutoCommit(false);
            try (var lock = blocker.createStatement()) {
                lock.execute("SELECT pg_advisory_xact_lock(hashtextextended(current_schema()::text, 0))");
                job = ok(member.request("POST", JOBS, canvas.request())).get("id").asText();
                verifyQueued(job);
                var before = CutoverInventory.capture(db, storage);
                rehearsal.release(approved);
                bean(CompositionInputGuard.class).cleanupEligibleObjects();
                var after = CutoverInventory.capture(db, storage);
                before.checkChanges(after, approved, List.of(retained.key()));
                verifyQueued(job);
                report.put("queued", job);
                report.put("before", before);
                report.put("beforeTotals", before.totals());
                report.put("after", after);
                report.put("afterTotals", after.totals());
            } finally {
                blocker.rollback();
            }
        } finally {
            db.execute("DROP TRIGGER hold_job ON composition_job");
            db.execute("DROP FUNCTION hold_job()");
        }
        var cancelled = ok(member.request("POST", JOBS + "/" + job + "/cancel", null));
        assertThat(cancelled.get("status").asText()).isEqualTo("cancelled");
    }

    private String memberTag(long id) {
        return CutoverInventory.fingerprint(schema + "/" + id);
    }

    private void verifyQueued(String job) throws Exception {
        var queued = ok(owner.request("GET", JOBS + "/" + job, null));
        assertThat(queued.get("status").asText()).isEqualTo("queued");
        assertThat(db.queryForObject("""
                SELECT count(*) FROM composition_input WHERE job_id=? AND released_at IS NULL
                """, Integer.class, job)).isEqualTo(2);
    }

    private String seed(String path, String text) throws Exception {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return bean(WorkspaceFileService.class).write(project, path, userId(owner), new ByteArrayInputStream(bytes),
                bytes.length, false, null, "utf-8").id();
    }

    private void checkTexts(ObjectNode source, JsonNode original, JsonNode attachment) throws Exception {
        String originalRead = "/api/workspaces/files/read?projectId=" + project + "&snapshot=true&path="
                + original.get("path").asText() + "&expectedFileId=" + original.get("fileId").asText()
                + "&expectedRevision=" + original.get("revision").asText();
        assertThat(ok(member.request("GET", originalRead, null)).get("text").asText()).isEqualTo("原稿");
        assertThat(ok(member.request("POST", TEXT + "read", source)).get("text").asText()).isEqualTo("成员修订");
        assertThat(ok(owner.request("POST", TEXT + "read", attachment)).get("text").asText()).isEqualTo("私人段落");
        assertThat(member.request("POST", TEXT + "read", attachment).status()).isEqualTo(404);
    }

    private TestHttp reopen(Object name) throws Exception {
        TestHttp fresh = new TestHttp(port);
        ok(fresh.request("POST", "/api/auth/login", Map.of("username", name, "password", PASSWORD)));
        return fresh;
    }

    private static ObjectNode upload(String text) {
        return JSON.createObjectNode().put("fileName", "content.md").put("mimeType", "text/markdown")
                .put("base64", Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8)));
    }

    private JsonNode awaitSuccess(String job) throws Exception {
        long deadline = System.nanoTime() + java.time.Duration.ofSeconds(120).toNanos();
        while (true) {
            var state = ok(owner.request("GET", JOBS + "/" + job, null));
            String status = state.path("status").asText();
            if ("succeeded".equals(status)) return state;
            assertThat(status).isIn("queued", "running");
            assertThat(System.nanoTime()).isLessThan(deadline);
            Thread.sleep(120);
        }
    }

    private byte[] download(TestHttp viewer, String asset, Integer... allowed) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/asset-library/assets/" + asset + "/raw");
        var request = HttpRequest.newBuilder(uri).header("Cookie", "takeOneSession=" + viewer.cookie()).GET();
        try (var http = HttpClient.newHttpClient()) {
            var result = http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            assertThat(result.statusCode()).isIn((Object[]) allowed);
            return result.body();
        }
    }
}
