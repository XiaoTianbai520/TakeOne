package com.toonflow.server.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * U2 & U6 首个管理员认领存量数据与后台管控回归。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AdminGovernanceRegressionTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Admin-Pass-123🎬";
    private TestHttp admin;
    private long adminId;
    private String adminName;

    @Test
    @Order(1)
    void firstAdminClaimsLegacyData() throws Exception {
        seedLegacyRows();
        Path legacyProject = dataDirectory.resolve("workspaces").resolve("legacyProject");
        Files.createDirectories(legacyProject.resolve(".agent").resolve("sessions"));
        Files.writeString(legacyProject.resolve(".agent").resolve("sessions").resolve("old.jsonl"), "{\"type\":\"session\"}\n");
        Files.createDirectories(dataDirectory.resolve("memories"));
        Files.writeString(dataDirectory.resolve("memories").resolve("memory.md"), "旧记忆");
        Files.writeString(dataDirectory.resolve("AGENTS.md"), "旧行为准则");
        Files.createDirectories(dataDirectory.resolve("providers"));
        Files.writeString(dataDirectory.resolve("providers").resolve("demo.ts"), "export default {};");

        Object[] registered = registerNamed("claim_admin", PASSWORD);
        admin = (TestHttp) registered[0];
        adminName = (String) registered[1];
        adminId = userId(admin);
        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");

        sql(statement -> {
            try {
                for (String table : new String[] {"sys_setting", "sys_personalization", "ai_language_provider",
                        "ai_media_provider", "skill_meta"}) {
                    try (var result = statement.executeQuery("SELECT count(*) FROM " + table + " WHERE user_id = 0")) {
                        assertThat(result.next()).isTrue();
                        assertThat(result.getLong(1)).as("%s 存量应被认领", table).isZero();
                    }
                    try (var result = statement.executeQuery("SELECT count(*) FROM " + table + " WHERE user_id = " + adminId)) {
                        assertThat(result.next()).isTrue();
                        assertThat(result.getLong(1)).as("%s 应归属首管理员", table).isPositive();
                    }
                }
                try (var result = statement.executeQuery(
                        "SELECT owner_user_id FROM workspace_project WHERE directory = 'legacyProject'")) {
                    assertThat(result.next()).isTrue();
                    assertThat(result.getLong(1)).isEqualTo(adminId);
                }
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        Path userRoot = dataDirectory.resolve("users").resolve(Long.toString(adminId));
        // 磁盘迁移在注册事务 afterCommit 执行：旧顶层 memories/ 整体移入个人空间。
        awaitFile(userRoot.resolve("memories").resolve("memory.md"));
        assertThat(Files.exists(dataDirectory.resolve("memories").resolve("memory.md"))).isFalse();
        awaitFile(legacyProject.resolve(".agent").resolve("sessions").resolve(Long.toString(adminId)).resolve("old.jsonl"));
        // 默认模式从数据库读取个人配置，迁移保留原始文件，不生成派生快照。
        assertThat(userRoot.resolve("settings.json")).doesNotExist();
        assertThat(Files.exists(dataDirectory.resolve("settings.json"))).isFalse();
        assertThat(Files.exists(dataDirectory.resolve("AGENTS.md"))).isFalse();
        assertThat(Files.readString(userRoot.resolve("AGENTS.md"))).isEqualTo("旧行为准则");
        assertThat(Files.readString(userRoot.resolve("memories/memory.md"))).isEqualTo("旧记忆");
        assertThat(Files.readString(userRoot.resolve("providers/demo.ts"))).isEqualTo("export default {};");
        TestHttp second = register("claim_second", PASSWORD);
        assertThat(second.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("user");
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
        // directory 为稳定项目键（项目 ID 字符串），物理工作区由服务端按 ID 推导。
        Path ownedPath = dataDirectory.resolve("workspaces").resolve(owned.dataText("directory"));
        Files.createDirectories(ownedPath.resolve(".agent").resolve("sessions").resolve(Long.toString(targetId)));
        Files.writeString(ownedPath.resolve("画布.json"), "{}");
        TestHttp.Response shared = admin.request("POST", "/api/workspaces/projects", Map.of("name", "adminShared"));
        long sharedId = shared.data().path("id").asLong();
        assertThat(admin.request("POST", "/api/workspaces/projects/" + sharedId + "/members",
                Map.of("username", targetName, "role", "editor")).status()).isEqualTo(200);
        Path sharedPath = dataDirectory.resolve("workspaces").resolve(shared.dataText("directory"));
        Path targetSessions = sharedPath.resolve(".agent").resolve("sessions").resolve(Long.toString(targetId));
        Files.createDirectories(targetSessions);
        Files.writeString(targetSessions.resolve("chat.jsonl"), "{\"type\":\"session\"}\n");
        target.putBytes("/api/assets/save?path=a.txt", "资产".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Path personal = dataDirectory.resolve("users").resolve(Long.toString(targetId));
        assertThat(Files.exists(personal)).isTrue();

        assertThat(admin.request("DELETE", "/api/admin/users/" + targetId,
                Map.of("confirmUsername", "wrong_name")).status()).isEqualTo(400);
        assertThat(admin.request("DELETE", "/api/admin/users/" + adminId,
                Map.of("confirmUsername", adminName)).status()).isEqualTo(400);

        TestHttp.Response deleted = admin.request("DELETE", "/api/admin/users/" + targetId,
                Map.of("confirmUsername", targetName));
        assertThat(deleted.status()).isEqualTo(200);
        assertThat(target.request("GET", "/api/auth/me", null).status()).isEqualTo(401);
        assertThat(Files.exists(ownedPath)).isFalse();
        assertThat(Files.exists(targetSessions)).isFalse();
        assertThat(Files.exists(personal)).isFalse();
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
        assertThat(Files.exists(sharedPath)).isTrue();
    }

    @Test
    @Order(5)
    void adminCannotAccessNonMemberPrivateProject() throws Exception {
        // 新建一个普通用户作为私有项目所有者；admin（首注册者）不是其成员。
        TestHttp owner = register("private_owner", PASSWORD);
        TestHttp.Response project = owner.request("POST", "/api/workspaces/projects", Map.of("name", "privateProj"));
        long projectId = project.data().path("id").asLong();
        String directory = project.dataText("directory");
        assertThat(admin.request("GET", "/api/workspaces/projects/" + projectId + "/members", null).status()).isEqualTo(403);
        assertThat(admin.request("PATCH", "/api/workspaces/projects/" + projectId,
                Map.of("name", "renamed")).status()).isEqualTo(403);
        TestHttp.Response files = admin.request("GET",
                "/api/workspaces/files/list?directory=" + java.net.URLEncoder.encode(directory, java.nio.charset.StandardCharsets.UTF_8), null);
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

    private void seedLegacyRows() throws Exception {
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO sys_setting (user_id, setting_key, setting_value, updated_at) "
                        + "VALUES (0, 'general', '{}'::jsonb, now())");
                statement.executeUpdate("INSERT INTO sys_personalization (user_id, doc_type, content, revision, updated_at) "
                        + "VALUES (0, 'memory', '旧记忆', '" + sha256("旧记忆") + "', now())");
                statement.executeUpdate("INSERT INTO ai_language_provider (user_id, provider_id, label, api_url, protocol, api_key, models, enabled, updated_at) "
                        + "VALUES (0, 'legacyLang', '旧语言', 'https://example.com/v1', 'openai-completions', 'k', '[{\"id\":\"m1\"}]'::jsonb, true, now())");
                statement.executeUpdate("INSERT INTO ai_media_provider (user_id, provider_id, file_name, label, source_code, revision, config, models, enabled, updated_at) "
                        + "VALUES (0, 'demo', 'demo.ts', '旧媒体', 'export default {};', '" + sha256("export default {};") + "', '{}'::jsonb, '[]'::jsonb, true, now())");
                statement.executeUpdate("INSERT INTO skill_meta (user_id, skill_name, description, enabled, updated_at) "
                        + "VALUES (0, 'legacy-skill', '旧技能', true, now())");
                statement.executeUpdate("INSERT INTO workspace_project (name, directory, last_opened_at, created_at) "
                        + "VALUES ('legacyProject', 'legacyProject', now(), now())");
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    private static String sha256(String text) {
        return com.toonflow.server.common.RevisionUtils.sha256(text);
    }

    /** 等待异步磁盘迁移完成（最多 5 秒）。 */
    private static void awaitFile(Path path) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (!Files.exists(path) && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(Files.exists(path)).as("文件应已落盘: %s", path).isTrue();
    }
}
