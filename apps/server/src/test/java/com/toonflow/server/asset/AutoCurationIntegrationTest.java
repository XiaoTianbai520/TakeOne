package com.toonflow.server.asset;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CapturedAsset;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.CaptureRequest;
import com.toonflow.server.service.asset.GeneratedAssetCaptureService.Output;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import com.toonflow.server.support.TestHttp;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * #36 自动整理、人工纠错与授权后模型分析：真实 PG 隔离 Schema + RustFS + 真实 HTTP 入口。
 * 付费模型只用本机受控供应商桩（127.0.0.1 随机端口），不发起任何外部请求。
 */
class AutoCurationIntegrationTest extends AbstractServerIntegrationTest {
    private static final String PASSWORD = "Curation-Pass-12345abc";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient RAW = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private static final String CURATION = "/api/asset-library/curation";
    private static final String PROFILES = "/api/asset-library/creative-profiles";
    private static final String TYPES = "/api/asset-library/creative-asset-types";

    private static ProviderStub stub;

    private TestHttp alice;
    private TestHttp bob;
    private TestHttp carol;
    private String bobName;
    private long aliceId;
    private GeneratedAssetCaptureService captureService;
    private MediaGenerationTaskMapper taskMapper;

    @BeforeAll
    static void startStub() throws Exception {
        stub = new ProviderStub();
    }

    @AfterAll
    static void stopStub() {
        if (stub != null) {
            stub.close();
        }
    }

    @Override
    protected List<String> additionalServerArguments() {
        return List.of("--toonflow.curation.analysis-timeout-ms=1200");
    }

    @BeforeAll
    void setUp() throws Exception {
        assertThat(storageConfigured()).as("集成测试需要可用的 RustFS/S3 存储").isTrue();
        Object[] alicePair = registerNamed("cur_curator", PASSWORD);
        alice = (TestHttp) alicePair[0];
        Object[] bobPair = registerNamed("cur_other", PASSWORD);
        bob = (TestHttp) bobPair[0];
        bobName = (String) bobPair[1];
        Object[] carolPair = registerNamed("cur_carol", PASSWORD);
        carol = (TestHttp) carolPair[0];
        aliceId = userId(alice);
        captureService = bean(GeneratedAssetCaptureService.class);
        taskMapper = bean(MediaGenerationTaskMapper.class);
    }

    // ================================================================== 用例 1：规则阶段自动关联（导入 + 生成收录）

    @Test
    void ruleCurationLinksOnUploadAndGeneratedCaptureWithoutModelCalls() throws Exception {
        stub.reset();
        JsonNode me = ok(alice.request("GET", "/api/auth/me", null));
        assertThat(me.path("id").asLong()).isEqualTo(aliceId);
        // 未配置任何模型时，规则阶段必须照常工作且零模型调用
        JsonNode models = ok(alice.request("GET", CURATION + "/models", null));
        assertThat(models.path("items").isArray()).isTrue();

        long projectId = createProject(alice, "规则自动整理");
        String linXia = createProfile(alice, "project", projectId, "preset-role", "林夏", Map.of()).path("id").asText();
        String street = createProfile(alice, "project", projectId, "preset-scene", "雨夜街道", Map.of()).path("id").asText();

        // 导入（#22）入口：文件名完全命中档案名 → 自动建立关联，素材立即可用
        JsonNode imported = uploadImage(alice, "project", projectId, "林夏.png");
        String a1 = imported.path("id").asText();
        await("上传素材自动关联 林夏", () -> profileIds(alice, a1).contains(linXia));
        JsonNode importedFull = asset(alice, a1);
        assertThat(importedFull.path("status").asText()).isEqualTo("ready");
        assertThat(profileIds(alice, a1)).containsExactly(linXia);
        // 已自动确认的规则候选不再停留在待整理列表
        assertThat(pendingFor(alice, "project", projectId, a1)).isEmpty();
        // 确认记录可追溯：source=rule, status=confirmed, reason=name_exact
        JsonNode all = ok(alice.request("GET", "/api/asset-library/creative-profiles/" + linXia + "/assets", null));
        assertThat(all.path("items").size()).isEqualTo(1);

        // 生成收录（#33）入口：同一产物同时命中生成来源（陆沉）与文件名（雨夜街道）
        String taskId = UUID.randomUUID().toString();
        String luChen = createProfile(alice, "project", projectId, "preset-role", "陆沉",
                Map.of("personality", taskId)).path("id").asText();
        String generatedFile = "雨夜街道.png";
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "无指定角色的夜景");
        insertTask(taskId, aliceId, projectId, payload);
        List<CapturedAsset> captured = captureService.capture(new CaptureRequest(aliceId, projectId, taskId, "image",
                "canvas", payload, "provider-x", "model-y", null, null, null,
                List.of(new Output(generatedFile, "image/png", png(Color.ORANGE)))));
        assertThat(captured).hasSize(1);
        String a2 = captured.get(0).assetId();
        await("生成收录同时关联 陆沉 与 雨夜街道",
                () -> profileIds(alice, a2).containsAll(List.of(luChen, street)));
        assertThat(profileIds(alice, a2)).containsExactlyInAnyOrder(luChen, street);
        assertThat(asset(alice, a2).path("status").asText()).isEqualTo("ready");
        assertThat(pendingFor(alice, "project", projectId, a2)).isEmpty();

        // 可重跑的确定性整理入口：重跑不重复关联、不产生新待处理，且仍无任何模型调用
        JsonNode rerun = ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a1, a2))));
        assertThat(rerun.path("processedAssets").asInt()).isGreaterThanOrEqualTo(2);
        assertThat(profileIds(alice, a1)).containsExactly(linXia);
        assertThat(profileIds(alice, a2)).containsExactlyInAnyOrder(luChen, street);
        assertThat(pendingFor(alice, "project", projectId, null)).isEmpty();
        assertThat(stub.calls.get()).isZero();
    }

    // ================================================================== 用例 2：人工纠错、跳过、解除不被规则覆盖

    @Test
    void manualDecisionsOverrideRulesAndCandidatesCanBeCorrectedSkippedAndDismissed() throws Exception {
        stub.reset();
        long projectId = createProject(alice, "人工纠错");
        Map<String, Object> appearance = field("appearance", "外观", "text", null);
        Map<String, Object> mood = field("mood", "气质", "select", List.of("冷峻", "温和"));
        String typeId = createType(alice, "project", projectId, "角色设定-" + marker(),
                List.of(appearance, mood)).path("id").asText();
        String lingShuang = createProfile(alice, "project", projectId, typeId, "凌霜", Map.of()).path("id").asText();
        String liShi = createProfile(alice, "project", projectId, typeId, "砾石", Map.of()).path("id").asText();
        String qingWu = createProfile(alice, "project", projectId, typeId, "青梧", Map.of()).path("id").asText();
        String baiZhi = createProfile(alice, "project", projectId, typeId, "白芷", Map.of()).path("id").asText();
        String xuanYi = createProfile(alice, "project", projectId, typeId, "玄衣", Map.of()).path("id").asText();

        // 1) 信息不足（文件名包含但非完全一致）：只给候选，不自动关联；确认后才建立关联
        JsonNode a1 = uploadImage(alice, "project", projectId, "凌霜_雨夜.png");
        String a1Id = a1.path("id").asText();
        await("凌霜链接候选出现", () -> pendingSuggestion(alice, projectId, a1Id, "link", lingShuang, null) != null);
        JsonNode candidate = pendingSuggestion(alice, projectId, a1Id, "link", lingShuang, null);
        assertThat(candidate.path("source").asText()).isEqualTo("rule");
        assertThat(candidate.path("status").asText()).isEqualTo("pending");
        assertThat(candidate.path("confidence").asDouble()).isBetween(0.6, 0.63);
        assertThat(candidate.path("reason").asText()).isEqualTo("name_contains");
        assertThat(candidate.path("conflict").asBoolean()).isFalse();
        assertThat(candidate.path("evidence").isArray()).isTrue();
        assertThat(candidate.path("evidence").size()).isGreaterThanOrEqualTo(1);
        assertThat(candidate.path("canConfirm").asBoolean()).isTrue();
        assertThat(candidate.path("canCorrect").asBoolean()).isTrue();
        assertThat(candidate.path("canSkip").asBoolean()).isTrue();
        assertThat(candidate.path("canDismiss").asBoolean()).isTrue();
        assertThat(profileIds(alice, a1Id)).isEmpty();
        // 素材立即可用：可查看、可手动编辑
        assertThat(asset(alice, a1Id).path("status").asText()).isEqualTo("ready");

        String candId = candidate.path("id").asText();
        JsonNode confirmed = ok(alice.request("POST", CURATION + "/suggestions/" + candId + "/confirm", null));
        assertThat(confirmed.path("status").asText()).isEqualTo("confirmed");
        assertThat(confirmed.path("resolvedProfileId").asText()).isEqualTo(lingShuang);
        assertThat(profileIds(alice, a1Id)).containsExactly(lingShuang);
        error(alice.request("POST", CURATION + "/suggestions/" + candId + "/confirm", null), 409,
                "SUGGESTION_ALREADY_DECIDED");
        // 重跑规则不得覆盖人工确认：仍是同一关联、不产生新待处理
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a1Id))));
        assertThat(profileIds(alice, a1Id)).containsExactly(lingShuang);
        assertThat(pendingFor(alice, "project", projectId, a1Id)).isEmpty();

        // 2) 已自动建立的关联被人工解除后，重跑规则不得再次自动关联
        String a2Id = uploadImage(alice, "project", projectId, "砾石.png").path("id").asText();
        await("砾石自动关联", () -> profileIds(alice, a2Id).contains(liShi));
        ok(alice.request("DELETE", PROFILES + "/" + liShi + "/assets/" + a2Id, null));
        assertThat(profileIds(alice, a2Id)).isEmpty();
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a2Id))));
        assertThat(profileIds(alice, a2Id)).isEmpty();
        assertThat(pendingFor(alice, "project", projectId, a2Id)).isEmpty();
        assertThat(decisionActions(alice, a2Id)).contains("unlinked");

        // 3) 冲突：生成来源指向 白芷，文件名却指向 青梧 → 档案候选带冲突说明，人工改判到 玄衣
        String taskId = UUID.randomUUID().toString();
        patchProfile(alice, baiZhi, Map.of("appearance", taskId));
        ObjectNode payload = MAPPER.createObjectNode();
        payload.put("prompt", "无指定角色的夜景");
        insertTask(taskId, aliceId, projectId, payload);
        List<CapturedAsset> captured = captureService.capture(new CaptureRequest(aliceId, projectId, taskId, "image",
                "canvas", payload, "provider-x", "model-y", null, null, null,
                List.of(new Output("青梧.png", "image/png", png(Color.CYAN)))));
        String a3Id = captured.get(0).assetId();
        await("冲突候选与来源自动关联出现",
                () -> pendingSuggestion(alice, projectId, a3Id, "link", qingWu, null) != null
                        && profileIds(alice, a3Id).contains(baiZhi));
        JsonNode conflict = pendingSuggestion(alice, projectId, a3Id, "link", qingWu, null);
        assertThat(conflict.path("conflict").asBoolean()).isTrue();
        assertThat(conflict.path("confidence").asDouble()).isLessThan(0.8);
        assertThat(conflict.path("reason").asText()).contains("conflict");
        assertThat(conflict.path("evidence").toString()).contains("conflict").contains("生成来源");
        assertThat(profileIds(alice, a3Id)).containsExactly(baiZhi);

        JsonNode corrected = ok(alice.request("POST", CURATION + "/suggestions/" + conflict.path("id").asText()
                + "/correct", Map.of("profileId", xuanYi)));
        assertThat(corrected.path("status").asText()).isEqualTo("corrected");
        assertThat(corrected.path("resolvedProfileId").asText()).isEqualTo(xuanYi);
        assertThat(profileIds(alice, a3Id)).containsExactlyInAnyOrder(baiZhi, xuanYi);
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a3Id))));
        assertThat(profileIds(alice, a3Id)).containsExactlyInAnyOrder(baiZhi, xuanYi);
        assertThat(pendingFor(alice, "project", projectId, a3Id)).isEmpty();
        assertThat(decisionActions(alice, a3Id)).contains("link_corrected");

        // 4) 已人工关联的档案：空缺 select 字段由文件名唯一命中选项给出规则候选，确认后写入
        String a4Id = uploadImage(alice, "project", projectId, "温和_立绘.png").path("id").asText();
        ok(alice.request("POST", PROFILES + "/" + lingShuang + "/assets", Map.of("assetId", a4Id)));
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a4Id))));
        JsonNode fieldCand = pendingSuggestion(alice, projectId, a4Id, "field", lingShuang, "mood");
        assertThat(fieldCand).isNotNull();
        assertThat(fieldCand.path("source").asText()).isEqualTo("rule");
        assertThat(fieldCand.path("proposedValue").asText()).isEqualTo("温和");
        assertThat(fieldCand.path("reason").asText()).isEqualTo("field_option");
        assertThat(fieldCand.path("confidence").asDouble()).isBetween(0.69, 0.71);
        JsonNode fieldConfirmed = ok(alice.request("POST", CURATION + "/suggestions/"
                + fieldCand.path("id").asText() + "/confirm", null));
        assertThat(fieldConfirmed.path("status").asText()).isEqualTo("confirmed");
        assertThat(fieldValue(alice, lingShuang, "mood")).isEqualTo("温和");
        assertThat(decisionActions(alice, a4Id)).contains("field_confirmed");

        // 5) 规则候选可跳过：不建立关联，重跑不再生成
        String a5Id = uploadImage(alice, "project", projectId, "凌霜二创.png").path("id").asText();
        await("凌霜二创候选出现", () -> pendingSuggestion(alice, projectId, a5Id, "link", lingShuang, null) != null);
        JsonNode skipCand = pendingSuggestion(alice, projectId, a5Id, "link", lingShuang, null);
        JsonNode skipped = ok(alice.request("POST", CURATION + "/suggestions/"
                + skipCand.path("id").asText() + "/skip", null));
        assertThat(skipped.path("status").asText()).isEqualTo("skipped");
        assertThat(profileIds(alice, a5Id)).isEmpty();
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a5Id))));
        assertThat(profileIds(alice, a5Id)).isEmpty();
        assertThat(pendingFor(alice, "project", projectId, a5Id)).isEmpty();
        assertThat(decisionActions(alice, a5Id)).contains("link_declined");

        assertThat(stub.calls.get()).isZero();
    }

    // ================================================================== 用例 3：跨空间/跨账号隔离（含无成员身份管理员）

    @Test
    void rulesAndSuggestionsStayInsideCurrentSpaceIncludingNonMemberAdmin() throws Exception {
        stub.reset();
        // 本类首个注册用户 alice 是平台管理员
        JsonNode me = ok(alice.request("GET", "/api/auth/me", null));
        assertThat(me.path("role").asText()).isEqualTo("admin");

        // carol 的私有个人空间：档案 + 素材自动关联
        String secretProfile = createProfile(carol, "personal", null, "preset-role", "机密女仆", Map.of())
                .path("id").asText();
        String carolAsset = uploadImage(carol, "personal", null, "机密女仆.png").path("id").asText();
        await("carol 个人素材自动关联", () -> profileIds(carol, carolAsset).contains(secretProfile));

        // alice 自己的个人空间没有该档案：同名文件不得匹配 carol 的私有档案
        String aliceSameName = uploadImage(alice, "personal", null, "机密女仆.png").path("id").asText();
        ok(alice.request("POST", CURATION + "/run", Map.of("scope", "personal", "assetIds", List.of(aliceSameName))));
        assertThat(profileIds(alice, aliceSameName)).isEmpty();
        assertThat(pendingFor(alice, "personal", null, aliceSameName)).isEmpty();

        // 同一用户的个人空间与项目空间也互不串用：项目档案 白鹿 不匹配个人素材
        long aliceProject = createProject(alice, "隔离项目");
        createProfile(alice, "project", aliceProject, "preset-role", "白鹿", Map.of());
        String personalAsset = uploadImage(alice, "personal", null, "白鹿.png").path("id").asText();
        ok(alice.request("POST", CURATION + "/run", Map.of("scope", "personal", "assetIds", List.of(personalAsset))));
        assertThat(profileIds(alice, personalAsset)).isEmpty();
        assertThat(pendingFor(alice, "personal", null, personalAsset)).isEmpty();

        // carol 的项目：档案与待确认候选（文件名包含非完全一致，停在待整理）
        long carolProject = createProject(carol, "carol 私有项目");
        String carolProfile = createProfile(carol, "project", carolProject, "preset-role", "白鹭", Map.of())
                .path("id").asText();
        String carolProjectAsset = uploadImage(carol, "project", carolProject, "白鹭_侧脸.png").path("id").asText();
        await("carol 项目候选出现",
                () -> pendingSuggestion(carol, carolProject, carolProjectAsset, "link", carolProfile, null) != null);
        JsonNode carolCand = pendingSuggestion(carol, carolProject, carolProjectAsset, "link", carolProfile, null);
        assertThat(carolCand.path("status").asText()).isEqualTo("pending");

        // 无成员身份的平台管理员 alice 与普通用户 bob：既看不见也改不动 carol 的整理数据
        for (TestHttp outsider : List.of(alice, bob)) {
            assertDenied(outsider.request("GET", CURATION + "/suggestions?scope=project&projectId=" + carolProject, null));
            assertDenied(outsider.request("GET", CURATION + "/suggestions?scope=personal&assetId=" + carolAsset, null));
            assertDenied(outsider.request("POST", CURATION + "/run", Map.of("scope", "project", "projectId",
                    carolProject, "assetIds", List.of(carolProjectAsset))));
            assertDenied(outsider.request("POST", CURATION + "/run", Map.of("assetIds", List.of(carolProjectAsset))));
            assertDenied(outsider.request("POST", CURATION + "/analyses", Map.of("assetIds",
                    List.of(carolProjectAsset), "providerId", "none", "modelId", "none")));
            assertDenied(outsider.request("GET", CURATION + "/analyses?scope=project&projectId=" + carolProject, null));
            assertDenied(outsider.request("POST", CURATION + "/suggestions/" + carolCand.path("id").asText()
                    + "/confirm", null));
            assertDenied(outsider.request("POST", CURATION + "/suggestions/" + carolCand.path("id").asText()
                    + "/skip", null));
            assertDenied(outsider.request("GET", CURATION + "/assets/" + carolProjectAsset + "/decisions", null));
        }
        // carol 的数据未被越权请求改变
        assertThat(profileIds(carol, carolProjectAsset)).isEmpty();
        assertThat(pendingSuggestion(carol, carolProject, carolProjectAsset, "link", carolProfile, null)).isNotNull();

        // alice 在自己项目里放同名文件，不会匹配 carol 项目中的档案；管理员列表只见自己的空间
        String aliceProjectAsset = uploadImage(alice, "project", aliceProject, "白鹭_侧脸.png").path("id").asText();
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", aliceProject, "assetIds", List.of(aliceProjectAsset))));
        assertThat(profileIds(alice, aliceProjectAsset)).isEmpty();
        assertThat(pendingFor(alice, "project", aliceProject, aliceProjectAsset)).isEmpty();
        JsonNode aliceList = ok(alice.request("GET", CURATION + "/suggestions?scope=personal", null));
        assertThat(aliceList.path("items").toString()).doesNotContain(carolProfile).doesNotContain("机密女仆");
        assertThat(stub.calls.get()).isZero();

        // carol 本人仍可正常确认自己的候选
        JsonNode carolConfirmed = ok(carol.request("POST", CURATION + "/suggestions/"
                + carolCand.path("id").asText() + "/confirm", null));
        assertThat(carolConfirmed.path("status").asText()).isEqualTo("confirmed");
        assertThat(profileIds(carol, carolProjectAsset)).containsExactly(carolProfile);
    }

    // ================================================================== 用例 4：服务端授权记录 + 受控模型分析 + 人工优先

    @Test
    void analysisRequiresServerBoundAuthorizationAndModelSuggestionsDoNotOverwriteHumans() throws Exception {
        stub.reset();
        configureProvider(alice, stub.baseUrl(), "sk-stub-curation-key");
        // 展示可用模型：显式授权弹窗据此展示单价与估算说明
        JsonNode modelList = ok(alice.request("GET", CURATION + "/models", null)).path("items");
        JsonNode offered = null;
        for (JsonNode item : modelList) {
            if ("curator-model".equals(item.path("modelId").asText())) {
                offered = item;
            }
        }
        assertThat(offered).as("已配置模型应出现在授权弹窗数据源").isNotNull();
        assertThat(offered.path("providerId").asText()).isEqualTo("curator");
        assertThat(offered.path("priced").asBoolean()).isTrue();
        assertThat(offered.path("inputPricePer1M").asDouble()).isEqualTo(2.0);
        assertThat(offered.path("outputPricePer1M").asDouble()).isEqualTo(8.0);
        assertThat(offered.path("currency").asText()).isEqualTo("USD");
        assertThat(offered.path("note").asText()).contains("以供应商实际计费为准");

        long projectId = createProject(alice, "授权分析");
        String linXia = createProfile(alice, "project", projectId, "preset-role", "林夏",
                Map.of("appearance", "初稿")).path("id").asText();
        String baiLu = createProfile(alice, "project", projectId, "preset-role", "白鹭", Map.of()).path("id").asText();
        String cangLan = createProfile(alice, "project", projectId, "preset-role", "苍岚", Map.of()).path("id").asText();
        String snowScene = createProfile(alice, "project", projectId, "preset-scene", "雪景", Map.of()).path("id").asText();

        String a1 = uploadImage(alice, "project", projectId, "林夏.png").path("id").asText();
        await("林夏规则自动关联", () -> profileIds(alice, a1).contains(linXia));
        // 人工修改档案字段：后续规则/模型都不得覆盖
        patchProfile(alice, linXia, Map.of("appearance", "人工定稿"));
        assertThat(fieldValue(alice, linXia, "appearance")).isEqualTo("人工定稿");

        // 同用户另一空间的素材与档案：不得以任何形式混入分析范围或模型输入
        long outsideProject = createProject(alice, "范围外项目");
        String secretProfile = createProfile(alice, "project", outsideProject, "preset-role", "秘密角色", Map.of())
                .path("id").asText();
        String outsideAsset = uploadImage(alice, "project", outsideProject, "范围外.png").path("id").asText();

        // ---- 预授权阶段：只有范围快照与费用估算，绝无模型调用
        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("assetIds", List.of(a1));
        createBody.put("providerId", "curator");
        createBody.put("modelId", "curator-model");
        createBody.put("idempotencyKey", "idem-analyze-1");
        JsonNode created = ok(alice.request("POST", CURATION + "/analyses", createBody));
        String analysisId = created.path("id").asText();
        assertThat(analysisId).isNotBlank();
        assertThat(created.path("status").asText()).isEqualTo("pending_authorization");
        assertThat(created.path("providerCallCount").asInt()).isZero();
        assertThat(created.path("authorizationToken").isNull()).isTrue();
        assertThat(created.path("ownerUserId").isNull()).isTrue();
        assertThat(created.path("projectId").asLong()).isEqualTo(projectId);
        assertThat(created.path("createdBy").asLong()).isEqualTo(aliceId);
        assertThat(created.path("scope").asText()).isEqualTo("project");
        assertThat(created.path("providerId").asText()).isEqualTo("curator");
        assertThat(created.path("modelId").asText()).isEqualTo("curator-model");
        assertThat(created.path("assetCount").asInt()).isEqualTo(1);
        assertThat(created.path("assetIds").size()).isEqualTo(1);
        assertThat(created.path("assetIds").get(0).asText()).isEqualTo(a1);
        assertThat(created.path("items").size()).isEqualTo(1);
        assertThat(created.path("items").get(0).path("assetId").asText()).isEqualTo(a1);
        assertThat(created.path("items").get(0).path("sha256").asText()).matches("[0-9a-f]{64}");
        assertThat(created.path("scopeHash").asText()).matches("[0-9a-f]{64}");
        assertThat(created.path("expiresAt").asText()).isNotBlank();
        assertThat(created.path("estimate").path("priced").asBoolean()).isTrue();
        assertThat(created.path("estimate").path("amount").asDouble()).isPositive();
        assertThat(created.path("estimate").path("currency").asText()).isEqualTo("USD");
        assertThat(created.path("estimate").path("totalTokens").asInt()).isPositive();
        assertThat(created.path("estimate").path("inputTokens").asInt()).isPositive();
        assertThat(created.path("estimate").path("maxOutputTokens").asInt()).isPositive();
        assertThat(created.path("estimateNote").asText()).contains("以供应商实际计费为准");
        assertThat(created.path("costBasis").asText()).isEqualTo("model_pricing");
        assertThat(created.path("items").toString()).doesNotContain(outsideAsset).doesNotContain(secretProfile);
        assertThat(stub.calls.get()).as("创建待授权任务不得调用供应商").isZero();

        // 幂等键：同账号同键返回同一个待授权任务，不新建、不调用
        JsonNode again = ok(alice.request("POST", CURATION + "/analyses", createBody));
        assertThat(again.path("id").asText()).isEqualTo(analysisId);
        assertThat(stub.calls.get()).isZero();

        String scopeHash = created.path("scopeHash").asText();
        // ---- 伪造/篡改授权全部拒绝，状态不变、供应商零调用
        Map<String, Object> noConfirm = authorizeBody(scopeHash, List.of(a1), "curator", "curator-model", "idem-analyze-1");
        noConfirm.remove("confirm");
        error(alice.request("POST", CURATION + "/analyses/" + analysisId + "/authorize", noConfirm), 400,
                "CONFIRMATION_REQUIRED");
        error(alice.request("POST", CURATION + "/analyses/" + analysisId + "/authorize",
                authorizeBody("0".repeat(64), List.of(a1), "curator", "curator-model", "idem-analyze-1")), 409,
                "AUTHORIZATION_MISMATCH");
        error(alice.request("POST", CURATION + "/analyses/" + analysisId + "/authorize",
                authorizeBody(scopeHash, List.of(a1, outsideAsset), "curator", "curator-model", "idem-analyze-1")), 409,
                "AUTHORIZATION_MISMATCH");
        error(alice.request("POST", CURATION + "/analyses/" + analysisId + "/authorize",
                authorizeBody(scopeHash, List.of(a1), "curator", "other-model", "idem-analyze-1")), 409,
                "AUTHORIZATION_MISMATCH");
        // 跨账号复用：bob 拿到 id/scopeHash 也无法授权、查看或拒绝 alice 的任务
        error(bob.request("POST", CURATION + "/analyses/" + analysisId + "/authorize",
                authorizeBody(scopeHash, List.of(a1), "curator", "curator-model", "idem-analyze-1")), 404,
                "ANALYSIS_NOT_FOUND");
        error(bob.request("GET", CURATION + "/analyses/" + analysisId, null), 404, "ANALYSIS_NOT_FOUND");
        error(bob.request("POST", CURATION + "/analyses/" + analysisId + "/reject",
                Map.of("scopeHash", scopeHash)), 404, "ANALYSIS_NOT_FOUND");
        // 无任何成员身份（bob）不能发起分析，也读不到越界素材
        assertDenied(bob.request("POST", CURATION + "/analyses", createBody));
        assertDenied(bob.request("GET", "/api/asset-library/assets/" + a1, null));
        // 查看者（editor）可读素材但不能发起付费分析
        addMember(alice, projectId, bobName, "editor");
        error(bob.request("POST", CURATION + "/analyses", createBody), 403, "FORBIDDEN");
        JsonNode bobTasks = ok(bob.request("GET", CURATION + "/analyses?scope=project&projectId=" + projectId, null))
                .path("items");
        assertThat(bobTasks.toString()).doesNotContain(analysisId);
        // 同一次分析跨空间混合：拒绝
        Map<String, Object> mixed = new LinkedHashMap<>(createBody);
        mixed.put("assetIds", List.of(a1, outsideAsset));
        mixed.put("idempotencyKey", "idem-mixed");
        error(alice.request("POST", CURATION + "/analyses", mixed), 409, "SCOPE_MISMATCH");
        // editor 可读素材但不具备整理/分析能力位
        JsonNode memberView = ok(bob.request("GET", "/api/asset-library/assets/" + a1, null));
        assertThat(memberView.path("capabilities").path("canCurate").asBoolean()).isFalse();
        // 越界项目素材本身不可读：不泄露存在性
        assertDenied(bob.request("GET", "/api/asset-library/assets/" + outsideAsset, null));
        JsonNode stillPending = ok(alice.request("GET", CURATION + "/analyses/" + analysisId, null));
        assertThat(stillPending.path("status").asText()).isEqualTo("pending_authorization");
        assertThat(stillPending.path("providerCallCount").asInt()).isZero();
        assertThat(stub.calls.get()).as("所有被拒绝的授权请求均不得触发模型调用").isZero();

        // ---- 显式授权后：按服务端落库范围调用受控供应商一次
        stub.respondWith(modelReply(a1,
                List.of(link(baiLu, 0.88, "文件名与台词提示为白鹭"),
                        link(cangLan, 0.55, "服装描述接近苍岚")),
                List.of(fieldSuggestion(linXia, "appearance", "模型改写", 0.91, "试图覆盖人工定稿"),
                        fieldSuggestion(baiLu, "personality", "寡言", 0.7, "语气描述"),
                        fieldSuggestion(cangLan, "appearance", "玄衣", 0.6, "服饰描述")),
                outsideAsset, secretProfile));
        Map<String, Object> auth = authorizeBody(scopeHash, List.of(a1), "curator", "curator-model", "idem-analyze-1");
        JsonNode completed = ok(alice.request("POST", CURATION + "/analyses/" + analysisId + "/authorize", auth));
        assertThat(completed.path("status").asText()).isEqualTo("completed");
        assertThat(completed.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(completed.path("errorCode").isNull()).isTrue();
        assertThat(completed.path("authorizationToken").asText()).isNotBlank();
        assertThat(completed.path("resultSummary").path("assetsProcessed").asInt()).isEqualTo(1);
        assertThat(completed.path("resultSummary").path("applied").asInt()).isZero();
        assertThat(completed.path("completedAt").asText()).isNotBlank();
        assertThat(stub.calls.get()).as("授权后应且仅应调用一次受控供应商").isEqualTo(1);

        // 调用参数在授权范围内：只发送 a1 与当前空间档案，不含范围外对象/档案，凭据来自服务端配置
        assertThat(stub.authorizations.get(0)).isEqualTo("Bearer sk-stub-curation-key");
        assertThat(stub.paths.get(0)).endsWith("/chat/completions");
        String sentBody = stub.bodies.get(0);
        assertThat(sentBody).contains("curator-model").contains(a1).contains("白鹭").contains("林夏");
        assertThat(sentBody).doesNotContain(outsideAsset).doesNotContain(secretProfile).doesNotContain("秘密角色");

        // 一次性授权：同一任务再次授权被拒绝且不再调用供应商
        error(alice.request("POST", CURATION + "/analyses/" + analysisId + "/authorize", auth), 409,
                "ANALYSIS_NOT_AUTHORIZABLE");
        assertThat(stub.calls.get()).isEqualTo(1);
        // 后续读取不回显授权令牌；建议与授权/素材/空间归属可追溯
        JsonNode reloaded = ok(alice.request("GET", CURATION + "/analyses/" + analysisId, null));
        assertThat(reloaded.path("authorizationToken").isNull()).isTrue();
        assertThat(reloaded.path("status").asText()).isEqualTo("completed");
        JsonNode modelSuggestions = reloaded.path("suggestions");
        assertThat(modelSuggestions.size()).isEqualTo(4);
        List<String> seen = new ArrayList<>();
        for (JsonNode s : modelSuggestions) {
            assertThat(s.path("source").asText()).isEqualTo("model");
            assertThat(s.path("status").asText()).isEqualTo("pending");
            assertThat(s.path("assetId").asText()).isEqualTo(a1);
            assertThat(s.path("analysisRequestId").asText()).isEqualTo(analysisId);
            assertThat(s.path("evidence").toString()).contains("model_analysis").contains("analysis_request")
                    .contains(analysisId);
            String key = s.path("kind").asText() + ":" + s.path("profileId").asText() + ":"
                    + (s.path("fieldKey").isNull() ? "" : s.path("fieldKey").asText());
            seen.add(key);
        }
        assertThat(seen).containsExactlyInAnyOrder("link:" + baiLu + ":", "link:" + cangLan + ":",
                "field:" + baiLu + ":personality", "field:" + cangLan + ":appearance");
        assertThat(modelSuggestions.toString()).doesNotContain(secretProfile).doesNotContain(outsideAsset);
        // 范围外对象被忽略：任何建议都不属于 outsideAsset
        JsonNode outsideDecisions = ok(alice.request("GET", CURATION + "/assets/" + outsideAsset + "/decisions", null));
        assertThat(outsideDecisions.size()).isZero();

        // ---- 人工核对模型建议：确认 / 更正 / 跳过，均不覆盖人工已写字段
        JsonNode linkBaiLu = pendingSuggestion(alice, projectId, a1, "link", baiLu, null);
        assertThat(linkBaiLu).isNotNull();
        JsonNode linkConfirmed = ok(alice.request("POST", CURATION + "/suggestions/"
                + linkBaiLu.path("id").asText() + "/confirm", null));
        assertThat(linkConfirmed.path("status").asText()).isEqualTo("confirmed");
        assertThat(linkConfirmed.path("resolvedProfileId").asText()).isEqualTo(baiLu);
        assertThat(profileIds(alice, a1)).contains(linXia, baiLu);

        JsonNode linkCangLan = pendingSuggestion(alice, projectId, a1, "link", cangLan, null);
        assertThat(linkCangLan).isNotNull();
        JsonNode linkCorrected = ok(alice.request("POST", CURATION + "/suggestions/"
                + linkCangLan.path("id").asText() + "/correct", Map.of("profileId", snowScene)));
        assertThat(linkCorrected.path("status").asText()).isEqualTo("corrected");
        assertThat(linkCorrected.path("resolvedProfileId").asText()).isEqualTo(snowScene);
        assertThat(profileIds(alice, a1)).contains(linXia, baiLu, snowScene).doesNotContain(cangLan);

        JsonNode fieldBaiLu = pendingSuggestion(alice, projectId, a1, "field", baiLu, "personality");
        assertThat(fieldBaiLu).isNotNull();
        assertThat(fieldBaiLu.path("proposedValue").asText()).isEqualTo("寡言");
        JsonNode fieldConfirmed = ok(alice.request("POST", CURATION + "/suggestions/"
                + fieldBaiLu.path("id").asText() + "/confirm", null));
        assertThat(fieldConfirmed.path("status").asText()).isEqualTo("confirmed");
        assertThat(fieldValue(alice, baiLu, "personality")).isEqualTo("寡言");

        JsonNode fieldCangLan = pendingSuggestion(alice, projectId, a1, "field", cangLan, "appearance");
        assertThat(fieldCangLan).isNotNull();
        JsonNode fieldSkipped = ok(alice.request("POST", CURATION + "/suggestions/"
                + fieldCangLan.path("id").asText() + "/skip", null));
        assertThat(fieldSkipped.path("status").asText()).isEqualTo("skipped");
        assertThat(fieldValue(alice, cangLan, "appearance")).isEqualTo("");
        // 人工定稿未被模型建议覆盖
        assertThat(fieldValue(alice, linXia, "appearance")).isEqualTo("人工定稿");
        assertThat(decisionActions(alice, a1)).contains("link_confirmed", "link_corrected", "field_confirmed",
                "field_skipped");

        // 重跑规则 + 授权第二次分析：已有人工决定与已有值字段不被再次建议或覆盖
        ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(a1))));
        assertThat(profileIds(alice, a1)).containsExactlyInAnyOrder(linXia, baiLu, snowScene);
        assertThat(fieldValue(alice, linXia, "appearance")).isEqualTo("人工定稿");
        stub.respondWith(modelReply(a1,
                List.of(link(baiLu, 0.99, "再次分析仍指向白鹭")),
                List.of(fieldSuggestion(linXia, "appearance", "模型改写2", 0.95, "再次试图覆盖人工定稿"),
                        fieldSuggestion(baiLu, "personality", "模型改写3", 0.95, "再次试图覆盖已确认字段"))));
        Map<String, Object> secondCreate = new LinkedHashMap<>(createBody);
        secondCreate.put("idempotencyKey", "idem-analyze-2");
        JsonNode second = ok(alice.request("POST", CURATION + "/analyses", secondCreate));
        JsonNode secondDone = ok(alice.request("POST", CURATION + "/analyses/" + second.path("id").asText()
                + "/authorize", authorizeBody(second.path("scopeHash").asText(), List.of(a1), "curator",
                        "curator-model", "idem-analyze-2")));
        assertThat(secondDone.path("status").asText()).isEqualTo("completed");
        assertThat(secondDone.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(secondDone.path("suggestions").size()).as("再次分析不得为人工已决定的档案/字段/已有值字段生成候选").isZero();
        assertThat(stub.calls.get()).isEqualTo(2);
        assertThat(fieldValue(alice, linXia, "appearance")).isEqualTo("人工定稿");
        assertThat(fieldValue(alice, baiLu, "personality")).isEqualTo("寡言");
        assertThat(fieldValue(alice, cangLan, "appearance")).isEqualTo("");
        assertThat(pendingFor(alice, "project", projectId, a1)).isEmpty();
    }

    // ================================================================== 用例 5：拒绝/失败/超时不阻塞素材，跨账号隔离

    @Test
    void rejectedFailedAndTimedOutAnalysesNeverBlockAssetsAndCrossAccountIsolation() throws Exception {
        stub.reset();
        configureProvider(alice, stub.baseUrl(), "sk-stub-curation-key");
        long projectId = createProject(alice, "失败隔离");
        String linXia = createProfile(alice, "project", projectId, "preset-role", "林夏", Map.of()).path("id").asText();
        String snowScene = createProfile(alice, "project", projectId, "preset-role", "雪景", Map.of()).path("id").asText();
        String a1 = uploadImage(alice, "project", projectId, "林夏.png").path("id").asText();
        String a2 = uploadImage(alice, "project", projectId, "雪景.png").path("id").asText();
        await("a1 自动关联", () -> profileIds(alice, a1).contains(linXia));
        await("a2 自动关联", () -> profileIds(alice, a2).contains(snowScene));

        // ---- 拒绝授权：拒绝前后均不产生模型调用
        Map<String, Object> rejectCreate = analysisBody(List.of(a1), "idem-reject");
        JsonNode rejectTask = ok(alice.request("POST", CURATION + "/analyses", rejectCreate));
        String rejectId = rejectTask.path("id").asText();
        String rejectHash = rejectTask.path("scopeHash").asText();
        error(alice.request("POST", CURATION + "/analyses/" + rejectId + "/reject",
                Map.of("scopeHash", "f".repeat(64), "idempotencyKey", "idem-reject")), 409, "AUTHORIZATION_MISMATCH");
        assertThat(stub.calls.get()).isZero();
        JsonNode rejected = ok(alice.request("POST", CURATION + "/analyses/" + rejectId + "/reject",
                Map.of("scopeHash", rejectHash, "idempotencyKey", "idem-reject")));
        assertThat(rejected.path("status").asText()).isEqualTo("rejected");
        assertThat(rejected.path("providerCallCount").asInt()).isZero();
        assertThat(stub.calls.get()).as("拒绝授权不得触发模型调用").isZero();
        // 拒绝后不可再授权
        error(alice.request("POST", CURATION + "/analyses/" + rejectId + "/authorize",
                authorizeBody(rejectHash, List.of(a1), "curator", "curator-model", "idem-reject")), 409,
                "ANALYSIS_NOT_AUTHORIZABLE");
        assertThat(stub.calls.get()).isZero();
        // 幂等：同键再次创建返回已有拒绝任务，不新建任务、不调用
        JsonNode rejectAgain = ok(alice.request("POST", CURATION + "/analyses", rejectCreate));
        assertThat(rejectAgain.path("id").asText()).isEqualTo(rejectId);
        assertThat(rejectAgain.path("status").asText()).isEqualTo("rejected");
        assertThat(stub.calls.get()).isZero();
        // 素材仍可读、仍可手动整理
        assertAssetReadableAndCuratable(projectId, a1, linXia);

        // ---- 供应商失败（HTTP 500）：任务 failed，素材与档案不受影响
        stub.respondWith("{\"items\":[]}");
        stub.mode = 500;
        JsonNode failTask = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a1, a2), "idem-fail")));
        String failId = failTask.path("id").asText();
        assertThat(failTask.path("assetCount").asInt()).isEqualTo(2);
        stub.calls.set(0);
        JsonNode failed = ok(alice.request("POST", CURATION + "/analyses/" + failId + "/authorize",
                authorizeBody(failTask.path("scopeHash").asText(), List.of(a1, a2), "curator", "curator-model",
                        "idem-fail")));
        assertThat(failed.path("status").asText()).isEqualTo("failed");
        assertThat(failed.path("errorCode").asText()).isEqualTo("PROVIDER_FAILED");
        assertThat(failed.path("errorMessage").asText()).isNotBlank();
        assertThat(failed.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(stub.calls.get()).isEqualTo(1);
        assertThat(failed.path("suggestions").size()).isZero();
        // 失败不可二次授权、不重复调用；状态可查询
        error(alice.request("POST", CURATION + "/analyses/" + failId + "/authorize",
                authorizeBody(failTask.path("scopeHash").asText(), List.of(a1, a2), "curator", "curator-model",
                        "idem-fail")), 409, "ANALYSIS_NOT_AUTHORIZABLE");
        assertThat(stub.calls.get()).isEqualTo(1);
        JsonNode failView = ok(alice.request("GET", CURATION + "/analyses/" + failId, null));
        assertThat(failView.path("status").asText()).isEqualTo("failed");
        assertThat(failView.path("errorCode").asText()).isEqualTo("PROVIDER_FAILED");
        assertAssetReadableAndCuratable(projectId, a1, linXia);
        assertAssetReadableAndCuratable(projectId, a2, snowScene);
        assertThat(profileIds(alice, a2)).containsExactly(snowScene);

        // ---- 供应商超时：任务 timeout，素材仍可用；后续仍可重新发起
        stub.mode = 200;
        stub.delayMs = 3000;
        stub.respondWith("{\"items\":[]}");
        JsonNode slowTask = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a2), "idem-slow")));
        String slowId = slowTask.path("id").asText();
        stub.calls.set(0);
        JsonNode timedOut = ok(alice.request("POST", CURATION + "/analyses/" + slowId + "/authorize",
                authorizeBody(slowTask.path("scopeHash").asText(), List.of(a2), "curator", "curator-model", "idem-slow")));
        assertThat(timedOut.path("status").asText()).isEqualTo("timeout");
        assertThat(timedOut.path("errorCode").asText()).isEqualTo("PROVIDER_TIMEOUT");
        assertThat(timedOut.path("errorMessage").asText()).isNotBlank();
        assertThat(timedOut.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(stub.calls.get()).isEqualTo(1);
        assertThat(timedOut.path("suggestions").size()).isZero();
        // 超时后再次授权被拒绝，不重新发起调用
        error(alice.request("POST", CURATION + "/analyses/" + slowId + "/authorize",
                authorizeBody(slowTask.path("scopeHash").asText(), List.of(a2), "curator", "curator-model",
                        "idem-slow")), 409, "ANALYSIS_NOT_AUTHORIZABLE");
        assertThat(stub.calls.get()).isEqualTo(1);
        assertAssetReadableAndCuratable(projectId, a2, snowScene);
        stub.delayMs = 0;

        // 响应头已成功返回也必须受同一调用期限约束，不能遗留 running 阻止删除。
        stub.bodyDelayMs = 3000;
        JsonNode bodyTask = ok(alice.request("POST", CURATION + "/analyses",
                analysisBody(List.of(a2), "idem-slow-body")));
        String bodyTaskId = bodyTask.path("id").asText();
        stub.calls.set(0);
        JsonNode bodyTimeout = ok(alice.request("POST", CURATION + "/analyses/" + bodyTaskId + "/authorize",
                authorizeBody(bodyTask.path("scopeHash").asText(), List.of(a2), "curator", "curator-model",
                        "idem-slow-body")));
        assertThat(bodyTimeout.path("status").asText()).isEqualTo("timeout");
        assertThat(bodyTimeout.path("errorCode").asText()).isEqualTo("PROVIDER_TIMEOUT");
        assertThat(bodyTimeout.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(stub.calls.get()).isEqualTo(1);
        assertAssetReadableAndCuratable(projectId, a2, snowScene);
        JsonNode deleteImpact = ok(alice.request("POST", "/api/asset-library/assets/" + a2 + "/delete-confirmation", null));
        assertThat(deleteImpact.path("canDelete").asBoolean()).isTrue();
        stub.bodyDelayMs = 0;

        // ---- 供应商返回无法解析的内容：任务 failed 且不写入模型建议
        stub.respondWith("not-json-at-all");
        JsonNode badTask = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a2), "idem-bad")));
        String badId = badTask.path("id").asText();
        stub.calls.set(0);
        JsonNode bad = ok(alice.request("POST", CURATION + "/analyses/" + badId + "/authorize",
                authorizeBody(badTask.path("scopeHash").asText(), List.of(a2), "curator", "curator-model", "idem-bad")));
        assertThat(bad.path("status").asText()).isEqualTo("failed");
        assertThat(bad.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(bad.path("suggestions").size()).isZero();
        assertThat(pendingFor(alice, "project", projectId, a2)).isEmpty();
        assertAssetReadableAndCuratable(projectId, a2, snowScene);
        stub.respondWith("{\"items\":[]}");

        // ---- 跨账号隔离：bob（先是陌生人，后被加为只读成员）无法授权/查看/拒绝 alice 的分析
        JsonNode crossTask = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a1), "idem-cross")));
        String crossId = crossTask.path("id").asText();
        String crossHash = crossTask.path("scopeHash").asText();
        stub.calls.set(0);
        error(bob.request("POST", CURATION + "/analyses/" + crossId + "/authorize",
                authorizeBody(crossHash, List.of(a1), "curator", "curator-model", "idem-cross")), 404,
                "ANALYSIS_NOT_FOUND");
        error(bob.request("GET", CURATION + "/analyses/" + crossId, null), 404, "ANALYSIS_NOT_FOUND");
        error(bob.request("POST", CURATION + "/analyses/" + crossId + "/reject",
                Map.of("scopeHash", crossHash)), 404, "ANALYSIS_NOT_FOUND");
        assertDenied(bob.request("POST", CURATION + "/analyses", analysisBody(List.of(a1), "idem-bob")));
        addMember(alice, projectId, bobName, "editor");
        error(bob.request("POST", CURATION + "/analyses/" + crossId + "/authorize",
                authorizeBody(crossHash, List.of(a1), "curator", "curator-model", "idem-cross")), 404,
                "ANALYSIS_NOT_FOUND");
        assertDenied(bob.request("GET", "/api/asset-library/curation/analyses/" + crossId, null));
        JsonNode bobList = ok(bob.request("GET", CURATION + "/analyses?scope=project&projectId=" + projectId, null));
        assertThat(bobList.path("items").toString()).doesNotContain(crossId).doesNotContain(rejectId)
                .doesNotContain(failId).doesNotContain(slowId).doesNotContain(badId);
        assertThat(stub.calls.get()).as("跨账号的越权授权尝试不得调用供应商").isZero();
        // alice 本人仍可拒绝自己的任务；任务列表对本人可查（含各状态）
        JsonNode ownRejected = ok(alice.request("POST", CURATION + "/analyses/" + crossId + "/reject",
                Map.of("scopeHash", crossHash, "idempotencyKey", "idem-cross")));
        assertThat(ownRejected.path("status").asText()).isEqualTo("rejected");
        JsonNode ownList = ok(alice.request("GET", CURATION + "/analyses?scope=project&projectId=" + projectId
                + "&limit=50", null)).path("items");
        List<String> statuses = new ArrayList<>();
        for (JsonNode item : ownList) {
            statuses.add(item.path("status").asText());
        }
        assertThat(statuses).contains("rejected", "failed", "timeout");
        assertThat(stub.calls.get()).isZero();
    }

    // ================================================================== 用例 6：幂等请求体摘要 + 授权失败态独立提交（T1/T8）

    @Test
    void idempotencyKeyBindsRequestBodyAndScopeChangedAuthorizationPersistsFailure() throws Exception {
        stub.reset();
        configureProvider(alice, stub.baseUrl(), "sk-stub-curation-key");
        long projectId = createProject(alice, "授权事务边界");
        String linXia = createProfile(alice, "project", projectId, "preset-role", "林夏", Map.of()).path("id").asText();
        String snowScene = createProfile(alice, "project", projectId, "preset-scene", "雪景", Map.of()).path("id")
                .asText();
        String a1 = uploadImage(alice, "project", projectId, "林夏.png").path("id").asText();
        String a2 = uploadImage(alice, "project", projectId, "雪景.png").path("id").asText();
        await("a1 自动关联", () -> profileIds(alice, a1).contains(linXia));
        await("a2 自动关联", () -> profileIds(alice, a2).contains(snowScene));

        // ---- T8：同一幂等键 + 不同请求体 → 409，不静默复用旧任务
        JsonNode first = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a1), "idem-digest")));
        String firstId = first.path("id").asText();
        assertThat(first.path("assetIds").size()).isEqualTo(1);
        error(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a2), "idem-digest")), 409,
                "IDEMPOTENCY_CONFLICT");
        error(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a1, a2), "idem-digest")), 409,
                "IDEMPOTENCY_CONFLICT");
        Map<String, Object> otherModel = analysisBody(List.of(a1), "idem-digest");
        otherModel.put("modelId", "other-model");
        error(alice.request("POST", CURATION + "/analyses", otherModel), 409, "IDEMPOTENCY_CONFLICT");
        Map<String, Object> otherProvider = analysisBody(List.of(a1), "idem-digest");
        otherProvider.put("providerId", "other-provider");
        error(alice.request("POST", CURATION + "/analyses", otherProvider), 409, "IDEMPOTENCY_CONFLICT");
        // 与原请求等价（素材/幂等键首尾空白差异）仍返回同一个任务
        Map<String, Object> same = analysisBody(List.of(" " + a1 + " "), " idem-digest ");
        JsonNode replay = ok(alice.request("POST", CURATION + "/analyses", same));
        assertThat(replay.path("id").asText()).isEqualTo(firstId);
        // 不同幂等键 + 同一请求体 → 新任务
        JsonNode second = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a1), "idem-digest-2")));
        assertThat(second.path("id").asText()).isNotEqualTo(firstId);
        assertThat(stub.calls.get()).isZero();

        // ---- T1：授权范围在签发后被修改 → 409 SCOPE_CHANGED，失败态/调用次数必须已持久化（不被异常回滚）
        String scopeHash = first.path("scopeHash").asText();
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("expectedVersion", 1);
        patch.put("tags", List.of("授权后改标签"));
        JsonNode patched = ok(alice.request("PATCH", "/api/asset-library/assets/" + a1, patch));
        assertThat(patched.path("version").asLong()).isEqualTo(2);
        stub.calls.set(0);
        error(alice.request("POST", CURATION + "/analyses/" + firstId + "/authorize",
                authorizeBody(scopeHash, List.of(a1), "curator", "curator-model", "idem-digest")), 409,
                "SCOPE_CHANGED");
        assertThat(stub.calls.get()).as("范围变化时不得调用供应商").isZero();
        assertThat(analysisColumn(firstId, "status")).isEqualTo("failed");
        assertThat(analysisColumn(firstId, "error_code")).isEqualTo("SCOPE_CHANGED");
        assertThat(analysisColumn(firstId, "provider_call_count")).isEqualTo("1");
        assertThat(analysisColumn(firstId, "authorization_token_hash")).isNotNull();
        assertThat(analysisColumn(firstId, "completed_at")).isNotNull();
        JsonNode failedView = ok(alice.request("GET", CURATION + "/analyses/" + firstId, null));
        assertThat(failedView.path("status").asText()).isEqualTo("failed");
        assertThat(failedView.path("errorCode").asText()).isEqualTo("SCOPE_CHANGED");
        assertThat(failedView.path("providerCallCount").asInt()).isEqualTo(1);
        // 失败态不可重放：再次授权返回状态不可授权，不重复调用
        error(alice.request("POST", CURATION + "/analyses/" + firstId + "/authorize",
                authorizeBody(scopeHash, List.of(a1), "curator", "curator-model", "idem-digest")), 409,
                "ANALYSIS_NOT_AUTHORIZABLE");
        assertThat(analysisColumn(firstId, "provider_call_count")).isEqualTo("1");
        assertThat(stub.calls.get()).isZero();

        // 重新创建（新幂等键、当前版本快照）后可正常授权并完成
        stub.respondWith("{\"items\":[]}");
        JsonNode fresh = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a1), "idem-digest-fresh")));
        String freshId = fresh.path("id").asText();
        assertThat(fresh.path("status").asText()).isEqualTo("pending_authorization");
        JsonNode done = ok(alice.request("POST", CURATION + "/analyses/" + freshId + "/authorize",
                authorizeBody(fresh.path("scopeHash").asText(), List.of(a1), "curator", "curator-model",
                        "idem-digest-fresh")));
        assertThat(done.path("status").asText()).isEqualTo("completed");
        assertThat(done.path("providerCallCount").asInt()).isEqualTo(1);
        assertThat(stub.calls.get()).isEqualTo(1);

        // ---- T1：过期路径的标记也必须在抛 409 前提交（原先被异常回滚，任务永远停在待授权）
        String a3 = uploadImage(alice, "project", projectId, "过期素材.png").path("id").asText();
        JsonNode expiring = ok(alice.request("POST", CURATION + "/analyses", analysisBody(List.of(a3), "idem-expiring")));
        String expiringId = expiring.path("id").asText();
        sql(statement -> {
            try {
                statement.executeUpdate("UPDATE curation_analysis_request SET expires_at = now() - interval '1 minute'"
                        + " WHERE id = '" + expiringId + "'");
            } catch (java.sql.SQLException e) {
                throw new RuntimeException(e);
            }
        });
        error(alice.request("POST", CURATION + "/analyses/" + expiringId + "/authorize",
                authorizeBody(expiring.path("scopeHash").asText(), List.of(a3), "curator", "curator-model",
                        "idem-expiring")), 409, "ANALYSIS_EXPIRED");
        assertThat(analysisColumn(expiringId, "status")).isEqualTo("expired");
        assertThat(analysisColumn(expiringId, "provider_call_count")).isEqualTo("0");
        assertThat(stub.calls.get()).as("过期任务不得调用供应商").isEqualTo(1);
    }

    private String analysisColumn(String analysisId, String column) throws Exception {
        java.util.concurrent.atomic.AtomicReference<String> value = new java.util.concurrent.atomic.AtomicReference<>();
        sql(statement -> {
            try (var rs = statement.executeQuery(
                    "SELECT " + column + " FROM curation_analysis_request WHERE id = '" + analysisId + "'")) {
                if (rs.next()) {
                    value.set(rs.getString(1));
                }
            } catch (java.sql.SQLException e) {
                throw new RuntimeException(e);
            }
        });
        return value.get();
    }

    // ================================================================== 辅助：受控供应商桩

    private static final class ProviderStub implements AutoCloseable {
        private final HttpServer server;
        private final ExecutorService executor = Executors.newCachedThreadPool();
        private final AtomicInteger calls = new AtomicInteger();
        private final List<String> bodies = new CopyOnWriteArrayList<>();
        private final List<String> authorizations = new CopyOnWriteArrayList<>();
        private final List<String> paths = new CopyOnWriteArrayList<>();
        private volatile int mode = 200;
        private volatile long delayMs = 0;
        private volatile long bodyDelayMs = 0;
        private volatile String content = "{\"items\":[]}";

        ProviderStub() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1", this::handle);
            server.setExecutor(executor);
            server.start();
        }

        String baseUrl() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        }

        void reset() {
            calls.set(0);
            bodies.clear();
            authorizations.clear();
            paths.clear();
            mode = 200;
            delayMs = 0;
            bodyDelayMs = 0;
            content = "{\"items\":[]}";
        }

        void respondWith(String contentJson) {
            content = contentJson;
        }

        private void handle(HttpExchange exchange) throws IOException {
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            calls.incrementAndGet();
            bodies.add(new String(requestBody, StandardCharsets.UTF_8));
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            paths.add(exchange.getRequestURI().getPath());
            if (delayMs > 0) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (mode != 200) {
                respond(exchange, 500, "{\"error\":{\"message\":\"stub upstream failure\"}}");
                return;
            }
            ObjectNode root = MAPPER.createObjectNode();
            root.put("id", "stub-" + UUID.randomUUID());
            root.put("object", "chat.completion");
            ObjectNode choice = root.putArray("choices").addObject();
            choice.put("index", 0);
            choice.put("finish_reason", "stop");
            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            message.put("content", content);
            ObjectNode usage = root.putObject("usage");
            usage.put("prompt_tokens", 120);
            usage.put("completion_tokens", 40);
            usage.put("total_tokens", 160);
            respond(exchange, 200, MAPPER.writeValueAsString(root));
        }

        private void respond(HttpExchange exchange, int status, String body) throws IOException {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            try {
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    long delay = bodyDelayMs;
                    if (delay > 0 && bytes.length > 1) {
                        out.write(bytes, 0, 1);
                        out.flush();
                        try {
                            Thread.sleep(delay);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        out.write(bytes, 1, bytes.length - 1);
                    } else {
                        out.write(bytes);
                    }
                }
            } catch (IOException ignored) {
                // 客户端超时主动断开时忽略写回失败
            } finally {
                exchange.close();
            }
        }

        @Override
        public void close() {
            server.stop(0);
            executor.shutdownNow();
        }
    }

    // ================================================================== 辅助：模型桩响应构造

    private static Map<String, Object> link(String profileId, double confidence, String reason) {
        Map<String, Object> link = new LinkedHashMap<>();
        link.put("profileId", profileId);
        link.put("confidence", confidence);
        link.put("reason", reason);
        return link;
    }

    private static Map<String, Object> fieldSuggestion(String profileId, String fieldKey, String value,
            double confidence, String reason) {
        Map<String, Object> field = new LinkedHashMap<>();
        field.put("profileId", profileId);
        field.put("fieldKey", fieldKey);
        field.put("value", value);
        field.put("confidence", confidence);
        field.put("reason", reason);
        return field;
    }

    private static String modelReply(String assetId, List<Map<String, Object>> links,
            List<Map<String, Object>> fields) throws IOException {
        return modelReply(assetId, links, fields, null, null);
    }

    private static String modelReply(String assetId, List<Map<String, Object>> links,
            List<Map<String, Object>> fields, String extraAssetId, String extraProfileId) throws IOException {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("assetId", assetId);
        item.put("links", links);
        item.put("fields", fields);
        List<Map<String, Object>> items = new ArrayList<>();
        items.add(item);
        if (extraAssetId != null && extraProfileId != null) {
            Map<String, Object> rogue = new LinkedHashMap<>();
            rogue.put("assetId", extraAssetId);
            rogue.put("links", List.of(link(extraProfileId, 0.99, "试图关联范围外档案")));
            rogue.put("fields", List.of());
            items.add(rogue);
        }
        return MAPPER.writeValueAsString(Map.of("items", items));
    }

    private static Map<String, Object> analysisBody(List<String> assetIds, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("assetIds", assetIds);
        body.put("providerId", "curator");
        body.put("modelId", "curator-model");
        body.put("idempotencyKey", idempotencyKey);
        return body;
    }

    private static Map<String, Object> authorizeBody(String scopeHash, List<String> assetIds, String providerId,
            String modelId, String idempotencyKey) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("confirm", true);
        body.put("scopeHash", scopeHash);
        body.put("assetIds", assetIds);
        body.put("providerId", providerId);
        body.put("modelId", modelId);
        body.put("idempotencyKey", idempotencyKey);
        return body;
    }

    // ================================================================== 辅助：HTTP / 夹具

    private void assertAssetReadableAndCuratable(long projectId, String assetId, String expectedProfileId)
            throws Exception {
        JsonNode asset = asset(alice, assetId);
        assertThat(asset.path("status").asText()).isEqualTo("ready");
        assertThat(profileIds(alice, assetId)).contains(expectedProfileId);
        ok(alice.request("GET", PROFILES + "/" + expectedProfileId, null));
        JsonNode run = ok(alice.request("POST", CURATION + "/run",
                Map.of("scope", "project", "projectId", projectId, "assetIds", List.of(assetId))));
        assertThat(run.path("processedAssets").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(profileIds(alice, assetId)).contains(expectedProfileId);
    }

    private void configureProvider(TestHttp actor, String baseUrl, String apiKey) throws IOException {
        Map<String, Object> pricing = new LinkedHashMap<>();
        pricing.put("inputPer1M", 2.0);
        pricing.put("outputPer1M", 8.0);
        pricing.put("currency", "USD");
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("id", "curator-model");
        model.put("label", "Curator Stub");
        model.put("maxOutputTokens", 512);
        model.put("pricing", pricing);
        Map<String, Object> provider = new LinkedHashMap<>();
        provider.put("id", "curator");
        provider.put("label", "受控供应商桩");
        provider.put("protocol", "openai-completions");
        provider.put("apiUrl", baseUrl);
        provider.put("apiKey", apiKey);
        provider.put("enabled", true);
        provider.put("models", List.of(model));
        JsonNode saved = ok(actor.request("PUT", "/api/settings/save",
                Map.of("settings", Map.of("providers", List.of(provider)))));
        assertThat(saved.path("models").isArray()).isTrue();
    }

    private static void assertDenied(TestHttp.Response response) {
        assertThat(response.status()).as(response.raw()).isIn(403, 404);
    }

    private static String marker() {
        return Long.toHexString(System.nanoTime() & 0xffffffL);
    }

    private static JsonNode ok(TestHttp.Response response) {
        assertThat(response.status()).as(response.raw()).isEqualTo(200);
        return response.data();
    }

    private static void error(TestHttp.Response response, int status, String code) {
        assertThat(response.status()).as(response.raw()).isEqualTo(status);
        assertThat(response.data().path("code").asText()).as(response.raw()).isEqualTo(code);
    }

    private long createProject(TestHttp actor, String name) throws IOException {
        return ok(actor.request("POST", "/api/workspaces/projects",
                Map.of("name", name + "-" + marker()))).path("id").asLong();
    }

    private void addMember(TestHttp actor, long pid, String username, String role) throws IOException {
        ok(actor.request("POST", "/api/workspaces/projects/" + pid + "/members",
                Map.of("username", username, "role", role)));
    }

    private JsonNode asset(TestHttp actor, String assetId) throws IOException {
        return ok(actor.request("GET", "/api/asset-library/assets/" + assetId, null));
    }

    private JsonNode upload(TestHttp actor, String scope, Long pid, String fileName, String mime, byte[] bytes)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("fileName", fileName);
        body.put("mimeType", mime);
        body.put("sizeBytes", bytes.length);
        JsonNode session = ok(actor.request("POST", "/api/asset-library/uploads", body));
        HttpRequest put = HttpRequest.newBuilder(URI.create(session.path("uploadUrl").asText()))
                .timeout(Duration.ofSeconds(60)).header("Content-Type", mime)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        HttpResponse<byte[]> uploaded = RAW.send(put, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(uploaded.statusCode()).as(new String(uploaded.body(), StandardCharsets.UTF_8)).isEqualTo(200);
        return ok(actor.request("POST", "/api/asset-library/uploads/" + session.path("uploadId").asText()
                + "/complete", null));
    }

    private JsonNode uploadImage(TestHttp actor, String scope, Long pid, String fileName) throws Exception {
        return upload(actor, scope, pid, fileName, "image/png", png(Color.GREEN));
    }

    private JsonNode createType(TestHttp actor, String scope, Long pid, String name, List<Map<String, Object>> fields)
            throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("name", name);
        body.put("fields", fields);
        return ok(actor.request("POST", TYPES, body));
    }

    private static Map<String, Object> field(String key, String label, String type, List<String> options) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("key", key);
        f.put("label", label);
        f.put("type", type);
        if (options != null) {
            f.put("options", options);
        }
        return f;
    }

    private JsonNode createProfile(TestHttp actor, String scope, Long pid, String typeId, String name,
            Map<String, Object> values) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scope", scope);
        if (pid != null) {
            body.put("projectId", pid);
        }
        body.put("typeId", typeId);
        body.put("name", name);
        body.put("values", values);
        return ok(actor.request("POST", PROFILES, body));
    }

    private JsonNode patchProfile(TestHttp actor, String profileId, Map<String, Object> values) throws IOException {
        JsonNode current = ok(actor.request("GET", PROFILES + "/" + profileId, null));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expectedVersion", current.path("version").asLong());
        body.put("values", values);
        return ok(actor.request("PATCH", PROFILES + "/" + profileId, body));
    }

    private String fieldValue(TestHttp actor, String profileId, String fieldKey) throws IOException {
        JsonNode profile = ok(actor.request("GET", PROFILES + "/" + profileId, null));
        JsonNode node = profile.path("values").path(fieldKey);
        return node.isMissingNode() || node.isNull() ? "" : node.asText();
    }

    private List<String> profileIds(TestHttp actor, String assetId) throws IOException {
        JsonNode data = ok(actor.request("GET", "/api/asset-library/assets/" + assetId + "/creative-profiles", null));
        List<String> ids = new ArrayList<>();
        for (JsonNode item : data.path("items")) {
            ids.add(item.path("id").asText());
        }
        return ids;
    }

    private List<JsonNode> pendingFor(TestHttp actor, String scope, Long pid, String assetId) throws IOException {
        String query = "scope=" + scope + (pid == null ? "" : "&projectId=" + pid)
                + (assetId == null ? "" : "&assetId=" + enc(assetId));
        JsonNode data = ok(actor.request("GET", CURATION + "/suggestions?" + query, null));
        List<JsonNode> items = new ArrayList<>();
        for (JsonNode item : data.path("items")) {
            if ("pending".equals(item.path("status").asText())) {
                items.add(item);
            }
        }
        return items;
    }

    private JsonNode pendingSuggestion(TestHttp actor, long projectId, String assetId, String kind, String profileId,
            String fieldKey) throws IOException {
        String query = "scope=project&projectId=" + projectId + "&assetId=" + enc(assetId);
        JsonNode data = ok(actor.request("GET", CURATION + "/suggestions?" + query, null));
        for (JsonNode item : data.path("items")) {
            if (!"pending".equals(item.path("status").asText())) {
                continue;
            }
            if (!kind.equals(item.path("kind").asText()) || !profileId.equals(item.path("profileId").asText())) {
                continue;
            }
            if (fieldKey != null && !fieldKey.equals(item.path("fieldKey").asText())) {
                continue;
            }
            return item;
        }
        return null;
    }

    private List<String> decisionActions(TestHttp actor, String assetId) throws IOException {
        JsonNode data = ok(actor.request("GET", CURATION + "/assets/" + assetId + "/decisions", null));
        List<String> actions = new ArrayList<>();
        for (JsonNode item : data) {
            actions.add(item.path("action").asText());
        }
        return actions;
    }

    private void insertTask(String taskId, long userId, long projectId, JsonNode payload) {
        MediaGenerationTask task = new MediaGenerationTask();
        task.setId(taskId);
        task.setUserId(userId);
        task.setProjectId(projectId);
        task.setWorkspaceDir("./workspaces/curation-test/" + projectId);
        task.setMediaType("image");
        task.setProviderId("provider-x");
        task.setModelId("model-y");
        task.setStatus("running");
        task.setProgress(10);
        task.setRequestPayload(payload);
        task.setResultFiles(MAPPER.createArrayNode());
        task.setTaskSource("canvas");
        OffsetDateTime now = OffsetDateTime.now();
        task.setCreatedAt(now);
        task.setUpdatedAt(now);
        taskMapper.insert(task);
    }

    private interface Condition {
        boolean test() throws Exception;
    }

    private static void await(String description, Condition condition) throws Exception {
        long deadline = System.currentTimeMillis() + 8000;
        Throwable last = null;
        while (System.currentTimeMillis() < deadline) {
            try {
                if (condition.test()) {
                    return;
                }
            } catch (Throwable t) {
                last = t;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("等待超时：" + description + (last == null ? "" : " / " + last));
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static byte[] png(Color color) throws IOException {
        BufferedImage image = new BufferedImage(24, 24, BufferedImage.TYPE_INT_RGB);
        Graphics2D graphics = image.createGraphics();
        try {
            graphics.setColor(color);
            graphics.fillRect(0, 0, 24, 24);
        } finally {
            graphics.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThat(ImageIO.write(image, "png", out)).isTrue();
        return out.toByteArray();
    }
}
