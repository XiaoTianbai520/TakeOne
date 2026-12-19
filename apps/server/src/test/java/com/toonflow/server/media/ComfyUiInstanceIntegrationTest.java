package com.toonflow.server.media;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiInstanceService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

/**
 * Issue #6：ComfyUI 实例管理、连接验证、访问授权、凭据隔离与网络目标校验 API 集成测试。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ComfyUiInstanceIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Comfy-Pass-12345!";
    private static final String EXPECTED_PUBLIC_TOKEN = "public-token-secret-987654";
    private static final String EXPECTED_PERSONAL_TOKEN = "personal-token-secret-123456";

    private HttpServer comfyServer;
    private int comfyPort;
    private String comfyIpv4Url;
    private String comfyLocalhostUrl;
    private final AtomicReference<String> lastReceivedAuth = new AtomicReference<>();

    private TestHttp admin;
    private TestHttp creatorA;
    private TestHttp creatorB;
    private long adminId;
    private long creatorAId;
    private long creatorBId;
    private String creatorBUsername;

    private String publicInstanceId;
    private String creatorAPersonalId;
    private String creatorBPersonalId;
    private String localhostAuthorizedEndpointId;

    @BeforeAll
    void startMockComfyAndSeedUsers() throws Exception {
        comfyServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        comfyServer.createContext("/system_stats", exchange -> {
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            lastReceivedAuth.set(auth);
            if (("Bearer " + EXPECTED_PUBLIC_TOKEN).equals(auth)
                    || ("Bearer " + EXPECTED_PERSONAL_TOKEN).equals(auth)) {
                byte[] body = """
                        {
                          "system": { "comfyui_version": "0.3.28", "os": "posix" },
                          "devices": [ { "name": "cuda:0 RTX 4090" } ]
                        }
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } else {
                exchange.sendResponseHeaders(401, -1);
            }
        });
        comfyServer.start();
        comfyPort = comfyServer.getAddress().getPort();
        comfyIpv4Url = "http://127.0.0.1:" + comfyPort;
        comfyLocalhostUrl = "http://localhost:" + comfyPort;

        admin = register("cui_admin", PASSWORD);
        adminId = userId(admin);
        creatorA = register("cui_creator_a", PASSWORD);
        creatorAId = userId(creatorA);
        Object[] bReg = registerNamed("cui_creator_b", PASSWORD);
        creatorB = (TestHttp) bReg[0];
        creatorBUsername = (String) bReg[1];
        creatorBId = userId(creatorB);

        assertThat(admin.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("admin");
        assertThat(creatorA.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("user");
        assertThat(creatorB.request("GET", "/api/auth/me", null).dataText("role")).isEqualTo("user");
    }

    @AfterAll
    void stopMockComfy() {
        if (comfyServer != null) {
            comfyServer.stop(0);
        }
    }

    @Test
    @Order(1)
    void adminManagesPublicInstanceAndAccessGrantsWhileCreatorsCannotModify() throws Exception {
        // 普通创作者无法创建公共实例或管理授权内网地址
        TestHttp.Response creatorCreatePublic = creatorA.request("POST", "/api/comfyui/instances", Map.of(
                "name", "非法公共实例",
                "scope", "public",
                "endpointUrl", comfyIpv4Url));
        assertThat(creatorCreatePublic.status()).isEqualTo(403);
        assertThat(creatorCreatePublic.errorCode()).isEqualTo("FORBIDDEN_ROLE");

        TestHttp.Response creatorAddEndpoint = creatorA.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyIpv4Url,
                "description", "越权登记"));
        assertThat(creatorAddEndpoint.status()).isEqualTo(403);
        assertThat(creatorAddEndpoint.errorCode()).isEqualTo("FORBIDDEN_ROLE");

        // 管理员创建公共 ComfyUI 实例（仅授权 creatorA，且凭据自动脱敏）
        TestHttp.Response created = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "工作室公共 ComfyUI",
                "scope", "public",
                "endpointUrl", comfyIpv4Url + "/",
                "authType", "bearer",
                "auth", Map.of("token", EXPECTED_PUBLIC_TOKEN),
                "accessPolicy", "selected_creators",
                "grantedUserIds", List.of(creatorAId)));
        assertThat(created.status()).isEqualTo(200);
        assertThat(created.raw()).doesNotContain(EXPECTED_PUBLIC_TOKEN);

        JsonNode data = created.data();
        publicInstanceId = data.path("id").asText();
        assertThat(publicInstanceId).isNotBlank();
        assertThat(data.path("endpointUrl").asText()).isEqualTo(comfyIpv4Url);
        assertThat(data.path("serviceKey").asText()).isEqualTo("comfyui:" + comfyIpv4Url);
        assertThat(data.path("hasCredentials").asBoolean()).isTrue();
        assertThat(data.path("accessPolicy").asText()).isEqualTo("selected_creators");
        assertThat(data.path("canEdit").asBoolean()).isTrue();
        assertThat(data.path("canManageAccess").asBoolean()).isTrue();

        // creatorA 可见且只读；creatorB 不可见且直接访问返回 403
        TestHttp.Response listA = creatorA.request("GET", "/api/comfyui/instances", null);
        assertThat(listA.status()).isEqualTo(200);
        assertThat(listA.raw()).doesNotContain(EXPECTED_PUBLIC_TOKEN);
        assertThat(listA.data()).hasSize(1);
        assertThat(listA.data().get(0).path("id").asText()).isEqualTo(publicInstanceId);
        assertThat(listA.data().get(0).path("canEdit").asBoolean()).isFalse();
        assertThat(listA.data().get(0).path("canDelete").asBoolean()).isFalse();
        assertThat(listA.data().get(0).path("canManageAccess").asBoolean()).isFalse();
        assertThat(listA.data().get(0).has("grantedUserIds")).isFalse();

        // 回归验证 [Spec c-1]：创建受限公共内网实例不得自动写入全局内网白名单；
        // creatorA 可测试该公共实例，而未被授权的 creatorB 既不能访问公共实例，也不能创建同地址个人实例绕过访问控制
        TestHttp.Response authListAfterPublic = admin.request("GET", "/api/comfyui/authorized-endpoints", null);
        assertThat(authListAfterPublic.status()).isEqualTo(200);
        assertThat(authListAfterPublic.raw()).doesNotContain(comfyIpv4Url);

        TestHttp.Response publicTestByCreatorA = creatorA.request(
                "POST", "/api/comfyui/instances/" + publicInstanceId + "/test", Map.of());
        assertThat(publicTestByCreatorA.status()).isEqualTo(200);
        assertThat(publicTestByCreatorA.data().path("probe").path("status").asText()).isEqualTo("reachable");

        TestHttp.Response listB = creatorB.request("GET", "/api/comfyui/instances", null);
        assertThat(listB.status()).isEqualTo(200);
        assertThat(listB.data()).isEmpty();
        assertThat(creatorB.request("GET", "/api/comfyui/instances/" + publicInstanceId, null).status())
                .isEqualTo(403);
        assertThat(creatorB.request("POST", "/api/comfyui/instances/" + publicInstanceId + "/test", Map.of()).status())
                .isEqualTo(403);

        TestHttp.Response bypassPersonal = creatorB.request("POST", "/api/comfyui/instances", Map.of(
                "name", "尝试借个人实例绕过受限公共内网地址",
                "scope", "personal",
                "endpointUrl", comfyIpv4Url));
        assertThat(bypassPersonal.status()).isEqualTo(403);
        assertThat(bypassPersonal.errorCode()).isEqualTo("ENDPOINT_NOT_AUTHORIZED");

        // 管理员在编辑态未保存时测试公共内网地址仍被允许（且云元数据地址始终被拒绝）
        TestHttp.Response adminUnsavedPublicProbe = admin.request("POST", "/api/comfyui/instances/test-connection", Map.of(
                "scope", "public",
                "endpointUrl", comfyIpv4Url,
                "authType", "bearer",
                "auth", Map.of("token", EXPECTED_PUBLIC_TOKEN)));
        assertThat(adminUnsavedPublicProbe.status()).isEqualTo(200);
        assertThat(adminUnsavedPublicProbe.data().path("status").asText()).isEqualTo("reachable");

        TestHttp.Response adminMetadataProbe = admin.request("POST", "/api/comfyui/instances/test-connection", Map.of(
                "scope", "public",
                "endpointUrl", "http://169.254.169.254:80"));
        assertThat(adminMetadataProbe.status()).isEqualTo(200);
        assertThat(adminMetadataProbe.data().path("status").asText()).isEqualTo("endpoint_not_authorized");

        // creatorA 不能编辑、删除或修改公共实例授权
        assertThat(creatorA.request("PUT", "/api/comfyui/instances/" + publicInstanceId, Map.of("name", "篡改"))
                .status()).isEqualTo(403);
        assertThat(creatorA.request("DELETE", "/api/comfyui/instances/" + publicInstanceId, null)
                .status()).isEqualTo(403);
        assertThat(creatorA.request("PUT", "/api/comfyui/instances/" + publicInstanceId + "/access",
                Map.of("accessPolicy", "all_creators")).status()).isEqualTo(403);

        // 管理员将公共实例授权调整为全员可用后，creatorB 也能看到并测试连接
        TestHttp.Response updateAccess = admin.request("PUT", "/api/comfyui/instances/" + publicInstanceId + "/access",
                Map.of("accessPolicy", "all_creators"));
        assertThat(updateAccess.status()).isEqualTo(200);
        assertThat(creatorB.request("GET", "/api/comfyui/instances", null).data()).hasSize(1);

        // 再收窄回仅 creatorA
        assertThat(admin.request("PUT", "/api/comfyui/instances/" + publicInstanceId + "/access", Map.of(
                "accessPolicy", "selected_creators",
                "grantedUserIds", List.of(creatorAId))).status()).isEqualTo(200);
        assertThat(creatorB.request("GET", "/api/comfyui/instances", null).data()).isEmpty();
    }

    @Test
    @Order(2)
    void personalInstancesEnforceCredentialMaskingPreservationAndStrictIsolation() throws Exception {
        // 管理员额外精确授权 http://localhost:<port>（与 127.0.0.1:<port> 指向同一物理服务）
        TestHttp.Response addedLocalhost = admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyLocalhostUrl,
                "description", "本机回环别名"));
        assertThat(addedLocalhost.status()).isEqualTo(200);
        localhostAuthorizedEndpointId = addedLocalhost.dataText("id");

        // creatorA 创建个人实例并配置本人凭据
        TestHttp.Response createdA = creatorA.request("POST", "/api/comfyui/instances", Map.of(
                "name", "创作者A个人算力",
                "scope", "personal",
                "endpointUrl", comfyLocalhostUrl,
                "authType", "bearer",
                "auth", Map.of("token", EXPECTED_PERSONAL_TOKEN)));
        assertThat(createdA.status()).isEqualTo(200);
        assertThat(createdA.raw()).doesNotContain(EXPECTED_PERSONAL_TOKEN);
        creatorAPersonalId = createdA.dataText("id");
        assertThat(createdA.data().path("hasCredentials").asBoolean()).isTrue();
        assertThat(createdA.data().path("canEdit").asBoolean()).isTrue();
        // 与公共实例的 http://127.0.0.1:<port> 共享同一稳定 serviceKey
        assertThat(createdA.data().path("serviceKey").asText()).isEqualTo("comfyui:" + comfyIpv4Url);

        // 编辑名称但不重填凭据时，原凭据保持不变并通过真实连接验证，同时验证 revision CAS 乐观锁
        String initialRevA = createdA.dataText("revision");
        TestHttp.Response updatedA = creatorA.request("PUT", "/api/comfyui/instances/" + creatorAPersonalId, Map.of(
                "name", "创作者A个人算力（已重命名）",
                "revision", initialRevA));
        assertThat(updatedA.status()).isEqualTo(200);
        assertThat(updatedA.raw()).doesNotContain(EXPECTED_PERSONAL_TOKEN);
        assertThat(updatedA.data().path("hasCredentials").asBoolean()).isTrue();
        assertThat(updatedA.dataText("revision")).isNotEqualTo(initialRevA);

        TestHttp.Response staleUpdateA = creatorA.request("PUT", "/api/comfyui/instances/" + creatorAPersonalId, Map.of(
                "name", "过期版本覆盖尝试",
                "revision", initialRevA));
        assertThat(staleUpdateA.status()).isEqualTo(409);
        assertThat(staleUpdateA.errorCode()).isEqualTo("ESTALE");

        TestHttp.Response testA = creatorA.request("POST", "/api/comfyui/instances/" + creatorAPersonalId + "/test",
                Map.of());
        assertThat(testA.status()).isEqualTo(200);
        assertThat(testA.raw()).doesNotContain(EXPECTED_PERSONAL_TOKEN);
        assertThat(testA.data().path("probe").path("status").asText()).isEqualTo("reachable");
        assertThat(testA.data().path("probe").path("comfyuiVersion").asText()).isEqualTo("0.3.28");
        assertThat(lastReceivedAuth.get()).isEqualTo("Bearer " + EXPECTED_PERSONAL_TOKEN);

        // 严格账号隔离：creatorB 和 admin 均不能查看、编辑、删除或测试 creatorA 的个人实例
        for (TestHttp other : List.of(creatorB, admin)) {
            assertThat(other.request("GET", "/api/comfyui/instances/" + creatorAPersonalId, null).status())
                    .isEqualTo(403);
            assertThat(other.request("PUT", "/api/comfyui/instances/" + creatorAPersonalId, Map.of("name", "偷改"))
                    .status()).isEqualTo(403);
            assertThat(other.request("DELETE", "/api/comfyui/instances/" + creatorAPersonalId, null).status())
                    .isEqualTo(403);
            assertThat(other.request("POST", "/api/comfyui/instances/" + creatorAPersonalId + "/test", Map.of())
                    .status()).isEqualTo(403);
            assertThat(other.request("GET", "/api/comfyui/instances", null).raw())
                    .doesNotContain(creatorAPersonalId)
                    .doesNotContain(EXPECTED_PERSONAL_TOKEN);
        }
    }

    @Test
    @Order(3)
    void networkTargetPolicyIsolatesAuthorizedComfyUiFromUnauthorizedPrivateAndGenericHttp() throws Exception {
        // 1. 未授权的内网地址 / 不同端口被 ComfyUI 明确拒绝（403 ENDPOINT_NOT_AUTHORIZED）
        int otherPort = comfyPort == 65535 ? 65534 : comfyPort + 1;
        TestHttp.Response wrongPort = creatorB.request("POST", "/api/comfyui/instances", Map.of(
                "name", "未授权端口",
                "scope", "personal",
                "endpointUrl", "http://127.0.0.1:" + otherPort));
        assertThat(wrongPort.status()).isEqualTo(403);
        assertThat(wrongPort.errorCode()).isEqualTo("ENDPOINT_NOT_AUTHORIZED");

        TestHttp.Response lanBlocked = creatorB.request("POST", "/api/comfyui/instances", Map.of(
                "name", "未授权局域网",
                "scope", "personal",
                "endpointUrl", "http://192.168.1.240:8188"));
        assertThat(lanBlocked.status()).isEqualTo(403);
        assertThat(lanBlocked.errorCode()).isEqualTo("ENDPOINT_NOT_AUTHORIZED");

        // 未保存连接测试返回结构化 endpoint_not_authorized 状态
        TestHttp.Response probeUnauthorized = creatorB.request("POST", "/api/comfyui/instances/test-connection", Map.of(
                "endpointUrl", "http://192.168.1.240:8188"));
        assertThat(probeUnauthorized.status()).isEqualTo(200);
        assertThat(probeUnauthorized.data().path("status").asText()).isEqualTo("endpoint_not_authorized");
        assertThat(probeUnauthorized.data().path("reachable").asBoolean()).isFalse();

        // 2. 通用 HTTP 媒体供应商即使指向已授权给 ComfyUI 的同一精确地址，仍继续被 SSRF 策略拦截（403）
        String genericHttpTemplate = """
                {
                  "id": "genericLocalProbe",
                  "label": "通用HTTP内网试探",
                  "baseUrl": "%s",
                  "endpoints": {
                    "image": {
                      "method": "POST",
                      "path": "/generate",
                      "body": { "prompt": "{{prompt}}" },
                      "resultUrlPath": "url"
                    }
                  },
                  "models": [
                    { "id": "m1", "label": "M1", "type": "image" }
                  ]
                }
                """.formatted(comfyIpv4Url);
        TestHttp.Response genericValidate = creatorA.request("POST", "/api/providers/media/validate",
                Map.of("source", genericHttpTemplate));
        assertThat(genericValidate.status()).isEqualTo(403);

        TestHttp.Response genericAdd = creatorA.request("POST", "/api/providers/media/add",
                Map.of("source", genericHttpTemplate));
        assertThat(genericAdd.status()).isEqualTo(403);
    }

    @Test
    @Order(4)
    void connectionProbeFailureStatesPreserveSavedConfiguration() throws Exception {
        // 管理员显式将该内网地址加入白名单后，创作者才可创建指向该地址的个人实例
        assertThat(admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyIpv4Url,
                "description", "显式授权供个人实例连接探测测试")).status()).isEqualTo(200);

        // 1. 认证失败后保留已保存配置
        TestHttp.Response createdB = creatorB.request("POST", "/api/comfyui/instances", Map.of(
                "name", "创作者B错密实例",
                "scope", "personal",
                "endpointUrl", comfyIpv4Url,
                "authType", "bearer",
                "auth", Map.of("token", "wrong-secret-token-000")));
        assertThat(createdB.status()).isEqualTo(200);
        creatorBPersonalId = createdB.dataText("id");

        TestHttp.Response authFailTest = creatorB.request("POST", "/api/comfyui/instances/" + creatorBPersonalId + "/test",
                Map.of());
        assertThat(authFailTest.status()).isEqualTo(200);
        assertThat(authFailTest.raw()).doesNotContain("wrong-secret-token-000");
        assertThat(authFailTest.data().path("probe").path("status").asText()).isEqualTo("auth_failed");
        assertThat(authFailTest.data().path("probe").path("reachable").asBoolean()).isFalse();

        // 配置完好保留
        TestHttp.Response afterAuthFail = creatorB.request("GET", "/api/comfyui/instances/" + creatorBPersonalId, null);
        assertThat(afterAuthFail.status()).isEqualTo(200);
        assertThat(afterAuthFail.dataText("name")).isEqualTo("创作者B错密实例");
        assertThat(afterAuthFail.dataText("endpointUrl")).isEqualTo(comfyIpv4Url);
        assertThat(afterAuthFail.data().path("hasCredentials").asBoolean()).isTrue();
        assertThat(afterAuthFail.dataText("lastCheckStatus")).isEqualTo("auth_failed");

        // 2. 管理员撤销 http://localhost:<port> 授权后，creatorA 的个人实例检测返回 endpoint_not_authorized 但配置保留
        assertThat(admin.request("DELETE", "/api/comfyui/authorized-endpoints/" + localhostAuthorizedEndpointId, null)
                .status()).isEqualTo(200);
        TestHttp.Response revokedTest = creatorA.request("POST", "/api/comfyui/instances/" + creatorAPersonalId + "/test",
                Map.of());
        assertThat(revokedTest.status()).isEqualTo(200);
        assertThat(revokedTest.data().path("probe").path("status").asText()).isEqualTo("endpoint_not_authorized");
        TestHttp.Response afterRevoke = creatorA.request("GET", "/api/comfyui/instances/" + creatorAPersonalId, null);
        assertThat(afterRevoke.status()).isEqualTo(200);
        assertThat(afterRevoke.dataText("name")).isEqualTo("创作者A个人算力（已重命名）");
        assertThat(afterRevoke.dataText("endpointUrl")).isEqualTo(comfyLocalhostUrl);

        // 3. 已授权但无监听端口的服务返回 offline 且配置保留
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            closedPort = socket.getLocalPort();
        }
        String offlineUrl = "http://127.0.0.1:" + closedPort;
        assertThat(admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", offlineUrl,
                "description", "离线测试端口")).status()).isEqualTo(200);
        TestHttp.Response offlineSaved = creatorB.request("POST", "/api/comfyui/instances", Map.of(
                "name", "离线实例",
                "scope", "personal",
                "endpointUrl", offlineUrl));
        assertThat(offlineSaved.status()).isEqualTo(200);
        String offlineId = offlineSaved.dataText("id");

        TestHttp.Response offlineTest = creatorB.request("POST", "/api/comfyui/instances/" + offlineId + "/test",
                Map.of());
        assertThat(offlineTest.status()).isEqualTo(200);
        assertThat(offlineTest.data().path("probe").path("status").asText()).isEqualTo("offline");
        assertThat(creatorB.request("GET", "/api/comfyui/instances/" + offlineId, null).dataText("name"))
                .isEqualTo("离线实例");
    }

    @Test
    @Order(5)
    void instanceAuthorizationIsIndependentOfProjectRbacAndUserDeleteCleansUp() throws Exception {
        // creatorA 建项目并把 creatorB 加为项目管理员，仍不授予 creatorB 访问 creatorA 个人实例或未授权公共实例的权限
        TestHttp.Response projectResp = creatorA.request("POST", "/api/workspaces/projects", Map.of("name", "协作短剧"));
        assertThat(projectResp.status()).isEqualTo(200);
        long projectId = projectResp.data().path("id").asLong();
        assertThat(creatorA.request("POST", "/api/workspaces/projects/" + projectId + "/members", Map.of(
                "username", creatorBUsername,
                "role", "manager")).status()).isEqualTo(200);

        ComfyUiInstanceService instanceService = bean(ComfyUiInstanceService.class);
        CurrentUser userA = new CurrentUser(creatorAId, "a", "A", "user", "t");
        CurrentUser userB = new CurrentUser(creatorBId, creatorBUsername, "B", "user", "t");

        // creatorA 即使不是其他项目成员也能解析获准访问的公共实例
        var resolvedPublic = instanceService.requireAccessibleInstance(userA, publicInstanceId);
        assertThat(resolvedPublic.serviceKey()).isEqualTo("comfyui:" + comfyIpv4Url);
        assertThat(resolvedPublic.authHeaders()).containsEntry("Authorization", "Bearer " + EXPECTED_PUBLIC_TOKEN);

        // creatorB 虽是 creatorA 项目的 manager，但对未授权公共实例和 creatorA 个人实例仍无权限
        org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class,
                () -> instanceService.requireAccessibleInstance(userB, publicInstanceId));
        org.junit.jupiter.api.Assertions.assertThrows(BusinessException.class,
                () -> instanceService.requireAccessibleInstance(userB, creatorAPersonalId));

        // 把 creatorB 加入公共实例授权后再级联删除 creatorB，验证其个人实例与授权记录均清理干净
        assertThat(admin.request("PUT", "/api/comfyui/instances/" + publicInstanceId + "/access", Map.of(
                "accessPolicy", "selected_creators",
                "grantedUserIds", List.of(creatorAId, creatorBId))).status()).isEqualTo(200);
        assertThat(admin.request("DELETE", "/api/admin/users/" + creatorBId,
                Map.of("confirmUsername", creatorBUsername)).status()).isEqualTo(200);

        sql(statement -> {
            try {
                try (var rs = statement.executeQuery(
                        "SELECT count(*) FROM comfyui_instance WHERE owner_user_id = " + creatorBId)) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isZero();
                }
                try (var rs = statement.executeQuery(
                        "SELECT count(*) FROM comfyui_instance_access WHERE user_id = " + creatorBId)) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getLong(1)).isZero();
                }
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
    }
}
