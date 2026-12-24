package com.toonflow.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.admin.AdminUserService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * U2 & U6 首个管理员设置与后台管控回归。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AdminGovernanceRegressionTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Admin-Pass-123🎬";
    private TestHttp admin;
    private long adminId;
    private String adminName;

    @Test
    @Order(1)
    void firstAdminStartsWithCurrentSettings() throws Exception {
        Object[] registered = registerNamed("first_admin", PASSWORD);
        admin = (TestHttp) registered[0];
        adminName = (String) registered[1];
        adminId = userId(admin);
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        for (String key : java.util.List.of("desktopUpdateSource", "mcp", "ffmpegMode", "customProviders", "mediaProviderConfigs")) {
            var response = admin.request("PUT", "/api/settings/save", Map.of("settings", Map.of(key, true)));
            assertThat(response.status()).isEqualTo(400);
            assertThat(response.raw()).contains(key);
        }
    }

    @Test
    @Order(2)
    void registrationToggleAndAdminCreate() throws Exception {
        assertThat(admin.request("PUT", "/api/admin/settings", Map.of("allowRegistration", false)).status()).isEqualTo(200);
        TestHttp.Response closed = client().anonymous("POST", "/api/auth/register",
                Map.of("username", "blocked_user", "password", PASSWORD));
        assertThat(closed.status()).isEqualTo(403);
        assertThat(closed.errorCode()).isEqualTo("REGISTRATION_CLOSED");
        String madeName = "admin_made_" + Long.toHexString(System.nanoTime() & 0xffffffL);
        TestHttp.Response created = admin.request("POST", "/api/admin/users",
                Map.of("username", madeName, "password", PASSWORD, "role", "user"));
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.dataText("username")).isEqualTo(madeName);
        TestHttp made = client();
        assertThat(made.request("POST", "/api/auth/login",
                Map.of("username", madeName, "password", PASSWORD)).status()).isEqualTo(200);
        assertThat(admin.request("PUT", "/api/admin/settings", Map.of("allowRegistration", true)).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void disableAndResetPasswordRevokeSessionsImmediately() throws Exception {
        Object[] registered = registerNamed("victim_user", PASSWORD);
        TestHttp victim = (TestHttp) registered[0];
        String victimName = (String) registered[1];
        long victimId = userId(victim);
        assertThat(victim.request("GET", "/api/auth/me", null).status()).isEqualTo(200);
        assertThat(admin.request("PATCH", "/api/admin/users/" + victimId,
                Map.of("status", "disabled")).status()).isEqualTo(200);
        TestHttp.Response disabled = victim.request("GET", "/api/auth/me", null);
        assertThat(disabled.status()).isEqualTo(401);
        // 会话已在同一事务内吊销，拦截器按 UNAUTHENTICATED 拒绝并清除 Cookie（契约 1.2）。
        assertThat(disabled.errorCode()).isEqualTo("UNAUTHENTICATED");
        // 禁用账号重新登录时返回 USER_DISABLED。
        TestHttp.Response disabledLogin = client().anonymous("POST", "/api/auth/login",
                Map.of("username", victimName, "password", PASSWORD));
        assertThat(disabledLogin.status()).isEqualTo(401);
        assertThat(disabledLogin.errorCode()).isEqualTo("USER_DISABLED");
        assertThat(admin.request("PATCH", "/api/admin/users/" + victimId,
                Map.of("status", "active")).status()).isEqualTo(200);
        TestHttp relogin = client();
        assertThat(relogin.request("POST", "/api/auth/login",
                Map.of("username", victimName, "password", PASSWORD)).status()).isEqualTo(200);
        assertThat(admin.request("PATCH", "/api/admin/users/" + victimId,
                Map.of("resetPassword", "Reset-Pass-456🎭")).status()).isEqualTo(200);
        assertThat(relogin.request("GET", "/api/auth/me", null).status()).isEqualTo(401);
        TestHttp newPassword = client();
        assertThat(newPassword.request("POST", "/api/auth/login",
                Map.of("username", victimName, "password", "Reset-Pass-456🎭")).status()).isEqualTo(200);
    }

    @Test
    @Order(4)
    void cascadeDeleteRemovesEverything() throws Exception {
        Object[] registered = registerNamed("delete_target", PASSWORD);
        TestHttp target = (TestHttp) registered[0];
        String targetName = (String) registered[1];
        long targetId = userId(target);
        TestHttp.Response owned = target.request("POST", "/api/workspaces/projects", Map.of("name", "targetOwned"));
        assertThat(owned.status()).isEqualTo(200);
        TestHttp.Response shared = admin.request("POST", "/api/workspaces/projects", Map.of("name", "adminShared"));
        long sharedId = shared.data().path("id").asLong();
        assertThat(admin.request("POST", "/api/workspaces/projects/" + sharedId + "/members",
                Map.of("username", targetName, "role", "editor")).status()).isEqualTo(200);
        assertThat(admin.request("DELETE", "/api/admin/users/" + targetId,
                Map.of("confirmUsername", "wrong_name")).status()).isEqualTo(400);
        assertThat(admin.request("DELETE", "/api/admin/users/" + adminId,
                Map.of("confirmUsername", adminName)).status()).isEqualTo(400);

        TestHttp.Response deleted = admin.request("DELETE", "/api/admin/users/" + targetId,
                Map.of("confirmUsername", targetName));
        assertThat(deleted.status()).isEqualTo(200);
        assertThat(target.request("GET", "/api/auth/me", null).status()).isEqualTo(401);
        sql(statement -> {
            try {
                try (var result = statement.executeQuery("SELECT count(*) FROM sys_user WHERE id = " + targetId)) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getLong(1)).isZero();
                }
                try (var result = statement.executeQuery("SELECT count(*) FROM workspace_project_member WHERE user_id = " + targetId)) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getLong(1)).isZero();
                }
                try (var result = statement.executeQuery("SELECT count(*) FROM workspace_project WHERE owner_user_id = " + targetId)) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getLong(1)).isZero();
                }
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    @Test
    @Order(5)
    void adminCannotAccessNonMemberPrivateProject() throws Exception {
        // 新建一个普通用户作为私有项目所有者；admin（首注册者）不是其成员。
        TestHttp owner = register("private_owner", PASSWORD);
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "privateProj"));
        long projectId = project.data().path("id").asLong();
        assertThat(admin.request("GET", "/api/workspaces/projects/" + projectId + "/members", null).status()).isEqualTo(403);
        assertThat(admin.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "renamed")).status()).isEqualTo(403);
        TestHttp.Response files = admin.request("GET",
                "/api/workspaces/files/list?projectId=" + projectId, null);
        assertThat(files.status()).isEqualTo(403);
        assertThat(admin.request("GET", "/api/workspaces/projects", null).raw()).doesNotContain("privateProj");
    }

    @Test
    @Order(6)
    void normalUserCannotDownloadOrCancelFfmpeg() throws Exception {
        TestHttp normal = register("ffmpeg_user", PASSWORD);
        TestHttp.Response download = normal.request("POST", "/api/ffmpeg/download", Map.of("source", "official"));
        assertThat(download.status()).isEqualTo(403);
        assertThat(download.errorCode()).isEqualTo("FORBIDDEN_ROLE");
        TestHttp.Response cancel = normal.request("POST", "/api/ffmpeg/cancel", Map.of());
        assertThat(cancel.status()).isEqualTo(403);
        assertThat(cancel.errorCode()).isEqualTo("FORBIDDEN_ROLE");
    }

    @Test
    @Order(7)
    void concurrentDeletionAndDemotionKeepAnActiveAdministrator() throws Exception {
        Object[] registered = registerNamed("second_admin", PASSWORD);
        TestHttp second = (TestHttp) registered[0];
        long secondId = userId(second);
        assertThat(admin.request("PATCH", "/api/admin/users/" + secondId,
                Map.of("role", "admin")).status()).isEqualTo(200);

        // 两次请求在鉴权时均为管理员，在业务入口同时放行，避免会话吊销掩盖并发问题。
        AdminUserService users = bean(AdminUserService.class);
        var patch = bean(com.fasterxml.jackson.databind.ObjectMapper.class).createObjectNode().put("role", "user");
        var start = new CyclicBarrier(2);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var deletion = pool.submit(() -> administratorChange(start,
                    () -> users.delete(adminId, secondId, (String) registered[1])));
            var demotion = pool.submit(() -> administratorChange(start,
                    () -> users.update(secondId, adminId, patch)));
            assertThat(java.util.List.of(deletion.get(20, TimeUnit.SECONDS), demotion.get(20, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 400);
        }
        var survivor = "admin".equals(admin.request("GET", "/api/auth/me", null).dataText("role")) ? admin : second;
        assertThat(survivor.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
    }

    private static int administratorChange(CyclicBarrier start, Runnable change) throws Exception {
        start.await(5, TimeUnit.SECONDS);
        try {
            change.run();
            return 200;
        } catch (BusinessException failure) {
            assertThat(failure.getMessage()).contains("至少一名");
            return failure.getStatus();
        }
    }
}
