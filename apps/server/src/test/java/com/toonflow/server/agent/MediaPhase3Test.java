package com.toonflow.server.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.mapper.MediaGenerationTaskMapper;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine;
import com.toonflow.server.media.service.DeclarativeMediaProviderEngine.ValidatedProvider;
import com.toonflow.server.media.service.MediaTaskService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Phase 3 声明式媒体供应商引擎与异步任务状态机单元测试（纯内存/Mock，不依赖数据库）。
 */
class MediaPhase3Test {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void validatesDeclarativeTemplateAndRejectsSsrfMetadataUrl() {
        DeclarativeMediaProviderEngine engine = new DeclarativeMediaProviderEngine(
                mock(AiMediaProviderMapper.class), mock(PathSandbox.class), objectMapper, false);

        String validJson = """
                {
                  "id": "demoImage",
                  "label": "示例生图",
                  "baseUrl": "https://api.example.com/v1",
                  "auth": { "type": "bearer", "apiKeyField": "apiKey" },
                  "endpoints": {
                    "image": {
                      "method": "POST",
                      "path": "/images/generations",
                      "body": { "model": "{{model}}", "prompt": "{{prompt}}" },
                      "resultUrlPath": "data.0.url"
                    }
                  },
                  "models": [
                    { "id": "img-1", "label": "标准生图", "type": "image" }
                  ]
                }
                """;

        ValidatedProvider validated = engine.validateTemplate(validJson);
        assertEquals("demoImage", validated.id());
        assertEquals("demoImage.json", validated.fileName());
        assertEquals(1, validated.models().size());
        assertEquals(64, validated.revision().length());

        String priced = validJson.replace("\"id\": \"img-1\"", "\"id\": \"img-1\", \"unitPrice\": 0.1");
        assertEquals(400, assertThrows(BusinessException.class, () -> engine.validateTemplate(priced)).getStatus());

        String conflicting = validJson.replace("\"id\": \"img-1\"", "\"id\": \"img-1\", \"modelId\": \"other\"");
        assertEquals(400, assertThrows(BusinessException.class,
                () -> engine.validateTemplate(conflicting)).getStatus());

        // SSRF 拦截云元数据与 localhost
        BusinessException metaEx = assertThrows(BusinessException.class,
                () -> engine.validateExternalUrl("http://169.254.169.254/latest/meta-data/"));
        assertEquals(403, metaEx.getStatus());

        BusinessException localEx = assertThrows(BusinessException.class,
                () -> engine.validateExternalUrl("http://127.0.0.1:8080/internal"));
        assertEquals(403, localEx.getStatus());
    }

    @Test
    void rendersTemplatePlaceholdersReadsJsonPathAndSanitizesSecrets() throws Exception {
        DeclarativeMediaProviderEngine engine = new DeclarativeMediaProviderEngine(
                mock(AiMediaProviderMapper.class), mock(PathSandbox.class), objectMapper, false);

        JsonNode tpl = objectMapper.readTree("""
                {"model":"{{model}}","prompt":"画风：{{prompt}}","duration":"{{duration}}"}
                """);
        JsonNode rendered = engine.renderJsonNode(tpl, Map.of("model", "v1", "prompt", "赛博朋克", "duration", 5));
        assertEquals("v1", rendered.path("model").asText());
        assertEquals("画风：赛博朋克", rendered.path("prompt").asText());
        assertEquals(5, rendered.path("duration").asInt());

        JsonNode sampleResp = objectMapper.readTree("""
                {"data":[{"url":"https://cdn.example.com/out.png"}]}
                """);
        assertEquals("https://cdn.example.com/out.png",
                DeclarativeMediaProviderEngine.readJsonPath(sampleResp, "data.0.url").asText());

        ObjectNode cfg = objectMapper.createObjectNode();
        cfg.put("apiKey", "sk-secret-999999");
        String sanitized = DeclarativeMediaProviderEngine.sanitizeSecrets(
                "failed with Bearer sk-secret-999999 and raw sk-secret-999999", cfg);
        assertFalse(sanitized.contains("sk-secret-999999"));
        assertTrue(sanitized.contains("••••••"));
    }

    @Test
    void submitAsyncIsIdempotentWhenSameIdempotencyKeyExists() {
        MediaGenerationTaskMapper mapper = mock(MediaGenerationTaskMapper.class);
        DeclarativeMediaProviderEngine engine = mock(DeclarativeMediaProviderEngine.class);
        MediaTaskService service = new MediaTaskService(mapper, engine, objectMapper);

        MediaGenerationTask existing = new MediaGenerationTask();
        existing.setId("task-existing");
        existing.setUserId(7L);
        existing.setStatus("running");
        when(mapper.selectOne(any())).thenReturn(existing);

        ObjectNode req = objectMapper.createObjectNode();
        req.put("providerId", "demoImage");
        req.put("modelId", "img-1");

        existing.setProjectId(10L);
        existing.setMediaType("image");
        existing.setTaskSource("canvas");
        existing.setRequestPayload(req.deepCopy());
        MediaGenerationTask returned = service.submitAsync(
                7L, 10L, "image", req, "idem-key-001");
        assertEquals("task-existing", returned.getId());
        verify(mapper, never()).insert(any(MediaGenerationTask.class));
    }

    @Test
    void cancelTaskMarksPendingTaskAsCancelled() {
        MediaGenerationTaskMapper mapper = mock(MediaGenerationTaskMapper.class);
        DeclarativeMediaProviderEngine engine = mock(DeclarativeMediaProviderEngine.class);
        MediaTaskService service = new MediaTaskService(mapper, engine, objectMapper);

        MediaGenerationTask pending = new MediaGenerationTask();
        pending.setId("task-1");
        pending.setUserId(7L);
        pending.setStatus("pending");
        pending.setProgress(0);

        MediaGenerationTask cancelled = new MediaGenerationTask();
        cancelled.setId("task-1");
        cancelled.setUserId(7L);
        cancelled.setStatus("cancelled");
        cancelled.setProgress(0);

        when(mapper.selectOne(any())).thenReturn(pending, cancelled);

        MediaGenerationTask result = service.cancelTask(7L, "task-1");
        assertEquals("cancelled", result.getStatus());
        verify(mapper).update(any(MediaGenerationTask.class), any());
    }

    @Test
    void providerViewSupportsBalanceWithoutGenerationPrices() {
        DeclarativeMediaProviderEngine engine = new DeclarativeMediaProviderEngine(
                mock(AiMediaProviderMapper.class), mock(PathSandbox.class), objectMapper, false);

        AiMediaProvider withBalance = new AiMediaProvider();
        withBalance.setProviderId("demoBal");
        withBalance.setFileName("demoBal.json");
        withBalance.setLabel("带余额");
        withBalance.setSourceCode("""
                {
                  "id": "demoBal",
                  "baseUrl": "https://api.example.com/v1",
                  "auth": { "type": "bearer", "apiKeyField": "apiKey" },
                  "balance": { "path": "/account/balance", "balancePath": "balance" },
                  "endpoints": { "image": { "path": "/img" } }
                }
                """);
        Map<String, Object> view = engine.toProviderView(withBalance);
        assertFalse(view.containsKey("supportsPrice"));
        assertEquals(true, view.get("supportsBalance"));
        assertEquals(null, view.get("loadError"));
        assertFalse(((List<?>) view.get("rules")).isEmpty());

        AiMediaProvider legacyTs = new AiMediaProvider();
        legacyTs.setProviderId("oldTs");
        legacyTs.setFileName("oldTs.ts");
        legacyTs.setSourceCode("export default defineProvider({});");
        Map<String, Object> legacyView = engine.toProviderView(legacyTs);
        assertEquals(false, legacyView.get("supportsBalance"));
        assertTrue(legacyView.get("loadError") instanceof String);
    }

    @Test
    void p3_1_pathSandboxCreatesNestedOutputDirectoriesWhenSavingMedia(@TempDir Path tempDir) throws Exception {
        PathSandbox sandbox = new PathSandbox(new com.toonflow.server.common.PerPathMutexQueue());
        String rel = "qaAssets/newSub/image-test.png";
        Path resolved = sandbox.resolve(tempDir, rel);
        Files.createDirectories(resolved.getParent());
        sandbox.writeAtomic(tempDir, rel, Base64.getDecoder().decode("iVBORw0KGgo="));
        assertTrue(Files.isRegularFile(tempDir.resolve(rel)));
    }

    @Test
    void sanitizesUnexpectedRuntimeExceptionMessagesInMediaTaskService() {
        MediaGenerationTaskMapper mapper = mock(MediaGenerationTaskMapper.class);
        DeclarativeMediaProviderEngine engine = mock(DeclarativeMediaProviderEngine.class);
        when(engine.executeGeneration(
                any(Long.class), any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new IllegalStateException("FATAL: password authentication failed for jdbc://secret-db-pass"));

        MediaTaskService service = new MediaTaskService(mapper, engine, objectMapper);
        ObjectNode req = objectMapper.createObjectNode();
        req.put("providerId", "demoImage");
        req.put("modelId", "img-1");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> service.executeSync(7L, 10L, "image", req));
        assertEquals(500, ex.getStatus());
        assertEquals("媒体生成失败", ex.getMessage());
        assertFalse(ex.getMessage().contains("secret-db-pass"));
    }
}
