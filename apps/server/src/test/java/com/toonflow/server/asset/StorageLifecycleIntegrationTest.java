package com.toonflow.server.asset;

import com.toonflow.server.support.CanvasFiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDeleteService;
import com.toonflow.server.service.composition.CompositionInputGuard;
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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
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
    void sharedImageSurvivesRemovalOfItsOriginalProjectUntilLastCopyIsDeleted() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("shared_owner", PASSWORD);
        Object[] guest = registerNamed("shared_editor", PASSWORD);
        TestHttp editor = (TestHttp) guest[0];
        long source = createProject(owner, "来源");
        long destination = createProject(owner, "已分享");
        addMember(owner, destination, (String) guest[1], "editor");
        String original = upload(owner, source, "frame.png", "image/png", PNG_1X1);
        String assets = "/api/asset-library/assets/";
        assertThat(editor.request("GET", assets + original + "/raw", null).status()).isIn(403, 404);
        assertThat(editor.request("POST", assets + original + "/copy",
                Map.of("targetProjectId", destination)).status()).isIn(403, 404);

        String key = storage.list("assets/projects/" + source + "/").stream().map(ObjectStorage.StoredObjectEntry::key)
                .filter(value -> value.endsWith("/original")).findFirst().orElseThrow();
        String forged = assets + URLEncoder.encode(key, StandardCharsets.UTF_8);
        assertThat(editor.request("GET", forged + "/raw", null).status()).isIn(400, 403, 404);
        assertThat(editor.request("POST", forged + "/copy", Map.of("targetProjectId", destination)).status())
                .isIn(400, 403, 404);

        String copy = copyToProject(owner, original, destination);
        assertThat(copy).isNotEqualTo(original);
        assertThat(copyToProject(owner, original, destination)).isEqualTo(copy);
        assertThat(storage.list("assets/projects/" + destination + "/")).as("副本复用不可变原图和衍生图").isEmpty();
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + source, null).status()).isEqualTo(200);
        assertThat(storage.list("assets/projects/" + source + "/")).hasSize(3);
        assertDownload(editor, copy, PNG_1X1);
        assertThat(admin.request("GET", assets + copy + "/raw", null).status()).isIn(403, 404);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + destination, null).status()).isEqualTo(200);
        assertThat(storage.list("assets/projects/" + source + "/")).isEmpty();
    }

    @Test
    void concurrentReplaceDeleteAndCopyRetainAuthorizedAudioAndRetryFailedCleanup() throws Exception {
        assumeTrue(storageConfigured());
        TestHttp owner = register("audio_owner", PASSWORD);
        Object[] guest = registerNamed("audio_editor", PASSWORD);
        TestHttp editor = (TestHttp) guest[0];
        long project = createProject(owner, "配音");
        addMember(owner, project, (String) guest[1], "editor");
        byte[] audio = MediaHeaders.wavBytes();
        String original = upload(owner, null, "voice.wav", "audio/wav", audio);
        String base = "/api/asset-library/assets/";
        String prefix = "assets/users/" + userId(owner) + "/" + original + "/";
        String first = copyToProject(owner, original, project);
        var keep = owner.confirmedCopy(original, project);
        keep.put("idempotencyKey", "keep-" + original);
        String kept = owner.request("POST", base + original + "/copy", keep).dataText("id");
        assertThat(kept).isNotBlank().isNotEqualTo(first);
        long destination = createProject(editor, "另一项目");
        String deletion = confirmedDeletePath(owner, first, 1);
        byte[] changed = audio.clone();
        changed[22] = 2;
        String updateId = startContentUpdate(owner, userId(owner), original, "voice.wav", "audio/wav", changed);
        String update = base + original + "/content-updates/" + updateId + "/complete";
        Map<String, Object> copyRequest = editor.confirmedCopy(kept, destination);
        copyRequest.put("idempotencyKey", "voice-" + original);
        String copied;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var replace = pool.submit(() -> owner.request("POST", update, null));
            var delete = pool.submit(() -> owner.request("DELETE", deletion, null));
            var copy = pool.submit(() -> editor.request("POST", base + kept + "/copy", copyRequest));
            var retry = pool.submit(() -> bean(StorageCleanupService.class).retryPending());
            assertThat(replace.get().status()).isEqualTo(200);
            assertThat(delete.get().status()).isEqualTo(200);
            assertThat(copy.get().status()).isEqualTo(200);
            copied = copy.get().dataText("id");
            assertThat(copied).isNotEqualTo(kept);
            retry.get();
        }
        assertThat(owner.request("DELETE", deletion, null).status()).isEqualTo(200);
        assertDownload(editor, kept, audio);
        assertDownload(owner, original, changed);
        assertThat(editor.request("GET", base + original + "/raw", null).status()).isIn(403, 404);
        assertThat(editor.request("POST", base + original + "/copy", copyRequest).status()).isIn(403, 404);
        assertThat(storage.list(prefix)).hasSize(2);

        assertThat(editor.request("POST", base + kept + "/copy", copyRequest).dataText("id")).isEqualTo(copied);
        assertThat(owner.request("DELETE", confirmedDeletePath(owner, kept, 1), null).status()).isEqualTo(200);
        assertDownload(editor, copied, audio);
        assertThat(owner.request("GET", base + copied + "/raw", null).status()).isIn(403, 404);
        String last = confirmedDeletePath(editor, copied, 1);
        String bucket = properties.getBucket();
        try {
            properties.setBucket("tests-missing-" + UUID.randomUUID());
            assertThat(editor.request("DELETE", last, null).status()).isEqualTo(200);
        } finally {
            properties.setBucket(bucket);
        }
        assertThat(storage.list(prefix)).hasSize(2);
        bean(StorageCleanupService.class).retryPending();
        assertThat(storage.list(prefix)).hasSize(1);
        assertDownload(owner, original, changed);
    }

    @Test
    void savedSubjectRequiresItsOwnLiveConfirmationAndReleasesOnlyItsParts() throws Exception {
        TestHttp owner = register("subject_delete", PASSWORD);
        String media = upload(owner, null, "front.png", "image/png", PNG_1X1);
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO personal_subject(id,owner_user_id,name,category,description) VALUES (?,?,'夏禾','角色','')",
                id, userId(owner));
        jdbc.update("""
                INSERT INTO personal_subject_part(subject_id,ordinal,kind,object_key,mime_type,size_bytes)
                SELECT ?,0,'image',object_key,mime_type,size_bytes FROM asset_item WHERE id=?
                """, id, media);
        String url = "/api/asset-library/subjects/" + id;
        String prepare = url + "/delete-confirmation";
        assertThat(admin.request("POST", prepare, null).status()).isEqualTo(404);
        var plan = owner.request("POST", prepare, null);
        assertThat(plan.status()).as(plan.raw()).isEqualTo(200);
        String token = plan.dataText("token");
        String suffix = "?confirm=true&expectedVersion=1&confirmationToken=" + token;
        assertThat(admin.request("DELETE", url + suffix, null).status()).isEqualTo(404);
        assertThat(owner.request("DELETE", "/api/asset-library/assets/" + id + suffix, null).status()).isEqualTo(404);
        assertThat(owner.request("DELETE", url + suffix.replace("true", "false"), null).status()).isEqualTo(400);
        assertThat(owner.request("PATCH", url, Map.of("name", "小夏", "expectedVersion", 1)).status()).isEqualTo(200);
        assertThat(owner.request("DELETE", url + suffix, null).status()).isEqualTo(409);
        String cancelled = owner.request("POST", prepare, null).dataText("token");
        assertThat(owner.request("POST", prepare + "/" + cancelled + "/cancel", null).status()).isEqualTo(200);
        String remove = url + "?confirm=true&expectedVersion=2&confirmationToken=";
        assertThat(owner.request("DELETE", remove + cancelled, null).status()).isEqualTo(409);
        String confirmed = remove + owner.request("POST", prepare, null).dataText("token");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> owner.request("DELETE", confirmed, null));
            var again = pool.submit(() -> owner.request("DELETE", confirmed, null));
            var cleanup = pool.submit(() -> bean(StorageCleanupService.class).retryPending());
            assertThat(List.of(first.get().dataText("replayed"), again.get().dataText("replayed")))
                    .containsExactlyInAnyOrder("true", "false");
            cleanup.get();
        }
        assertThat(owner.request("GET", url, null).status()).isEqualTo(404);
        assertDownload(owner, media, PNG_1X1);
        String prefix = "assets/users/" + userId(owner) + "/" + media + "/";
        assertThat(owner.request("DELETE", confirmedDeletePath(owner, media, 1), null).status()).isEqualTo(200);
        assertThat(storage.list(prefix)).isEmpty();
    }

    @Test
    void rolledBackReleaseCannotRemoveBytesEvenWhenCleanupIsRequestedBeforeCommit() throws Exception {
        TestHttp user = register("rollback_delete", PASSWORD);
        long owner = userId(user);
        String media = upload(user, null, "voice.wav", "audio/wav", MediaHeaders.wavBytes());
        var deletion = bean(AssetDeleteService.class);
        var plan = deletion.preflight(owner, media);
        var tx = new TransactionTemplate(bean(PlatformTransactionManager.class));
        tx.executeWithoutResult(status -> {
            deletion.confirmDelete(owner, media, plan.expectedVersion(), true, plan.token());
            bean(CompositionInputGuard.class).cleanupEligibleObjects();
            status.setRollbackOnly();
        });
        assertDownload(user, media, MediaHeaders.wavBytes());
        assertThat(deletion.confirmDelete(owner, media, plan.expectedVersion(), true, plan.token()).replayed()).isFalse();
        assertThat(storage.list("assets/users/" + owner + "/" + media + "/")).isEmpty();
    }

    @Test
    void personalSaveAndConcurrentReleaseKeepEverySuccessfulCopyReadable() throws Exception {
        TestHttp user = register("save_release", PASSWORD);
        long project = createProject(user, "个人副本");
        String saved = "/api/asset-library/saved";
        String original = upload(user, project, "雨.png", "image/png", PNG_1X1);
        String source = confirmedDeletePath(user, original, 1);
        String prefix = "assets/projects/" + project + "/" + original + "/";
        var first = user.request("POST", saved, Map.of("idempotencyKey", UUID.randomUUID().toString(),
                "sources", List.of(Map.of("id", original, "version", 1, "name", "雨一.png"))));
        assertThat(first.status()).as(first.raw()).isEqualTo(200);
        String copy = first.data().get(0).path("id").asText();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var another = pool.submit(() -> user.request("POST", saved, Map.of("idempotencyKey",
                    UUID.randomUUID().toString(), "sources", List.of(Map.of("id", original,
                            "version", 1, "name", "雨二.png")))));
            var remove = pool.submit(() -> user.request("DELETE", source, null));
            var cleanup = pool.submit(() -> bean(StorageCleanupService.class).retryPending());
            assertThat(remove.get().status()).isEqualTo(200);
            cleanup.get();
            var result = another.get();
            assertThat(result.status()).as(result.raw()).isIn(200, 404, 409);
            assertDownload(user, copy, PNG_1X1);
            assertThat(user.request("DELETE", confirmedDeletePath(user, copy, 1), null).status()).isEqualTo(200);
            if (result.status() == 200) {
                String id = result.data().get(0).path("id").asText();
                assertDownload(user, id, PNG_1X1);
                assertThat(user.request("DELETE", confirmedDeletePath(user, id, 1), null).status()).isEqualTo(200);
            }
        }
        bean(StorageCleanupService.class).retryPending();
        assertThat(storage.list(prefix)).isEmpty();
    }

    private String confirmedDeletePath(TestHttp actor, String assetId, long version) throws Exception {
        String path = "/api/asset-library/assets/" + assetId;
        TestHttp.Response confirmation = actor.request("POST", path + "/delete-confirmation", null);
        assertThat(confirmation.status()).as(confirmation.raw()).isEqualTo(200);
        return path + "?expectedVersion=" + version + "&confirm=true&confirmationToken=" + confirmation.dataText("token");
    }

    private void assertDownload(TestHttp actor, String id, byte[] expected) throws Exception {
        HttpResponse<byte[]> response = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/api/asset-library/assets/" + id + "/raw"))
                .header("Cookie", "takeOneSession=" + actor.cookie()).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(expected);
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
        long editorId = userId(editor);
        TestHttp outsider = register("lifecycle_outsider", PASSWORD);

        long projectId = createProject(owner, "删除项目");
        long otherProjectId = createProject(owner, "保留项目");
        addMember(owner, projectId, managerName, "manager");
        addMember(owner, projectId, editorName, "editor");

        // 四类素材（图片带缩略图/预览衍生对象）、个人原件、项目副本与其他项目副本。
        String textAssetId = upload(owner, projectId, "note.txt", "text/plain", bytes("项目文本"));
        String imageAssetId = upload(owner, projectId, "photo.png", "image/png", PNG_1X1);
        // 非 owner 成员发起且尚未过期/完成的内容更新会话：暂存对象位于成员个人 staging 前缀下，不能随项目级联删库后孤立。
        String contentUpdateId = startContentUpdate(editor, editorId, textAssetId, "note.txt", "text/plain",
                bytes("项目文本更新"));
        String contentUpdateStagingPrefix = "staging/" + editorId + "/" + contentUpdateId + "/";
        String contentUpdateStagingKey = contentUpdateStagingPrefix + "original";
        jdbc.update("""
                INSERT INTO asset_stale_object (object_key, asset_id, asset_version, role, reason, created_at)
                VALUES (?, ?, 1, 'original', 'updated', now())
                """, "assets/projects/" + projectId + "/stale-metadata-only", textAssetId);
        String videoAssetId = upload(owner, projectId, "movie.mp4", "video/mp4",
                MediaHeaders.mp4Bytes());
        upload(owner, projectId, "voice.wav", "audio/wav",
                MediaHeaders.wavBytes());
        String personalId = upload(owner, null, "personal.txt", "text/plain", bytes("个人原件"));
        String projectCopyId = copyToProject(owner, personalId, projectId);
        String otherCopyId = copyToProject(owner, projectCopyId, otherProjectId);

        installSkill(owner, projectId, "lifecycle", "Project skill");
        installSkill(owner, null, "personal-lifecycle", "Personal skill");
        assertThat(owner.request("GET", "/api/skills/read?name=personal-lifecycle&path=SKILL.md", null)
                .dataText("content")).contains("Personal skill");

        // 逻辑工作区文件（含历史 revision）与上传暂存对象（项目待传 + 个人待传）。
        assertThat(writeFile(owner, projectId, "story.json", "第一版").status()).isEqualTo(200);
        assertThat(writeFile(owner, projectId, "story.json", "第二版").status()).isEqualTo(200);
        assertThat(writeFile(owner, projectId, "notes.json", "笔记").status()).isEqualTo(200);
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
        assertThat(storage.list(contentUpdateStagingPrefix)).isNotEmpty();
        assertThat(storage.list(compositionStagingPrefix)).isNotEmpty();
        assertThat(storage.list(personalStagingPrefix)).isNotEmpty();
        assertThat(storage.list("users/" + ownerId + "/skills/")).isNotEmpty();
        assertThat(count("SELECT count(*) FROM asset_item WHERE project_id = ?", projectId)).isEqualTo(6);
        assertThat(count("SELECT count(*) FROM asset_content_update WHERE id = ?", contentUpdateId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM asset_stale_object WHERE asset_id = ?", textAssetId)).isEqualTo(1);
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
        assertThat(storage.list(contentUpdateStagingPrefix)).isEmpty();
        assertThat(storage.list(compositionStagingPrefix)).isEmpty();
        assertThat(owner.request("GET", "/api/asset-library/assets/" + personalId + "/raw", null).raw())
                .isEqualTo("个人原件");
        assertThat(owner.request("GET", "/api/asset-library/assets/" + otherCopyId + "/raw", null).raw())
                .isEqualTo("个人原件");
        assertThat(storage.list("assets/projects/" + otherProjectId + "/")).isEmpty();
        assertThat(storage.list(personalStagingPrefix)).isNotEmpty();
        assertThat(storage.list("users/" + ownerId + "/skills/")).isNotEmpty();
        assertThat(owner.request("GET", "/api/skills/read?name=personal-lifecycle&path=SKILL.md", null)
                .dataText("content")).contains("Personal skill");

        assertThat(count("SELECT count(*) FROM workspace_project WHERE id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM workspace_project_member WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_item WHERE project_id = ?", projectId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_content_update WHERE id = ?", contentUpdateId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_stale_object WHERE asset_id = ?", textAssetId)).isZero();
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
                """, projectId)).isEqualTo(2);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND prefix = ? AND repeat_until IS NOT NULL
                """, projectId, contentUpdateStagingKey)).isEqualTo(1);
        storage.putBytes(projectStagingPrefix + "late.txt", bytes("late"), "text/plain");
        jdbc.update("""
                UPDATE storage_cleanup_action SET repeat_until = now() - interval '1 second',
                    retry_at = now() - interval '1 second'
                WHERE scope = 'project' AND scope_id = ?
                """, projectId);
        bean(StorageCleanupService.class).retryPending();
        assertThat(storage.list(projectStagingPrefix)).isEmpty();
        assertThat(storage.list(contentUpdateStagingPrefix)).isEmpty();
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
        assertThat(writeFile(owner, projectId, "a.json", "A").status()).isEqualTo(200);
        assertThat(writeFile(owner, projectId, "b.json", "B").status()).isEqualTo(200);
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
        StorageCleanupService partialCleanup = new StorageCleanupService(jdbc, partialStorage, properties,
                bean(CompositionInputGuard.class));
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

    @Test
    void adminDeletingAccountRemovesPersonalAssetsSkillsAndStagingAndPreservesCopies() throws Exception {
        assumeTrue(storageConfigured());
        Object[] victimReg = registerNamed("lifecycle_victim", PASSWORD);
        TestHttp victim = (TestHttp) victimReg[0];
        String victimName = (String) victimReg[1];
        long victimId = userId(victim);
        TestHttp bystander = register("lifecycle_bystander", PASSWORD);
        long bystanderId = userId(bystander);

        long sharedProject = createProject(admin, "保留独立副本");
        assertThat(admin.request("POST", "/api/workspaces/projects/" + sharedProject + "/members",
                Map.of("username", victimName, "role", "editor")).status()).isEqualTo(200);

        // 四类个人素材（图片含缩略图/预览衍生对象）。
        String textId = upload(victim, null, "victim-note.txt", "text/plain", bytes("个人文本原件"));
        String contentUpdateId = startContentUpdate(victim, victimId, textId, "victim-note.txt", "text/plain",
                bytes("个人文本更新"));
        String victimContentStagingPrefix = "staging/" + victimId + "/" + contentUpdateId + "/";
        String victimContentStagingKey = victimContentStagingPrefix + "original";
        jdbc.update("""
                INSERT INTO asset_stale_object (object_key, asset_id, asset_version, role, reason, created_at)
                VALUES (?, ?, 1, 'original', 'updated', now())
                """, "assets/users/" + victimId + "/stale-metadata-only", textId);
        String imageId = upload(victim, null, "victim-photo.png", "image/png", PNG_1X1);
        upload(victim, null, "victim-movie.mp4", "video/mp4",
                MediaHeaders.mp4Bytes());
        upload(victim, null, "victim-voice.wav", "audio/wav",
                MediaHeaders.wavBytes());
        String personalAssetsPrefix = "assets/users/" + victimId + "/";
        assertThat(storage.list(personalAssetsPrefix + imageId + "/v1/"))
                .extracting(ObjectStorage.StoredObjectEntry::key)
                .containsExactlyInAnyOrder(personalAssetsPrefix + imageId + "/v1/original",
                        personalAssetsPrefix + imageId + "/v1/thumbnail",
                        personalAssetsPrefix + imageId + "/v1/preview");
        // 历史版本/尝试对象同样位于个人素材前缀内，删除账号时一并清除。
        storage.putBytes(personalAssetsPrefix + imageId + "/v2/legacy-attempt/original", bytes("旧版本"),
                "image/png");

        TestHttp.Response copied = victim.request("POST", "/api/asset-library/assets/" + textId + "/copy",
                victim.confirmedCopy(textId, sharedProject));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.dataText("id");
        assertThat(admin.request("GET", "/api/asset-library/assets/" + copyId + "/raw", null).raw())
                .isEqualTo("个人文本原件");
        assertThat(storage.list("assets/projects/" + sharedProject + "/" + copyId + "/")).isEmpty();

        String skillName = "victim-skill";
        installSkill(victim, null, skillName, "Victim personal skill");
        String skillId = jdbc.queryForObject("""
                SELECT id FROM skill_item WHERE scope = 'personal' AND owner_user_id = ? AND skill_name = ?
                """, String.class, victimId, skillName);
        assertThat(count("SELECT count(*) FROM skill_file WHERE skill_id = ?", skillId)).isGreaterThan(0);
        assertThat(count("SELECT count(*) FROM skill_meta WHERE user_id = ? AND skill_name = ?", victimId, skillName))
                .isEqualTo(1);
        String victimSkillsPrefix = "users/" + victimId + "/skills/";
        assertThat(storage.list(victimSkillsPrefix)).isNotEmpty();
        TestHttp.Response skillUpdated = victim.request("PUT", "/api/skills/save",
                Map.of("name", skillName, "path", "SKILL.md",
                        "content", "---\nname: " + skillName
                                + "\ndescription: Victim personal skill v2\n---\n\n# v2\n"));
        assertThat(skillUpdated.status()).as(skillUpdated.raw()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT revision FROM skill_item WHERE id = ?", Long.class, skillId))
                .isEqualTo(2L);

        TestHttp.Response pending = createUpload(victim, null, "victim-pending.txt", "text/plain",
                bytes("pending personal"));
        put(pending, "text/plain", bytes("pending personal"));
        String pendingUploadId = pending.dataText("uploadId");
        String victimStagingPrefix = "staging/" + victimId + "/";
        assertThat(storage.list(victimStagingPrefix + pendingUploadId + "/")).isNotEmpty();

        String bystanderAssetId = upload(bystander, null, "bystander-note.txt", "text/plain", bytes("其他用户个人素材"));
        installSkill(bystander, null, "bystander-skill", "Bystander personal skill");
        long bystanderProject = createProject(bystander, "其他用户项目");
        String bystanderProjectAssetId = upload(bystander, bystanderProject, "bystander-project.txt", "text/plain",
                bytes("其他用户项目素材"));

        String endpoint = "/api/admin/users/" + victimId;
        assertThat(victim.request("DELETE", endpoint, Map.of("confirmUsername", victimName)).status()).isEqualTo(403);
        assertThat(bystander.request("DELETE", endpoint, Map.of("confirmUsername", victimName)).status())
                .isEqualTo(403);
        TestHttp.Response wrongConfirm = admin.request("DELETE", endpoint, Map.of("confirmUsername", "wrong_name"));
        assertThat(wrongConfirm.status()).isEqualTo(400);
        assertThat(storage.list(personalAssetsPrefix)).isNotEmpty();
        assertThat(victim.request("GET", "/api/auth/me", null).status()).isEqualTo(200);

        TestHttp.Response deleted = admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName));
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);

        assertThat(storage.list(personalAssetsPrefix)).extracting(ObjectStorage.StoredObjectEntry::key)
                .containsExactly(personalAssetsPrefix + textId + "/v1/original");
        assertThat(storage.list(victimSkillsPrefix)).isEmpty();
        assertThat(storage.list(victimStagingPrefix)).isEmpty();
        assertThat(storage.list(victimContentStagingPrefix)).isEmpty();
        assertThat(count("SELECT count(*) FROM sys_user WHERE id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_item WHERE owner_user_id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_content_update WHERE id = ?", contentUpdateId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_stale_object WHERE object_key = ?",
                personalAssetsPrefix + "stale-metadata-only")).isZero();
        assertThat(count("SELECT count(*) FROM asset_upload WHERE uploader_user_id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_folder WHERE owner_user_id = ?", victimId)).isZero();
        assertThat(count("""
                SELECT count(*) FROM skill_item WHERE scope = 'personal' AND owner_user_id = ?
                """, victimId)).isZero();
        assertThat(count("SELECT count(*) FROM skill_file WHERE skill_id = ?", skillId)).isZero();
        assertThat(count("SELECT count(*) FROM skill_meta WHERE user_id = ?", victimId)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT owner_user_id FROM storage_cleanup_job WHERE scope = 'personal' AND scope_id = ?
                """, Long.class, victimId)).isEqualTo(victimId);
        assertThat(jdbc.queryForObject("""
                SELECT confirmation_name FROM storage_cleanup_job WHERE scope = 'personal' AND scope_id = ?
                """, String.class, victimId)).isEqualTo(victimName);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND last_error IS NOT NULL
                """, victimId)).isZero();
        // 仍有效的预签名上传与内容更新会话保留暂存清理目标直到会话过期，其余前缀清理任务已完成。
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'personal' AND scope_id = ?
                """, victimId)).isEqualTo(2);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND prefix = ? AND repeat_until IS NOT NULL
                """, victimId, victimStagingPrefix + pendingUploadId + "/")).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND prefix = ? AND repeat_until IS NOT NULL
                """, victimId, victimContentStagingKey)).isEqualTo(1);

        jdbc.update("""
                UPDATE storage_cleanup_action SET repeat_until = now() - interval '1 second',
                    retry_at = now() - interval '1 second'
                WHERE scope = 'personal' AND scope_id = ?
                """, victimId);
        bean(StorageCleanupService.class).retryPending();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'personal' AND scope_id = ?
                """, victimId)).isZero();
        assertThat(storage.list(victimContentStagingPrefix)).isEmpty();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_job WHERE scope = 'personal' AND scope_id = ?
                """, victimId)).isEqualTo(1);

        assertThat(victim.request("GET", "/api/auth/me", null).status()).isEqualTo(401);
        assertThat(admin.request("GET", "/api/asset-library/assets/" + copyId + "/raw", null).raw())
                .isEqualTo("个人文本原件");
        assertThat(storage.list("assets/projects/" + sharedProject + "/" + copyId + "/")).isEmpty();
        assertThat(bystander.request("GET", "/api/asset-library/assets/" + bystanderAssetId + "/raw", null).raw())
                .isEqualTo("其他用户个人素材");
        assertThat(bystander.request("GET", "/api/skills/read?name=bystander-skill&path=SKILL.md", null)
                .dataText("content")).contains("Bystander personal skill");
        assertThat(bystander.request("GET", "/api/asset-library/assets/" + bystanderProjectAssetId + "/raw", null)
                .raw()).isEqualTo("其他用户项目素材");
        assertThat(storage.list("assets/users/" + bystanderId + "/")).isNotEmpty();
        assertThat(storage.list("users/" + bystanderId + "/skills/")).isNotEmpty();

        // 删除成功后重复请求幂等返回；错误确认仍被拒绝，未知账号为 404。
        assertThat(admin.request("DELETE", endpoint, Map.of("confirmUsername", "wrong_name")).status()).isEqualTo(400);
        assertThat(admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName)).status()).isEqualTo(200);
        assertThat(admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName)).status()).isEqualTo(200);
        assertThat(admin.request("DELETE", "/api/admin/users/99999999", Map.of("confirmUsername", "nobody")).status())
                .isEqualTo(404);
    }

    @Test
    void accountDeletionStorageFailureKeepsDurableCleanupAndRecoversOnRetry() throws Exception {
        assumeTrue(storageConfigured());
        Object[] victimReg = registerNamed("lifecycle_fail_victim", PASSWORD);
        TestHttp victim = (TestHttp) victimReg[0];
        String victimName = (String) victimReg[1];
        long victimId = userId(victim);
        TestHttp bystander = register("lifecycle_fail_bystander", PASSWORD);
        long bystanderId = userId(bystander);

        long sharedProject = createProject(admin, "故障恢复保留副本");
        assertThat(admin.request("POST", "/api/workspaces/projects/" + sharedProject + "/members",
                Map.of("username", victimName, "role", "editor")).status()).isEqualTo(200);
        String personalTextId = upload(victim, null, "failure-personal.txt", "text/plain", bytes("恢复后仍保留副本"));
        TestHttp.Response copied = victim.request("POST", "/api/asset-library/assets/" + personalTextId + "/copy",
                victim.confirmedCopy(personalTextId, sharedProject));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        String copyId = copied.dataText("id");

        long ownedProject = createProject(victim, "故障恢复删除所属项目");
        upload(victim, ownedProject, "owned.txt", "text/plain", bytes("所属项目素材"));
        String ownedAssetsPrefix = "assets/projects/" + ownedProject + "/";
        assertThat(storage.list(ownedAssetsPrefix)).isNotEmpty();

        String skillName = "failure-skill";
        installSkill(victim, null, skillName, "Failure cleanup skill");
        String victimSkillsPrefix = "users/" + victimId + "/skills/";
        assertThat(storage.list(victimSkillsPrefix)).isNotEmpty();

        TestHttp.Response singlePending = createUpload(victim, null, "failure-single.txt", "text/plain",
                bytes("single staging"));
        put(singlePending, "text/plain", bytes("single staging"));
        String victimStagingPrefix = "staging/" + victimId + "/";
        assertThat(storage.list(victimStagingPrefix)).isNotEmpty();

        long threshold = properties.getMultipartThresholdBytes();
        TestHttp.Response multipart;
        try {
            properties.setMultipartThresholdBytes(1L);
            multipart = createUpload(victim, null, "failure-multipart.txt", "text/plain",
                    bytes("multipart staging"));
        } finally {
            properties.setMultipartThresholdBytes(threshold);
        }
        assertThat(multipart.status()).as(multipart.raw()).isEqualTo(200);
        assertThat(multipart.dataText("mode")).isEqualTo("multipart");
        String multipartUploadId = multipart.dataText("uploadId");
        String s3UploadId = jdbc.queryForObject("SELECT s3_upload_id FROM asset_upload WHERE id = ?", String.class,
                multipartUploadId);
        assertThat(s3UploadId).isNotBlank();
        String multipartPrefix = "staging/" + victimId + "/" + multipartUploadId + "/";
        String fullMultipartPrefix = storageKeyPrefix() + multipartPrefix;
        assertThat(multipartUploadIds(fullMultipartPrefix)).contains(s3UploadId);

        String bystanderAssetId = upload(bystander, null, "failure-bystander.txt", "text/plain", bytes("旁观者素材"));

        String endpoint = "/api/admin/users/" + victimId;
        String bucket = properties.getBucket();
        try {
            properties.setBucket("tests-missing-" + UUID.randomUUID());
            TestHttp.Response failed = admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName));
            assertThat(failed.status()).as(failed.raw()).isEqualTo(424);
            assertThat(failed.errorCode()).isEqualTo("STORAGE_CLEANUP_PENDING");
            TestHttp.Response failedAgain = admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName));
            assertThat(failedAgain.status()).as(failedAgain.raw()).isEqualTo(424);
            assertThat(failedAgain.errorCode()).isEqualTo("STORAGE_CLEANUP_PENDING");
        } finally {
            properties.setBucket(bucket);
        }

        // 数据库级联已生效，但持久清理任务与目标前缀、分片凭据仍保留，对象未被误报为已清理。
        assertThat(count("SELECT count(*) FROM sys_user WHERE id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_item WHERE owner_user_id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM skill_item WHERE owner_user_id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM asset_upload WHERE uploader_user_id = ?", victimId)).isZero();
        assertThat(count("SELECT count(*) FROM workspace_project WHERE id = ?", ownedProject)).isZero();
        assertThat(jdbc.queryForObject("""
                SELECT confirmation_name FROM storage_cleanup_job WHERE scope = 'personal' AND scope_id = ?
                """, String.class, victimId)).isEqualTo(victimName);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?
                """, ownedProject)).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND last_error IS NOT NULL AND attempts > 0
                """, victimId)).isGreaterThanOrEqualTo(5);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND prefix = ?
                """, victimId, "assets/users/" + victimId + "/")).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND prefix = ?
                """, victimId, victimSkillsPrefix)).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND multipart_id = ?
                """, victimId, s3UploadId)).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND last_error IS NOT NULL AND attempts > 0
                """, ownedProject)).isGreaterThanOrEqualTo(1);

        assertThat(storage.list("assets/users/" + victimId + "/")).isNotEmpty();
        assertThat(storage.list(victimSkillsPrefix)).isNotEmpty();
        assertThat(storage.list(victimStagingPrefix)).isNotEmpty();
        assertThat(storage.list(ownedAssetsPrefix)).isNotEmpty();
        assertThat(multipartUploadIds(fullMultipartPrefix)).contains(s3UploadId);

        TestHttp.Response recovered = admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName));
        assertThat(recovered.status()).as(recovered.raw()).isEqualTo(200);

        assertThat(storage.list("assets/users/" + victimId + "/")).extracting(ObjectStorage.StoredObjectEntry::key)
                .containsExactly("assets/users/" + victimId + "/" + personalTextId + "/v1/original");
        assertThat(storage.list(victimSkillsPrefix)).isEmpty();
        assertThat(storage.list(victimStagingPrefix)).isEmpty();
        assertThat(storage.list(ownedAssetsPrefix)).isEmpty();
        assertThat(storage.list("projects/" + ownedProject + "/")).isEmpty();
        assertThat(multipartUploadIds(fullMultipartPrefix)).isEmpty();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'personal' AND scope_id = ? AND last_error IS NOT NULL
                """, victimId)).isZero();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action
                WHERE scope = 'project' AND scope_id = ? AND last_error IS NOT NULL
                """, ownedProject)).isZero();

        // 待上传会话的重复清理目标保留到过期后调度重试完成，任务墓碑最终保留。
        jdbc.update("""
                UPDATE storage_cleanup_action SET repeat_until = now() - interval '1 second',
                    retry_at = now() - interval '1 second'
                WHERE scope = 'personal' AND scope_id = ?
                """, victimId);
        bean(StorageCleanupService.class).retryPending();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'personal' AND scope_id = ?
                """, victimId)).isZero();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_action WHERE scope = 'project' AND scope_id = ?
                """, ownedProject)).isZero();
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_job WHERE scope = 'personal' AND scope_id = ?
                """, victimId)).isEqualTo(1);
        assertThat(count("""
                SELECT count(*) FROM storage_cleanup_job WHERE scope = 'project' AND scope_id = ?
                """, ownedProject)).isEqualTo(1);

        assertThat(admin.request("GET", "/api/asset-library/assets/" + copyId + "/raw", null).raw())
                .isEqualTo("恢复后仍保留副本");
        assertThat(storage.list("assets/projects/" + sharedProject + "/" + copyId + "/")).isEmpty();
        assertThat(bystander.request("GET", "/api/asset-library/assets/" + bystanderAssetId + "/raw", null).raw())
                .isEqualTo("旁观者素材");
        assertThat(storage.list("assets/users/" + bystanderId + "/")).isNotEmpty();
        assertThat(admin.request("GET", "/api/workspaces/projects/" + sharedProject + "/members", null).status())
                .isEqualTo(200);
        assertThat(admin.request("DELETE", endpoint, Map.of("confirmUsername", victimName)).status()).isEqualTo(200);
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

    private String startContentUpdate(TestHttp actor, long actorId, String assetId, String fileName, String mimeType,
            byte[] newBytes) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", 1L);
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", (long) newBytes.length);
        body.put("idempotencyKey", "cu-" + UUID.randomUUID());
        TestHttp.Response created = actor.request("POST",
                "/api/asset-library/assets/" + assetId + "/content-updates", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String uploadId = created.dataText("uploadId");
        put(created, mimeType, newBytes);
        String stagingPrefix = "staging/" + actorId + "/" + uploadId + "/";
        assertThat(storage.list(stagingPrefix)).as("内容更新暂存对象应已写入").isNotEmpty();
        return uploadId;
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
                actor.confirmedCopy(assetId, targetProjectId));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        return copied.dataText("id");
    }

    private TestHttp.Response writeFile(TestHttp actor, long projectId, String path, String content)
            throws Exception {
        return actor.putBytes(CanvasFiles.writeUrl(actor, projectId, path),
                CanvasFiles.document(content).getBytes(StandardCharsets.UTF_8));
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
