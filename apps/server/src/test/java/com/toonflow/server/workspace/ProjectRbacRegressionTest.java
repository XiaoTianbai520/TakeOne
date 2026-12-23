package com.toonflow.server.workspace;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.auth.SessionCookieInterceptor;
import com.toonflow.server.service.user.UserIdentity;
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
        // 服务端返回的 directory 是稳定项目 ID 兼容字段；本地物理路径由项目 ID 推导。
        assertThat(project.dataText("directory")).isEqualTo(Long.toString(projectId));
        directory = dataDirectory.resolve("workspaces").resolve(Long.toString(projectId))
                .toAbsolutePath().normalize().toString();
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", managerName, "role", "manager")).status()).isEqualTo(200);
        assertThat(owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", editorName, "role", "editor")).status()).isEqualTo(200);
    }

    private String encodedDirectory() {
        return URLEncoder.encode(directory, StandardCharsets.UTF_8);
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
        assertThat(outsider.request("GET", "/api/workspaces/files/list?directory=" + encodedDirectory(), null).status()).isEqualTo(403);
        assertThat(outsider.request("GET", "/api/workspaces/check?directory=" + encodedDirectory(), null).status()).isEqualTo(403);
        assertThat(outsider.putBytes("/api/workspaces/files/write?directory=" + encodedDirectory() + "&path=x.txt",
                "x".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(403);
        Path unregistered = dataDirectory.resolve("workspaces").resolve("unregisteredDir");
        Files.createDirectories(unregistered);
        assertThat(owner.request("GET", "/api/workspaces/files/list?directory="
                + URLEncoder.encode(unregistered.toString(), StandardCharsets.UTF_8), null).status()).isEqualTo(403);
    }

    @Test
    @Order(6)
    void agentSessionsAreIsolatedBetweenMembers() throws Exception {
        // 会话数据只经公开 HTTP 入口写入逻辑工作区（RustFS），不再依赖本地物理目录。
        String otherPath = ".agent/sessions/" + ownerId + "/owner-only.jsonl";
        String ownPath = ".agent/sessions/" + editorId + "/editor-only.jsonl";
        assertThat(owner.putBytes("/api/workspaces/files/write?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8),
                "{\"type\":\"session\",\"owner\":\"owner\"}\n".getBytes(StandardCharsets.UTF_8)).status())
                .isEqualTo(200);
        assertThat(editor.putBytes("/api/workspaces/files/write?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(ownPath, StandardCharsets.UTF_8),
                "{\"type\":\"session\",\"owner\":\"editor\"}\n".getBytes(StandardCharsets.UTF_8)).status())
                .isEqualTo(200);
        assertThat(editor.request("GET", "/api/workspaces/files/read?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8), null).status()).isEqualTo(403);
        assertThat(editor.putBytes("/api/workspaces/files/write?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8),
                "hack".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(403);
        // 本人会话可完整读取，修复既有 404 回归。
        assertThat(editor.request("GET", "/api/workspaces/files/read?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(ownPath, StandardCharsets.UTF_8), null).raw())
                .contains("\"owner\":\"editor\"");
        TestHttp.Response listing = editor.request("GET", "/api/workspaces/files/list?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(".agent/sessions", StandardCharsets.UTF_8), null);
        assertThat(listing.status()).isEqualTo(200);
        List<String> names = new ArrayList<>();
        listing.data().path("entries").forEach(entry -> names.add(entry.path("name").asText()));
        assertThat(names).containsExactly(Long.toString(editorId));
        // 递归列举父目录与项目根都不得泄露他人会话路径、名称、大小、revision 或时间。
        for (String parent : List.of(".agent", "")) {
            String query = "/api/workspaces/files/list?recursive=true&directory=" + encodedDirectory()
                    + "&path=" + URLEncoder.encode(parent, StandardCharsets.UTF_8);
            TestHttp.Response recursive = editor.request("GET", query, null);
            assertThat(recursive.status()).isEqualTo(200);
            assertThat(recursive.raw()).doesNotContain(".agent/sessions/" + ownerId)
                    .doesNotContain("owner-only.jsonl")
                    .contains("editor-only.jsonl");
        }
        // 非递归根目录也不出现他人会话 ID。
        TestHttp.Response rootListing = editor.request("GET",
                "/api/workspaces/files/list?directory=" + encodedDirectory(), null);
        assertThat(rootListing.status()).isEqualTo(200);
        assertThat(rootListing.raw()).doesNotContain(".agent/sessions/" + ownerId)
                .doesNotContain("owner-only.jsonl");
        // 直接 stat 与批量复制/递归删除同样按会话所有者拦截。
        assertThat(editor.request("GET", "/api/workspaces/files/stat?directory=" + encodedDirectory()
                + "&path=" + URLEncoder.encode(otherPath, StandardCharsets.UTF_8), null).status()).isEqualTo(403);
        assertThat(editor.request("POST", "/api/workspaces/files/copy", Map.of("directory", directory,
                "path", ".agent/sessions/" + ownerId,
                "target", ".agent/sessions/" + editorId + "/stolen")).status()).isEqualTo(403);
        assertThat(editor.request("DELETE", "/api/workspaces/files/remove", Map.of("directory", directory,
                "path", ".agent", "recursive", true)).status()).isEqualTo(403);
        assertThat(editor.request("GET", "/api/workspaces/files/search?directory=" + encodedDirectory()
                + "&q=owner-only", null).raw()).doesNotContain("owner-only.jsonl");
        assertThat(editor.request("POST", "/api/workspaces/files/rename",
                Map.of("directory", directory, "path", ".agent", "target", ".agentMoved")).status()).isEqualTo(403);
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
    void internalTrustedHeadersBoundary() throws Exception {
        TestHttp.Response trusted = client().internal("GET", "/api/settings/get", null,
                INTERNAL_TOKEN, Long.toString(ownerId), Map.of());
        assertThat(trusted.status()).isEqualTo(200);
        TestHttp disabledUser = register("internal_disabled", PASSWORD);
        long disabledId = userId(disabledUser);
        assertThat(owner.request("PATCH", "/api/admin/users/" + disabledId,
                Map.of("status", "disabled")).status()).isEqualTo(200);
        TestHttp.Response disabled = client().internal("GET", "/api/settings/get", null,
                INTERNAL_TOKEN, Long.toString(disabledId), Map.of());
        assertThat(disabled.status()).isEqualTo(401);
        assertThat(disabled.errorCode()).isEqualTo("USER_DISABLED");
        TestHttp.Response wrongToken = client().internal("GET", "/api/settings/get", null,
                "wrong-token", Long.toString(ownerId), Map.of());
        assertThat(wrongToken.status()).isEqualTo(401);
        assertThat(client().internal("GET", "/api/settings/get", null,
                null, Long.toString(ownerId), Map.of()).status()).isEqualTo(401);
        // Tomcat 受信代理阀门只信任回环代理写入的转发头：回环直连声明外部客户端后，
        // 内部调用的来源判定必须以还原后的 8.8.8.8 为准并拒绝，而不是继续当作回环放行。
        TestHttp.Response spoofed = client().internal("GET", "/api/settings/get", null,
                INTERNAL_TOKEN, Long.toString(ownerId), Map.of("X-Forwarded-For", "8.8.8.8"));
        assertThat(spoofed.status()).isEqualTo(401);
        // 代理声明的客户端仍是回环时，内部调用保持可用。
        TestHttp.Response loopbackClient = client().internal("GET", "/api/settings/get", null,
                INTERNAL_TOKEN, Long.toString(ownerId), Map.of("X-Forwarded-For", "127.0.0.1"));
        assertThat(loopbackClient.status()).isEqualTo(200);
    }

    @Test
    @Order(10)
    void untrustedSourceWithValidTokenIsRejected() throws Exception {
        var interceptor = bean(SessionCookieInterceptor.class);
        var identity = bean(UserIdentity.class);
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.setRemoteAddr("8.8.8.8");
        request.addHeader("X-Toonflow-Internal-Token", INTERNAL_TOKEN);
        request.addHeader("X-TakeOne-User-Id", Long.toString(ownerId));
        request.setRequestURI("/api/settings/get");
        var response = new org.springframework.mock.web.MockHttpServletResponse();
        assertThat(interceptor.preHandle(request, response, new Object())).isFalse();
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(identity.isTrustedInternal(request)).isFalse();
        var loopback = new org.springframework.mock.web.MockHttpServletRequest();
        loopback.setRemoteAddr("127.0.0.1");
        loopback.addHeader("X-Toonflow-Internal-Token", INTERNAL_TOKEN);
        loopback.addHeader("X-TakeOne-User-Id", Long.toString(ownerId));
        assertThat(identity.isTrustedInternal(loopback)).isTrue();
        assertThat(identity.resolve(loopback)).isEqualTo(ownerId);
    }
}
