package com.toonflow.server.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionAnswerInput;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionEvent;
import com.toonflow.server.agent.bridge.UserQuestionBridge;
import com.toonflow.server.agent.multi.SpecialistRole;
import com.toonflow.server.agent.tools.AgentToolContext;
import com.toonflow.server.agent.tools.AgentToolkitAssembler;
import com.toonflow.server.agent.tools.AssetLibraryToolkit;
import com.toonflow.server.agent.tools.AssetSearchToolkit;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import com.toonflow.server.support.TestStorage;
import io.agentscope.core.message.Base64Source;
import io.agentscope.core.message.ImageBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.tool.Toolkit;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * #28 助手素材库工具与历史引用解析的集成验证（真实 PG + RustFS + Spring 服务）。
 */
class AgentLibraryReuseRuntimeIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Reuse-Pass-12345abc";
    private static final String ASSETS = "/api/asset-library/assets";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private AssetLibraryService assetLibraryService;
    private UserQuestionBridge questionBridge;
    private AgentToolkitAssembler assembler;

    private TestHttp alice;
    private TestHttp bob;
    private String aliceName;
    private String bobName;
    private long aliceId;
    private long bobId;

    @BeforeAll
    void setUpAccounts() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] alicePair = registerNamed("agrt_alice", PASSWORD);
        alice = (TestHttp) alicePair[0];
        aliceName = (String) alicePair[1];
        Object[] bobPair = registerNamed("agrt_bob", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = (String) bobPair[1];
        aliceId = userId(alice);
        bobId = userId(bob);
        assetLibraryService = bean(AssetLibraryService.class);
        questionBridge = bean(UserQuestionBridge.class);
        assembler = bean(AgentToolkitAssembler.class);
    }

    // ------------------------------------------------------------------ 用例 2：工具读写与确认复制

    private static final AssetSearchScope REQUESTED = new AssetSearchScope(false,
            AssetSearchScope.Range.ALL, AssetSearchScope.Range.ALL, true);

    @Test
    void conversationMediaUsesTheActualFormatAndTheSelectedCanvasOutputVersion() throws Exception {
        long project = createProject(alice, "画布提及与附件");
        String write = "/api/workspaces/files/write?projectId=" + project + "&path=";
        byte[] photo = png(10, 10, Color.RED);
        var saved = alice.putBytes(write + "photo.png", photo);
        var canvas = alice.putBytes(write + "scene.json", """
                {"toonflowCanvas":true,"viewport":{"x":0,"y":0,"zoom":1},"nodes":[
                   {"id":"photo","type":"imageNode","position":{"x":0,"y":0},"data":{"label":"彩照",
                    "outputs":{"image":{"dataType":"IMAGE","value":{"url":"photo.png","mimeType":"image/png"}}}}}
                ],"edges":[]}
                """.getBytes(StandardCharsets.UTF_8));
        assertThat(canvas.status()).isEqualTo(200);
        var mentions = MAPPER.createArrayNode().add(MAPPER.<JsonNode>valueToTree(bean(MentionSourceService.class)
                .query(aliceId, project, "selectCanvas", "scene.json", "photo", "image", null, null, null)));
        var service = bean(AgentExecutionService.class);
        assertThat(service.buildUserMsg(aliceId, project, "查看图片", null, mentions)
                .getContentBlocks(ImageBlock.class)).hasSize(1);
        assertThat(mentions.at("/0/source/fileId").textValue()).isEqualTo(saved.dataText("id"));
        assertThat(mentions.at("/0/source/canvasFileId").textValue()).isEqualTo(canvas.dataText("id"));
        assertThat(alice.putBytes(write + "photo.png&expectedRevision=1&expectedFileId=" + saved.dataText("id"),
                png(10, 10, Color.BLUE)).status()).isEqualTo(200);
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
    void assistantToolsSearchOrganizeAndImportUnderSameAuthorizationWithExplicitConfirmation() throws Exception {
        long p1 = createProject(alice, "工具项目一");
        long p2 = createProject(alice, "工具项目二");
        addMember(alice, p1, bobName, "editor");

        byte[] imageBytes = png(32, 24, new Color(30, 120, 200));
        String imageName = "工具主视觉-" + marker() + ".png";
        String imageId = upload(alice, "personal", null, imageName, "image/png", imageBytes, "image/png")
                .path("id").asText();
        String noteName = "工具设定-" + marker() + ".txt";
        String noteId = upload(alice, "personal", null, noteName, "text/plain",
                "第一幕：雨夜独白。".getBytes(StandardCharsets.UTF_8), "text/plain").path("id").asText();
        String projectNoteName = "项目设定-" + marker() + ".png";
        String projectNoteId = upload(alice, "project", p1, projectNoteName, "image/png",
                imageBytes, "image/png").path("id").asText();
        String bobSecretName = "bob秘密-" + marker() + ".txt";
        String bobSecretId = upload(bob, "personal", null, bobSecretName, "text/plain",
                "不可见".getBytes(StandardCharsets.UTF_8), "text/plain").path("id").asText();
        String personalFolder = createFolder(alice, "personal", null, "个人工具夹-" + marker());
        String projectFolder = createFolder(alice, "project", p1, "项目工具夹-" + marker());

        AgentToolContext plainCtx = AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test")
                .projectId(p1).searchGrant(REQUESTED)
                .build();
        // 组装器注册：主助手与具备 asset 权限的专职子 Agent 都能看到素材库工具
        Toolkit mainToolkit = assembler.assemble(plainCtx);
        assertThat(mainToolkit.getToolNames()).contains(
                "searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset", "copyLibraryAssetToProject")
                .doesNotContain("assetOperator", "ls", "read", "write", "edit");
        Toolkit roleToolkit = assembler.assembleForRole(plainCtx, List.of(), SpecialistRole.GENERAL, null);
        assertThat(roleToolkit.getToolNames()).contains(
                "searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset", "copyLibraryAssetToProject")
                .doesNotContain("assetOperator", "ls", "read", "write", "edit");
        AssetLibraryToolkit aliceToolkit = new AssetLibraryToolkit(plainCtx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);

        // 检索：只返回授权范围
        var search = new AssetSearchToolkit(bean(AssistantAssetSearch.class), plainCtx.searchTask(), MAPPER, () -> {});
        JsonNode personal = json(search.searchLibraryAssets("saved", null, null, null, null, 50));
        assertThat(assetIds(personal.path("items"))).contains(imageId)
                .doesNotContain(noteId, projectNoteId, bobSecretId);
        JsonNode project = json(search.searchLibraryAssets("uploads", null, null, null, null, 50));
        assertThat(assetIds(project.path("items"))).contains(projectNoteId)
                .doesNotContain(imageId, noteId, bobSecretId);
        JsonNode filtered = json(search.searchLibraryAssets("saved", null, "工具主视觉", null, null, 50));
        assertThat(assetIds(filtered.path("items"))).containsExactly(imageId);
        JsonNode folders = json(aliceToolkit.listLibraryFolders());
        assertThat(folderIds(folders.path("items"))).contains(personalFolder).doesNotContain(projectFolder);

        // 越界检索：非成员看项目 → 403/404；非法 scope → 400；不存在的项目 → 404
        AgentToolContext bobCtx = AgentToolContext.builder(bobId, "/tmp/toonflow-agent-test-bob").projectId(p1).build();
        AssetLibraryToolkit bobToolkit = new AssetLibraryToolkit(bobCtx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
        assertThatThrownBy(() -> new AssetSearchToolkit(bean(AssistantAssetSearch.class), bobCtx.searchTask(), MAPPER, () -> {}).searchLibraryAssets("history", p2, null, null, null, 10))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(403));
        assertThatThrownBy(() -> search.searchLibraryAssets("galaxy", null, null, null, null, 10))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> search.searchLibraryAssets("history", 999999999L, null, null, null, 10))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));

        // 整理：移动 + 乐观锁改名；过期版本 409 且不覆盖已存内容；他人整理私人素材 404
        JsonNode moved = json(aliceToolkit.organizeLibraryAsset("move", imageId, 1L, null, personalFolder, null));
        assertThat(moved.path("asset").path("folderId").asText()).isEqualTo(personalFolder);
        assertThat(moved.path("asset").path("version").asLong()).isEqualTo(2);
        String renamed = "工具主视觉-已改名-" + marker() + ".png";
        assertThatThrownBy(() -> aliceToolkit.organizeLibraryAsset("rename", imageId, 1L, renamed, null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(409));
        assertThat(assetLibraryService.getAsset(aliceId, imageId).name()).isEqualTo(imageName);
        JsonNode renamedNode = json(aliceToolkit.organizeLibraryAsset("rename", imageId, 2L, renamed, null, null));
        assertThat(renamedNode.path("asset").path("name").asText()).isEqualTo(renamed);
        assertThat(renamedNode.path("asset").path("version").asLong()).isEqualTo(3);
        JsonNode tagged = json(aliceToolkit.organizeLibraryAsset("tag", imageId, 3L, null, null,
                List.of("主视觉", "角色")));
        assertThat(tagged.path("asset").path("tags").toString()).contains("主视觉").contains("角色");
        assertThatThrownBy(() -> aliceToolkit.organizeLibraryAsset("favorite", imageId, 4L, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(assetLibraryService.getAsset(aliceId, imageId).version()).isEqualTo(4);
        assertThatThrownBy(() -> bobToolkit.organizeLibraryAsset("rename", imageId, 4L, "被篡改.png", null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));
        assertThat(assetLibraryService.getAsset(aliceId, imageId).name()).isEqualTo(renamed);
        assertThatThrownBy(() -> aliceToolkit.organizeLibraryAsset("rename", "../../etc/passwd", 1L, "bad.png", null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));

        // 助手读取他人私有素材：404，且绝不弹确认卡片
        int eventsBefore = 0;
        assertThatThrownBy(() -> bobToolkit.copyLibraryAssetToProject(imageId, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));
        assertThat(questionBridge.pendingCount()).isZero();

        // 已确认取消：不新增任何项目素材
        String workspaceDir = "/tmp/toonflow-agent-ws-" + marker();
        List<QuestionEvent> events = new CopyOnWriteArrayList<>();
        UserQuestionBridge.QuestionSession session = questionBridge.openSession(
                String.valueOf(aliceId), workspaceDir, events::add, null);
        AgentToolContext confirmedCtx = AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test")
                .projectId(p1).searchGrant(REQUESTED)
                .questionSession(session)
                .activeToolCallIdSupplier(() -> "call-import-1")
                .build();
            AssetLibraryToolkit confirmingToolkit = new AssetLibraryToolkit(confirmedCtx, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
            int projectTotalBefore = projectLibraryTotal(p1);
            long targetRowsBeforeCancel = projectAssetRowCount(p1);
            long sourceCopyRowsBeforeCancel = count("SELECT count(*) FROM asset_item WHERE source_asset_id = '"
                    + imageId + "'");
            long copyOpsBeforeCancel = count("SELECT count(*) FROM asset_copy_operation WHERE target_project_id = " + p1);
            long objectsBeforeCancel = objectCount();
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try {
            Future<String> cancelled = pool.submit(() -> confirmingToolkit.copyLibraryAssetToProject(imageId, null));
            awaitEvents(events, 1);
            QuestionEvent first = events.get(0);
            assertThat(first.type()).isEqualTo("question");
            assertThat(first.toolCallId()).isEqualTo("call-import-1");
            assertThat(first.title()).isEqualTo("导入素材到项目确认");
            assertThat(first.question()).contains(renamed).contains("ID " + p1).contains("项目成员可见")
                    .contains("共享影响", aliceName, bobName);
            assertThat(first.options()).containsExactly("确认导入", "取消");
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, first.callId(),
                    new QuestionAnswerInput("取消", null, null, null));
            JsonNode cancelResult = json(cancelled.get(10, TimeUnit.SECONDS));
            assertThat(cancelResult.path("copied").asBoolean()).isFalse();
                assertThat(cancelResult.path("cancelled").asBoolean()).isTrue();
                assertThat(projectLibraryTotal(p1)).as("取消导入后项目素材数量不变").isEqualTo(projectTotalBefore);
                assertThat(projectAssetIds(p1)).doesNotContain(imageId);
                assertThat(projectAssetRowCount(p1)).isEqualTo(targetRowsBeforeCancel);
                assertThat(count("SELECT count(*) FROM asset_item WHERE source_asset_id = '" + imageId + "'"))
                        .isEqualTo(sourceCopyRowsBeforeCancel);
                assertThat(count("SELECT count(*) FROM asset_copy_operation WHERE target_project_id = " + p1))
                        .isEqualTo(copyOpsBeforeCancel);
                assertThat(objectCount()).as("取消导入不得复制对象").isEqualTo(objectsBeforeCancel);

            // 确认导入：生成独立项目副本，项目成员可见，但隐藏私密来源谱系
            Future<String> confirmed = pool.submit(() -> confirmingToolkit.copyLibraryAssetToProject(imageId, null));
            awaitEvents(events, 2);
            QuestionEvent second = events.get(1);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, second.callId(),
                    new QuestionAnswerInput("确认导入", null, null, null));
            JsonNode copyResult = json(confirmed.get(10, TimeUnit.SECONDS));
            assertThat(copyResult.path("copied").asBoolean()).isTrue();
            String copyId = copyResult.path("assetId").asText();
            assertThat(copyId).isNotBlank().isNotEqualTo(imageId);
            assertThat(copyResult.path("scope").asText()).isEqualTo("project");
            assertThat(copyResult.path("projectId").asLong()).isEqualTo(p1);
            assertThat(copyResult.path("name").asText()).isEqualTo(renamed);
            assertThat(projectLibraryTotal(p1)).isEqualTo(projectTotalBefore + 1);
            TestHttp.Response bobView = bob.request("GET", "/api/asset-library/assets/" + copyId, null);
            assertThat(bobView.status()).as(bobView.raw()).isEqualTo(200);
            assertThat(bobView.data().path("name").asText()).isEqualTo(renamed);
            assertThat(bobView.data().path("scope").asText()).isEqualTo("project");
            assertThat(bobView.data().path("sourceAssetId").isNull())
                    .as("非创建者成员不可见私密来源谱系").isTrue();
            assertThat(rawBytes(bob, "/api/asset-library/assets/" + copyId + "/raw"))
                    .as("项目副本内容与源图片一致").isEqualTo(imageBytes);

            // 再次确认导入：幂等返回同一副本，不产生第二份项目素材
            Future<String> again = pool.submit(() -> confirmingToolkit.copyLibraryAssetToProject(imageId, null));
            awaitEvents(events, 3);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, events.get(2).callId(),
                    new QuestionAnswerInput("确认导入", null, null, null));
            JsonNode againResult = json(again.get(10, TimeUnit.SECONDS));
            assertThat(againResult.path("copied").asBoolean()).isTrue();
            assertThat(againResult.path("assetId").asText()).isEqualTo(copyId);
            assertThat(projectLibraryTotal(p1)).isEqualTo(projectTotalBefore + 1);

            // 已是目标项目素材：直接按稳定 ID 引用，不重复弹确认、不复制
            JsonNode already = json(confirmingToolkit.copyLibraryAssetToProject(projectNoteId, p1));
            assertThat(already.path("alreadyInProject").asBoolean()).isTrue();
            assertThat(already.path("copied").asBoolean()).isFalse();
            assertThat(already.path("assetId").asText()).isEqualTo(projectNoteId);
            assertThat(events).hasSize(3);

            // 伪造 ID / 非成员把项目素材导入无权限项目：同一权限规则（404 / 403），不产生项目内容
            assertThatThrownBy(() -> confirmingToolkit.copyLibraryAssetToProject("../../secret.png", null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));
            assertThatThrownBy(() -> confirmingToolkit.copyLibraryAssetToProject(projectNoteId, 0L))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> bobToolkit.copyLibraryAssetToProject(projectNoteId, p2))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isIn(403, 404));
            assertThat(projectLibraryTotal(p2)).isZero();
            assertThat(projectLibraryTotal(p1)).isEqualTo(projectTotalBefore + 1);

            // 确认等待期间撤销目标项目的成员资格：不能沿用确认之前的授权。
            long revokedProject = createProject(bob, "撤权确认项目");
            addMember(bob, revokedProject, aliceName, "editor");
            Future<String> revoked = pool.submit(() -> confirmingToolkit.copyLibraryAssetToProject(imageId, revokedProject));
            awaitEvents(events, 4);
            TestHttp.Response removal = bob.request("DELETE",
                    "/api/workspaces/projects/" + revokedProject + "/members/" + aliceId, null);
            assertThat(removal.status()).isEqualTo(200);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, events.get(3).callId(),
                    new QuestionAnswerInput("确认导入", null, null, null));
            assertThatThrownBy(() -> revoked.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class);
            TestHttp.Response afterRevocation = bob.request("GET",
                    "/api/asset-library/assets?scope=project&projectId=" + revokedProject, null);
            assertThat(afterRevocation.status()).isEqualTo(200);
            assertThat(afterRevocation.data().path("total").asInt()).isZero();
        } finally {
            pool.shutdownNow();
            session.dispose();
        }
    }

    @Test
    void externalProjectMaterialImportRequiresConfirmationAndCreatesIndependentCopyWithNoCancelSideEffects()
            throws Exception {
        String m = marker();
        long targetProject = createProject(alice, "外项目导入目标-" + m);
        long sourceProject = createProject(alice, "外项目导入来源-" + m);
        addMember(alice, targetProject, bobName, "editor");
        byte[] imageBytes = png(36, 28, new Color(120, 40, 160));
        String imageName = "外项目素材-" + m + ".png";
        String externalAssetId = upload(alice, "project", sourceProject, imageName, "image/png", imageBytes, "image/png")
                .path("id").asText();

        String workspaceDir = "/tmp/toonflow-agent-ws-ext-" + m;
        List<QuestionEvent> events = new CopyOnWriteArrayList<>();
        UserQuestionBridge.QuestionSession session = questionBridge.openSession(
                String.valueOf(aliceId), workspaceDir, events::add, null);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            long targetRowsBefore = projectAssetRowCount(targetProject);
            long copyOpsBefore = count("SELECT count(*) FROM asset_copy_operation WHERE target_project_id = "
                    + targetProject);
            long sourceRowsBefore = count("SELECT count(*) FROM asset_item WHERE source_asset_id = '"
                    + externalAssetId + "'");
            long objectsBefore = objectCount();

            // 无确认会话不得静默复制，也不写入任何对象/元数据
            AssetLibraryToolkit noConfirmToolkit = new AssetLibraryToolkit(
                    AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test").projectId(targetProject).searchGrant(REQUESTED).build(),
                    assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
            assertThatThrownBy(() -> noConfirmToolkit.copyLibraryAssetToProject(externalAssetId, targetProject))
                    .isInstanceOf(IllegalStateException.class);
            assertNoCopySideEffects(targetProject, externalAssetId, targetRowsBefore, sourceRowsBefore,
                    copyOpsBefore, objectsBefore);

            // 取消导入：说明来源项目、目标项目与共享影响；不创建副本、不复制对象、不写共享元数据
            AssetLibraryToolkit cancelToolkit = questionToolkit(aliceId, targetProject, session,
                    "call-ext-cancel-" + m);
            Future<String> cancelled = pool.submit(
                    () -> cancelToolkit.copyLibraryAssetToProject(externalAssetId, targetProject));
            awaitEvents(events, 1);
            QuestionEvent cancelQuestion = events.get(0);
            assertThat(cancelQuestion.type()).isEqualTo("question");
            assertThat(cancelQuestion.toolCallId()).isEqualTo("call-ext-cancel-" + m);
            assertThat(cancelQuestion.title()).isEqualTo("导入素材到项目确认");
            assertThat(cancelQuestion.question())
                    .contains(imageName)
                    .contains("来自项目 " + sourceProject)
                    .contains("ID " + targetProject)
                    .contains("独立副本")
                    .contains("项目成员可见")
                    .contains("共享影响", aliceName, bobName);
            assertThat(cancelQuestion.options()).containsExactly("确认导入", "取消");
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, cancelQuestion.callId(),
                    new QuestionAnswerInput("取消", null, null, null));
            JsonNode cancelledResult = json(cancelled.get(10, TimeUnit.SECONDS));
            assertThat(cancelledResult.path("copied").asBoolean()).isFalse();
            assertThat(cancelledResult.path("cancelled").asBoolean()).isTrue();
            assertNoCopySideEffects(targetProject, externalAssetId, targetRowsBefore, sourceRowsBefore,
                    copyOpsBefore, objectsBefore);
            assertThat(alice.request("GET", ASSETS + "/" + externalAssetId, null).data()
                    .path("version").asLong()).isEqualTo(1L);

            // 确认导入：目标项目内新增独立副本，共用不可变文件，元数据可追溯来源项目
            AssetLibraryToolkit confirmToolkit = questionToolkit(aliceId, targetProject, session,
                    "call-ext-confirm-" + m);
            Future<String> confirmed = pool.submit(
                    () -> confirmToolkit.copyLibraryAssetToProject(externalAssetId, targetProject));
            awaitEvents(events, 2);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, events.get(1).callId(),
                    new QuestionAnswerInput("确认导入", null, null, null));
            JsonNode copyResult = json(confirmed.get(10, TimeUnit.SECONDS));
            assertThat(copyResult.path("copied").asBoolean()).isTrue();
            String copyId = copyResult.path("assetId").asText();
            assertThat(copyId).isNotBlank().isNotEqualTo(externalAssetId);
            assertThat(copyResult.path("scope").asText()).isEqualTo("project");
            assertThat(copyResult.path("projectId").asLong()).isEqualTo(targetProject);
            assertThat(copyResult.path("name").asText()).isEqualTo(imageName);
            long targetRowsAfterCopy = targetRowsBefore + 1;
            long objectsAfterCopy = objectCount();
            assertThat(projectAssetRowCount(targetProject)).isEqualTo(targetRowsAfterCopy);
            assertThat(objectsAfterCopy).isEqualTo(objectsBefore);
            assertThat(count("SELECT count(*) FROM asset_item WHERE id = '" + copyId + "' AND origin = 'copied'"
                    + " AND source_asset_id = '" + externalAssetId + "' AND source_scope = 'project'"
                    + " AND source_project_id = " + sourceProject + " AND shared_by_user_id = " + aliceId
                    + " AND shared_at IS NOT NULL AND deleted_at IS NULL")).isEqualTo(1L);
            assertThat(queryString("SELECT object_key FROM asset_item WHERE id = '" + copyId + "'"))
                    .isEqualTo(queryString("SELECT object_key FROM asset_item WHERE id = '" + externalAssetId + "'"));
            TestHttp.Response bobView = bob.request("GET", ASSETS + "/" + copyId, null);
            assertThat(bobView.status()).as(bobView.raw()).isEqualTo(200);
            assertThat(bobView.data().path("projectId").asLong()).isEqualTo(targetProject);
            assertThat(bobView.data().path("sourceProjectId").asLong()).isEqualTo(sourceProject);
            assertThat(rawBytes(bob, ASSETS + "/" + copyId + "/raw")).isEqualTo(imageBytes);
            assertThat(bob.request("GET", ASSETS + "/" + externalAssetId, null).status()).isIn(403, 404);
            assertThat(alice.request("GET", ASSETS + "/" + externalAssetId, null).data()
                    .path("version").asLong()).isEqualTo(1L);

            // 重复调用确认：复用同一目标项目副本，不新增素材或对象
            AssetLibraryToolkit repeatToolkit = questionToolkit(aliceId, targetProject, session,
                    "call-ext-repeat-" + m);
            Future<String> repeated = pool.submit(
                    () -> repeatToolkit.copyLibraryAssetToProject(externalAssetId, targetProject));
            awaitEvents(events, 3);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, events.get(2).callId(),
                    new QuestionAnswerInput("确认导入", null, null, null));
            JsonNode repeatedResult = json(repeated.get(10, TimeUnit.SECONDS));
            assertThat(repeatedResult.path("copied").asBoolean()).isTrue();
            assertThat(repeatedResult.path("assetId").asText()).isEqualTo(copyId);
            assertThat(projectAssetRowCount(targetProject)).isEqualTo(targetRowsAfterCopy);
            assertThat(objectCount()).isEqualTo(objectsAfterCopy);

            // 非来源项目成员不能借助手复制外部项目素材：不弹确认、不写入
            AssetLibraryToolkit bobToolkit = new AssetLibraryToolkit(
                    AgentToolContext.builder(bobId, "/tmp/toonflow-agent-test-bob").projectId(targetProject).searchGrant(REQUESTED).build(),
                    assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
            assertThatThrownBy(() -> bobToolkit.copyLibraryAssetToProject(externalAssetId, targetProject))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isIn(403, 404));
            assertThat(events).hasSize(3);
            assertThat(projectAssetRowCount(targetProject)).isEqualTo(targetRowsAfterCopy);

            // 确认等待期间撤销来源项目成员资格：不能沿用确认前授权
            long revocableSource = createProject(bob, "可撤权来源-" + m);
            addMember(bob, revocableSource, aliceName, "editor");
            String revocableId = upload(alice, "project", revocableSource, "待撤权素材-" + m + ".png", "image/png",
                    imageBytes, "image/png").path("id").asText();
            long rowsBeforeRevoke = projectAssetRowCount(targetProject);
            long objectsBeforeRevoke = objectCount();
            AssetLibraryToolkit revokeToolkit = questionToolkit(aliceId, targetProject, session,
                    "call-ext-revoke-" + m);
            Future<String> revoking = pool.submit(
                    () -> revokeToolkit.copyLibraryAssetToProject(revocableId, targetProject));
            awaitEvents(events, 4);
            TestHttp.Response removed = bob.request("DELETE",
                    "/api/workspaces/projects/" + revocableSource + "/members/" + aliceId, null);
            assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, events.get(3).callId(),
                    new QuestionAnswerInput("确认导入", null, null, null));
            assertThatThrownBy(() -> revoking.get(10, TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class);
            assertThat(projectAssetRowCount(targetProject)).isEqualTo(rowsBeforeRevoke);
            assertThat(objectCount()).isEqualTo(objectsBeforeRevoke);
        } finally {
            pool.shutdownNow();
            session.dispose();
        }
    }

    @Test
    void assistantUsesOnlyLogicalWorkspaceAndLibrary() throws Exception {
        String m = marker();
        TestHttp.Response legacy = alice.request("GET", "/api/assets/list", null);
        assertThat(legacy.status()).as(legacy.raw()).isIn(404, 405);

        long project = createProject(alice, "切换后工具项目-" + m);
        ProjectAccess access = bean(ProjectAccessService.class).access(project, aliceId);
        assertThat(access.workspaceRef()).isEqualTo("logical://project/" + project + "/workspace");

        AgentToolContext context = AgentToolContext.builder(aliceId, access.workspaceRef())
                .projectId(project).build();
        Toolkit mainToolkit = assembler.assemble(context);
        assertThat(mainToolkit.getToolNames()).contains("searchLibraryAssets", "listLibraryFolders",
                "organizeLibraryAsset", "copyLibraryAssetToProject", "deleteLibraryAsset")
                .doesNotContain("assetOperator", "ls", "read", "write", "edit");
        for (SpecialistRole role : SpecialistRole.values()) {
            Toolkit roleToolkit = assembler.assembleForRole(context, List.of(), role, null);
            assertThat(roleToolkit.getToolNames()).as("角色 %s", role)
                    .contains("searchLibraryAssets", "copyLibraryAssetToProject", "deleteLibraryAsset")
                    .doesNotContain("assetOperator", "ls", "read", "write", "edit");
        }

        byte[] bytes = png(20, 20, new Color(20, 160, 120));
        String assetId = upload(alice, "personal", null, "切换后个人素材-" + m + ".png", "image/png",
                bytes, "image/png").path("id").asText();
        var toolkit = new AssetSearchToolkit(bean(AssistantAssetSearch.class), context.searchTask(), MAPPER, () -> {});
        JsonNode searched = json(toolkit.searchLibraryAssets(null, null, null, null, null, 50));
        assertThat(searched.path("ok").asBoolean()).isTrue();
        assertThat(assetIds(searched.path("items"))).doesNotContain(assetId);

        // cutover 态旧个人素材目录查询与磁盘素材选择被拒绝，不读取或回退旧本地目录
        MentionSourceService mentionSource = bean(MentionSourceService.class);
        for (String operation : List.of("assets", "selectAsset", "folders")) {
            assertThatThrownBy(() -> mentionSource.query(aliceId, project, operation, null, null, null, null, null, 50))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(400));
        }

        String path = "cutover/" + m + ".txt";
        assertThat(alice.putBytes("/api/workspaces/files/write?projectId=" + project + "&path=" + path,
                "内部进度".getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(415);
        assertThat(logicalWorkspaceExists(project, aliceId, path)).isFalse();
    }

    @Test
    void assistantDeletionUsesServerConfirmationTokenAndRejectsForgedExpiredCrossAccountAndCrossTargetTokens()
            throws Exception {
        String m = marker();
        long project = createProject(alice, "助手删除令牌项目-" + m);
        addMember(alice, project, bobName, "editor");
        JsonNode assetA = upload(alice, "project", project, "令牌素材A-" + m + ".png", "image/png",
                png(20, 20, Color.BLUE), "image/png");
        JsonNode assetB = upload(alice, "project", project, "令牌素材B-" + m + ".txt", "text/plain",
                "B".getBytes(StandardCharsets.UTF_8), "text/plain");
        String aId = assetA.path("id").asText();
        String bId = assetB.path("id").asText();
        long aVersion = assetA.path("version").asLong();
        long bVersion = assetB.path("version").asLong();

        // 直调服务：伪造/跨账号/跨目标令牌一律拒绝且不删除
        AssetDtos.AssetDeleteImpactView impactA = assetLibraryService.preflightDelete(aliceId, aId);
        assertThat(impactA.expectedVersion()).isEqualTo(aVersion);
        assertThatThrownBy(() -> assetLibraryService.deleteAsset(aliceId, aId, aVersion, true, "forged-" + m))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(((BusinessException) ex).getStatus()).isEqualTo(404);
                    assertThat(errorCode((BusinessException) ex)).isEqualTo("DELETE_CONFIRMATION_INVALID");
                });
        assertThatThrownBy(() -> assetLibraryService.deleteAsset(bobId, aId, aVersion, true, impactA.token()))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(((BusinessException) ex).getStatus()).isEqualTo(404);
                    assertThat(errorCode((BusinessException) ex)).isEqualTo("DELETE_CONFIRMATION_INVALID");
                });
        assertThatThrownBy(() -> assetLibraryService.deleteAsset(aliceId, bId, bVersion, true, impactA.token()))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> {
                    assertThat(((BusinessException) ex).getStatus()).isEqualTo(404);
                    assertThat(errorCode((BusinessException) ex)).isEqualTo("DELETE_CONFIRMATION_INVALID");
                });
        assertThat(alice.request("GET", ASSETS + "/" + aId, null).status()).isEqualTo(200);
        assertThat(alice.request("GET", ASSETS + "/" + bId, null).status()).isEqualTo(200);

        String workspaceDir = "/tmp/toonflow-agent-ws-del-" + m;
        List<QuestionEvent> events = new CopyOnWriteArrayList<>();
        UserQuestionBridge.QuestionSession session = questionBridge.openSession(
                String.valueOf(aliceId), workspaceDir, events::add, null);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            // 助手删除确认等待期间令牌过期：确认后不删除
            AssetLibraryToolkit expiringToolkit = questionToolkit(aliceId, project, session,
                    "call-del-expire-" + m);
            Future<String> expiring = pool.submit(() -> expiringToolkit.deleteLibraryAsset(aId, null));
            awaitEvents(events, 1);
            QuestionEvent deleteQuestion = events.get(0);
            assertThat(deleteQuestion.title()).isEqualTo("删除素材确认");
            assertThat(deleteQuestion.options()).containsExactly("确认删除", "取消");
            exec("UPDATE asset_delete_confirmation SET expires_at = now() - interval '1 minute'"
                    + " WHERE asset_id = '" + aId + "' AND user_id = " + aliceId + " AND status = 'pending'");
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, deleteQuestion.callId(),
                    new QuestionAnswerInput("确认删除", null, null, null));
            JsonNode expiredResult = json(expiring.get(10, TimeUnit.SECONDS));
            assertThat(expiredResult.path("ok").asBoolean()).isFalse();
            assertThat(expiredResult.path("deleted").asBoolean()).isFalse();
            assertThat(expiredResult.path("code").asText()).isEqualTo("DELETE_CONFIRMATION_EXPIRED");
            assertThat(alice.request("GET", ASSETS + "/" + aId, null).status()).isEqualTo(200);

            // 项目成员在确认等待期间被移出：确认后权限复核失败且不删除
            String bobWorkspace = "/tmp/toonflow-agent-ws-del-bob-" + m;
            List<QuestionEvent> bobEvents = new CopyOnWriteArrayList<>();
            UserQuestionBridge.QuestionSession bobSession = questionBridge.openSession(
                    String.valueOf(bobId), bobWorkspace, bobEvents::add, null);
            try {
                AssetLibraryToolkit bobToolkit = questionToolkit(bobId, project, bobSession,
                        "call-del-revoke-" + m);
                String bobAsset = upload(bob, "project", project, "撤权-" + m + ".png", "image/png",
                        png(20, 20, Color.RED), "image/png").path("id").asText();
                Future<String> revoked = pool.submit(() -> bobToolkit.deleteLibraryAsset(bobAsset, null));
                awaitEvents(bobEvents, 1);
                TestHttp.Response removal = alice.request("DELETE",
                        "/api/workspaces/projects/" + project + "/members/" + bobId, null);
                assertThat(removal.status()).as(removal.raw()).isEqualTo(200);
                questionBridge.answerQuestion(String.valueOf(bobId), bobWorkspace, bobEvents.get(0).callId(),
                        new QuestionAnswerInput("确认删除", null, null, null));
                JsonNode revokedResult = json(revoked.get(10, TimeUnit.SECONDS));
                assertThat(revokedResult.path("ok").asBoolean()).isFalse();
                assertThat(revokedResult.path("deleted").asBoolean()).isFalse();
                assertThat(revokedResult.path("code").asText()).isIn("ASSET_NOT_FOUND", "FORBIDDEN_ROLE", "PROJECT_ACCESS_DENIED");
                assertThat(alice.request("GET", ASSETS + "/" + aId, null).status()).isEqualTo(200);
                // 被移出后再次调用：预检即拒绝，不再弹确认卡片
                assertThatThrownBy(() -> bobToolkit.deleteLibraryAsset(bobAsset, null))
                        .isInstanceOf(BusinessException.class)
                        .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isIn(403, 404));
                assertThat(bobEvents).hasSize(1);
            } finally {
                bobSession.dispose();
            }
        } finally {
            pool.shutdownNow();
            session.dispose();
        }
    }

    // ------------------------------------------------------------------ 用例 3：历史引用解析

    @Test
    void buildUserMsgReresolvesLibraryMentionsAfterRenameMoveAndDropsContentWhenRevokedOrDeleted() throws Exception {
        long p1 = createProject(alice, "引用项目");
        addMember(alice, p1, bobName, "editor");

        byte[] personalBytes = png(40, 30, new Color(180, 60, 40));
        String personalName = "引用主视觉-" + marker() + ".png";
        String personalImageId = upload(alice, "personal", null, personalName, "image/png", personalBytes, "image/png")
                .path("id").asText();
        String personalNoteName = "引用设定-" + marker() + ".txt";
        String personalNoteText = "第一幕：雨夜独白。";
        String personalNoteId = upload(alice, "personal", null, personalNoteName, "text/plain",
                personalNoteText.getBytes(StandardCharsets.UTF_8), "text/plain").path("id").asText();
        byte[] projectBytes = png(24, 24, new Color(40, 160, 90));
        String projectName = "项目分镜-" + marker() + ".png";
        String projectImageId = upload(alice, "project", p1, projectName, "image/png", projectBytes, "image/png")
                .path("id").asText();

        // buildUserMsg 只依赖 AssetLibraryService；其余执行期协作者与本次解析无关，传 null 以保持测试无 Mockito 依赖。
        AgentExecutionService service = new AgentExecutionService(
                null, null, null, null, null, questionBridge, null, null, assetLibraryService, null, null, null, MAPPER);
        String prompt = "请参考 {{mention:m1}} 与 {{mention:m2}} 继续创作";
        String mentionsJson = "[{\"id\":\"m1\",\"label\":\"旧名称-绝不应出现\",\"source\":{\"kind\":\"asset\",\"assetId\":\""
                + personalImageId + "\",\"scope\":\"personal\",\"version\":1},\"dataType\":\"IMAGE\","
                + "\"value\":{\"url\":\"old-client-blob-url\",\"mimeType\":\"image/png\"}},"
                + "{\"id\":\"m2\",\"label\":\"旧文本标签\",\"source\":{\"kind\":\"asset\",\"assetId\":\""
                + personalNoteId + "\",\"scope\":\"personal\",\"version\":1},\"dataType\":\"STRING\","
                + "\"value\":\"旧文本快照内容\"}]";

        // 1) 解析最新名称与真实内容：不信任客户端快照的 label/value
        Msg first = service.buildUserMsg(aliceId, null, prompt, null, MAPPER.readTree(mentionsJson));
        String firstText = first.getTextContent();
        assertThat(firstText).contains("@" + personalName).doesNotContain("旧名称-绝不应出现");
        assertThat(firstText).contains("\"label\":\"" + personalName + "\"");
        assertThat(firstText).contains("/api/asset-library/assets/" + personalImageId + "/raw");
        assertThat(firstText).doesNotContain("old-client-blob-url");
        assertThat(firstText).contains(personalNoteText).doesNotContain("旧文本快照内容").doesNotContain("旧文本标签");
        List<ImageBlock> firstImages = first.getContentBlocks(ImageBlock.class);
        assertThat(firstImages).hasSize(1);
        Base64Source firstSource = (Base64Source) firstImages.get(0).getSource();
        assertThat(firstSource.getMediaType()).isEqualTo("image/png");
        assertThat(firstSource.getData()).isEqualTo(Base64.getEncoder().encodeToString(personalBytes));

        // 历史 kind=assetLibrary 引用同样按稳定 assetId 重新鉴权并读取最新名称/内容
        String legacyKindMentionsJson = "[{\"id\":\"m3\",\"label\":\"旧资产库标签\",\"source\":{\"kind\":"
                + "\"assetLibrary\",\"assetId\":\"" + personalNoteId + "\",\"scope\":\"personal\",\"version\":1},"
                + "\"dataType\":\"STRING\",\"value\":\"旧文本快照内容\"}]";
        Msg legacyKind = service.buildUserMsg(aliceId, null, "参考 {{mention:m3}}", null,
                MAPPER.readTree(legacyKindMentionsJson));
        assertThat(legacyKind.getTextContent()).contains("@" + personalNoteName)
                .contains("\"label\":\"" + personalNoteName + "\"")
                .contains(personalNoteText).doesNotContain("旧资产库标签").doesNotContain("旧文本快照内容");

        // 2) 改名 + 移动后，用同一份旧 mentions 重开历史对话：解析到最新名称、版本与位置，图片仍加载
        String personalFolder = createFolder(alice, "personal", null, "引用夹-" + marker());
        String renamedImage = "引用主视觉-已改名-" + marker() + ".png";
        AssetDtos.AssetView moved = assetLibraryService.updateAsset(aliceId, personalImageId,
                new AssetDtos.UpdateAssetRequest(1L, renamedImage, MAPPER.getNodeFactory().textNode(personalFolder),
                        null));
        assertThat(moved.version()).isEqualTo(2);
        String renamedNote = "引用设定-已改名-" + marker() + ".txt";
        assetLibraryService.updateAsset(aliceId, personalNoteId,
                new AssetDtos.UpdateAssetRequest(1L, renamedNote, null, null));
        Msg reopened = service.buildUserMsg(aliceId, null, prompt, null, MAPPER.readTree(mentionsJson));
        String reopenedText = reopened.getTextContent();
        assertThat(reopenedText).contains("@" + renamedImage).doesNotContain(personalName);
        assertThat(reopenedText).contains("\"label\":\"" + renamedImage + "\"");
        assertThat(reopenedText).contains("\"version\":2");
        assertThat(reopenedText).contains("\"folderId\":\"" + personalFolder + "\"");
        assertThat(reopenedText).contains("\"label\":\"" + renamedNote + "\"");
        assertThat(reopenedText).contains(personalNoteText).doesNotContain("旧名称-绝不应出现");
        List<ImageBlock> reopenedImages = reopened.getContentBlocks(ImageBlock.class);
        assertThat(reopenedImages).hasSize(1);
        assertThat(((Base64Source) reopenedImages.get(0).getSource()).getData())
                .isEqualTo(Base64.getEncoder().encodeToString(personalBytes));

        // 3) 他人拿到历史 mentions 中的私有素材 ID：无权读取 → 不泄露名称/旧快照/图片
        Msg bobAttempt = service.buildUserMsg(bobId, null, prompt, null, MAPPER.readTree(mentionsJson));
        String bobText = bobAttempt.getTextContent();
        assertThat(bobText).contains("不可用素材").contains("\"unavailable\":true");
        assertThat(bobText).doesNotContain(renamedImage).doesNotContain(personalNoteText)
                .doesNotContain("旧名称-绝不应出现").doesNotContain("old-client-blob-url")
                .doesNotContain("旧文本快照内容");
        assertThat(bobAttempt.getContentBlocks(ImageBlock.class)).isEmpty();

        // 4) 项目引用：成员可解析并加载媒体；被移出项目后同一历史引用不可再刷新
        String projectMentions = "[{\"id\":\"p1\",\"label\":\"旧项目标签\",\"source\":{\"kind\":\"asset\",\"assetId\":\""
                + projectImageId + "\",\"scope\":\"project\",\"projectId\":" + p1 + ",\"version\":1},"
                + "\"dataType\":\"IMAGE\",\"value\":{\"url\":\"old-project-blob\",\"mimeType\":\"image/png\"}}]";
        Msg bobMember = service.buildUserMsg(bobId, null, "看 {{mention:p1}}", null,
                MAPPER.readTree(projectMentions));
        assertThat(bobMember.getTextContent()).contains(projectName).contains("\"projectId\":" + p1)
                .doesNotContain("旧项目标签").doesNotContain("old-project-blob");
        assertThat(bobMember.getContentBlocks(ImageBlock.class)).hasSize(1);
        assertThat(((Base64Source) bobMember.getContentBlocks(ImageBlock.class).get(0).getSource()).getData())
                .isEqualTo(Base64.getEncoder().encodeToString(projectBytes));

        TestHttp.Response removed = alice.request("DELETE",
                "/api/workspaces/projects/" + p1 + "/members/" + bobId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        Msg bobRevoked = service.buildUserMsg(bobId, null, "看 {{mention:p1}}", null,
                MAPPER.readTree(projectMentions));
        String revokedText = bobRevoked.getTextContent();
        assertThat(revokedText).contains("不可用素材").contains("\"unavailable\":true");
        assertThat(revokedText).doesNotContain(projectName).doesNotContain("旧项目标签").doesNotContain("old-project-blob");
        assertThat(bobRevoked.getContentBlocks(ImageBlock.class)).isEmpty();

        // 5) 已删除素材：所有者重开历史对话也只得到不可用占位，不回显旧文本
        // #39：删除必须先预检领取一次性令牌，再带令牌 + 预检版本 + confirm=true 确认。
        TestHttp.Response noteImpact = alice.request("POST",
                "/api/asset-library/assets/" + personalNoteId + "/delete-confirmation", null);
        assertThat(noteImpact.status()).as(noteImpact.raw()).isEqualTo(200);
        TestHttp.Response deleted = alice.request("DELETE",
                "/api/asset-library/assets/" + personalNoteId + "?expectedVersion="
                        + noteImpact.data().path("expectedVersion").asLong() + "&confirm=true&confirmationToken="
                        + URLEncoder.encode(noteImpact.data().path("token").asText(), StandardCharsets.UTF_8), null);
        assertThat(deleted.status()).as(deleted.raw()).isEqualTo(200);
        Msg afterDelete = service.buildUserMsg(aliceId, null, prompt, null, MAPPER.readTree(mentionsJson));
        assertThat(afterDelete.getTextContent()).doesNotContain(personalNoteText).doesNotContain("旧文本快照内容")
                .contains("不可用素材");
        assertThat(afterDelete.getContentBlocks(ImageBlock.class)).hasSize(1);
    }

    // ------------------------------------------------------------------ helpers

    private int projectLibraryTotal(long projectId) throws Exception {
        TestHttp.Response response = alice.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=library&size=100", null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data().path("total").asInt();
    }

    private List<String> projectAssetIds(long projectId) throws Exception {
        TestHttp.Response response = alice.request("GET",
                "/api/asset-library/assets?scope=project&projectId=" + projectId + "&view=library&size=100", null);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        List<String> ids = new ArrayList<>();
        for (JsonNode item : response.data().path("items")) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    private byte[] rawBytes(TestHttp actor, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(60));
        builder.header("Cookie", "takeOneSession=" + actor.cookie());
        HttpResponse<byte[]> response = RAW.send(builder.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(response.statusCode()).as("GET %s", path).isEqualTo(200);
        return response.body();
    }

    private static void awaitEvents(List<QuestionEvent> events, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (events.size() < expected) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("等待确认提问事件超时：期望 " + expected + "，实际 " + events.size());
            }
            Thread.sleep(20);
        }
    }

    private static JsonNode json(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception exception) {
            throw new IllegalStateException("无法解析工具返回 JSON：" + raw, exception);
        }
    }

    private static List<String> assetIds(JsonNode items) {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : items) {
            ids.add(item.path("assetId").asText());
        }
        return ids;
    }

    private static List<String> folderIds(JsonNode items) {
        List<String> ids = new ArrayList<>();
        for (JsonNode item : items) {
            ids.add(item.path("folderId").asText());
        }
        return ids;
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

    private void addMember(TestHttp owner, long projectId, String username, String role) throws Exception {
        TestHttp.Response response = owner.request("POST", "/api/workspaces/projects/" + projectId + "/members",
                Map.of("username", username, "role", role));
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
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

    private String createFolder(TestHttp actor, String scope, Long projectId, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (projectId != null) {
            body.put("projectId", projectId);
        }
        body.put("name", name);
        TestHttp.Response response = actor.request("POST", "/api/asset-library/folders", body);
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        String id = response.data().path("id").asText();
        assertThat(id).isNotBlank();
        return id;
    }

    private AssetLibraryToolkit questionToolkit(
            long actorId,
            long projectId,
            UserQuestionBridge.QuestionSession session,
            String callId) {
        AgentToolContext context = AgentToolContext.builder(actorId, "/tmp/toonflow-agent-test")
                .projectId(projectId).searchGrant(REQUESTED)
                .questionSession(session)
                .activeToolCallIdSupplier(() -> callId)
                .build();
        return new AssetLibraryToolkit(context, assetLibraryService, bean(AssistantAssetSearch.class), MAPPER);
    }

    private long objectCount() {
        String prefix = storageKeyPrefix();
        return TestStorage.listKeys(storageConfig(), storageBucket()).stream()
                .filter(key -> key.startsWith(prefix))
                .count();
    }

    private long projectAssetRowCount(long projectId) throws Exception {
        return count("SELECT count(*) FROM asset_item WHERE scope = 'project' AND project_id = " + projectId
                + " AND deleted_at IS NULL");
    }

    private void assertNoCopySideEffects(long targetProjectId, String sourceAssetId, long targetRowsBefore,
            long sourceRowsBefore, long copyOpsBefore, long objectsBefore) throws Exception {
        assertThat(projectAssetRowCount(targetProjectId)).isEqualTo(targetRowsBefore);
        assertThat(count("SELECT count(*) FROM asset_item WHERE source_asset_id = '" + sourceAssetId + "'"))
                .isEqualTo(sourceRowsBefore);
        assertThat(count("SELECT count(*) FROM asset_copy_operation WHERE target_project_id = " + targetProjectId))
                .isEqualTo(copyOpsBefore);
        assertThat(objectCount()).isEqualTo(objectsBefore);
    }

    private void exec(String sqlText) throws Exception {
        sql(statement -> {
            try {
                statement.execute(sqlText);
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
    }

    private long count(String sqlText) throws Exception {
        String value = queryString(sqlText);
        return value == null ? 0L : Long.parseLong(value);
    }

    private String queryString(String sqlText) throws Exception {
        AtomicReference<String> holder = new AtomicReference<>();
        sql(statement -> {
            try (var result = statement.executeQuery(sqlText)) {
                if (result.next()) {
                    holder.set(result.getString(1));
                }
            } catch (Exception exception) {
                throw new IllegalStateException(exception);
            }
        });
        return holder.get();
    }

    private static String errorCode(BusinessException exception) {
        Object data = exception.getData();
        if (data instanceof Map<?, ?> map && map.get("code") != null) {
            return String.valueOf(map.get("code"));
        }
        return "";
    }
}
