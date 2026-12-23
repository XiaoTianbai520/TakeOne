package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.storage.StorageCleanupService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageExceptions;
import com.toonflow.server.storage.StorageProperties;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.ListMultipartUploadsRequest;

/**
 * #45 永久删除项目后的逻辑工作区文件、素材/衍生对象、技能、暂存对象与元数据清理验收。
 */
@Tag("integration")
class StorageLifecycleIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Lifecycle-Pass-123";
    private static final byte[] PNG_1X1 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+a8e0AAAAASUVORK5CYII=");
    private static final Path PROTOTYPE_SAMPLES = Path.of("..", "web", "src", "pages", "workspace", "panels",
            "assetPrototype");

    private TestHttp admin;
    private ObjectStorage storage;
    private StorageProperties properties;
    private JdbcTemplate jdbc;

    @BeforeAll
    void seedAdmin() throws Exception {
        // 首个注册账号固定为系统管理员，用于验证非成员管理员同样不能删除或读取他人项目。
        admin = register("lifecycle_admin", PASSWORD);
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        storage = bean(ObjectStorage.class);
        properties = bean(StorageProperties.class);
        jdbc = bean(JdbcTemplate.class);
    }

    @Test
    void deletingProjectRemovesOnlyItsBusinessObjectsAndPreservesOriginals() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_owner", PASSWORD);
        long ownerId = userId(owner);
        Object[] managerReg = registerNamed("lifecycle_manager", PASSWORD);
        TestHttp manager = (TestHttp) managerReg[0];
        String managerName = (String) managerReg[1];
        Object[] editorReg = registerNamed("lifecycle_editor", PASSWORD);
        TestHttp editor = (TestHttp) editorReg[0];
        String editorName = (String) editorReg[1];
        TestHttp outsider = register("lifecycle_outsider", PASSWORD);

        long projectId = createProject(owner, "删除项目");
        long otherProjectId = createProject(owner, "保留项目");
        addMember(owner, projectId, managerName, "manager");
        addMember(owner, projectId, editorName, "editor");

        // 四类素材（图片带缩略图/预览衍生对象）、个人原件、项目副本与其他项目副本。
        String textAssetId = upload(owner, projectId, "note.txt", "text/plain", bytes("项目文本"));
        String imageAssetId = upload(owner, projectId, "photo.png", "image/png", PNG_1X1);
        String videoAssetId = upload(owner, projectId, "movie.webm", "video/webm",
                Files.readAllBytes(PROTOTYPE_SAMPLES.resolve("summer.webm")));
        upload(owner, projectId, "voice.mp3", "audio/mpeg",
                Files.readAllBytes(PROTOTYPE_SAMPLES.resolve("summer.mp3")));
        String personalId = upload(owner, null, "personal.txt", "text/plain", bytes("个人原件"));
        String projectCopyId = copyToProject(owner, personalId, projectId);
        String otherCopyId = copyToProject(owner, projectCopyId, otherProjectId);

        installSkill(owner, projectId, "lifecycle", "Project skill");
        installSkill(owner, null, "personal-lifecycle", "Personal skill");
        assertThat(owner.request("GET", "/api/skills/read?name=personal-lifecycle&path=SKILL.md", null)
                .dataText("content")).contains("Personal skill");

        // 逻辑工作区文件（含历史 revision）与上传暂存对象（项目待传 + 个人待传）。
        assertThat(writeFile(owner, projectId, "story.md", "第一版").status()).isEqualTo(200);
        assertThat(writeFile(owner, projectId, "story.md", "第二版").status()).isEqualTo(200);
        assertThat(writeFile(owner, projectId, "notes.md", "笔记").status()).isEqualTo(200);
        TestHttp.Response pending = createUpload(owner, projectId, "pending.txt", "text/plain", bytes("pending"));
        put(pending, "text/plain", bytes("pending"));
        String pendingUploadId = pending.dataText("uploadId");
        String projectStagingPrefix = "staging/" + ownerId + "/" + pendingUploadId + "/";
        TestHttp.Response personalPending = createUpload(owner, null, "personal-pending.txt", "text/plain",
                bytes("personal pending"));
        put(personalPending, "text/plain", bytes("personal pending"));
        String personalStagingPrefix = "staging/" + ownerId + "/" + personalPending.dataText("uploadId") + "/";

        // 无外键约束的项目附属元数据与合成暂存对象必须在项目删除时一并清理。
        String workflowReuseKey = "reuse-" + UUID.randomUUID();
        jdbc.update("""
                INSERT INTO asset_workflow_reuse (user_id, idempotency_key, asset_id, workflow_id)
                VALUES (?, ?, CAST(? AS UUID), ?)
                """, ownerId, workflowReuseKey, projectCopyId, "wf-lifecycle");
        String jobId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO composition_job (id, project_id, created_by, idempotency_key, request_hash, status,
                    request_json, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'queued', '{}'::jsonb, now(), now())
                """, jobId, projectId, ownerId, "job-" + jobId, "a".repeat(64));
        jdbc.update("""
                INSERT INTO composition_input (job_id, role, position, asset_id, scope, project_id, origin,
                    asset_version, object_key, created_at)
                VALUES (?, 'video', 0, ?, 'project', ?, 'upload', 1, ?, now())
                """, jobId, videoAssetId, projectId, "assets/projects/" + projectId + "/" + videoAssetId
                        + "/v1/original");
        String compositionStagingPrefix = "compositions/attempts/" + jobId + "/";
        storage.putBytes(compositionStagingPrefix + "scratch.bin", bytes("composition-staging"),
                "application/octet-stream");
        String analysisId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO curation_analysis_request (id, scope, project_id, created_by, provider_id, model_id,
                    protocol, model_label, asset_ids, items, asset_count, scope_hash, status, estimate,
                    estimate_total_tokens, estimate_note, cost_basis, expires_at)
                VALUES (?, 'project', ?, ?, 'prov', 'model', 'openai', 'Lifecycle Model', CAST(? AS jsonb),
                    '[]'::jsonb, 1, ?, 'completed', '{}'::jsonb, 1, 'note', 'free', now())
                """, analysisId, projectId, ownerId, "[\"" + textAssetId + "\"]", "b".repeat(64));
        String suggestionId = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO curation_suggestion (id, asset_id, scope, project_id, kind, source, status, confidence,
                    reason, evidence, conflict, analysis_request_id, dedupe_key)
                VALUES (?, ?, 'project', ?, 'link', 'rule', 'pending', 0.5, 'reason', '{}'::jsonb, FALSE, ?, ?)
                """, suggestionId, textAssetId, projectId, analysisId, "dedupe-" + suggestionId);

        assertThat(storage.list("assets/projects/" + projectId + "/")).isNotEmpty();
        assertThat(storage.list("assets/projects/" + projectId + "/" + imageAssetId + "/v1/"))
                .extracting(ObjectStorage.StoredObjectEntry::key)
                .containsExactlyInAnyOrder(
                        "assets/projects/" + projectId + "/" + imageAssetId + "/v1/original",
                        "assets/projects/" + projectId + "/" + imageAssetId + "/v1/thumbnail",
                        "assets/projects/" + projectId + "/" + imageAssetId + "/v1/preview");
        assertThat(storage.list("projects/" + projectId + "/files/")).isNotEmpty();
        assertThat(storage.list("projects/" + projectId + "/skills/")).isNotEmpty();
        assertThat(storage.list(projectStagingPrefix)).isNotEmpty();
        assertThat(storage.list(compositionStagingPrefix)).isNotEmpty();
        assertThat(storage.list(personalStagingPrefix)).isNotEmpty();
        assertThat(storage.list("users/" + ownerId + "/skills/")).isNotEmpty();
        assertThat(count("SELECT count(*) FROM asset_item WHERE project_id = ?", projectId)).isEqualTo(6);
        assertThat(count("SELECT count(*) FROM skill_item WHERE project_id = ?", projectId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM workspace_file WHERE project_id = ?", projectId)).isEqualTo(2);
        assertThat(count("SELECT count(*) FROM workspace_file_revision WHERE project_id = ?", projectId))
                .isEqualTo(3);
        assertThat(count("SELECT count(*) FROM asset_workflow_reuse WHERE idempotency_key = ?", workflowReuseKey))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM composition_job WHERE project_id = ?", projectId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM curation_analysis_request WHERE project_id = ?", projectId))
                .isEqualTo(1);
        assertThat(count("SELECT count(*) FROM curation_suggestion WHERE id = ?", suggestionId)).isEqualTo(1);

        String endpoint = "/api/workspaces/projects/" + projectId;
        // 非成员（含系统管理员）、经理与编辑者均不可删除；不存在的项目返回 404，数据保持不变。
        assertThat(outsider.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(manager.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(editor.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(admin.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/99999999", null).status()).isEqualTo(404);
        assertThat(count("SELECT count(*) FROM asset_item WHERE project_id = ?", projectId)).isEqualTo(6);
        assertThat(storage.list("assets/projects/" + projectId + "/")).isNotEmpty();
        assertThat(owner.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status())
                .isEqualTo(200);

        TestHttp.Response deleted = owner.request("DELETE", endpoint, null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        assertThat(deleted.data().isNull()).isTrue();

        assertThat(storage.list("assets/projects/" + projectId + "/")).isEmpty();
        assertThat(storage.list("projects/" + projectId + "/")).isEmpty();
        assertThat(storage.list(projectStagingPrefix)).isEmpty();
        assertThat(storage.list(compositionStagingPrefix)).isEmpty();
        assertThat(owner.request("GET", "/api/asset-library/assets/" + personalId + "/raw", null).raw())
                .isEqualTo("个人原件");
        assertThat(owner.request("GET", "/api/asset-library/assets/" + otherCopyId + "/raw", null).raw())
                .isEqualTo("个人原件");
        assertThat(storage.list("assets/projects/" + otherProjectId + "/")).isNotEmpty();
        assertThat(storage.list(personalStagingPrefix)).isNotEmpty();
        assertThat(storage.list("users/" + ownerId + "/skills/")).isNotEmpty();
        assertThat(owner.request("GET", "/api/skills/read?name=personal-lifecycle&path=SKILL.md", null)
                .dataText("content")).contains("Personal skill");

        assertThat(count("SELECT count(*) FROM workspace_project WHERE id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM workspace_project_member WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_item WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_upload WHERE id = ?", pendingUploadId)).isZero();
        assertThat(count("SELECT count(*) FROM skill_item WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM workspace_file WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM workspace_file_revision WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_workflow_reuse WHERE idempotency_key = ?", workflowReuseKey))
                .isZero();
        assertThat(count("SELECT count(*) FROM composition_job WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM composition_input WHERE job_id = ?", jobId)).isZero();
        assertThat(count("SELECT count(*) FROM curation_analysis_request WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM curation_suggestion WHERE id = ?", suggestionId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT owner_user_id FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                Long.class, projectId)).isEqualTo(ownerId);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND last_error IS NOT NULL
                """, projectId)).isZero();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ?
                  AND prefix IN ('projects/%d/', 'assets/projects/%d/')
                """.formatted(projectId, projectId), projectId)).isZero();
        // 待上传会话的清理目标保留到会话过期，晚到写入的暂存对象由下一次重试清掉后再移除任务。
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND repeat_until IS NOT NULL AND last_error IS NULL
                """, projectId)).isEqualTo(1);
        storage.putBytes(projectStagingPrefix + "late.txt", bytes("late"), "text/plain");
        jdbc.update("""
                UPDATE storage_cleanup_action SET repeat_until = now() - interval '1 second',
                    retry_at = now() - interval '1 second'
                WHERE scope = 'project' AND scope_id = ?
                """, projectId);
        bean(StorageCleanupService.class).retryPending();
        assertThat(storage.list(projectStagingPrefix)).isEmpty();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'project' AND scope_id = ?
                """, projectId)).isZero();

        // 成功清理后保留项目墓碑：所有者重放幂等 200，其他用户仍拒绝。
        assertThat(owner.request("DELETE", endpoint, null).status()).isEqualTo(200);
        assertThat(outsider.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(admin.request("DELETE", endpoint, null).status()).isEqualTo(403);
    }

    @Test
    void projectDeleteFailureRecordsRetryableCleanupAndConcurrentRetriesAreIdempotent() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_retry_owner", PASSWORD);
        long ownerId = userId(owner);
        TestHttp outsider = register("lifecycle_retry_outsider", PASSWORD);
        long projectId = createProject(owner, "清理重试");
        upload(owner, projectId, "retry.txt", "text/plain", bytes("项目内容"));
        String prefix = "assets/projects/" + projectId + "/";
        String endpoint = "/api/workspaces/projects/" + projectId;
        String bucket = properties.getBucket();
        try {
            // 不存在的临时桶让全部对象清理真实失败，有对象的原测试桶始终保持隔离。
            properties.setBucket("tests-missing-" + UUID.randomUUID());
            TestHttp.Response failed = owner.request("DELETE", endpoint, null);
            assertThat(failed.status()).as(failed.raw()).isEqualTo(424);
            assertThat(failed.errorCode()).isEqualTo("STORAGE_CLEANUP_PENDING");
        } finally {
            properties.setBucket(bucket);
        }
        assertThat(storage.list(prefix)).isNotEmpty();
        assertThat(count("SELECT count(*) FROM workspace_project WHERE id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_item WHERE project_id = ?", projectId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT owner_user_id FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                Long.class, projectId)).isEqualTo(ownerId);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND last_error IS NOT NULL AND attempts > 0
                """, projectId)).isEqualTo(3);
        // 清理未完成期间非所有者不能重试，对象保持原样等待重试。
        assertThat(outsider.request("DELETE", endpoint, null).status()).isEqualTo(403);
        assertThat(storage.list(prefix)).isNotEmpty();

        CompletableFuture<TestHttp.Response> first = CompletableFuture.supplyAsync(() -> deleteResponse(owner, endpoint));
        CompletableFuture<TestHttp.Response> second = CompletableFuture.supplyAsync(() -> deleteResponse(owner, endpoint));
        assertThat(first.get().status()).isEqualTo(200);
        assertThat(second.get().status()).isEqualTo(200);
        assertThat(storage.list(prefix)).isEmpty();
        assertThat(storage.list("projects/" + projectId + "/")).isEmpty();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'project' AND scope_id = ?
                """, projectId)).isZero();
        assertThat(jdbc.queryForObject(
                "SELECT owner_user_id FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                Long.class, projectId)).isEqualTo(ownerId);
    }

    @Test
    void scheduledRetryCompletesPendingObjectCleanup() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_scheduled_owner", PASSWORD);
        long projectId = createProject(owner, "定时重试");
        upload(owner, projectId, "scheduled.txt", "text/plain", bytes("等待定时清理"));
        String prefix = "assets/projects/" + projectId + "/";
        String endpoint = "/api/workspaces/projects/" + projectId;
        String bucket = properties.getBucket();
        try {
            properties.setBucket("tests-missing-" + UUID.randomUUID());
            assertThat(owner.request("DELETE", endpoint, null).status()).isEqualTo(424);
        } finally {
            properties.setBucket(bucket);
        }
        assertThat(storage.list(prefix)).isNotEmpty();

        jdbc.update("""
                UPDATE storage_cleanup_action SET retry_at = now() - interval '1 minute'
                WHERE scope = 'project' AND scope_id = ?
                """, projectId);
        bean(StorageCleanupService.class).retryPending();

        assertThat(storage.list(prefix)).isEmpty();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'project' AND scope_id = ?
                """, projectId)).isZero();
        assertThat(count("SELECT count(*) FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                projectId)).isEqualTo(1);
        assertThat(owner.request("DELETE", endpoint, null).status()).isEqualTo(200);
    }

    @Test
    void partialObjectDeleteFailureIsTrackedAndRetryCompletesCleanup() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_partial_owner", PASSWORD);
        long projectId = createProject(owner, "部分失败清理");
        upload(owner, projectId, "partial.txt", "text/plain", bytes("部分失败"));
        assertThat(writeFile(owner, projectId, "a.md", "A").status()).isEqualTo(200);
        assertThat(writeFile(owner, projectId, "b.md", "B").status()).isEqualTo(200);
        String workspacePrefix = "projects/" + projectId + "/";
        String assetPrefix = "assets/projects/" + projectId + "/";
        String endpoint = "/api/workspaces/projects/" + projectId;
        String bucket = properties.getBucket();
        try {
            properties.setBucket("tests-missing-" + UUID.randomUUID());
            TestHttp.Response failed = owner.request("DELETE", endpoint, null);
            assertThat(failed.status()).as(failed.raw()).isEqualTo(424);
        } finally {
            properties.setBucket(bucket);
        }
        int before = storage.list(workspacePrefix).size();
        assertThat(before).isGreaterThanOrEqualTo(2);

        AtomicBoolean failOnce = new AtomicBoolean(true);
        ObjectStorage partialStorage = (ObjectStorage) Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[] {ObjectStorage.class}, (proxy, method, args) -> {
                    if ("deletePrefix".equals(method.getName()) && workspacePrefix.equals(args[0])
                            && failOnce.compareAndSet(true, false)) {
                        // 真实删除一个对象后抛出逐键失败，模拟部分删除失败而非整体不可用。
                        List<ObjectStorage.StoredObjectEntry> entries = storage.list(workspacePrefix);
                        storage.delete(entries.get(0).key());
                        throw new StorageExceptions.StorageUnavailableException("STORAGE_PARTIAL_DELETE");
                    }
                    try {
                        return method.invoke(storage, args);
                    } catch (InvocationTargetException exception) {
                        throw exception.getCause();
                    }
                });
        StorageCleanupService partialCleanup = new StorageCleanupService(jdbc, partialStorage, properties);
        assertThatThrownBy(() -> partialCleanup.clean("project", projectId))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getStatus()).isEqualTo(424);
                    assertThat(exception.getData()).isEqualTo(Map.of("code", "STORAGE_CLEANUP_PENDING"));
                });

        assertThat(storage.list(workspacePrefix)).hasSize(before - 1);
        assertThat(storage.list(assetPrefix)).isEmpty();
        assertThat(jdbc.queryForObject("""
                SELECT last_error FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND prefix = ?
                """, String.class, projectId, workspacePrefix)).isEqualTo("STORAGE_PARTIAL_DELETE");
        assertThat(jdbc.queryForObject("""
                SELECT attempts FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND prefix = ?
                """, Integer.class, projectId, workspacePrefix)).isEqualTo(2);

        partialCleanup.clean("project", projectId);
        assertThat(storage.list(workspacePrefix)).isEmpty();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'project' AND scope_id = ?
                """, projectId)).isZero();
        assertThat(count("SELECT count(*) FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?",
                projectId)).isEqualTo(1);
    }

    @Test
    void projectDeleteAbortsPendingMultipartUploadStaging() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("lifecycle_multipart_owner", PASSWORD);
        long ownerId = userId(owner);
        long projectId = createProject(owner, "分片暂存清理");
        long threshold = properties.getMultipartThresholdBytes();
        TestHttp.Response created;
        try {
            properties.setMultipartThresholdBytes(1L);
            created = createUpload(owner, projectId, "multipart.txt", "text/plain", bytes("multipart pending"));
        } finally {
            properties.setMultipartThresholdBytes(threshold);
        }
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        assertThat(created.dataText("mode")).isEqualTo("multipart");
        String uploadId = created.dataText("uploadId");
        String s3UploadId = jdbc.queryForObject("SELECT s3_upload_id FROM asset_upload WHERE id = ?", String.class,
                uploadId);
        assertThat(s3UploadId).isNotBlank();
        String stagingPrefix = "staging/" + ownerId + "/" + uploadId + "/";
        String fullPrefix = storageKeyPrefix() + stagingPrefix;
        assertThat(multipartUploadIds(fullPrefix)).contains(s3UploadId);

        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId, null).status()).isEqualTo(200);

        assertThat(storage.list(stagingPrefix)).isEmpty();
        assertThat(multipartUploadIds(fullPrefix)).isEmpty();
        assertThat(count("SELECT count(*) FROM asset_upload WHERE id = ?", uploadId)).isZero();
    }

    private List<String> multipartUploadIds(String fullPrefix) {
        TestStorage.Config config = storageConfig();
        String region = config.region() == null || config.region().isBlank() ? "us-east-1" : config.region();
        try (S3Client s3 = S3Client.builder()
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(config.accessKey(), config.secretKey())))
                .region(Region.of(region))
                .endpointOverride(URI.create(config.endpoint()))
                .forcePathStyle(true)
                .build()) {
            return s3.listMultipartUploads(ListMultipartUploadsRequest.builder()
                    .bucket(storageBucket())
                    .prefix(fullPrefix)
                    .build()).uploads().stream().map(upload -> upload.uploadId()).toList();
        }
    }

    private static TestHttp.Response deleteResponse(TestHttp actor, String endpoint) {
        try {
            return actor.request("DELETE", endpoint, null);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private long createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("id").asLong();
    }

    private void addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response added = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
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

    private String copyToProject(TestHttp actor, String assetId, long targetProjectId) throws Exception {
        TestHttp.Response copied = actor.request("POST", "/api/asset-library/assets/" + assetId + "/copy",
                Map.of("targetProjectId", targetProjectId));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        return copied.dataText("id");
    }

    private TestHttp.Response writeFile(TestHttp actor, long projectId, String path, String content)
            throws Exception {
        return actor.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=" + path,
                content.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private void installSkill(TestHttp actor, Long projectId, String skillName, String description) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(skillName + "/SKILL.md"));
            zip.write(bytes("---\nname: " + skillName + "\ndescription: " + description + "\n---\n" + description));
            zip.closeEntry();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", projectId == null ? "personal" : "project");
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", skillName + ".zip");
        body.put("base64", Base64.getEncoder().encodeToString(out.toByteArray()));
        var response = actor.request("POST", "/api/skills/install", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private int count(String sql, Object... args) {
        Integer value = jdbc.queryForObject(sql, Integer.class, args);
        return value == null ? 0 : value;
    }
}
