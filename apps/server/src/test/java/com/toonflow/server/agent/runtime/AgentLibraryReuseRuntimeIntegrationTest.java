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
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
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
import java.nio.file.Path;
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
import javax.imageio.ImageIO;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * #28 助手素材库工具与历史引用解析的集成验证（真实 PG + RustFS + Spring 服务）。
 */
class AgentLibraryReuseRuntimeIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Reuse-Pass-12345abc";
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
        String projectNoteName = "项目设定-" + marker() + ".txt";
        String projectNoteId = upload(alice, "project", p1, projectNoteName, "text/plain",
                "项目共享设定".getBytes(StandardCharsets.UTF_8), "text/plain").path("id").asText();
        String bobSecretName = "bob秘密-" + marker() + ".txt";
        String bobSecretId = upload(bob, "personal", null, bobSecretName, "text/plain",
                "不可见".getBytes(StandardCharsets.UTF_8), "text/plain").path("id").asText();
        String personalFolder = createFolder(alice, "personal", null, "个人工具夹-" + marker());
        String projectFolder = createFolder(alice, "project", p1, "项目工具夹-" + marker());

        AgentToolContext plainCtx = AgentToolContext.builder(aliceId, "/tmp/toonflow-agent-test")
                .projectId(p1)
                .build();
        // 组装器注册：主助手与具备 asset 权限的专职子 Agent 都能看到素材库工具
        Toolkit mainToolkit = assembler.assemble(plainCtx);
        assertThat(mainToolkit.getToolNames()).contains(
                "searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset", "copyLibraryAssetToProject")
                .doesNotContain("assetOperator");
        Toolkit roleToolkit = assembler.assembleForRole(plainCtx, List.of(), SpecialistRole.GENERAL, null);
        assertThat(roleToolkit.getToolNames()).contains(
                "searchLibraryAssets", "listLibraryFolders", "organizeLibraryAsset", "copyLibraryAssetToProject")
                .doesNotContain("assetOperator");
        AssetLibraryToolkit aliceToolkit = new AssetLibraryToolkit(plainCtx, assetLibraryService, MAPPER);

        // 检索：只返回授权范围
        JsonNode personal = json(aliceToolkit.searchLibraryAssets(null, null, null, null, null, 50));
        assertThat(assetIds(personal.path("items"))).contains(imageId, noteId)
                .doesNotContain(projectNoteId, bobSecretId);
        JsonNode project = json(aliceToolkit.searchLibraryAssets("project", null, "all", null, null, 50));
        assertThat(assetIds(project.path("items"))).contains(projectNoteId)
                .doesNotContain(imageId, noteId, bobSecretId);
        JsonNode filtered = json(aliceToolkit.searchLibraryAssets("personal", null, null, "工具设定", null, 50));
        assertThat(assetIds(filtered.path("items"))).containsExactly(noteId);
        JsonNode folders = json(aliceToolkit.listLibraryFolders("personal", null));
        assertThat(folderIds(folders.path("items"))).contains(personalFolder).doesNotContain(projectFolder);
        JsonNode projectFolders = json(aliceToolkit.listLibraryFolders("project", p1));
        assertThat(folderIds(projectFolders.path("items"))).contains(projectFolder).doesNotContain(personalFolder);

        // 越界检索：非成员看项目 → 403/404；非法 scope → 400；不存在的项目 → 404
        AgentToolContext bobCtx = AgentToolContext.builder(bobId, "/tmp/toonflow-agent-test-bob").projectId(p1).build();
        AssetLibraryToolkit bobToolkit = new AssetLibraryToolkit(bobCtx, assetLibraryService, MAPPER);
        assertThatThrownBy(() -> bobToolkit.searchLibraryAssets("project", p2, null, null, null, 10))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(403));
        assertThatThrownBy(() -> bobToolkit.searchLibraryAssets("galaxy", null, null, null, null, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> aliceToolkit.searchLibraryAssets("project", 999999999L, null, null, null, 10))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));

        // 整理：移动 + 乐观锁改名；过期版本 409 且不覆盖已存内容；他人整理私人素材 404
        JsonNode moved = json(aliceToolkit.organizeLibraryAsset("move", imageId, 1L, null, personalFolder, null, null));
        assertThat(moved.path("asset").path("folderId").asText()).isEqualTo(personalFolder);
        assertThat(moved.path("asset").path("version").asLong()).isEqualTo(2);
        String renamed = "工具主视觉-已改名-" + marker() + ".png";
        assertThatThrownBy(() -> aliceToolkit.organizeLibraryAsset("rename", imageId, 1L, renamed, null, null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(409));
        assertThat(assetLibraryService.getAsset(aliceId, imageId).name()).isEqualTo(imageName);
        JsonNode renamedNode = json(aliceToolkit.organizeLibraryAsset("rename", imageId, 2L, renamed, null, null, null));
        assertThat(renamedNode.path("asset").path("name").asText()).isEqualTo(renamed);
        assertThat(renamedNode.path("asset").path("version").asLong()).isEqualTo(3);
        JsonNode tagged = json(aliceToolkit.organizeLibraryAsset("tag", imageId, 3L, null, null,
                List.of("主视觉", "角色"), null));
        assertThat(tagged.path("asset").path("tags").toString()).contains("主视觉").contains("角色");
        JsonNode faved = json(aliceToolkit.organizeLibraryAsset("favorite", imageId, 4L, null, null, null, true));
        assertThat(faved.path("asset").path("favorite").asBoolean()).isTrue();
        // 个人收藏不改共享元数据，version 保持 4。
        assertThat(faved.path("asset").path("version").asLong()).isEqualTo(4);
        assertThatThrownBy(() -> bobToolkit.organizeLibraryAsset("rename", imageId, 4L, "被篡改.png", null, null, null))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(404));
        assertThat(assetLibraryService.getAsset(aliceId, imageId).name()).isEqualTo(renamed);
        assertThatThrownBy(() -> aliceToolkit.organizeLibraryAsset("favorite", "../../etc/passwd", 1L, null, null, null, true))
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
                .projectId(p1)
                .questionSession(session)
                .activeToolCallIdSupplier(() -> "call-import-1")
                .build();
        AssetLibraryToolkit confirmingToolkit = new AssetLibraryToolkit(confirmedCtx, assetLibraryService, MAPPER);
        int projectTotalBefore = projectLibraryTotal(p1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<String> cancelled = pool.submit(() -> confirmingToolkit.copyLibraryAssetToProject(imageId, null));
            awaitEvents(events, 1);
            QuestionEvent first = events.get(0);
            assertThat(first.type()).isEqualTo("question");
            assertThat(first.toolCallId()).isEqualTo("call-import-1");
            assertThat(first.title()).isEqualTo("导入素材到项目确认");
            assertThat(first.question()).contains(renamed).contains("ID " + p1).contains("项目成员可见")
                    .contains("共享影响");
            assertThat(first.options()).containsExactly("确认导入", "取消");
            questionBridge.answerQuestion(String.valueOf(aliceId), workspaceDir, first.callId(),
                    new QuestionAnswerInput("取消", null, null, null));
            JsonNode cancelResult = json(cancelled.get(10, TimeUnit.SECONDS));
            assertThat(cancelResult.path("copied").asBoolean()).isFalse();
            assertThat(cancelResult.path("cancelled").asBoolean()).isTrue();
            assertThat(projectLibraryTotal(p1)).as("取消导入后项目素材数量不变").isEqualTo(projectTotalBefore);
            assertThat(projectAssetIds(p1)).doesNotContain(imageId);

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
                    .satisfies(ex -> assertThat(((BusinessException) ex).getStatus()).isEqualTo(403));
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
                null, null, null, null, null, questionBridge, null, null, null, assetLibraryService, null, MAPPER);
        String prompt = "请参考 {{mention:m1}} 与 {{mention:m2}} 继续创作";
        String mentionsJson = "[{\"id\":\"m1\",\"label\":\"旧名称-绝不应出现\",\"source\":{\"kind\":\"asset\",\"assetId\":\""
                + personalImageId + "\",\"scope\":\"personal\",\"version\":1},\"dataType\":\"IMAGE\","
                + "\"value\":{\"url\":\"old-client-blob-url\",\"mimeType\":\"image/png\"}},"
                + "{\"id\":\"m2\",\"label\":\"旧文本标签\",\"source\":{\"kind\":\"asset\",\"assetId\":\""
                + personalNoteId + "\",\"scope\":\"personal\",\"version\":1},\"dataType\":\"STRING\","
                + "\"value\":\"旧文本快照内容\"}]";

        // 1) 解析最新名称与真实内容：不信任客户端快照的 label/value
        Msg first = service.buildUserMsg(aliceId, prompt, null, MAPPER.readTree(mentionsJson), Path.of("/tmp/ws"));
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

        // 2) 改名 + 移动后，用同一份旧 mentions 重开历史对话：解析到最新名称、版本与位置，图片仍加载
        String personalFolder = createFolder(alice, "personal", null, "引用夹-" + marker());
        String renamedImage = "引用主视觉-已改名-" + marker() + ".png";
        AssetDtos.AssetView moved = assetLibraryService.updateAsset(aliceId, personalImageId,
                new AssetDtos.UpdateAssetRequest(1L, renamedImage, MAPPER.getNodeFactory().textNode(personalFolder),
                        null, null, null));
        assertThat(moved.version()).isEqualTo(2);
        String renamedNote = "引用设定-已改名-" + marker() + ".txt";
        assetLibraryService.updateAsset(aliceId, personalNoteId,
                new AssetDtos.UpdateAssetRequest(1L, renamedNote, null, null, null, null));
        Msg reopened = service.buildUserMsg(aliceId, prompt, null, MAPPER.readTree(mentionsJson), Path.of("/tmp/ws"));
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
        Msg bobAttempt = service.buildUserMsg(bobId, prompt, null, MAPPER.readTree(mentionsJson), Path.of("/tmp/ws"));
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
        Msg bobMember = service.buildUserMsg(bobId, "看 {{mention:p1}}", null,
                MAPPER.readTree(projectMentions), Path.of("/tmp/ws"));
        assertThat(bobMember.getTextContent()).contains(projectName).contains("\"projectId\":" + p1)
                .doesNotContain("旧项目标签").doesNotContain("old-project-blob");
        assertThat(bobMember.getContentBlocks(ImageBlock.class)).hasSize(1);
        assertThat(((Base64Source) bobMember.getContentBlocks(ImageBlock.class).get(0).getSource()).getData())
                .isEqualTo(Base64.getEncoder().encodeToString(projectBytes));

        TestHttp.Response removed = alice.request("DELETE",
                "/api/workspaces/projects/" + p1 + "/members/" + bobId, null);
        assertThat(removed.status()).as(removed.raw()).isEqualTo(200);
        Msg bobRevoked = service.buildUserMsg(bobId, "看 {{mention:p1}}", null,
                MAPPER.readTree(projectMentions), Path.of("/tmp/ws"));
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
        Msg afterDelete = service.buildUserMsg(aliceId, prompt, null, MAPPER.readTree(mentionsJson), Path.of("/tmp/ws"));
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
}
