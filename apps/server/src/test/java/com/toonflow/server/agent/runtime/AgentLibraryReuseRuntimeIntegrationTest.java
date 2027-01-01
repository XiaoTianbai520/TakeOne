package com.toonflow.server.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import io.agentscope.core.message.ImageBlock;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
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

/** 助手只读取发给本轮对话的附件，创作时按画布节点的实际版本引用。 */
class AgentLibraryReuseRuntimeIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Reuse-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private TestHttp alice;
    private long aliceId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] alicePair = registerNamed("agrt_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceId = userId(alice);
    }

    @Test
    void conversationMediaUsesTheActualFormatAndTheSelectedCanvasOutputVersion() throws Exception {
        long project = createProject(alice, "画布提及与附件");
        var photo = upload(alice, "project", project, "彩照.png", "image/png", png(10, 10, Color.RED), "image/png");
        var placed = com.toonflow.server.support.CanvasFiles.place(alice, project, "scene.json", null, photo);
        String nodeId = placed.data().at("/nodeIds/0").textValue();
        var canvas = alice.request("GET", "/api/workspaces/files/read?projectId=" + project
                + "&path=scene.json&snapshot=true", null);
        assertThat(canvas.status()).isEqualTo(200);
        String resultId = MAPPER.readTree(canvas.dataText("text")).at("/nodes/0/data/outputs/image/value/resultId").textValue();
        var mentions = MAPPER.createArrayNode().add(MAPPER.<JsonNode>valueToTree(bean(MentionSourceService.class)
                .query(aliceId, project, "selectCanvas", "scene.json", nodeId, "image", null, null, null)));
        var service = bean(AgentExecutionService.class);
        assertThat(service.buildUserMsg(aliceId, project, "查看图片", null, mentions)
                .getContentBlocks(ImageBlock.class)).hasSize(1);
        assertThat(mentions.at("/0/source/fileId").textValue()).isEqualTo(resultId);
        assertThat(mentions.at("/0/source/canvasFileId").textValue()).isEqualTo(canvas.dataText("fileId"));
        var next = upload(alice, "project", project, "蓝.png", "image/png", png(10, 10, Color.BLUE), "image/png");
        com.toonflow.server.support.CanvasFiles.place(alice, project, "scene.json", nodeId, next);
        assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "查看图片", null, mentions))
                .isInstanceOf(BusinessException.class).hasMessageContaining("重新选择");
    }

    @Test
    void anIncompleteImageExportIsNotPresentedAsAnImage() throws Exception {
        long project = createProject(alice, "图片导出中断");
        var saved = alice.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=photo.png",
                "导出未完成".getBytes(StandardCharsets.UTF_8));
        assertThat(saved.status()).isEqualTo(415);
        var bytes = "导出未完成".getBytes(StandardCharsets.UTF_8);
        var partial = bean(WorkspaceFileService.class).write(project, "photo.png", aliceId,
                new java.io.ByteArrayInputStream(bytes), bytes.length, true, null, null);
        var attachments = MAPPER.createArrayNode();
        attachments.addObject().put("name", "photo.png").put("path", "photo.png").put("mimeType", "image/png")
                .put("fileId", partial.id()).put("revision", partial.revision());
        var service = bean(AgentExecutionService.class);
        assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "看图", attachments, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("重新选择");
    }

    @Test
    void attachmentUsesSelectedFileIdentityAndRevisionUntilModelRead() throws Exception {
        long project = createProject(alice, "附件身份");
        String write = "/api/workspaces/files/write?projectId=" + project + "&path=ref.png";
        var saved = alice.putBytes(write, png(10, 10, Color.RED));
        var attachments = MAPPER.createArrayNode();
        attachments.addObject().put("name", "ref.png").put("path", "ref.png").put("mimeType", "image/png")
                .put("fileId", saved.dataText("id")).put("revision", saved.dataText("revision"));
        var service = bean(AgentExecutionService.class);
        assertThat(service.buildUserMsg(aliceId, project, "看图", attachments, null)
                .getContentBlocks(ImageBlock.class)).hasSize(1);
        var updated = alice.putBytes(write + "&expectedRevision=1&expectedFileId=" + saved.dataText("id"),
                png(10, 10, Color.BLUE));
        assertThat(updated.status()).isEqualTo(200);
        assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "看图", attachments, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("重新选择");
        assertThat(alice.request("DELETE", "/api/workspaces/files/remove", Map.of("projectId", project,
                "path", "ref.png", "expectedFileId", updated.dataText("id"), "expectedRevision", "2")).status()).isEqualTo(200);
        assertThat(alice.putBytes(write, png(10, 10, Color.GREEN)).status()).isEqualTo(200);
        assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "看图", attachments, null))
                .isInstanceOf(BusinessException.class).hasMessageContaining("重新选择");
    }

    @Test
    void chatAttachmentsArePersonalProjectUploadsNotGeneralLibraryAccess() throws Exception {
        long project = createProject(alice, "对话附件");
        long other = createProject(alice, "另一项目");
        byte[] bytes = png(20, 20, Color.BLUE);
        var attached = com.toonflow.server.composition.TimelineMedia.upload(alice, project, "手动上传.png", "image/png", bytes);
        var saved = upload(alice, "personal", null, "私人.png", "image/png", bytes, "image/png");
        var outside = com.toonflow.server.composition.TimelineMedia.upload(alice, other, "外部.png", "image/png", bytes);
        var service = bean(AgentExecutionService.class);
        var mentions = MAPPER.createArrayNode();
        var mention = mentions.addObject().put("id", "upload").put("label", "不可信名称").put("dataType", "IMAGE");
        var source = mention.putObject("source").put("kind", "asset").put("assetId", attached.path("id").asText())
                .put("scope", "project").put("projectId", project).put("version", 1);
        var reply = service.buildUserMsg(aliceId, project, "看附件", null, mentions);
        assertThat(reply.getContentBlocks(ImageBlock.class)).hasSize(1);
        assertThat(reply.getTextContent()).doesNotContain(attached.path("id").asText(), "/api/asset-library");
        assertThat(reply.getTextContent()).contains("手动上传.png").doesNotContain("不可信名称");
        for (var denied : List.of(saved, outside)) {
            source.put("assetId", denied.get("id").asText());
            assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "看附件", null, mentions))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("手动添加");
        }
        source.put("assetId", attached.get("id").asText()).put("version", 99);
        assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "看附件", null, mentions))
                .isInstanceOf(BusinessException.class);
        source.put("version", 1).put("kind", "assetLibrary");
        assertThatThrownBy(() -> service.buildUserMsg(aliceId, project, "看附件", null, mentions))
                .isInstanceOf(BusinessException.class);
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static byte[] png(int width, int height, Color color) throws Exception {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, width, height);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(image, "png", output);
        return output.toByteArray();
    }

    private long createProject(TestHttp owner, String name) throws Exception {
        TestHttp.Response response = owner.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + marker()));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        long id = response.data().path("id").asLong();
        assertThat(id).isPositive();
        return id;
    }

    private JsonNode upload(TestHttp actor, String scope, Long projectId, String fileName, String mimeType,
            byte[] bytes, String contentType) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mimeType);
        body.put("sizeBytes", (long) bytes.length);
        TestHttp.Response created = actor.request("POST", "/api/asset-library/uploads", body);
        assertThat(created.status()).as(created.raw()).isEqualTo(200);
        JsonNode session = created.data();
        String uploadId = session.path("uploadId").asText();
        HttpRequest.Builder put = HttpRequest.newBuilder(URI.create(session.path("uploadUrl").asText()))
                .timeout(Duration.ofSeconds(120))
                .header("Content-Type", contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes));
        HttpResponse<byte[]> putResponse = RAW.send(put.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(putResponse.statusCode()).as("预签名 PUT 上传失败：%s",
                new String(putResponse.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        TestHttp.Response completed = actor.request("POST", "/api/asset-library/uploads/" + uploadId + "/complete",
                null);
        assertThat(completed.status()).as(completed.raw()).isEqualTo(200);
        return completed.data();
    }
}
