package com.toonflow.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.sql.SQLException;
import java.util.Map;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * 前后端分离反向代理边界回归：宿主 Nginx 经回环反代时，Tomcat 受信代理阀门还原
 * 客户端 IP 与协议；会话记录、登录限流桶和 Secure Cookie 都使用还原后的客户端信息。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ForwardedClientIpIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Passw0rd-Proxy-测试1";
    private static final String PROXIED_CLIENT = "203.0.113.10";
    private static final String PROXIED_XFF = "X-Forwarded-For";
    private static final String PROXIED_PROTO = "X-Forwarded-Proto";
    private String adminName;

    @Test
    @Order(1)
    void trustedLoopbackProxyRestoresClientAddressAndSecureCookie() throws Exception {
        String username = unique("proxy_https");
        TestHttp.Response registered = client().anonymous("POST", "/api/auth/register",
                Map.of("username", username, "password", PASSWORD),
                Map.of(PROXIED_XFF, PROXIED_CLIENT, PROXIED_PROTO, "https"));
        assertThat(registered.status()).isEqualTo(200);
        assertThat(registered.setCookies())
                .anyMatch(header -> header.startsWith("takeOneSession=") && header.contains("; Secure"));
        adminName = username;
        assertThat(storedSessionIp(username)).isEqualTo(PROXIED_CLIENT);
    }

    @Test
    @Order(2)
    void proxyChainUsesRightmostClientAddressAndHttpDoesNotSetSecure() throws Exception {
        // 客户端自带的伪造头位于左侧，Nginx 追加的真实客户端在右侧；必须取右侧客户端。
        String username = unique("proxy_http");
        TestHttp.Response registered = client().anonymous("POST", "/api/auth/register",
                Map.of("username", username, "password", PASSWORD),
                Map.of(PROXIED_XFF, "198.51.100.7, " + PROXIED_CLIENT, PROXIED_PROTO, "http"));
        assertThat(registered.status()).isEqualTo(200);
        assertThat(registered.setCookies())
                .noneMatch(header -> header.startsWith("takeOneSession=") && header.contains("; Secure"));
        assertThat(storedSessionIp(username)).isEqualTo(PROXIED_CLIENT);
    }

    @Test
    @Order(3)
    void authRateLimitBucketsFollowRestoredClientIp() throws Exception {
        String attackerIp = "203.0.113.20";
        Map<String, String> attackerHeaders = Map.of(PROXIED_XFF, attackerIp, PROXIED_PROTO, "https");
        for (int attempt = 1; attempt <= 10; attempt++) {
            TestHttp.Response failed = client().anonymous("POST", "/api/auth/login",
                    Map.of("username", "ghost_proxy_client", "password", "Wrong-Pass-999"), attackerHeaders);
            assertThat(failed.status()).as("failure %s", attempt).isEqualTo(401);
        }
        // 同 IP 第 11 次请求即使换成正确账号也被 IP 桶拦截。
        TestHttp.Response limited = client().anonymous("POST", "/api/auth/login",
                Map.of("username", adminName, "password", PASSWORD), attackerHeaders);
        assertThat(limited.status()).isEqualTo(429);

        // 另一个代理还原出的客户端 IP 不受影响。
        TestHttp.Response otherClient = client().anonymous("POST", "/api/auth/login",
                Map.of("username", adminName, "password", PASSWORD), Map.of(PROXIED_XFF, "203.0.113.21"));
        assertThat(otherClient.status()).isEqualTo(200);

        // 被限流的只是 attackerIp，127.0.0.1 桶仍然干净：直连注册不受波及。
        TestHttp.Response direct = client().anonymous("POST", "/api/auth/register",
                Map.of("username", unique("proxy_direct"), "password", PASSWORD));
        assertThat(direct.status()).isEqualTo(200);
    }

    private static String unique(String prefix) {
        return prefix + "_" + Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private String storedSessionIp(String username) throws SQLException {
        String[] found = new String[1];
        sql(statement -> {
            try (var result = statement.executeQuery(
                    "SELECT s.ip_address FROM sys_user_session s JOIN sys_user u ON u.id = s.user_id"
                            + " WHERE u.username = '" + username + "'")) {
                if (!result.next()) {
                    throw new IllegalStateException("未找到会话记录：" + username);
                }
                found[0] = result.getString(1);
            } catch (SQLException exception) {
                throw new IllegalStateException(exception);
            }
        });
        return found[0];
    }
}
