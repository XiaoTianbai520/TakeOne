package com.toonflow.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.util.Map;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * U1 认证与密码/会话门禁回归：未登录 401、注册/登录/登出 Cookie 语义、
 * Unicode 码点密码策略、Argon2id PHC 存储与 PBKDF2 旧散列自动升级。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AuthSessionRegressionTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Passw0rd-测试🎬";
    private String adminName;

    @Test
    @Order(1)
    void unauthenticatedRequestsAreRejected() throws Exception {
        TestHttp anonymous = client();
        for (String[] request : new String[][] {
                {"GET", "/api/settings/get"},
                {"GET", "/api/auth/me"},
                {"GET", "/api/workspaces/projects"},
                {"GET", "/api/assets/list"},
                {"GET", "/api/skills/get"},
                {"GET", "/api/ffmpeg/status"},
                {"GET", "/api/ai/media/balanceEvents?accountIds=" + "a".repeat(64)},
                {"POST", "/api/agent"},
                {"POST", "/api/ai/generate"},
                {"GET", "/api/workspaces/files/read?directory=/tmp&path=a.txt"}}) {
            TestHttp.Response response = anonymous.anonymous(request[0], request[1],
                    "POST".equals(request[0]) ? Map.of() : null);
            assertThat(response.status()).as("%s %s", request[0], request[1]).isEqualTo(401);
            assertThat(response.errorCode()).isEqualTo("UNAUTHENTICATED");
        }
        assertThat(anonymous.anonymous("GET", "/api/auth/bootstrap", null).status()).isEqualTo(200);
    }

    @Test
    @Order(2)
    void firstUserBecomesAdminAndSessionLifecycleWorks() throws Exception {
        Object[] registered = registerNamed("auth_admin", PASSWORD);
        TestHttp admin = (TestHttp) registered[0];
        adminName = (String) registered[1];
        TestHttp.Response me = admin.request("GET", "/api/auth/me", null);
        assertThat(me.status()).isEqualTo(200);
        assertThat(me.dataText("role")).isEqualTo("admin");
        assertThat(admin.cookie()).isNotBlank();

        // 有效会话登出：200 + 吊销 + 清除 Cookie 头。
        TestHttp.Response logout = admin.request("POST", "/api/auth/logout", Map.of());
        assertThat(logout.status()).isEqualTo(200);
        assertThat(clearCookie(logout)).isTrue();
        assertThat(admin.request("GET", "/api/auth/me", null).status()).isEqualTo(401);

        // 失效会话登出：401，同样下发清除 Cookie 头。
        TestHttp.Response again = admin.request("POST", "/api/auth/logout", Map.of());
        assertThat(again.status()).isEqualTo(401);
        assertThat(clearCookie(again)).isTrue();

        // 缺失会话登出：401 + 清除 Cookie 头。
        TestHttp fresh = client();
        TestHttp.Response missing = fresh.request("POST", "/api/auth/logout", Map.of());
        assertThat(missing.status()).isEqualTo(401);
        assertThat(clearCookie(missing)).isTrue();

        // 重新登录后 Cookie 恢复可用。
        assertThat(admin.request("POST", "/api/auth/login",
                Map.of("username", adminName, "password", PASSWORD)).status()).isEqualTo(200);
        assertThat(admin.request("GET", "/api/auth/me", null).status()).isEqualTo(200);
    }

    @Test
    @Order(3)
    void passwordPolicyCountsUnicodeCodePoints() throws Exception {
        String eight = "ab🎬cd🎭ef"; // 8 code points
        String seven = "ab🎬cd🎭e"; // 7 code points
        String seventyTwo = "x".repeat(70) + "🎬🎭"; // 72 code points
        String seventyThree = "x".repeat(71) + "🎬🎭"; // 73 code points
        assertThat(client().anonymous("POST", "/api/auth/register",
                Map.of("username", "pw_seven", "password", seven)).status()).isEqualTo(400);
        assertThat(client().anonymous("POST", "/api/auth/register",
                Map.of("username", "pw_seventy_three", "password", seventyThree)).status()).isEqualTo(400);
        TestHttp eightUser = register("pw_eight", eight);
        assertThat(eightUser.request("GET", "/api/auth/me", null).status()).isEqualTo(200);
        TestHttp longUser = register("pw_seventy_two", seventyTwo);
        assertThat(longUser.request("GET", "/api/auth/me", null).status()).isEqualTo(200);
        assertThat(seventyTwo.length()).isEqualTo(74);
    }

    @Test
    @Order(4)
    void passwordsAreStoredAsArgon2idPhc() throws Exception {
        sql(statement -> {
            try (var result = statement.executeQuery(
                    "SELECT password_hash FROM sys_user WHERE username = '" + adminName + "'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).startsWith("$argon2id$v=19$m=19456,t=2,p=1$");
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
    }

    @Test
    @Order(5)
    void legacyPbkdf2HashUpgradesOnSuccessfulLogin() throws Exception {
        String legacyPassword = "Legacy-Pass-123";
        byte[] salt = new byte[16];
        new java.security.SecureRandom().nextBytes(salt);
        var spec = new javax.crypto.spec.PBEKeySpec(legacyPassword.toCharArray(), salt, 210_000, 256);
        byte[] digest = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).getEncoded();
        var encoder = java.util.Base64.getEncoder().withoutPadding();
        String legacyHash = "pbkdf2-sha256$210000$" + encoder.encodeToString(salt) + "$" + encoder.encodeToString(digest);
        String legacyName = "legacy_user_" + Long.toHexString(System.nanoTime() & 0xffffffL);
        sql(statement -> {
            try {
                statement.executeUpdate("INSERT INTO sys_user (username, nickname, password_hash, role, status, created_at, updated_at) "
                        + "VALUES ('" + legacyName + "', '" + legacyName + "', '" + legacyHash + "', 'user', 'active', now(), now())");
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        TestHttp legacy = client();
        assertThat(legacy.request("POST", "/api/auth/login",
                Map.of("username", legacyName, "password", legacyPassword)).status()).isEqualTo(200);
        sql(statement -> {
            try (var result = statement.executeQuery(
                    "SELECT password_hash FROM sys_user WHERE username = '" + legacyName + "'")) {
                assertThat(result.next()).isTrue();
                assertThat(result.getString(1)).startsWith("$argon2id$v=19$");
            } catch (java.sql.SQLException exception) {
                throw new RuntimeException(exception);
            }
        });
        TestHttp again = client();
        assertThat(again.request("POST", "/api/auth/login",
                Map.of("username", legacyName, "password", legacyPassword)).status()).isEqualTo(200);
    }

    @Test
    @Order(6)
    void wrongPasswordAndUnknownUserReturn401() throws Exception {
        TestHttp http = client();
        TestHttp.Response wrong = http.anonymous("POST", "/api/auth/login",
                Map.of("username", adminName, "password", "Wrong-Pass-999"));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(wrong.errorCode()).isEqualTo("INVALID_CREDENTIALS");
        assertThat(http.anonymous("POST", "/api/auth/login",
                Map.of("username", "no_such_user", "password", PASSWORD)).status()).isEqualTo(401);
    }

    private static boolean clearCookie(TestHttp.Response response) {
        return response.setCookies().stream().anyMatch(header ->
                header.startsWith("takeOneSession=;") && header.contains("Max-Age=0"));
    }
}
