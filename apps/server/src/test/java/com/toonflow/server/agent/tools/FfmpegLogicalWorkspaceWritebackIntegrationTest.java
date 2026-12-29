package com.toonflow.server.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.ffmpeg.FfmpegCallPlan;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteRequest;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegPathGuard;
import com.toonflow.server.service.ffmpeg.FfmpegTask;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspace.WorkspaceImageImporter;
import com.toonflow.server.storage.ObjectStorage;
import org.springframework.transaction.PlatformTransactionManager;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * 工单 #52：FFmpeg 逻辑工作区暂存物化与并发写回保护。
 *
 * <p>使用真实隔离 PostgreSQL（每类独占 Schema）与 RustFS（隔离前缀）以及公开逻辑文件接口构造确定性并发场景：
 * 物化后由协作者通过 HTTP 逻辑文件接口先写入/修改/删除重建同名文件，随后 FFmpeg 暂存目录写回必须携带读取时
 * revision 与身份/摘要执行 CAS，冲突时明确逐文件报告并保留协作者最新版本，临时目录在成功/失败/冲突后均彻底清理。</p>
 */
class FfmpegLogicalWorkspaceWritebackIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Ffmpeg-Writeback-123🎬";

    private WorkspaceFileService files;
    private TestHttp owner;
    private long ownerId;
    private TestHttp collaborator;
    private long collaboratorId;
    private long projectId;

    @BeforeAll
    void requireStorage() {
        assertThat(storageConfigured()).as("集成测试需要 .env.local 或环境变量提供 TOONFLOW_STORAGE_*").isTrue();
    }

    @BeforeEach
    void setUpFixture() throws Exception {
        files = bean(WorkspaceFileService.class);
        Object[] o = registerNamed("ffwb_owner", PASSWORD);
        owner = (TestHttp) o[0];
        ownerId = userId(owner);
        Object[] c = registerNamed("ffwb_collab", PASSWORD);
        collaborator = (TestHttp) c[0];
        collaboratorId = userId(collaborator);
        String collaboratorName = (String) c[1];
        TestHttp.Response created = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", "FFmpeg回写保护_" + Long.toHexString(System.nanoTime())));
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        projectId = created.data().path("id").asLong();
        TestHttp.Response added = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", collaboratorName, "role", "editor"));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);
    }

    // ------------------------------------------------------------------ 并发修改已有文件

    @Test
    void onlyMediaCanEnterOrLeaveTheTemporaryWorkspace() throws Exception {
        var canvas = owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=scene.json", """
                {"toonflowCanvas":true,"nodes":[{"id":"n","type":"textNode","position":{"x":0,"y":0},"width":300,"height":200,
                "data":{"label":"文本","prompt":"","mentions":[],"parameters":{}}}],
                 "edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                """.getBytes(StandardCharsets.UTF_8));
        var ref = Map.of("projectId", projectId, "fileId", canvas.dataText("id"), "path", "scene.json", "revision", "1");
        var text = owner.request("POST", "/api/workspaces/text/save",
                Map.of("canvas", ref, "nodeId", "n", "text", "正文"));
        assertThat(text.status()).as(text.raw()).isEqualTo(200);
        try (var staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            assertThat(staging.root().resolve("scene.json")).doesNotExist();
            assertThat(staging.root().resolve("assets/n/content.md")).doesNotExist();
            Files.writeString(staging.root().resolve("progress.md"), "visible");
            Files.writeString(staging.root().resolve("fake.png"), "visible");
            Files.writeString(staging.root().resolve("copy.json"), """
                    {"toonflowCanvas":true,"nodes":[],"edges":[],"viewport":{"x":0,"y":0,"zoom":1}}
                    """);
            var denied = syncBackConflict(staging);
            assertThat(denied).isNotNull();
            assertThat(denied.getStatus()).isEqualTo(415);
            assertThat(listOf(dataOf(denied), "failed")).hasSize(3);
        }
        assertThat(bean(org.springframework.jdbc.core.JdbcTemplate.class).queryForList(
                "SELECT logical_path FROM workspace_file WHERE project_id=?", String.class, projectId))
                .containsExactlyInAnyOrder("scene.json", "assets/n/content.md");
        assertThat(owner.request("POST", "/api/workspaces/text/read", text.data()).dataText("text")).isEqualTo("正文");
    }

    @Test
    void existingFileConcurrentUpdateConflictsAndPreservesCollaboratorRevision() throws Exception {
        String path = "media/source.png";
        TestHttp.Response created = put(owner, projectId, path, "source-v1");
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        assertThat(created.dataText("revision")).isEqualTo("1");
        String fileId = created.dataText("id");

        Path tempRoot;
        BusinessException conflict = null;
        TestHttp.Response collabSave;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Path staged = tempRoot.resolve(path);
            assertThat(Files.readAllBytes(staged)).isEqualTo(frame("source-v1"));
            // FFmpeg 基于物化时的 v1 产生新内容。
            Files.write(staged, frame("ffmpeg-output-based-on-v1"));

            // 任务执行期间协作者先更新为 v2。
            collabSave = writeWithRevision(collaborator, projectId, path, "collaborator-v2", "1");
            assertThat(collabSave.status()).as(collabSave.raw()).isEqualTo(200);
            assertThat(collabSave.dataText("revision")).isEqualTo("2");

            conflict = syncBackConflict(staging);
        }
        assertThat(Files.exists(tempRoot)).as("冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("晚到写回必须报告冲突而不是静默成功").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(conflict.getMessage()).contains(path).contains("冲突").contains("未覆盖");
        assertThat(String.valueOf(data.get("currentRevision"))).isEqualTo("2");
        assertThat(String.valueOf(data.get("updatedBy"))).isEqualTo(Long.toString(collaboratorId));
        Map<String, Object> entry = entryFor(listOf(data, "conflicts"), path);
        assertThat(entry.get("action")).isEqualTo("update");
        assertThat(entry.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(String.valueOf(entry.get("currentRevision"))).isEqualTo("2");
        assertThat(listOf(data, "applied")).isEmpty();

        // 协作者的新版本完整保留，FFmpeg 结果未覆盖且没有生成第三个 revision。
        TestHttp.Response snap = stat(owner, projectId, path);
        assertThat(snap.status()).as(snap.raw()).isEqualTo(200);
        checkFrame(path, "collaborator-v2");
        assertThat(snap.dataText("revision")).isEqualTo("2");
        assertThat(snap.dataText("sha256")).isEqualTo(collabSave.dataText("sha256"));
        assertThat(stat(owner, projectId, path).dataText("id")).isEqualTo(fileId);
        assertThat(stat(owner, projectId, path).dataText("updatedBy")).isEqualTo(Long.toString(collaboratorId));
        assertThat(revisionCount(path)).isEqualTo(2);
    }

    // ------------------------------------------------------------------ 并发新建同名文件

    @Test
    void newFileConcurrentCreateUsesExclusiveCreateAndReportsConflict() throws Exception {
        String path = "generated/new-scene.png";

        Path tempRoot;
        BusinessException conflict = null;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Path staged = tempRoot.resolve(path);
            Files.createDirectories(staged.getParent());
            Files.write(staged, frame("ffmpeg-created-new-file"));

            // 任务执行期间协作者先创建同名文件。
            TestHttp.Response collabCreate = put(collaborator, projectId, path, "collaborator-created-first");
            assertThat(collabCreate.status()).as(collabCreate.raw()).isEqualTo(200);
            assertThat(collabCreate.dataText("revision")).isEqualTo("1");
            String collabId = collabCreate.dataText("id");

            conflict = syncBackConflict(staging);
            // 在目录清理前确认逻辑层已有协作者版本。
            assertThat(conflict).isNotNull();
            TestHttp.Response snap = stat(owner, projectId, path);
            checkFrame(path, "collaborator-created-first");
            assertThat(snap.dataText("revision")).isEqualTo("1");
            assertThat(snap.dataText("sha256")).isEqualTo(collabCreate.dataText("sha256"));
            assertThat(stat(owner, projectId, path).dataText("id")).isEqualTo(collabId);
            assertThat(revisionCount(path)).isEqualTo(1);
        }
        assertThat(Files.exists(tempRoot)).as("冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("排他创建冲突不得静默覆盖").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("EEXIST");
        assertThat(data.get("path")).isEqualTo(path);
        assertThat(conflict.getMessage()).contains(path).contains("冲突").contains("未覆盖");
        Map<String, Object> entry = entryFor(listOf(data, "conflicts"), path);
        assertThat(entry.get("action")).isEqualTo("create");
        assertThat(entry.get("code")).isEqualTo("EEXIST");
        assertThat(listOf(data, "applied")).isEmpty();
    }

    // ------------------------------------------------------------------ 删除冲突

    @Test
    void deleteAfterCollaboratorModificationConflictsAndKeepsUpdatedFile() throws Exception {
        String path = "docs/obsolete.png";
        TestHttp.Response created = put(owner, projectId, path, "obsolete-v1");
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String fileId = created.dataText("id");

        Path tempRoot;
        BusinessException conflict = null;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Files.delete(tempRoot.resolve(path));

            // 任务执行期间协作者修改该文件到 v2。
            TestHttp.Response collabSave = writeWithRevision(collaborator, projectId, path, "collaborator-modified", "1");
            assertThat(collabSave.status()).as(collabSave.raw()).isEqualTo(200);
            assertThat(collabSave.dataText("revision")).isEqualTo("2");

            conflict = syncBackConflict(staging);
        }
        assertThat(Files.exists(tempRoot)).as("冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("删除必须校验物化 revision，不能误删协作者更新").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(conflict.getMessage()).contains(path);
        Map<String, Object> entry = entryFor(listOf(data, "conflicts"), path);
        assertThat(entry.get("action")).isEqualTo("delete");
        assertThat(entry.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(String.valueOf(entry.get("currentRevision"))).isEqualTo("2");
        assertThat(listOf(data, "applied")).isEmpty();

        TestHttp.Response snap = stat(owner, projectId, path);
        assertThat(snap.status()).as(snap.raw()).isEqualTo(200);
        checkFrame(path, "collaborator-modified");
        assertThat(snap.dataText("revision")).isEqualTo("2");
        assertThat(stat(owner, projectId, path).dataText("id")).isEqualTo(fileId);
    }

    @Test
    void deleteAfterCollaboratorDeleteAndRecreateConflictsAndKeepsRebornFile() throws Exception {
        String path = "docs/reborn.png";
        TestHttp.Response created = put(owner, projectId, path, "old-version");
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String oldId = created.dataText("id");

        Path tempRoot;
        BusinessException conflict = null;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Files.delete(tempRoot.resolve(path));

            // 协作者删除后重建同名文件：新文件 id 变化但 revision 仍从 1 开始。
            TestHttp.Response removed = remove(collaborator, projectId, path);
            assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
            TestHttp.Response reborn = put(collaborator, projectId, path, "new-version-after-recreate");
            assertThat(reborn.status()).as(reborn.raw()).isEqualTo(200);
            assertThat(reborn.dataText("revision")).isEqualTo("1");
            String newId = reborn.dataText("id");
            assertThat(newId).isNotEqualTo(oldId);

            conflict = syncBackConflict(staging);
            // 删除 CAS 不得删掉协作者重建的新文件。
            TestHttp.Response snap = stat(owner, projectId, path);
            assertThat(snap.status()).as(snap.raw()).isEqualTo(200);
            checkFrame(path, "new-version-after-recreate");
            assertThat(snap.dataText("revision")).isEqualTo("1");
            assertThat(stat(owner, projectId, path).dataText("id")).isEqualTo(newId);
        }
        assertThat(Files.exists(tempRoot)).as("冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("删除重建后删除 CAS 必须识别身份变化").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        Map<String, Object> entry = entryFor(listOf(data, "conflicts"), path);
        assertThat(entry.get("action")).isEqualTo("delete");
        assertThat(entry.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(String.valueOf(entry.get("currentRevision"))).isEqualTo("1");
        assertThat(listOf(data, "applied")).isEmpty();
    }

    @Test
    void updateAfterDeleteAndRecreateWithSameContentStillConflictsByIdentity() throws Exception {
        String path = "docs/identity-recreated.png";
        TestHttp.Response created = put(owner, projectId, path, "same-content");
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        String oldId = created.dataText("id");

        Path tempRoot;
        BusinessException conflict = null;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Files.write(tempRoot.resolve(path), frame("ffmpeg-overwrite-attempt"));

            // 删除后以相同内容重建：revision 与 sha256 都相同，但文件身份 id 已变化。
            TestHttp.Response removed = remove(collaborator, projectId, path);
            assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
            TestHttp.Response reborn = put(collaborator, projectId, path, "same-content");
            assertThat(reborn.status()).as(reborn.raw()).isEqualTo(200);
            assertThat(reborn.dataText("revision")).isEqualTo("1");
            assertThat(reborn.dataText("sha256")).isEqualTo(created.dataText("sha256"));
            String newId = reborn.dataText("id");
            assertThat(newId).isNotEqualTo(oldId);

            conflict = syncBackConflict(staging);
            TestHttp.Response snap = stat(owner, projectId, path);
            assertThat(snap.status()).as(snap.raw()).isEqualTo(200);
            checkFrame(path, "same-content");
            assertThat(snap.dataText("revision")).isEqualTo("1");
            assertThat(stat(owner, projectId, path).dataText("id")).isEqualTo(newId);
        }
        assertThat(Files.exists(tempRoot)).as("冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("相同 revision/sha 但身份变化也必须冲突，不得误覆盖重建文件").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        Map<String, Object> entry = entryFor(listOf(data, "conflicts"), path);
        assertThat(entry.get("action")).isEqualTo("update");
        assertThat(entry.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(listOf(data, "applied")).isEmpty();
    }

    // ------------------------------------------------------------------ 多文件混合写回

    @Test
    void multiFileMixedWritebackReportsPerFileResultsAndKeepsConsistentState() throws Exception {
        String updateOk = "docs/update-ok.png";
        String updateConflict = "docs/update-conflict.png";
        String deleteOk = "docs/delete-ok.png";
        String deleteConflict = "docs/delete-conflict.png";
        String createOk = "generated/new-ok.png";
        String createConflict = "generated/new-conflict.png";
        assertThat(put(owner, projectId, updateOk, "u1").status()).isEqualTo(200);
        assertThat(put(owner, projectId, updateConflict, "uc1").status()).isEqualTo(200);
        assertThat(put(owner, projectId, deleteOk, "d1").status()).isEqualTo(200);
        assertThat(put(owner, projectId, deleteConflict, "dc1").status()).isEqualTo(200);

        Path tempRoot;
        BusinessException conflict = null;
        TestHttp.Response collabNew;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Files.write(tempRoot.resolve(updateOk), frame("u2-ffmpeg"));
            Files.write(tempRoot.resolve(updateConflict), frame("uc2-ffmpeg"));
            Files.delete(tempRoot.resolve(deleteOk));
            Files.delete(tempRoot.resolve(deleteConflict));
            Path stagedNewOk = tempRoot.resolve(createOk);
            Path stagedNewConflict = tempRoot.resolve(createConflict);
            Files.createDirectories(stagedNewOk.getParent());
            Files.write(stagedNewOk, frame("new-ok-ffmpeg"));
            Files.write(stagedNewConflict, frame("new-conflict-ffmpeg"));

            // 协作者在任务执行期间制造三类冲突：更新、删除目标被更新、新建同名文件。
            assertThat(writeWithRevision(collaborator, projectId, updateConflict, "uc2-collab", "1").status())
                    .isEqualTo(200);
            assertThat(writeWithRevision(collaborator, projectId, deleteConflict, "dc2-collab", "1").status())
                    .isEqualTo(200);
            collabNew = put(collaborator, projectId, createConflict, "new-conflict-collab");
            assertThat(collabNew.status()).as(collabNew.raw()).isEqualTo(200);

            conflict = syncBackConflict(staging);
        }
        assertThat(Files.exists(tempRoot)).as("部分冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("多文件混合冲突不得被吞掉或报成全部成功").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(conflict.getMessage()).contains("冲突").contains("未覆盖")
                .contains(updateConflict).contains(deleteConflict).contains(createConflict);

        List<Map<String, Object>> conflicts = listOf(data, "conflicts");
        assertThat(conflicts).extracting(entry -> entry.get("path"))
                .containsExactlyInAnyOrder(deleteConflict, createConflict, updateConflict);
        assertThat(entryFor(conflicts, updateConflict).get("action")).isEqualTo("update");
        assertThat(entryFor(conflicts, updateConflict).get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(String.valueOf(entryFor(conflicts, updateConflict).get("currentRevision"))).isEqualTo("2");
        assertThat(entryFor(conflicts, deleteConflict).get("action")).isEqualTo("delete");
        assertThat(entryFor(conflicts, deleteConflict).get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        assertThat(entryFor(conflicts, createConflict).get("action")).isEqualTo("create");
        assertThat(entryFor(conflicts, createConflict).get("code")).isEqualTo("EEXIST");

        List<Map<String, Object>> applied = listOf(data, "applied");
        assertThat(applied).extracting(entry -> entry.get("path"))
                .containsExactlyInAnyOrder(deleteOk, createOk, updateOk);
        assertThat(entryFor(applied, updateOk).get("action")).isEqualTo("update");
        assertThat(entryFor(applied, createOk).get("action")).isEqualTo("create");
        assertThat(entryFor(applied, deleteOk).get("action")).isEqualTo("delete");

        // 非冲突写入均已生效；冲突文件保留协作者版本，无半写或数据损坏。
        checkFrame(updateOk, "u2-ffmpeg");
        assertThat(stat(owner, projectId, updateOk).dataText("revision")).isEqualTo("2");
        checkFrame(updateConflict, "uc2-collab");
        assertThat(stat(owner, projectId, updateConflict).dataText("revision")).isEqualTo("2");
        assertThat(stat(owner, projectId, deleteOk).status()).isEqualTo(404);
        checkFrame(deleteConflict, "dc2-collab");
        assertThat(stat(owner, projectId, deleteConflict).dataText("revision")).isEqualTo("2");
        checkFrame(createOk, "new-ok-ffmpeg");
        assertThat(stat(owner, projectId, createOk).dataText("revision")).isEqualTo("1");
        checkFrame(createConflict, "new-conflict-collab");
        assertThat(stat(owner, projectId, createConflict).dataText("revision")).isEqualTo("1");
        assertThat(stat(owner, projectId, createConflict).dataText("sha256"))
                .isEqualTo(collabNew.dataText("sha256"));
    }

    // ------------------------------------------------------------------ 成功路径 + 工具集成

    @Test
    void conflictFreeWritebackUsesMaterializedRevisionAndCleansStagingDirectory() throws Exception {
        String updatePath = "media/source.png";
        String deletePath = "media/obsolete.png";
        String createPath = "media/derived.png";
        assertThat(put(owner, projectId, updatePath, "v1").status()).isEqualTo(200);
        assertThat(put(owner, projectId, deletePath, "old").status()).isEqualTo(200);

        Path tempRoot;
        try (LogicalWorkspaceStaging staging = LogicalWorkspaceStaging.materialize(files, projectId, ownerId)) {
            tempRoot = staging.root();
            Files.write(tempRoot.resolve(updatePath), frame("v2-from-ffmpeg"));
            Files.delete(tempRoot.resolve(deletePath));
            Files.write(tempRoot.resolve(createPath), frame("derived-by-ffmpeg"));
            staging.syncBack();
        }
        assertThat(Files.exists(tempRoot)).as("成功写回后临时目录必须清理").isFalse();
        TestHttp.Response updated = stat(owner, projectId, updatePath);
        checkFrame(updatePath, "v2-from-ffmpeg");
        assertThat(updated.dataText("revision")).isEqualTo("2");
        assertThat(stat(owner, projectId, deletePath).status()).isEqualTo(404);
        TestHttp.Response createdNew = stat(owner, projectId, createPath);
        assertThat(createdNew.status()).isEqualTo(200);
        checkFrame(createPath, "derived-by-ffmpeg");
        assertThat(createdNew.dataText("revision")).isEqualTo("1");
    }

    @Test
    void stoppingDuringFirstWriteBackLeavesTheNextMediaAndRemovalUntouched() throws Exception {
        for (String path : List.of("one.png", "two.png", "keep.png")) {
            assertThat(put(owner, projectId, path, path).status()).isEqualTo(200);
        }
        var writing = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var storage = bean(ObjectStorage.class);
        var slow = (ObjectStorage) java.lang.reflect.Proxy.newProxyInstance(
                ObjectStorage.class.getClassLoader(), new Class<?>[]{ObjectStorage.class}, (proxy, method, args) -> {
                    if (method.getName().equals("putBytes")) {
                        writing.countDown();
                        assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
                    }
                    return method.invoke(storage, args);
                });
        var pausedFiles = new WorkspaceFileService(slow, bean(WorkspaceFileRepository.class), bean(ProjectAccessService.class),
                bean(WorkspaceImageImporter.class), bean(PlatformTransactionManager.class), bean(CanvasMedia.class));
        var stopped = new CompletableFuture<Void>();
        var service = new ScriptedFfmpegExecuteService(root -> {
            Files.write(root.resolve("one.png"), frame("updated-one"));
            Files.write(root.resolve("two.png"), frame("updated-two"));
            Files.delete(root.resolve("keep.png"));
        });
        var toolkit = assistant(service, stopped, pausedFiles);
        try (var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = worker.submit(() -> toolkit.ffmpeg(List.of(), null, null));
            try {
                assertThat(writing.await(10, TimeUnit.SECONDS)).isTrue();
                stopped.complete(null);
            } finally {
                release.countDown();
            }
            assertThatThrownBy(() -> result.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            assertThat(List.of(stat(owner, projectId, "one.png").dataText("revision"), stat(owner, projectId, "two.png").dataText("revision")))
                    .containsExactlyInAnyOrder("1", "2");
            checkFrame("keep.png", "keep.png");
        }
    }

    private FfmpegToolkit assistant(FfmpegExecuteService service, CompletableFuture<Void> stopped, WorkspaceFileService store) {
        var context = AgentToolContext.builder(ownerId, "projects/" + projectId + "/workspace")
                .projectId(projectId).policy(ConversationPolicy.forMessage(() -> "autonomous", "execute",
                        "调整媒体", stopped, () -> {})).build();
        return new FfmpegToolkit(context, service, bean(FfmpegPathGuard.class), bean(ObjectMapper.class), store);
    }

    @Test
    void stoppingDuringFfmpegCancelsTheRunningTaskAndDiscardsStaging() throws Exception {
        var stopped = new CompletableFuture<Void>();
        var service = new ScriptedFfmpegExecuteService(root -> {
            Files.write(root.resolve("new.png"), frame("new"));
            stopped.complete(null);
        });
        var toolkit = assistant(service, stopped, files);
        assertThatThrownBy(() -> toolkit.ffmpeg(List.of(), null, null)).isInstanceOf(IllegalStateException.class);
        assertThat(service.task.isCancelled()).isTrue();
        assertThat(stat(owner, projectId, "new.png").status()).isEqualTo(404);
    }

    @Test
    void ffmpegToolkitPropagatesWritebackConflictAndCleansStagingDirectory() throws Exception {
        String path = "tool/source.png";
        assertThat(put(owner, projectId, path, "tool-v1").status()).isEqualTo(200);

        Path[] stagingRoot = new Path[1];
        ScriptedFfmpegExecuteService service = new ScriptedFfmpegExecuteService(root -> {
            stagingRoot[0] = root;
            Files.write(root.resolve(path), frame("tool-ffmpeg-output"));
            TestHttp.Response collabSave = writeWithRevision(collaborator, projectId, path,
                    "collaborator-tool-v2", "1");
            assertThat(collabSave.status()).as(collabSave.raw()).isEqualTo(200);
        });
        AgentToolContext context = AgentToolContext.builder(ownerId, "logical://project/" + projectId + "/workspace")
                .projectId(projectId)
                .build();
        FfmpegToolkit toolkit = new FfmpegToolkit(context, service, bean(FfmpegPathGuard.class),
                bean(ObjectMapper.class), files);

        BusinessException conflict = null;
        try {
            toolkit.ffmpeg(List.of(), Map.of("method", "run", "args", List.of()), null);
        } catch (BusinessException ex) {
            conflict = ex;
        }
        assertThat(stagingRoot[0]).as("逻辑工作区工具必须物化到临时目录").isNotNull();
        assertThat(Files.exists(stagingRoot[0])).as("工具写回冲突后临时目录必须清理").isFalse();
        assertThat(conflict).as("FfmpegToolkit 必须把逐文件冲突反馈给调用方，而不是把冲突报成成功").isNotNull();
        assertThat(conflict.getStatus()).isEqualTo(409);
        Map<String, Object> data = dataOf(conflict);
        assertThat(data.get("code")).isEqualTo("FILE_VERSION_CONFLICT");
        Map<String, Object> entry = entryFor(listOf(data, "conflicts"), path);
        assertThat(entry.get("action")).isEqualTo("update");
        assertThat(String.valueOf(entry.get("currentRevision"))).isEqualTo("2");
        TestHttp.Response snap = stat(owner, projectId, path);
        checkFrame(path, "collaborator-tool-v2");
        assertThat(snap.dataText("revision")).isEqualTo("2");
    }

    // ------------------------------------------------------------------ 辅助（真实逻辑文件 HTTP 接口）

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static byte[] frame(String label) throws IOException {
        var image = new java.awt.image.BufferedImage(8, 8, java.awt.image.BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, label.hashCode());
        var bytes = new java.io.ByteArrayOutputStream();
        assertThat(javax.imageio.ImageIO.write(image, "png", bytes)).isTrue();
        return bytes.toByteArray();
    }

    private void checkFrame(String path, String label) throws Exception {
        try (var stream = files.open(projectId, path, ownerId).stream()) {
            assertThat(stream.readAllBytes()).isEqualTo(frame(label));
        }
    }

    private TestHttp.Response put(TestHttp actor, long projectId, String path, String content) throws Exception {
        return actor.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=" + enc(path),
                frame(content));
    }

    private TestHttp.Response writeWithRevision(TestHttp actor, long projectId, String path, String content,
            String expectedRevision) throws Exception {
        return actor.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=" + enc(path)
                + "&expectedRevision=" + enc(expectedRevision) + "&expectedFileId="
                + stat(actor, projectId, path).dataText("id"), frame(content));
    }

    private TestHttp.Response remove(TestHttp actor, long projectId, String path) throws Exception {
        var current = stat(actor, projectId, path);
        return actor.request("DELETE", "/api/workspaces/files/remove",
                Map.of("projectId", projectId, "path", path, "expectedFileId", current.dataText("id"),
                        "expectedRevision", current.dataText("revision")));
    }

    private TestHttp.Response stat(TestHttp actor, long projectId, String path) throws Exception {
        return actor.request("GET", "/api/workspaces/files/stat?projectId=" + projectId + "&path=" + enc(path), null);
    }

    private int revisionCount(String path) throws Exception {
        return bean(com.toonflow.server.service.workspacefile.WorkspaceFileRepository.class)
                .revisions(stat(owner, projectId, path).dataText("id")).size();
    }

    private BusinessException syncBackConflict(LogicalWorkspaceStaging staging) {
        try {
            staging.syncBack();
            return null;
        } catch (BusinessException ex) {
            return ex;
        } catch (IOException ex) {
            throw new AssertionError("写回不应以 IO 异常结束", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(BusinessException ex) {
        assertThat(ex.getData()).isInstanceOf(Map.class);
        return (Map<String, Object>) ex.getData();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOf(Map<String, Object> data, String key) {
        Object value = data.get(key);
        assertThat(value).as(key).isInstanceOf(List.class);
        return (List<Map<String, Object>>) value;
    }

    private static Map<String, Object> entryFor(List<Map<String, Object>> entries, String path) {
        return entries.stream()
                .filter(entry -> path.equals(entry.get("path")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("缺少路径条目 " + path + "，实际为 " + entries));
    }

    @FunctionalInterface
    private interface ScriptedRun {
        void run(Path root) throws Exception;
    }

    /** 只替换进程执行步骤，其余（含物化/写回）走真实逻辑工作区暂存与逻辑文件服务。 */
    private static final class ScriptedFfmpegExecuteService extends FfmpegExecuteService {
        private final ScriptedRun run;
        private FfmpegTask task;

        ScriptedFfmpegExecuteService(ScriptedRun run) {
            super(null, null, null, null, null, null, null, new ObjectMapper());
            this.run = run;
        }

        @Override
        public FfmpegToolLocator.Tools requireTools() {
            return new FfmpegToolLocator.Tools(Path.of("ffmpeg"), Path.of("ffprobe"));
        }

        @Override
        public void validate(Path root, FfmpegCallPlan plan, FfmpegExecuteRequest.Call operation) {
            // 测试只验证暂存物化与并发写回，不实际拉起 ffmpeg 进程。
        }

        @Override
        public FfmpegTask register(String key) {
            task = new FfmpegTask(key);
            return task;
        }

        @Override
        public void unregister(String key, FfmpegTask task) {
        }

        @Override
        public void execute(Path root, FfmpegExecuteRequest request, FfmpegCallPlan plan, FfmpegTask task,
                FfmpegToolLocator.Tools tools, Sink sink) throws IOException {
            try {
                run.run(root);
            } catch (IOException ex) {
                throw ex;
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
            sink.send("end", List.of("stdout-ok", "stderr-ok"));
        }
    }
}
