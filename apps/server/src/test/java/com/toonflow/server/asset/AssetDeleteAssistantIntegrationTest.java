package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** 助手不能操作库中原件，用户仍可在素材库确认删除。 */
class AssetDeleteAssistantIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Delete-Asst-Pass-12345abc";
    private static final String ASSETS = "/api/asset-library/assets";
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private AgentToolkitAssembler assembler;

    private TestHttp alice;
    private TestHttp bob;
    private long aliceId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] al = registerNamed("delasst_alice", PASSWORD);
        alice = (TestHttp) al[0];
        Object[] bo = registerNamed("delasst_bob", PASSWORD);
        bob = (TestHttp) bo[0];
        aliceId = userId(alice);
        assembler = bean(AgentToolkitAssembler.class);
    }

    // ------------------------------------------------------------------ tests

    @Test
    void deletingLibraryOriginalsIsManualAndDoesNotRevokeExistingCopies() throws Exception {
        long project = createProject(alice, "手动管理原件");
        String id = uploadPng(alice, "personal", null, "原件.png").path("id").asText();
        var copied = alice.request("POST", ASSETS + "/" + id + "/copy", alice.confirmedCopy(id, project));
        assertThat(copied.status()).as(copied.raw()).isEqualTo(200);
        var copy = copied.dataText("id");
        var context = AgentToolContext.builder(aliceId, "logical://project/" + project + "/workspace")
                .projectId(project).initialCanvasId("scene.json").build();
        assertThat(assembler.assemble(context).getToolNames()).doesNotContain("deleteLibraryAsset");
        for (var role : SpecialistRole.values()) {
            assertThat(assembler.assembleForRole(context, List.of(), role, null).getToolNames())
                    .doesNotContain("deleteLibraryAsset");
        }
        String item = ASSETS + "/" + id;
        assertThat(bob.request("POST", item + "/delete-confirmation", null).status()).isEqualTo(404);
        var confirmation = alice.request("POST", item + "/delete-confirmation", null);
        assertThat(confirmation.status()).isEqualTo(200);
        var deleted = alice.request("DELETE", item + "?expectedVersion=" + confirmation.data().path("expectedVersion").asLong()
                + "&confirm=true&confirmationToken=" + confirmation.dataText("token"), null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        assertThat(alice.request("GET", item, null).status()).isEqualTo(404);
        assertThat(alice.request("GET", ASSETS + "/" + copy, null).status()).isEqualTo(200);
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        TestHttp.Response project = actor.request("POST", "/api/workspaces/projects", Map.of("name", name));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return project.data().path("id").asLong();
    }

    private static byte[] png(int width, int height, Color color) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", out)).isTrue();
        return out.toByteArray();
    }

    private JsonNode uploadPng(TestHttp actor, String scope, Long pid, String fileName) throws Exception {
        byte[] bytes = png(24, 24, Color.BLUE);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("fileName", fileName);
        body.put("mimeType", "image/png");
        body.put("sizeBytes", bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        HttpRequest.Builder put = HttpRequest.newBuilder(URI.create(session.path("uploadUrl").asText()))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", "image/png")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        HttpResponse<byte[]> putResponse = RAW.send(put.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(putResponse.statusCode()).as("预签名 PUT 上传失败：%s",
                new String(putResponse.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST",
                "/api/asset-library/uploads/" + session.path("uploadId").asText() + "/complete", null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed.data();
    }
}
