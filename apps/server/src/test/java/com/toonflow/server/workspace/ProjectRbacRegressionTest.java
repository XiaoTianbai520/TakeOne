package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * U4 项目三级 RBAC 与内部受信调用边界回归。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ProjectRbacRegressionTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Rbac-Pass-123🎬";
    private TestHttp owner;
    private TestHttp manager;
    private TestHttp editor;
    private TestHttp outsider;
    private long ownerId;
    private long managerId;
    private long editorId;
    private long projectId;
    private String directory;
    private String managerName;
    private String editorName;
    private String outsiderName;

    @BeforeAll
    void seedProject() throws Exception {
        owner = register("rbac_owner", PASSWORD);
        ownerId = userId(owner);
        Object[] mgr = registerNamed("rbac_manager", PASSWORD);
        manager = (TestHttp) mgr[0];
        managerName = (String) mgr[1];
        managerId = userId(manager);
        Object[] edt = registerNamed("rbac_editor", PASSWORD);
        editor = (TestHttp) edt[0];
        editorName = (String) edt[1];
        editorId = userId(editor);
        Object[] out = registerNamed("rbac_outsider", PASSWORD);
        outsider = (TestHttp) out[0];
        outsiderName = (String) out[1];
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "rbacProj"));
        assertThat(project.status()).isEqualTo(200);
        projectId = project.data().path("id").asLong();
        assertThat(project.data().has("directory")).isFalse();
        directory = dataDirectory.resolve("workspaces").resolve(Long.toString(projectId))
                .toAbsolutePath().normalize().toString();
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", managerName, "role", "manager")).status()).isEqualTo(200);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", editorName, "role", "editor")).status()).isEqualTo(200);
    }

    @Test
    @Order(1)
    void renameMatrix() throws Exception {
        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "rbacRenamed")).status()).isEqualTo(200);
        assertThat(manager.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "rbacRenamed2")).status()).isEqualTo(200);
        assertThat(editor.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "nope")).status()).isEqualTo(403);
        assertThat(outsider.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "nope")).status()).isEqualTo(403);
    }

    @Test
    @Order(2)
    void addMemberMatrix() throws Exception {
        Object[] extraReg = registerNamed("rbac_extra", PASSWORD);
        TestHttp extra = (TestHttp) extraReg[0];
        String extraName = (String) extraReg[1];
        long extraId = userId(extra);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", extraName, "role", "editor")).status()).isEqualTo(200);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + extraId, null).status()).isEqualTo(200);
        assertThat(manager.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", extraName, "role", "manager")).status()).isEqualTo(403);
        assertThat(manager.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", extraName, "role", "editor")).status()).isEqualTo(200);
        assertThat(editor.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", outsiderName, "role", "editor")).status()).isEqualTo(403);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + extraId, null).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void changeRoleMatrix() throws Exception {
        assertThat(manager.request("PATCH", "/api/workspaces/projects/" + projectId + "/members/" + editorId,
                Map.of("role", "manager")).status()).isEqualTo(403);
        assertThat(editor.request("PATCH", "/api/workspaces/projects/" + projectId + "/members/" + managerId,
                Map.of("role", "editor")).status()).isEqualTo(403);
        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + projectId + "/members/" + editorId,
                Map.of("role", "manager")).status()).isEqualTo(200);
        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + projectId + "/members/" + editorId,
                Map.of("role", "editor")).status()).isEqualTo(200);
        assertThat(owner.request("PATCH", "/api/workspaces/projects/" + projectId + "/members/" + editorId,
                Map.of("role", "owner")).status()).isEqualTo(400);
    }

    @Test
    @Order(4)
    void removeAndLeaveMatrix() throws Exception {
        Object[] tempReg = registerNamed("rbac_temp", PASSWORD);
        TestHttp temp = (TestHttp) tempReg[0];
        String tempName = (String) tempReg[1];
        long tempId = userId(temp);
        Object[] tempMgrReg = registerNamed("rbac_temp_mgr", PASSWORD);
        String tempMgrName = (String) tempMgrReg[1];
        long tempManagerId = userId((TestHttp) tempMgrReg[0]);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", tempName, "role", "editor")).status()).isEqualTo(200);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", tempMgrName, "role", "manager")).status()).isEqualTo(200);
        assertThat(manager.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + tempManagerId, null).status()).isEqualTo(403);
        assertThat(editor.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + tempId, null).status()).isEqualTo(403);
        assertThat(manager.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + tempId, null).status()).isEqualTo(200);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", tempName, "role", "editor")).status()).isEqualTo(200);
        assertThat(temp.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + tempId, null).status()).isEqualTo(200);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + ownerId, null).status()).isEqualTo(400);
        assertThat(manager.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + ownerId, null).status()).isEqualTo(403);
        assertThat(owner.request("DELETE", "/api/workspaces/projects/" + projectId + "/members/" + tempManagerId, null).status()).isEqualTo(200);
    }

    @Test
    @Order(5)
    void nonMemberDirectoryRequestsAreForbidden() throws Exception {
        assertThat(outsider.request("GET", "/api/workspaces/files/list?projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(outsider.request("GET", "/api/workspaces/check?projectId=" + projectId, null).status()).isEqualTo(403);
        assertThat(outsider.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=x.txt",
                "x".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(403);
        Path unregistered = dataDirectory.resolve("workspaces").resolve("unregisteredDir");
        Files.createDirectories(unregistered);
        assertThat(owner.request("GET", "/api/workspaces/files/list?directory="
                + URLEncoder.encode(unregistered.toString(), StandardCharsets.UTF_8), null).status()).isEqualTo(400);
    }

    @Test
    @Order(6)
    void agentSessionsAreIsolatedBetweenMembers() throws Exception {
        // 用户各自通过当前对话入口读取自己的会话；文件接口不再能读写任何会话。
        var first = owner.request("POST", "/api/agent/create", Map.of("projectId", projectId));
        var second = editor.request("POST", "/api/agent/create", Map.of("projectId", projectId));
        assertThat(first.status()).isEqualTo(200);
        assertThat(second.status()).isEqualTo(200);
        String get = "/api/agent/get?projectId=" + projectId + "&sessionFile=";
        assertThat(editor.request("GET", get + first.dataText("file"), null).status()).isEqualTo(404);
        assertThat(editor.request("GET", get + second.dataText("file"), null).data()).isEqualTo(second.data());
        assertThat(editor.request("GET", "/api/agent/list?projectId=" + projectId, null).raw())
                .contains(second.dataText("file")).doesNotContain(first.dataText("file"));
        String otherPath = ".agent/sessions/" + ownerId + "/owner-only.jsonl";
        String ownPath = ".agent/sessions/" + editorId + "/editor-only.jsonl";
        assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8),
                "{\"type\":\"session\",\"owner\":\"owner\"}\n".getBytes(StandardCharsets.UTF_8)).status())
                .isEqualTo(415);
        assertThat(editor.putBytes("/api/workspaces/files/write?projectId=" + projectId
                + "&path=" + URLEncoder.encode(ownPath, StandardCharsets.UTF_8),
                "{\"type\":\"session\",\"owner\":\"editor\"}\n".getBytes(StandardCharsets.UTF_8)).status())
                .isEqualTo(415);
        assertThat(editor.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8), null).status()).isEqualTo(403);
        assertThat(editor.putBytes("/api/workspaces/files/write?projectId=" + projectId
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8),
                "hack".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(403);
        // 本人的会话也不通过文件接口访问。
        assertThat(editor.request("GET", "/api/workspaces/files/read?projectId=" + projectId
                + "&path=" + URLEncoder.encode(ownPath, StandardCharsets.UTF_8), null).status()).isEqualTo(404);
        TestHttp.Response listing = editor.request("GET", "/api/workspaces/files/list?projectId=" + projectId
                + "&path=" + URLEncoder.encode(".agent/sessions", StandardCharsets.UTF_8), null);
        assertThat(listing.status()).isEqualTo(404);
        assertThat(listing.raw()).doesNotContain("owner-only.jsonl", "editor-only.jsonl");
        // 递归列举父目录与项目根都不得泄露他人会话路径、名称、大小、revision 或时间。
        for (String parent : List.of(".agent", "")) {
            String query = "/api/workspaces/files/list?recursive=true&projectId=" + projectId
                    + "&path=" + URLEncoder.encode(parent, StandardCharsets.UTF_8);
            TestHttp.Response recursive = editor.request("GET", query, null);
            assertThat(recursive.status()).isEqualTo(parent.isEmpty() ? 200 : 404);
            assertThat(recursive.raw()).doesNotContain(".agent/sessions/" + ownerId)
                    .doesNotContain("owner-only.jsonl")
                    .doesNotContain("editor-only.jsonl");
        }
        // 非递归根目录也不出现他人会话 ID。
        TestHttp.Response rootListing = editor.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId, null);
        assertThat(rootListing.status()).isEqualTo(200);
        assertThat(rootListing.raw()).doesNotContain(".agent/sessions/" + ownerId)
                .doesNotContain("owner-only.jsonl");
        // 直接 stat 与批量复制/递归删除同样按会话所有者拦截。
        assertThat(editor.request("GET", "/api/workspaces/files/stat?projectId=" + projectId
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8), null).status()).isEqualTo(403);
        assertThat(editor.request("POST", "/api/workspaces/files/copy", Map.of("projectId", projectId,
                "path", ".agent/sessions/" + ownerId,
                "target", ".agent/sessions/" + editorId + "/stolen")).status()).isEqualTo(404);
        assertThat(editor.request("DELETE", "/api/workspaces/files/remove", Map.of("projectId", projectId,
                "path", ".agent", "recursive", true)).status()).isEqualTo(403);
        assertThat(editor.request("GET", "/api/workspaces/files/search?projectId=" + projectId
                + "&q=owner-only", null).raw()).doesNotContain("owner-only.jsonl");
        assertThat(editor.request("POST", "/api/workspaces/files/rename",
                Map.of("projectId", projectId, "path", ".agent", "target", ".agentMoved")).status()).isEqualTo(404);
    }

    @Test
    @Order(7)
    void legacyWorkspaceDirectoryEndpointsRemoved() throws Exception {
        assertThat(owner.request("GET", "/api/workspaces/list", null).status()).isEqualTo(404);
        assertThat(owner.request("POST", "/api/workspaces/selectDirectory", Map.of()).status()).isEqualTo(404);
    }

    @Test
    @Order(8)
    void transferSwitchesOwnedAndSharedScopes() throws Exception {
        assertThat(owner.request("GET", "/api/workspaces/projects?scope=owned", null).raw()).contains("rbacRenamed2");
        assertThat(manager.request("GET", "/api/workspaces/projects?scope=shared", null).raw()).contains("rbacRenamed2");
        assertThat(manager.request("POST", "/api/workspaces/projects/" + projectId + "/transfer",
                Map.of("targetUserId", editorId)).status()).isEqualTo(403);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/transfer",
                Map.of("targetUserId", userId(outsider))).status()).isEqualTo(400);
        TestHttp.Response transferred = owner.request("POST", "/api/workspaces/projects/" + projectId + "/transfer",
                Map.of("targetUserId", managerId));
        assertThat(transferred.status()).isEqualTo(200);
        assertThat(transferred.dataText("role")).isEqualTo("manager");
        assertThat(owner.request("GET", "/api/workspaces/projects?scope=owned", null).raw()).doesNotContain("rbacRenamed2");
        assertThat(owner.request("GET", "/api/workspaces/projects?scope=shared", null).raw()).contains("rbacRenamed2");
        assertThat(manager.request("GET", "/api/workspaces/projects?scope=owned", null).raw()).contains("rbacRenamed2");
        assertThat(manager.request("GET", "/api/workspaces/projects?scope=shared", null).raw()).doesNotContain("rbacRenamed2");
        assertThat(manager.request("DELETE", "/api/workspaces/projects/" + projectId, null).status()).isEqualTo(200);
        assertThat(Files.exists(Path.of(directory))).isFalse();
    }

    @Test
    @Order(9)
    void headersCannotReplaceSessionEvenFromLoopback() throws Exception {
        for (String address : java.util.List.of("127.0.0.1", "8.8.8.8")) {
            TestHttp.Response response = client().internal("GET", "/api/settings/get", null,
                    "retired-token", Long.toString(ownerId), Map.of("X-Forwarded-For", address));
            assertThat(response.status()).isEqualTo(401);
            assertThat(response.errorCode()).isEqualTo("UNAUTHENTICATED");
        }
    }
}
