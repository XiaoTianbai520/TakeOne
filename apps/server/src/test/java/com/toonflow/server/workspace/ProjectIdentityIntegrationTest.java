package com.toonflow.server.workspace;

import com.toonflow.server.support.CanvasFiles;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 工单 #16：项目身份（workspace_project.id）与磁盘目录解耦的端到端验收。
 */
@Tag("integration")
class ProjectIdentityIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Identity-Pass-123🎬";
    private static TestHttp admin;
    private static long adminId;

    @BeforeAll
    void seedAdmin() throws Exception {
        // 首个注册用户在本类隔离 Schema 中成为系统管理员，用于验证非成员管理员无内容特权。
        admin = register("identity_admin", PASSWORD);
        adminId = userId(admin);
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Path physicalDirectory(long projectId) {
        return dataDirectory.resolve("workspaces").resolve(Long.toString(projectId)).toAbsolutePath().normalize();
    }

    private long createProject(TestHttp actor, String name) throws Exception {
        TestHttp.Response created = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(created.status()).isEqualTo(200);
        return created.data().path("id").asLong();
    }

    private String addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response added = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(added.status()).isEqualTo(200);
        return added.dataText("username");
    }

    @Test
    void projectRemainsVisibleAndAccessibleWithoutPhysicalDirectory() throws Exception {
        TestHttp owner = register("id_nodir_owner", PASSWORD);
        String name = "无物理目录项目";
        TestHttp.Response created = owner.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(created.status()).isEqualTo(200);
        long projectId = created.data().path("id").asLong();
        String key = Long.toString(projectId);
        Path physical = physicalDirectory(projectId);
        assertThat(created.data().has("path")).isFalse();
        assertThat(created.data().has("directory")).isFalse();
        // 创建只依赖数据库自增 ID，不要求磁盘目录成功建立。
        assertThat(Files.exists(physical)).isFalse();

        // 列表与打开仅依赖项目记录与成员关系；即使磁盘目录被外部移除仍可找到并访问。
        String listRaw = owner.request("GET", "/api/workspaces/projects", null).raw();
        assertThat(listRaw).contains("\"id\":" + projectId).contains(name);
        TestHttp.Response checked = owner.request("GET", "/api/workspaces/check?projectId=" + projectId, null);
        assertThat(checked.status()).isEqualTo(200);
        assertThat(checked.data().path("projectId").asLong()).isEqualTo(projectId);
        assertThat(checked.dataText("role")).isEqualTo("owner");
        assertThat(checked.data().has("directory")).isFalse();
        assertThat(checked.data().has("path")).isFalse();

        Files.deleteIfExists(physical);
        assertThat(Files.exists(physical)).isFalse();
        // 目录不存在时列文件返回空列表而不是拒绝或报错。
        TestHttp.Response emptyListing = owner.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId, null);
        assertThat(emptyListing.status()).isEqualTo(200);
        assertThat(emptyListing.data().path("empty").asBoolean()).isTrue();
        assertThat(emptyListing.data().path("entries").size()).isZero();

        // check 在磁盘不可用时仍成功，项目身份不因目录缺失而失效。
        Files.deleteIfExists(physical);
        assertThat(owner.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status())
                .isEqualTo(200);

        // 首次写入按项目 ID 懒创建目录并落到标准位置。
        Files.deleteIfExists(physical);
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=note.json",
                CanvasFiles.document("hello").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=note.json",
                null).raw()).isEqualTo(CanvasFiles.document("hello"));
        assertThat(new String(logicalWorkspaceBytes(projectId, userId(owner), "note.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("hello"));
        // 即使有人删除遗留物理目录中的同名文件，公开读取仍以 RustFS 逻辑文件为准。
        Files.deleteIfExists(physical.resolve("note.json"));
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=note.json",
                null).raw()).isEqualTo(CanvasFiles.document("hello"));
    }

    @Test
    void sameNamedProjectsKeepIndependentIdentitiesAndData() throws Exception {
        TestHttp owner = register("id_samename_owner", PASSWORD);
        String name = "同名项目";
        long firstId = createProject(owner, name);
        long secondId = createProject(owner, name);
        assertThat(firstId).isNotEqualTo(secondId);
        String firstKey = Long.toString(firstId);
        String secondKey = Long.toString(secondId);
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + firstId + "&path=marker.json",
                CanvasFiles.document("first-project").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + secondId + "&path=marker.json",
                CanvasFiles.document("second-project").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);

        TestHttp.Response firstRead = owner.request("GET",
                "/api/workspaces/files/read?projectId=" + firstId + "&path=marker.json", null);
        TestHttp.Response secondRead = owner.request("GET",
                "/api/workspaces/files/read?projectId=" + secondId + "&path=marker.json", null);
        assertThat(firstRead.status()).isEqualTo(200);
        assertThat(secondRead.status()).isEqualTo(200);
        assertThat(firstRead.raw()).isEqualTo(CanvasFiles.document("first-project"));
        assertThat(secondRead.raw()).isEqualTo(CanvasFiles.document("second-project"));

        assertThat(owner.request("GET", "/api/workspaces/files/read?directory=" + enc(firstKey) + "&path=marker.json",
                null).status()).isEqualTo(400);
        assertThat(owner.request("GET", "/api/workspaces/check?projectId=" + firstId + "&directory=" + enc(secondKey),
                null).status()).isEqualTo(400);
        assertThat(owner.request("DELETE", "/api/workspaces/files/remove",
                Map.of("projectId", firstId, "directory", secondKey, "path", "bad")).status()).isEqualTo(400);

        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + firstId,
                Map.of("name", "同名项目-改")).status()).isEqualTo(200);
        TestHttp.Response list = owner.request("GET", "/api/workspaces/projects", null);
        assertThat(list.raw()).contains("\"id\":" + firstId).contains("同名项目-改")
                .contains("\"id\":" + secondId).contains(name);
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + secondId + "&path=marker.json",
                null).raw()).isEqualTo(CanvasFiles.document("second-project"));
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + firstId + "&path=marker.json",
                null).raw()).isEqualTo(CanvasFiles.document("first-project"));
        assertThat(new String(logicalWorkspaceBytes(firstId, userId(owner), "marker.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("first-project"));
    }

    @Test
    void renameAndTransferKeepIdentityRoleAndContent() throws Exception {
        Object[] ownerReg = registerNamed("id_transfer_owner", PASSWORD);
        TestHttp owner = (TestHttp) ownerReg[0];
        String ownerName = (String) ownerReg[1];
        long ownerId = userId(owner);
        Object[] mgrReg = registerNamed("id_transfer_manager", PASSWORD);
        TestHttp manager = (TestHttp) mgrReg[0];
        String managerName = (String) mgrReg[1];
        long managerId = userId(manager);
        Object[] editorReg = registerNamed("id_transfer_editor", PASSWORD);
        TestHttp editor = (TestHttp) editorReg[0];
        String editorName = (String) editorReg[1];

        long projectId = createProject(owner, "身份保持项目");
        String key = Long.toString(projectId);
        addMember(owner, projectId, managerName, "manager");
        addMember(owner, projectId, editorName, "editor");
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=asset.json",
                CanvasFiles.document("payload").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);

        // editor 不能改名；owner 改名不改变项目 ID/目录字段，也不搬动成果。
        assertThat(editor.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "editor-rename")).status()).isEqualTo(403);
        TestHttp.Response renamed = owner.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "身份保持项目-改名"));
        assertThat(renamed.status()).isEqualTo(200);
        assertThat(renamed.data().path("id").asLong()).isEqualTo(projectId);
        assertThat(renamed.data().has("directory")).isFalse();
        assertThat(renamed.data().has("path")).isFalse();
        assertThat(renamed.dataText("name")).isEqualTo("身份保持项目-改名");
        assertThat(new String(logicalWorkspaceBytes(projectId, ownerId, "asset.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("payload"));

        // 转让后项目 ID 与成果不变，目标成员成为 owner，原 owner 降为 manager。
        TestHttp.Response transferred = owner.request("POST", "/api/workspaces/projects/" + projectId + "/transfer",
                Map.of("targetUserId", managerId));
        assertThat(transferred.status()).isEqualTo(200);
        assertThat(transferred.data().path("id").asLong()).isEqualTo(projectId);
        assertThat(transferred.data().has("directory")).isFalse();
        assertThat(transferred.data().has("path")).isFalse();
        assertThat(transferred.dataText("role")).isEqualTo("manager");
        assertThat(manager.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=asset.json",
                null).raw()).isEqualTo(CanvasFiles.document("payload"));
        assertThat(new String(logicalWorkspaceBytes(projectId, managerId, "asset.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("payload"));

        assertThat(manager.request("GET", "/api/workspaces/check?projectId=" + projectId, null)
                .dataText("role")).isEqualTo("owner");
        assertThat(owner.request("GET", "/api/workspaces/check?projectId=" + projectId, null)
                .dataText("role")).isEqualTo("manager");
        assertThat(editor.request("GET", "/api/workspaces/check?projectId=" + projectId, null)
                .dataText("role")).isEqualTo("editor");
        TestHttp.Response members = manager.request("GET", "/api/workspaces/projects/" + projectId + "/members", null);
        assertThat(members.status()).isEqualTo(200);
        Map<String, String> roles = new java.util.HashMap<>();
        members.data().forEach(member -> roles.put(member.path("username").asText(), member.path("role").asText()));
        assertThat(roles).containsEntry(managerName, "owner")
                .containsEntry(ownerName, "manager")
                .containsEntry(editorName, "editor");

        // 转让后原 owner（manager）仍可管理改名与读文件，但不能再转让、删项目或升降他人角色。
        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "身份保持项目-二次改名")).status()).isEqualTo(200);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/transfer",
                Map.of("targetUserId", ownerId)).status()).isEqualTo(403);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId, null).status()).isEqualTo(403);
        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + projectId + "/members/" + userId(editor),
                Map.of("role", "manager")).status()).isEqualTo(403);
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=asset.json", null)
                .raw()).isEqualTo(CanvasFiles.document("payload"));
        assertThat(manager.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=asset.json", null)
                .raw()).isEqualTo(CanvasFiles.document("payload"));
        assertThat(editor.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "still-denied")).status()).isEqualTo(403);
        assertThat(new String(logicalWorkspaceBytes(projectId, ownerId, "asset.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("payload"));
    }

    @Test
    void removedAndLeftMembersLoseReentryFileAndRestrictedAccess() throws Exception {
        TestHttp owner = register("id_remove_owner", PASSWORD);
        Object[] removedReg = registerNamed("id_removed_user", PASSWORD);
        TestHttp removed = (TestHttp) removedReg[0];
        String removedName = (String) removedReg[1];
        long removedId = userId(removed);
        Object[] leaverReg = registerNamed("id_leaver_user", PASSWORD);
        TestHttp leaver = (TestHttp) leaverReg[0];
        String leaverName = (String) leaverReg[1];
        long leaverId = userId(leaver);

        String projectName = "移除退出项目";
        long projectId = createProject(owner, projectName);
        String key = Long.toString(projectId);
        addMember(owner, projectId, removedName, "editor");
        addMember(owner, projectId, leaverName, "editor");
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=shared.json",
                CanvasFiles.document("keep-me").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(removed.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status()).isEqualTo(200);

        // 被移除成员：再次进入、列文件、读文件、写入、重新申请加入、管理接口全部拒绝。
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + removedId, null)
                .status()).isEqualTo(200);
        assertThat(removed.request("GET", "/api/workspaces/projects", null).raw()).doesNotContain(projectName);
        assertThat(removed.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(removed.request("GET", "/api/workspaces/check?directory=" + enc(key), null).status())
                .isEqualTo(400);
        assertThat(removed.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(removed.request("GET", "/api/workspaces/files/list?directory=" + enc(key), null).status())
                .isEqualTo(400);
        assertThat(removed.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=shared.json", null).status()).isEqualTo(403);
        assertThat(removed.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=shared.json",
                "hack".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(403);
        assertThat(removed.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", removedName, "role", "editor")).status()).isEqualTo(403);
        assertThat(removed.request("GET", "/api/workspaces/projects/" + projectId + "/members", null).status())
                .isEqualTo(403);

        // 主动退出成员：同样失去进入、读文件与受限访问能力。
        assertThat(leaver.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + leaverId, null)
                .status()).isEqualTo(200);
        assertThat(leaver.request("GET", "/api/workspaces/projects", null).raw()).doesNotContain(projectName);
        assertThat(leaver.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(leaver.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=shared.json", null).status()).isEqualTo(403);
        assertThat(leaver.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", leaverName, "role", "editor")).status()).isEqualTo(403);

        // 成员移除/退出不搬动或删除共享成果。
        assertThat(new String(logicalWorkspaceBytes(projectId, userId(owner), "shared.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("keep-me"));
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=shared.json", null).raw()).isEqualTo(CanvasFiles.document("keep-me"));
    }

    @Test
    void nonMemberSystemAdminHasNoContentPrivilege() throws Exception {
        TestHttp owner = register("id_admin_outsider_owner", PASSWORD);
        String projectName = "管理员非成员项目";
        long projectId = createProject(owner, projectName);
        String key = Long.toString(projectId);
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=secret.json",
                CanvasFiles.document("secret").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
        assertThat(adminId).isPositive();
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        assertThat(admin.request("GET", "/api/workspaces/projects", null).raw()).doesNotContain(projectName);
        assertThat(admin.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(admin.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null).status())
                .isEqualTo(403);
        assertThat(admin.request("GET", "/api/workspaces/files/list?directory=" + enc(key), null).status())
                .isEqualTo(400);
        assertThat(admin.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=secret.json", null).status()).isEqualTo(403);
        assertThat(admin.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=secret.json",
                "overwritten".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(403);
        assertThat(admin.request("GET", "/api/workspaces/projects/" + projectId + "/members", null).status())
                .isEqualTo(403);
        assertThat(admin.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "admin-rename")).status()).isEqualTo(403);
        assertThat(admin.request("DELETE", "/api/workspaces/projects/" + projectId, null).status()).isEqualTo(403);
        assertThat(new String(logicalWorkspaceBytes(projectId, userId(owner), "secret.json"), StandardCharsets.UTF_8))
                .isEqualTo(CanvasFiles.document("secret"));
        assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=secret.json", null)
                .raw()).isEqualTo(CanvasFiles.document("secret"));
    }
}
