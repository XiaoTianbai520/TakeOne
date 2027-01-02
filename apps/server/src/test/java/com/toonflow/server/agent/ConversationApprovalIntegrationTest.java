package com.toonflow.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ConversationApprovalIntegrationTest extends AbstractServerIntegrationTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private TestHttp user;
    private long project;

    @BeforeAll
    void setUp() throws Exception {
        user = (TestHttp) registerNamed("approval", "Approval-Test-12345")[0];
        project = user.request("POST", "/api/workspaces/projects", Map.of("name", "镜头")).data().path("id").asLong();
    }

    @Test
    void generationDecisionsCannotStartTasks() throws Exception {
        String session = user.request("POST", "/api/agent/create", Map.of("projectId", project)).dataText("file");
        for (String decision : List.of("approve", "reject", "cancel", "skip")) {
            assertThat(user.request("POST", "/api/agent/answer", Map.of("projectId", project,
                    "callId", UUID.randomUUID().toString(), "sessionFile", session, "decision", decision))
                    .status()).isEqualTo(400);
        }
    }

    @Test
    void retiredApprovalModesAreUnavailable() throws Exception {
        String session = user.request("POST", "/api/agent/create", Map.of("projectId", project)).dataText("file");
        assertThat(user.request("PATCH", "/api/agent/approval-mode",
                Map.of("projectId", project, "sessionFile", session, "approvalMode", "autonomous")).status()).isNotEqualTo(200);
        for (String mode : List.of("required","autonomous")) {
            assertThat(user.request("POST", "/api/agent", Map.of("projectId", project,
                    "prompt", "生成图片", "providerId", "local", "modelId", "studio", "approvalMode", mode))
                    .status()).isEqualTo(400);
        }
    }

    @Test
    void retiredTaskApiCannotCreateListResumeOrStopAndChatRejectsQuotas() throws Exception {
        String root = "/api/agent/tasks";
        String task = root + "/" + UUID.randomUUID();
        var old = Map.of("projectId", project, "limits", Map.of("image", 1, "audio", 1, "video", 1));
        assertThat(user.request("GET", root + "?projectId=" + project, null).status()).isEqualTo(404);
        assertThat(user.request("POST", root, old).status()).isIn(404, 405);
        assertThat(user.request("POST", task + "/extend", old).status()).isIn(404, 405);
        assertThat(user.request("POST", task + "/stop?projectId=" + project, null).status()).isIn(404, 405);
        var obsolete = JSON.valueToTree(old);
        ((ObjectNode) obsolete).put("providerId", "local").put("modelId", "studio").put("prompt", "生成");
        assertThat(user.request("POST", "/api/agent", obsolete).status()).isEqualTo(400);
    }
}
