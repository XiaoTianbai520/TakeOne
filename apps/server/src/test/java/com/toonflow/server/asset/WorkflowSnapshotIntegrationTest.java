package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CaptureRequest;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.Output;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

/**
 * #35 可选保存上游工作流：真实 HTTP + 远程 PG 隔离 schema + 真实 RustFS + 受控 ComfyUI。
 *
 * <p>覆盖默认不保存、显式保留后的完整快照与脱敏、再次读取一致、复用还原为可编辑草稿、
 * 输入失效/工作流被删/无权查看的显式提示，以及项目成员/被移出成员/陌生人/系统管理员隔离。</p>
 */
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkflowSnapshotIntegrationTest extends AbstractServerIntegrationTest {

    private static final String PASSWORD = "Passw0rd!123";
    private static final String TOKEN = "workflow-snapshot-secret-353";
    private static final String MODEL_ID = "snapFlowImg";
    private static final String PRIVATE_MODEL_ID = "privSnapFlowImg";
    private static final String LATE_MODEL_ID = "lateSnapFlowImg";
    private static final byte[] PNG_1X1 = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==");

    private static final String OBJECT_INFO_JSON = """
            {
              "CheckpointLoaderSimple": {
                "input": { "required": { "ckpt_name": [["sd_xl_base_1.0.safetensors"]] } },
                "output_node": false
              },
              "CLIPTextEncode": {
                "input": { "required": { "text": ["STRING", {}], "clip": ["CLIP"] } },
                "output_node": false
              },
              "KSampler": {
                "input": { "required": { "seed": ["INT", {}], "steps": ["INT", {}] } },
                "output_node": false
              },
              "LoadImage": {
                "input": { "required": { "image": [["placeholder.png"]] } },
                "output_node": false
              },
              "SaveImage": {
                "input": { "required": { "filename_prefix": ["STRING", {}], "images": ["IMAGE"] } },
                "output_node": true
              }
            }
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private HttpServer comfyServer;
    private final AtomicInteger promptSeq = new AtomicInteger(0);
    private final AtomicInteger uploadSeq = new AtomicInteger(0);

    private TestHttp admin;
    private TestHttp creator;
    private TestHttp editor;
    private long creatorId;
    private long editorId;
    private String editorName;
    private String instanceId;
    private String workflowId;
    private String workflowVersionId;

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.media.allow-private-network=true");
    }

    @BeforeAll
    void setUpFixtures() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        comfyServer = startControlledComfy();
        String comfyUrl = "http://127.0.0.1:" + comfyServer.getAddress().getPort();

        admin = (TestHttp) registerNamed("snap_wf_admin", PASSWORD)[0];
        creator = (TestHttp) registerNamed("snap_wf_creator", PASSWORD)[0];
        creatorId = userId(creator);
        Object[] editorReg = registerNamed("snap_wf_editor", PASSWORD);
        editor = (TestHttp) editorReg[0];
        editorName = (String) editorReg[1];
        editorId = userId(editor);

        assertThat(admin.request("POST", "/api/comfyui/authorized-endpoints", Map.of(
                "endpointUrl", comfyUrl, "description", "工作流快照测试实例")).status()).isEqualTo(200);
        TestHttp.Response instance = admin.request("POST", "/api/comfyui/instances", Map.of(
                "name", "工作流快照公共实例",
                "scope", "public",
                "endpointUrl", comfyUrl,
                "authType", "bearer",
                "auth", Map.of("token", TOKEN),
                "accessPolicy", "all_creators"));
        assertThat(instance.status()).as(instance.raw()).isEqualTo(200);
        instanceId = instance.dataText("id");

        TestHttp.Response workflow = admin.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows",
                buildRefImageWorkflowPayload("public", "快照参考图工作流", MODEL_ID, "snapPrefix"));
        assertThat(workflow.status()).as(workflow.raw()).isEqualTo(200);
        workflowId = workflow.dataText("id");
        TestHttp.Response published = admin.request(
                "POST", "/api/comfyui/workflows/" + workflowId + "/publish", Map.of());
        assertThat(published.status()).as(published.raw()).isEqualTo(200);
        workflowVersionId = published.data().path("version").path("id").asText();
        assertThat(workflowVersionId).isNotBlank();
        assertThat(creator.request("PUT", "/api/comfyui/workflows/" + workflowId + "/enabled",
                Map.of("enabled", true)).status()).isEqualTo(200);
    }

    @AfterAll
    void tearDownServer() {
        if (comfyServer != null) {
            comfyServer.stop(0);
        }
    }

    @Test
    void defaultPathDoesNotSaveWorkflowSnapshotAndReuseIsRejected() throws Exception {
        Project project = newProject("snap-default");
        writeWorkspaceFile(project, "refs/char1.png");
        Map<String, Object> body = taskBody(project, "assets/snapDefault", "snap-default-" + UUID.randomUUID(),
                "默认不保存快照 prompt 11aa", false);
        body.put("images", List.of(Map.of("path", "refs/char1.png", "mimeType", "image/png")));
        body.put("apiKey", "sk-live-default-SECRET-35");

        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");

        JsonNode artifacts = listAssets(project.id(), "artifacts");
        List<JsonNode> forTask = itemsForTask(artifacts, taskId);
        assertThat(forTask).as(artifacts.toString()).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();
        assertThat(forTask.get(0).path("hasWorkflow").asBoolean()).isFalse();
        assertThat(snapshotInDb(assetId)).isNull();

        TestHttp.Response detailResp = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(detailResp.status()).as(detailResp.raw()).isEqualTo(200);
        JsonNode detail = detailResp.data();
        assertThat(detail.path("hasWorkflow").asBoolean()).isFalse();
        JsonNode workflow = detail.path("workflow");
        assertThat(workflow.isMissingNode() || workflow.isNull()).as("未勾选时 workflow 必须为空：" + detail).isTrue();
        assertThat(detailResp.raw()).doesNotContain("CheckpointLoaderSimple", "KSampler", "snapPrefix",
                "sd_xl_base_1.0.safetensors");

        TestHttp.Response reuse = creator.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-default-1"));
        assertError(reuse, 409, "WORKFLOW_NOT_SAVED");
    }

    @Test
    void preserveWorkflowSavesSanitizedSnapshotReReadConsistentAndReuseRestoresEditableDraft() throws Exception {
        Project project = newProject("snap-preserve");
        writeWorkspaceFile(project, "refs/char1.png");
        String prompt = "雾中提灯 preserved prompt 7f3a";
        Map<String, Object> body = taskBody(project, "assets/snapPreserve", "snap-preserve-" + UUID.randomUUID(),
                prompt, true);
        body.put("images", List.of(Map.of("path", "refs/char1.png", "mimeType", "image/png")));
        body.put("negativePrompt", "blurry");
        body.put("apiKey", "sk-live-SECRET-35");
        body.put("headers", Map.of("Authorization", "Bearer top-secret-token-35", "X-Custom", "x-secret-35"));
        body.put("callbackUrl", "https://temp-storage.example.com/out?X-Amz-Signature=deadbeef35");
        body.put("other", Map.of("token", "other-token-35", "note", "kept-param-35"));

        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");

        JsonNode artifacts = listAssets(project.id(), "artifacts");
        List<JsonNode> forTask = itemsForTask(artifacts, taskId);
        assertThat(forTask).as(artifacts.toString()).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();
        assertThat(forTask.get(0).path("hasWorkflow").asBoolean()).isTrue();

        String rawSnapshot = snapshotInDb(assetId);
        assertThat(rawSnapshot).as("勾选后库中必须有快照").isNotBlank();
        for (String secret : List.of("sk-live-SECRET-35", "top-secret-token-35", "x-secret-35", "deadbeef35",
                "other-token-35", "temp-storage.example.com")) {
            assertThat(rawSnapshot).as("库中快照不得含敏感值 " + secret).doesNotContain(secret);
        }

        TestHttp.Response firstResp = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(firstResp.status()).as(firstResp.raw()).isEqualTo(200);
        JsonNode detail = firstResp.data();
        assertThat(detail.path("hasWorkflow").asBoolean()).isTrue();
        JsonNode wf = detail.path("workflow");
        assertThat(wf.path("status").asText()).as(detail.toString()).isEqualTo("AVAILABLE");
        assertThat(wf.path("saveStatus").asText()).isEqualTo("COMPLETE");
        assertThat(wf.path("canReuse").asBoolean()).isTrue();
        assertThat(wf.path("code").isMissingNode() || wf.path("code").isNull()).isTrue();
        assertThat(wf.path("workflow").path("workflowId").asText()).isEqualTo(workflowId);
        assertThat(wf.path("workflow").path("versionId").asText()).isEqualTo(workflowVersionId);
        assertThat(wf.path("workflow").path("versionNumber").asInt()).isEqualTo(1);
        assertThat(wf.path("workflow").path("modelId").asText()).isEqualTo(MODEL_ID);

        // 节点 / 连接：完整保留上游节点与连接关系
        Set<String> nodeIds = new HashSet<>();
        for (JsonNode node : wf.path("nodes")) {
            nodeIds.add(node.path("id").asText());
        }
        assertThat(nodeIds).as(wf.path("nodes").toString()).containsExactlyInAnyOrder("3", "4", "6", "9", "16");
        assertThat(wf.path("nodes")).allSatisfy(node -> assertThat(node.path("classType").asText()).isNotBlank());
        assertThat(findLink(wf.path("links"), "3", "9", "images")).as(wf.path("links").toString()).isNotNull();
        assertThat(findLink(wf.path("links"), "4", "6", "clip")).as(wf.path("links").toString()).isNotNull();
        assertThat(findLink(wf.path("links"), "4", "6", "clip").path("fromOutput").asInt()).isEqualTo(1);
        assertThat(wf.path("definition").path("workflowJson").has("16")).isTrue();

        // 参数：保留可分享参数，敏感项被剔除并显式记录
        JsonNode params = wf.path("params");
        assertThat(params.path("prompt").asText()).isEqualTo(prompt);
        assertThat(params.path("negativePrompt").asText()).isEqualTo("blurry");
        assertThat(params.path("other").path("note").asText()).isEqualTo("kept-param-35");
        assertThat(params.has("apiKey")).isFalse();
        assertThat(params.has("headers")).isFalse();
        assertThat(params.has("callbackUrl")).isFalse();
        assertThat(params.path("other").has("token")).isFalse();
        List<String> redactionPaths = new ArrayList<>();
        for (JsonNode redaction : wf.path("redactions")) {
            redactionPaths.add(redaction.path("path").asText());
            assertThat(redaction.path("reason").asText()).isNotBlank();
        }
        assertThat(redactionPaths).as(wf.path("redactions").toString())
                .contains("params.apiKey", "params.headers", "params.callbackUrl", "params.other.token");

        // 引用关系：工作流版本 + 输入素材
        JsonNode versionRef = findReference(wf.path("references"), "workflow_version", null);
        assertThat(versionRef).as(wf.path("references").toString()).isNotNull();
        assertThat(versionRef.path("id").asText()).isEqualTo(workflowVersionId);
        assertThat(versionRef.path("status").asText()).isEqualTo("AVAILABLE");
        JsonNode inputRef = findReference(wf.path("references"), "input", "refs/char1.png");
        assertThat(inputRef).as(wf.path("references").toString()).isNotNull();
        assertThat(inputRef.path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(inputRef.path("mediaKind").asText()).isEqualTo("image");

        for (String secret : List.of("sk-live-SECRET-35", "top-secret-token-35", "x-secret-35", "deadbeef35",
                "other-token-35", "temp-storage.example.com")) {
            assertThat(firstResp.raw()).as("详情不得含敏感值 " + secret).doesNotContain(secret);
        }

        // 再次读取一致
        TestHttp.Response secondResp = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(secondResp.status()).as(secondResp.raw()).isEqualTo(200);
        assertThat(secondResp.data()).as("重复读取快照与状态必须一致").isEqualTo(detail);

        // 复用：还原为当前用户的可编辑个人草稿；同一幂等键不重复新建；权限归属正确
        String reuseKey = "reuse-preserve-" + UUID.randomUUID();
        TestHttp.Response reuse1 = creator.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/reuse", Map.of(),
                Map.of("Idempotency-Key", reuseKey));
        assertThat(reuse1.status()).as(reuse1.raw()).isEqualTo(200);
        JsonNode reuseData = reuse1.data();
        assertThat(reuseData.path("created").asBoolean()).isTrue();
        assertThat(reuseData.path("reused").asBoolean()).isTrue();
        assertThat(reuseData.path("sourceAssetId").asText()).isEqualTo(assetId);
        String draftId = reuseData.path("workflow").path("id").asText();
        assertThat(draftId).isNotBlank().isNotEqualTo(workflowId);
        assertThat(reuseData.path("workflow").path("scope").asText()).isEqualTo("personal");
        assertThat(reuseData.path("workflow").path("ownerUserId").asLong()).isEqualTo(creatorId);
        assertThat(reuseData.path("workflow").path("modelId").asText()).startsWith(MODEL_ID + "_reuse_");
        assertThat(reuseData.path("workflow").path("draftDefinition").path("workflowJson").has("16")).isTrue();
        assertThat(reuseData.path("workflow").path("draftDefinition").path("workflowJson").has("9")).isTrue();
        String draftModelId = reuseData.path("workflow").path("modelId").asText();

        TestHttp.Response draftGet = creator.request("GET", "/api/comfyui/workflows/" + draftId, null);
        assertThat(draftGet.status()).as(draftGet.raw()).isEqualTo(200);
        assertThat(draftGet.data().path("id").asText()).isEqualTo(draftId);
        assertThat(draftGet.data().path("draftDefinition").path("workflowJson").path("6").path("inputs")
                .path("text").asText()).isEqualTo("");

        int draftsAfterFirst = personalDraftCount(creatorId, draftModelId);
        assertThat(draftsAfterFirst).isEqualTo(1);

        TestHttp.Response reuse2 = creator.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/reuse", Map.of(),
                Map.of("Idempotency-Key", reuseKey));
        assertThat(reuse2.status()).as(reuse2.raw()).isEqualTo(200);
        assertThat(reuse2.data().path("created").asBoolean()).isFalse();
        assertThat(reuse2.data().path("workflow").path("id").asText()).isEqualTo(draftId);
        assertThat(personalDraftCount(creatorId, draftModelId)).isEqualTo(1);

        // 个人草稿只属于创建者：其他账号既不能读取也不能复用其归属
        TestHttp.Response editorDraftGet = editor.request("GET", "/api/comfyui/workflows/" + draftId, null);
        assertThat(editorDraftGet.status()).as(editorDraftGet.raw()).isEqualTo(403);
        assertThat(editorDraftGet.body().path("data").path("code").asText()).isEqualTo("WORKFLOW_ACCESS_DENIED");
    }

    @Test
    void invalidInputIsExplicitlyReportedAndBlocksReuse() throws Exception {
        Project project = newProject("snap-input-invalid");
        writeWorkspaceFile(project, "refs/char1.png");
        Map<String, Object> body = taskBody(project, "assets/snapInput", "snap-input-" + UUID.randomUUID(),
                "输入失效测试 prompt 22bb", true);
        body.put("images", List.of(Map.of("path", "refs/char1.png", "mimeType", "image/png")));
        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");
        List<JsonNode> forTask = itemsForTask(listAssets(project.id(), "artifacts"), taskId);
        assertThat(forTask).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();

        TestHttp.Response before = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(before.data().path("workflow").path("status").asText()).isEqualTo("AVAILABLE");

        // 输入被删除后：快照明确标记不可用，禁止复用
        bean(WorkspaceFileService.class).remove(project.id(), "refs/char1.png", false, creatorId);
        TestHttp.Response afterResp = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(afterResp.status()).as(afterResp.raw()).isEqualTo(200);
        JsonNode wf = afterResp.data().path("workflow");
        assertThat(wf.path("status").asText()).as(wf.toString()).isEqualTo("INPUT_UNAVAILABLE");
        assertThat(wf.path("code").asText()).isEqualTo("INPUT_UNAVAILABLE");
        assertThat(wf.path("canReuse").asBoolean()).isFalse();
        assertThat(wf.path("message").asText()).isNotBlank();
        JsonNode inputRef = findReference(wf.path("references"), "input", "refs/char1.png");
        assertThat(inputRef).isNotNull();
        assertThat(inputRef.path("status").asText()).isEqualTo("UNAVAILABLE");
        assertThat(inputRef.path("code").asText()).isEqualTo("INPUT_MISSING");
        assertThat(wf.path("issues").isArray()).isTrue();
        assertThat(wf.path("issues").toString()).contains("INPUT_UNAVAILABLE");
        assertThat(wf.path("issues").toString()).contains("refs/char1.png");

        // 复原输入后自动重新可用
        writeWorkspaceFile(project, "refs/char1.png");
        TestHttp.Response restored = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(restored.data().path("workflow").path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(restored.data().path("workflow").path("canReuse").asBoolean()).isTrue();

        // 再次删除并尝试复用：明确 409 INPUT_UNAVAILABLE，不产生草稿
        bean(WorkspaceFileService.class).remove(project.id(), "refs/char1.png", false, creatorId);
        TestHttp.Response reuse = creator.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-invalid-" + UUID.randomUUID()));
        assertError(reuse, 409, "INPUT_UNAVAILABLE");
        assertThat(reuse.body().path("data").path("issues").toString()).contains("refs/char1.png");
        assertThat(personalDraftCountForAsset(creatorId)).isEqualTo(0);
    }

    @Test
    void privateWorkflowIsRedactedForMembersWithoutAccessAndNonMembersGet404() throws Exception {
        TestHttp.Response workflow = creator.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows",
                buildPlainWorkflowPayload("personal", "私有上游机密流 9x7", PRIVATE_MODEL_ID, "privPrefix"));
        assertThat(workflow.status()).as(workflow.raw()).isEqualTo(200);
        String privateWorkflowId = workflow.dataText("id");
        TestHttp.Response published = creator.request(
                "POST", "/api/comfyui/workflows/" + privateWorkflowId + "/publish", Map.of());
        assertThat(published.status()).as(published.raw()).isEqualTo(200);
        String privateVersionId = published.data().path("version").path("id").asText();
        assertThat(creator.request("PUT", "/api/comfyui/workflows/" + privateWorkflowId + "/enabled",
                Map.of("enabled", true)).status()).isEqualTo(200);

        Project project = newProject("snap-private");
        TestHttp.Response added = creator.request("POST", "/api/workspaces/projects/" + project.id() + "/members",
                Map.of("username", editorName, "role", "editor"));
        assertThat(added.status()).as(added.raw()).isEqualTo(200);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.id());
        body.put("mediaType", "image");
        body.put("providerId", instanceId);
        body.put("modelId", PRIVATE_MODEL_ID);
        body.put("prompt", "私有流快照测试 prompt 33cc");
        body.put("outputDirectory", "assets/snapPrivate");
        body.put("idempotencyKey", "snap-private-" + UUID.randomUUID());
        body.put("preserveWorkflow", true);
        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");
        List<JsonNode> forTask = itemsForTask(listAssets(project.id(), "artifacts"), taskId);
        assertThat(forTask).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();
        assertThat(forTask.get(0).path("hasWorkflow").asBoolean()).isTrue();

        // 创建者本人：可完整查看并复用
        TestHttp.Response ownerDetail = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(ownerDetail.status()).as(ownerDetail.raw()).isEqualTo(200);
        assertThat(ownerDetail.data().path("workflow").path("status").asText()).isEqualTo("AVAILABLE");
        assertThat(ownerDetail.data().path("workflow").path("workflow").path("versionId").asText())
                .isEqualTo(privateVersionId);
        assertThat(ownerDetail.data().path("workflow").path("definition").path("workflowJson").has("4")).isTrue();

        // 项目编辑者（无该私有工作流访问权）：明确拒绝，不返回定义内容
        TestHttp.Response editorDetail = editor.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(editorDetail.status()).as(editorDetail.raw()).isEqualTo(200);
        JsonNode editorWf = editorDetail.data().path("workflow");
        assertThat(editorWf.path("status").asText()).as(editorWf.toString()).isEqualTo("WORKFLOW_ACCESS_DENIED");
        assertThat(editorWf.path("code").asText()).isEqualTo("WORKFLOW_ACCESS_DENIED");
        assertThat(editorWf.path("canReuse").asBoolean()).isFalse();
        assertThat(editorWf.path("message").asText()).isNotBlank();
        JsonNode editorDef = editorWf.path("definition");
        assertThat(editorDef.isMissingNode() || editorDef.isNull() || editorDef.isEmpty()).as(editorWf.toString()).isTrue();
        assertThat(editorWf.path("nodes").isArray()).isTrue();
        assertThat(editorWf.path("nodes")).isEmpty();
        assertThat(editorWf.path("links")).isEmpty();
        assertThat(editorWf.path("issues").toString()).contains("WORKFLOW_ACCESS_DENIED");
        assertThat(editorDetail.raw()).doesNotContain("CheckpointLoaderSimple", "KSampler", "privPrefix",
                "sd_xl_base_1.0.safetensors", "私有上游机密流");
        assertThat(editorDetail.raw()).doesNotContain("definition");
        TestHttp.Response history = editor.request("GET", "/api/asset-library/generation-history/" + assetId, null);
        assertThat(history.status()).isEqualTo(200);
        assertThat(history.data().path("modelLabel").asText()).isEqualTo("privSnapFlowImg");
        assertThat(history.raw()).doesNotContain("私有上游机密流", "workflowId", "versionId", "definition");

        TestHttp.Response editorReuse = editor.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/reuse", Map.of(),
                Map.of("Idempotency-Key", "reuse-editor-" + UUID.randomUUID()));
        assertError(editorReuse, 403, "WORKFLOW_ACCESS_DENIED");

        // 非项目成员：详情沿用 #15 既有的 403 契约，新的复用入口不可见用 404 防存在性泄漏
        TestHttp stranger = (TestHttp) registerNamed("snap_wf_stranger", PASSWORD)[0];
        assertError(stranger.request("GET", "/api/asset-library/assets/" + assetId, null), 403, "FORBIDDEN_ROLE");
        assertError(stranger.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-stranger-1")), 404, "ASSET_NOT_FOUND");

        // 系统管理员但非项目成员：同样不可越权
        assertError(admin.request("GET", "/api/asset-library/assets/" + assetId, null), 403, "FORBIDDEN_ROLE");
        assertError(admin.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-admin-1")), 404, "ASSET_NOT_FOUND");

        // 被移出项目的成员：立即失去资产与复用入口访问
        TestHttp.Response removed = creator.request("DELETE",
                "/api/workspaces/projects/" + project.id() + "/members/" + editorId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        assertError(editor.request("GET", "/api/asset-library/assets/" + assetId, null), 403, "FORBIDDEN_ROLE");
        assertError(editor.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-removed-1")), 404, "ASSET_NOT_FOUND");

        // 上游工作流被删除后：创建者也看到明确不可用状态，不再返回定义，拒绝复用
        TestHttp.Response deleted = creator.request("DELETE", "/api/comfyui/workflows/" + privateWorkflowId, null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        TestHttp.Response afterDelete = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(afterDelete.status()).as(afterDelete.raw()).isEqualTo(200);
        JsonNode goneWf = afterDelete.data().path("workflow");
        assertThat(goneWf.path("status").asText()).as(goneWf.toString()).isEqualTo("WORKFLOW_UNAVAILABLE");
        assertThat(goneWf.path("code").asText()).isEqualTo("WORKFLOW_UNAVAILABLE");
        assertThat(goneWf.path("canReuse").asBoolean()).isFalse();
        assertThat(goneWf.path("message").asText()).isNotBlank();
        assertThat(goneWf.path("nodes")).isEmpty();
        assertThat(goneWf.path("links")).isEmpty();
        assertThat(afterDelete.raw()).doesNotContain("CheckpointLoaderSimple", "KSampler", "privPrefix",
                "sd_xl_base_1.0.safetensors", "私有上游机密流");
        assertError(creator.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/reuse",
                Map.of(), Map.of("Idempotency-Key", "reuse-gone-1")), 409, "WORKFLOW_UNAVAILABLE");
    }

    // ------------------------------------------------------------------ #57 生成后再决定保存上游工作流、跨空间复制

    @Test
    void saveGeneratedAssetAttachesWorkflowLaterIdempotentlyAndCopiesSanitizedSnapshot() throws Exception {
        TestHttp.Response workflow = admin.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows",
                buildPlainWorkflowPayload("public", "后补快照工作流", LATE_MODEL_ID, "latePrefix"));
        assertThat(workflow.status()).as(workflow.raw()).isEqualTo(200);
        String lateWorkflowId = workflow.dataText("id");
        TestHttp.Response published = admin.request(
                "POST", "/api/comfyui/workflows/" + lateWorkflowId + "/publish", Map.of());
        assertThat(published.status()).as(published.raw()).isEqualTo(200);
        String lateVersionId = published.data().path("version").path("id").asText();
        assertThat(creator.request("PUT", "/api/comfyui/workflows/" + lateWorkflowId + "/enabled",
                Map.of("enabled", true)).status()).isEqualTo(200);

        Project project = newProject("snap-late");
        Project secondProject = newProject("snap-late-target");
        writeWorkspaceFile(project, "refs/char1.png");
        String prompt = "生成后再决定保存上游工作流 57ae";
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.id());
        body.put("mediaType", "image");
        body.put("providerId", instanceId);
        body.put("modelId", LATE_MODEL_ID);
        body.put("prompt", prompt);
        body.put("negativePrompt", "blurry");
        body.put("outputDirectory", "assets/snapLate");
        body.put("idempotencyKey", "snap-late-" + UUID.randomUUID());
        body.put("images", List.of(Map.of("path", "refs/char1.png", "mimeType", "image/png")));
        body.put("apiKey", "sk-live-late-SECRET-57");
        body.put("headers", Map.of("Authorization", "Bearer late-secret-token-57"));
        body.put("callbackUrl", "https://late-temp.example.com/out?X-Amz-Signature=late57");
        body.put("other", Map.of("token", "late-other-token-57", "note", "kept-57"));

        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");
        List<JsonNode> forTask = itemsForTask(listAssets(project.id(), "artifacts"), taskId);
        assertThat(forTask).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();
        assertThat(forTask.get(0).path("hasWorkflow").asBoolean()).isFalse();
        assertThat(snapshotInDb(assetId)).isNull();

        // 默认不保留上游工作流：保存到当前项目只原地精选，不写入快照
        TestHttp.Response saved = creator.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", project.id(), "preserveWorkflow", false));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        assertThat(saved.data().path("id").asText()).isEqualTo(assetId);
        assertThat(saved.data().path("curated").asBoolean()).isTrue();
        assertThat(saved.data().path("hasWorkflow").asBoolean()).isFalse();
        assertThat(snapshotInDb(assetId)).isNull();
        long versionBeforeSnapshot = saved.data().path("version").asLong();

        // 生成之后再决定保存上游工作流：脱敏快照幂等复用，不重复生成
        TestHttp.Response firstSnapshot = creator.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/snapshot", Map.of());
        assertThat(firstSnapshot.status()).as(firstSnapshot.raw()).isEqualTo(200);
        assertThat(firstSnapshot.data().path("hasWorkflow").asBoolean()).isTrue();
        String rawSnapshot = snapshotInDb(assetId);
        assertThat(rawSnapshot).isNotBlank();
        for (String secret : List.of("sk-live-late-SECRET-57", "late-secret-token-57", "late57",
                "late-other-token-57", "late-temp.example.com")) {
            assertThat(rawSnapshot).as("库中快照不得含敏感值 " + secret).doesNotContain(secret);
        }
        TestHttp.Response detail = creator.request("GET", "/api/asset-library/assets/" + assetId, null);
        assertThat(detail.status()).as(detail.raw()).isEqualTo(200);
        assertThat(detail.data().path("version").asLong()).isEqualTo(versionBeforeSnapshot);
        JsonNode wf = detail.data().path("workflow");
        assertThat(wf.path("status").asText()).as(wf.toString()).isEqualTo("AVAILABLE");
        assertThat(wf.path("workflow").path("workflowId").asText()).isEqualTo(lateWorkflowId);
        assertThat(wf.path("workflow").path("versionId").asText()).isEqualTo(lateVersionId);
        assertThat(wf.path("params").path("prompt").asText()).isEqualTo(prompt);
        assertThat(wf.path("params").path("negativePrompt").asText()).isEqualTo("blurry");
        assertThat(wf.path("params").has("apiKey")).isFalse();
        assertThat(wf.path("params").has("headers")).isFalse();
        assertThat(wf.path("params").has("callbackUrl")).isFalse();
        List<String> redactionPaths = new ArrayList<>();
        for (JsonNode redaction : wf.path("redactions")) {
            redactionPaths.add(redaction.path("path").asText());
        }
        assertThat(redactionPaths).contains("params.apiKey", "params.headers", "params.callbackUrl",
                "params.other.token");
        assertThat(wf.path("nodes")).isNotEmpty();
        assertThat(findReference(wf.path("references"), "workflow_version", null)).isNotNull();
        assertThat(findReference(wf.path("references"), "input", "refs/char1.png")).isNotNull();

        TestHttp.Response secondSnapshot = creator.request("POST",
                "/api/asset-library/assets/" + assetId + "/workflow/snapshot", Map.of());
        assertThat(secondSnapshot.status()).as(secondSnapshot.raw()).isEqualTo(200);
        assertThat(snapshotInDb(assetId)).isEqualTo(rawSnapshot);
        assertThat(creator.request("GET", "/api/asset-library/assets/" + assetId, null)
                .data().path("version").asLong()).isEqualTo(versionBeforeSnapshot);

        // 跨空间保存到个人：默认不复制上游工作流；显式勾选后才复制脱敏快照
        TestHttp.Response personalNoWorkflow = creator.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "personal", "name", "later-personal.png", "preserveWorkflow", false));
        assertThat(personalNoWorkflow.status()).as(personalNoWorkflow.raw()).isEqualTo(200);
        String personalNoWorkflowId = personalNoWorkflow.data().path("id").asText();
        assertThat(personalNoWorkflowId).isNotEqualTo(assetId);
        assertThat(personalNoWorkflow.data().path("hasWorkflow").asBoolean()).isFalse();
        assertThat(snapshotInDb(personalNoWorkflowId)).isNull();
        assertThat(personalNoWorkflow.data().path("generationMeta").path("originalPrompt").asText())
                .isEqualTo(prompt);
        assertThat(personalNoWorkflow.data().path("generationMeta").toString())
                .doesNotContain("sk-live-late-SECRET-57", "late-secret-token-57", "late-temp.example.com");

        TestHttp.Response personalWithWorkflow = creator.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "personal", "name", "later-personal-wf.png", "preserveWorkflow", true));
        assertThat(personalWithWorkflow.status()).as(personalWithWorkflow.raw()).isEqualTo(200);
        String personalWithWorkflowId = personalWithWorkflow.data().path("id").asText();
        assertThat(personalWithWorkflowId).isNotBlank().isNotEqualTo(assetId)
                .isNotEqualTo(personalNoWorkflowId);
        assertThat(personalWithWorkflow.data().path("hasWorkflow").asBoolean()).isTrue();
        String personalSnapshot = snapshotInDb(personalWithWorkflowId);
        assertThat(personalSnapshot).isNotBlank();
        for (String secret : List.of("sk-live-late-SECRET-57", "late-secret-token-57", "late57",
                "late-other-token-57", "late-temp.example.com")) {
            assertThat(personalSnapshot).doesNotContain(secret);
        }
        assertThat(personalSnapshot).contains(lateWorkflowId, lateVersionId, "refs/char1.png");

        // 跨空间保存到另一项目：独立副本保留生成信息与脱敏快照
        TestHttp.Response projectCopy = creator.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", secondProject.id(), "preserveWorkflow", true));
        assertThat(projectCopy.status()).as(projectCopy.raw()).isEqualTo(200);
        String projectCopyId = projectCopy.data().path("id").asText();
        assertThat(projectCopyId).isNotBlank().isNotEqualTo(assetId);
        assertThat(projectCopy.data().path("projectId").asLong()).isEqualTo(secondProject.id());
        assertThat(projectCopy.data().path("hasWorkflow").asBoolean()).isTrue();
        assertThat(projectCopy.data().path("generationMeta").path("originalPrompt").asText()).isEqualTo(prompt);
        String copiedSnapshot = snapshotInDb(projectCopyId);
        assertThat(copiedSnapshot).isNotBlank().doesNotContain("sk-live-late-SECRET-57");
        assertThat(copiedSnapshot).contains(lateWorkflowId, lateVersionId);
    }

    @Test
    void unauthorizedPrivateUpstreamIsRejectedWhenSavingWorkflowSnapshotOrPromoting() throws Exception {
        TestHttp.Response workflow = creator.request("POST", "/api/comfyui/instances/" + instanceId + "/workflows",
                buildPlainWorkflowPayload("personal", "私有上游严格拒绝 57", "privStrictFlowImg", "strictPrefix"));
        assertThat(workflow.status()).as(workflow.raw()).isEqualTo(200);
        String privateWorkflowId = workflow.dataText("id");
        TestHttp.Response published = creator.request(
                "POST", "/api/comfyui/workflows/" + privateWorkflowId + "/publish", Map.of());
        assertThat(published.status()).as(published.raw()).isEqualTo(200);
        String privateVersionId = published.data().path("version").path("id").asText();
        assertThat(creator.request("PUT", "/api/comfyui/workflows/" + privateWorkflowId + "/enabled",
                Map.of("enabled", true)).status()).isEqualTo(200);

        Project project = newProject("snap-private-strict");
        addMember(creator, project.id(), editorName, "editor");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.id());
        body.put("mediaType", "image");
        body.put("providerId", instanceId);
        body.put("modelId", "privStrictFlowImg");
        body.put("prompt", "私有上游产物 prompt 57");
        body.put("outputDirectory", "assets/snapStrict");
        body.put("idempotencyKey", "snap-strict-" + UUID.randomUUID());
        TestHttp.Response submitted = creator.request("POST", "/api/ai/media/tasks", body);
        assertThat(submitted.status()).as(submitted.raw()).isEqualTo(200);
        String taskId = submitted.dataText("id");
        JsonNode terminal = awaitTerminal(creator, taskId);
        assertThat(terminal.path("status").asText()).as(terminal.toString()).isEqualTo("completed");
        List<JsonNode> forTask = itemsForTask(listAssets(project.id(), "artifacts"), taskId);
        assertThat(forTask).hasSize(1);
        String assetId = forTask.get(0).path("id").asText();
        assertThat(snapshotInDb(assetId)).isNull();

        // 项目编辑者无权查看创建者的私有工作流：先校验精选/保存权限，不得探测上游工作流是否存在
        assertError(editor.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/snapshot", Map.of()),
                403, "FORBIDDEN_ROLE");
        assertThat(snapshotInDb(assetId)).isNull();
        assertError(editor.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", project.id(), "preserveWorkflow", true)),
                403, "WORKFLOW_ACCESS_DENIED");
        assertThat(snapshotInDb(assetId)).isNull();
        assertThat(listAssets(project.id(), "artifacts").path("items").get(0).path("curated").asBoolean()).isFalse();

        // 拥有权限的创建者可保存；之后无权限成员勾选保留快照仍被拒绝
        TestHttp.Response saved = creator.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", project.id(), "preserveWorkflow", true));
        assertThat(saved.status()).as(saved.raw()).isEqualTo(200);
        assertThat(saved.data().path("hasWorkflow").asBoolean()).isTrue();
        String savedSnapshot = snapshotInDb(assetId);
        assertThat(savedSnapshot).isNotBlank();
        assertError(editor.request("POST", "/api/asset-library/assets/" + assetId + "/workflow/snapshot", Map.of()),
                403, "FORBIDDEN_ROLE");
        assertError(editor.request("POST", "/api/asset-library/assets/" + assetId + "/save",
                Map.of("scope", "project", "projectId", project.id(), "preserveWorkflow", true)),
                403, "WORKFLOW_ACCESS_DENIED");
        assertThat(snapshotInDb(assetId)).isEqualTo(savedSnapshot);

        // 生成收录入口若显式要求保留他人私有上游，同样拒绝入库（不静默脱敏后放行）
        MediaGenerationTask forged = new MediaGenerationTask();
        String forgedTaskId = UUID.randomUUID().toString();
        forged.setId(forgedTaskId);
        forged.setUserId(editorId);
        forged.setProjectId(project.id());
        forged.setWorkspaceDir("logical://project/" + project.id() + "/workspace");
        forged.setMediaType("image");
        forged.setProviderId(instanceId);
        forged.setModelId("privStrictFlowImg");
        forged.setStatus("completed");
        forged.setProgress(10);
        Map<String, Object> forgedPayload = new LinkedHashMap<>();
        forgedPayload.put("prompt", "越权收录");
        forgedPayload.put("preserveWorkflow", true);
        forged.setRequestPayload(objectMapper.valueToTree(forgedPayload));
        forged.setResultFiles(objectMapper.createArrayNode());
        forged.setTaskSource("canvas");
        forged.setComfyuiInstanceId(instanceId);
        forged.setWorkflowId(privateWorkflowId);
        forged.setWorkflowVersionId(privateVersionId);
        // Jackson 2.19 的 ObjectNode.put(String, JsonNode) 返回旧值（Map.put 语义），这里必须用 set 保留新对象。
        forged.setWorkflowDefinitionSnapshot(objectMapper.createObjectNode()
                .set("workflowJson", objectMapper.createObjectNode()));
        forged.setCreatedAt(java.time.OffsetDateTime.now());
        forged.setUpdatedAt(java.time.OffsetDateTime.now());
        bean(MediaGenerationTaskMapper.class).insert(forged);
        try {
            bean(GeneratedAssetCaptureService.class).capture(new CaptureRequest(editorId, project.id(), forgedTaskId,
                    "image",
                List.of(new Output("forged.png", "image/png", PNG_1X1))));
            org.junit.jupiter.api.Assertions.fail("未授权私有上游引用必须被拒绝");
        } catch (BusinessException exception) {
            assertThat(exception.getStatus()).isEqualTo(403);
            assertThat(String.valueOf(exception.getData())).contains("WORKFLOW_ACCESS_DENIED");
        }
        assertThat(listAssets(project.id(), "artifacts").path("total").asLong()).isEqualTo(1L);
    }

    // ------------------------------------------------------------------ helpers

    private record Project(long id, String key) {
    }

    private Project newProject(String label) throws Exception {
        TestHttp.Response project = creator.request("POST", "/api/workspaces/projects",
                Map.of("name", label + "-" + Long.toHexString(System.nanoTime() & 0xffffffL)));
        assertThat(project.status()).as(project.raw()).isEqualTo(200);
        return new Project(project.data().path("id").asLong(), project.data().path("id").asText());
    }

    private void addMember(TestHttp actor, long projectId, String username, String role) throws Exception {
        TestHttp.Response response = actor.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
    }

    private Map<String, Object> taskBody(Project project, String outputDirectory, String idempotencyKey,
            String prompt, boolean preserveWorkflow) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("projectId", project.id());
        body.put("mediaType", "image");
        body.put("providerId", instanceId);
        body.put("modelId", MODEL_ID);
        body.put("prompt", prompt);
        body.put("outputDirectory", outputDirectory);
        body.put("idempotencyKey", idempotencyKey);
        if (preserveWorkflow) {
            body.put("preserveWorkflow", true);
        }
        return body;
    }

    private void writeWorkspaceFile(Project project, String path) throws Exception {
        bean(WorkspaceFileService.class).write(project.id(), path, creatorId,
                new ByteArrayInputStream(PNG_1X1), PNG_1X1.length, false, null, null);
    }

    private JsonNode awaitTerminal(TestHttp actor, String taskId) throws Exception {
        for (int i = 0; i < 240; i++) {
            TestHttp.Response resp = actor.request("GET", "/api/ai/media/tasks/" + taskId, null);
            assertThat(resp.status()).as(resp.raw()).isEqualTo(200);
            JsonNode data = resp.data();
            String status = data.path("status").asText();
            if ("completed".equals(status) || "failed".equals(status) || "cancelled".equals(status)) {
                return data;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("等待任务终态超时：" + taskId);
    }

    private JsonNode listAssets(long projectId, String view) throws Exception {
        TestHttp.Response resp = creator.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=" + view + "&size=100",
                null);
        assertThat(resp.status()).as(resp.raw()).isEqualTo(200);
        return resp.data();
    }

    private static List<JsonNode> itemsForTask(JsonNode page, String taskId) {
        List<JsonNode> matched = new ArrayList<>();
        for (JsonNode item : page.path("items")) {
            if (taskId.equals(item.path("generationTaskId").asText())) {
                matched.add(item);
            }
        }
        return matched;
    }

    private static JsonNode findLink(JsonNode links, String fromNode, String toNode, String toInput) {
        for (JsonNode link : links) {
            if (fromNode.equals(link.path("fromNode").asText()) && toNode.equals(link.path("toNode").asText())
                    && toInput.equals(link.path("toInput").asText())) {
                return link;
            }
        }
        return null;
    }

    private static JsonNode findReference(JsonNode references, String kind, String pathOrNull) {
        for (JsonNode ref : references) {
            if (!kind.equals(ref.path("kind").asText())) {
                continue;
            }
            if (pathOrNull == null || pathOrNull.equals(ref.path("path").asText())) {
                return ref;
            }
        }
        return null;
    }

    private static void assertError(TestHttp.Response resp, int status, String code) {
        assertThat(resp.status()).as("期望 %d %s，实际响应：%s", status, code, resp.raw()).isEqualTo(status);
        assertThat(resp.body().path("data").path("code").asText()).as("错误码不符：%s", resp.raw()).isEqualTo(code);
    }

    private String snapshotInDb(String assetId) throws Exception {
        String[] holder = new String[1];
        boolean[] seen = new boolean[1];
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(
                    "SELECT workflow_snapshot::text FROM asset_item WHERE id = '" + assetId + "'")) {
                if (rs.next()) {
                    seen[0] = true;
                    holder[0] = rs.getString(1);
                }
            } catch (java.sql.SQLException ex) {
                throw new RuntimeException(ex);
            }
        });
        assertThat(seen[0]).as("素材 %s 应存在于数据库", assetId).isTrue();
        return holder[0];
    }

    private int personalDraftCount(long ownerId, String modelId) throws Exception {
        return countQuery("SELECT count(*) FROM comfyui_workflow WHERE owner_user_id = " + ownerId
                + " AND scope = 'personal' AND model_id = '" + modelId + "'");
    }

    private int personalDraftCountForAsset(long ownerId) throws Exception {
        return countQuery("SELECT count(*) FROM comfyui_workflow WHERE owner_user_id = " + ownerId
                + " AND scope = 'personal' AND model_id LIKE 'privSnapFlowImg_reuse_%'");
    }

    private int countQuery(String query) throws Exception {
        int[] count = new int[1];
        sql(statement -> {
            try (ResultSet rs = statement.executeQuery(query)) {
                if (rs.next()) {
                    count[0] = rs.getInt(1);
                }
            } catch (java.sql.SQLException ex) {
                throw new RuntimeException(ex);
            }
        });
        return count[0];
    }

    private HttpServer startControlledComfy() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/system_stats", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, """
                    {"system":{"comfyui_version":"0.3.30","os":"posix"},"devices":[{"name":"cuda:0 RTX 4090"}]}
                    """);
        });
        server.createContext("/object_info", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            writeJson(exchange, 200, OBJECT_INFO_JSON);
        });
        server.createContext("/upload/image", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.getRequestBody().readAllBytes();
            String name = "refs/up_" + uploadSeq.incrementAndGet() + "_char1.png";
            writeJson(exchange, 200, objectMapper.writeValueAsString(
                    Map.of("name", name, "subfolder", "", "type", "input")));
        });
        server.createContext("/prompt", exchange -> {
            if (!authorized(exchange)) {
                exchange.sendResponseHeaders(401, -1);
                exchange.close();
                return;
            }
            exchange.getRequestBody().readAllBytes();
            String promptId = "prompt-snap-" + promptSeq.incrementAndGet();
            writeJson(exchange, 200, "{\"prompt_id\":\"" + promptId + "\"}");
        });
        server.createContext("/history/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String promptId = path.substring(path.lastIndexOf('/') + 1);
            List<Map<String, Object>> images = new ArrayList<>();
            images.add(Map.of("filename", "out_" + promptId + ".png", "subfolder", "", "type", "output"));
            Map<String, Object> history = Map.of(
                    promptId, Map.of(
                            "status", Map.of("completed", true, "status_str", "success"),
                            "outputs", Map.of("9", Map.of("images", images))));
            writeJson(exchange, 200, objectMapper.writeValueAsString(history));
        });
        server.createContext("/view", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "image/png");
            exchange.sendResponseHeaders(200, PNG_1X1.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(PNG_1X1);
            }
        });
        server.start();
        return server;
    }

    private static boolean authorized(HttpExchange exchange) {
        return ("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"));
    }

    private static void writeJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private Map<String, Object> buildPlainWorkflowPayload(String scope, String name, String modelId, String prefix) {
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("4", Map.of("class_type", "CheckpointLoaderSimple",
                "inputs", Map.of("ckpt_name", "sd_xl_base_1.0.safetensors")));
        graph.put("6", Map.of("class_type", "CLIPTextEncode",
                "inputs", Map.of("text", "", "clip", List.of("4", 1))));
        graph.put("3", Map.of("class_type", "KSampler", "inputs", Map.of("seed", 1, "steps", 20)));
        graph.put("9", Map.of("class_type", "SaveImage",
                "inputs", Map.of("filename_prefix", "init", "images", List.of("3", 0))));

        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", name);
        definition.put("modelId", modelId);
        definition.put("mediaType", "image");
        definition.put("generationMode", "text2image");
        definition.put("workflowJson", graph);
        definition.put("inputs", Map.of(
                "prompt", Map.of("enabled", true, "required", true),
                "customParameters", List.of()));
        definition.put("bindings", List.of(
                Map.of("nodeId", "6", "inputName", "text", "kind", "input", "source", "prompt"),
                Map.of("nodeId", "9", "inputName", "filename_prefix", "kind", "fixed", "value", prefix)));
        definition.put("outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")));
        return Map.of("scope", scope, "definition", definition);
    }

    private Map<String, Object> buildRefImageWorkflowPayload(String scope, String name, String modelId, String prefix) {
        Map<String, Object> graph = new LinkedHashMap<>();
        graph.put("4", Map.of("class_type", "CheckpointLoaderSimple",
                "inputs", Map.of("ckpt_name", "sd_xl_base_1.0.safetensors")));
        graph.put("6", Map.of("class_type", "CLIPTextEncode",
                "inputs", Map.of("text", "", "clip", List.of("4", 1))));
        graph.put("3", Map.of("class_type", "KSampler", "inputs", Map.of("seed", 1, "steps", 20)));
        graph.put("16", Map.of("class_type", "LoadImage", "inputs", Map.of("image", "placeholder.png")));
        graph.put("9", Map.of("class_type", "SaveImage",
                "inputs", Map.of("filename_prefix", "init", "images", List.of("3", 0))));

        Map<String, Object> definition = new LinkedHashMap<>();
        definition.put("name", name);
        definition.put("modelId", modelId);
        definition.put("mediaType", "image");
        definition.put("generationMode", "reference2image");
        definition.put("workflowJson", graph);
        definition.put("inputs", Map.of(
                "prompt", Map.of("enabled", true, "required", true),
                "customParameters", List.of(),
                "referenceInputs", Map.of(
                        "images", Map.of("enabled", true, "required", true, "minCount", 1, "maxCount", 1))));
        definition.put("bindings", List.of(
                Map.of("nodeId", "6", "inputName", "text", "kind", "input", "source", "prompt"),
                Map.of("nodeId", "16", "inputName", "image", "kind", "input", "source", "ref.images[0].filename"),
                Map.of("nodeId", "9", "inputName", "filename_prefix", "kind", "fixed", "value", prefix)));
        definition.put("outputs", List.of(Map.of("nodeId", "9", "mediaType", "image", "field", "images")));
        return Map.of("scope", scope, "definition", definition);
    }
}
