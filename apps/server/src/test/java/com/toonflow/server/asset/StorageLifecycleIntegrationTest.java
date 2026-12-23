package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageProperties;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class StorageLifecycleIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Lifecycle-Pass-123";

    @Test
    void deletingProjectRemovesOnlyItsBusinessObjects() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_owner", PASSWORD);
        TestHttp outsider = register("lifecycle_outsider", PASSWORD);
        long projectId = createProject(owner, "删除项目");
        long otherId = createProject(owner, "保留项目");
        String personalId = upload(owner, null, "personal.txt", "text/plain", bytes("原件"));
        String otherAssetId = upload(owner, otherId, "other.txt", "text/plain", bytes("其他项目"));
        upload(owner, projectId, "note.txt", "text/plain", bytes("项目素材"));
        upload(owner, projectId, "photo.png", "image/png", Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8e0AAAAASUVORK5CYII="));
        Path samples = Path.of("..", "web", "src", "pages", "workspace", "panels", "assetPrototype");
        upload(owner, projectId, "movie.webm", "video/webm", Files.readAllBytes(samples.resolve("summer.webm")));
        upload(owner, projectId, "voice.mp3", "audio/mpeg", Files.readAllBytes(samples.resolve("summer.mp3")));
        installSkill(owner, projectId);
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=story.md",
                bytes("剧本")).status()).isEqualTo(200);
        TestHttp.Response pending = createUpload(owner, projectId, "pending.txt", "text/plain", bytes("pending"));
        put(pending, "text/plain", bytes("pending"));
        String stagingPrefix = "staging/" + userId(owner) + "/" + pending.dataText("uploadId") + "/";
        ObjectStorage storage = bean(ObjectStorage.class);
        assertThat(storage.list("assets/projects/" + projectId + "/")).isNotEmpty();
        assertThat(storage.list("projects/" + projectId + "/skills/")).isNotEmpty();
        assertThat(storage.list("projects/" + projectId + "/files/")).isNotEmpty();
        assertThat(storage.list(stagingPrefix)).isNotEmpty();

        String endpoint = "/api/workspaces/projects/" + projectId;
        assertThat(outsider.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(owner.request("DELETE", endpoint, null).status()).isEqualTo(200);
        assertThat(storage.list("projects/" + projectId + "/")).isEmpty();
        assertThat(storage.list("assets/projects/" + projectId + "/")).isEmpty();
        assertThat(storage.list(stagingPrefix)).isEmpty();
        assertThat(owner.request("GET", "/api/asset-library/assets/" + personalId + "/raw", null).status())
                .isEqualTo(200);
        assertThat(owner.request("GET", "/api/asset-library/assets/" + otherAssetId + "/raw", null).status())
                .isEqualTo(200);
    }

    @Test
    void projectDeleteFailureRetainsRetryAndConcurrentCallsAreIdempotent() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_retry", PASSWORD);
        long projectId = createProject(owner, "清理重试");
        upload(owner, projectId, "retry.txt", "text/plain", bytes("项目内容"));
        ObjectStorage storage = bean(ObjectStorage.class);
        String prefix = "assets/projects/" + projectId + "/";
        String endpoint = "/api/workspaces/projects/" + projectId;
        StorageProperties properties = bean(StorageProperties.class);
        String bucket = properties.getBucket();
        try {
            // 不存在的临时桶让清理真实失败。有对象的原测试桶始终保持隔离。
            properties.setBucket("tests-missing-" + UUID.randomUUID());
            var failed = owner.request("DELETE", endpoint, null);
            assertThat(failed.status()).as(failed.raw()).isEqualTo(424);
            assertThat(failed.errorCode()).isEqualTo("STORAGE_CLEANUP_PENDING");
        } finally {
            properties.setBucket(bucket);
        }
        assertThat(storage.list(prefix)).isNotEmpty();
        CompletableFuture<Integer> first = CompletableFuture.supplyAsync(() -> delete(owner, endpoint));
        CompletableFuture<Integer> second = CompletableFuture.supplyAsync(() -> delete(owner, endpoint));
        assertThat(first.get()).isEqualTo(200);
        assertThat(second.get()).isEqualTo(200);
        assertThat(storage.list(prefix)).isEmpty();
    }

    private static int delete(TestHttp actor, String endpoint) {
        try {
            return actor.request("DELETE", endpoint, null).status();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    private long createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("id").asLong();
    }

    private String upload(TestHttp actor, Long projectId, String fileName, String mime, byte[] data)
            throws Exception {
        TestHttp.Response created = createUpload(actor, projectId, fileName, mime, data);
        put(created, mime, data);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/"
                + created.dataText("uploadId") + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return created.dataText("assetId");
    }

    private TestHttp.Response createUpload(TestHttp actor, Long projectId, String fileName, String mime, byte[] data)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", projectId == null ? "personal" : "project");
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mime);
        body.put("sizeBytes", data.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        return created;
    }

    private static void put(TestHttp.Response session, String mime, byte[] data) throws Exception {
        HttpResponse<Void> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create(session.dataText("uploadUrl"))).header("Content-Type", mime)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(200);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void installSkill(TestHttp actor, Long projectId) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("lifecycle/SKILL.md"));
            zip.write(bytes("---\nname: lifecycle\ndescription: lifecycle\n---\nLifecycle skill"));
            zip.closeEntry();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", projectId == null ? "personal" : "project");
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", "lifecycle.zip");
        body.put("base64", Base64.getEncoder().encodeToString(out.toByteArray()));
        var response = actor.request("POST", "/api/skills/install", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }
}

