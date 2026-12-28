package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.common.PerPathMutexQueue;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 读取实际内置模板，通过内存 HTTP 替身检查提交、鉴权、轮询和结果落盘。 */
class BuiltinCloudProviderTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiMediaProviderMapper providers = mock(AiMediaProviderMapper.class);
    private final WorkspaceFileService files = mock(WorkspaceFileService.class);
    private final DeclarativeMediaProviderEngine engine = new DeclarativeMediaProviderEngine(
            providers, new PathSandbox(new PerPathMutexQueue()), json, mock(MediaNetworkGuard.class), null, files);
    private final ObjectNode config = json.createObjectNode()
            .put("apiKey", UUID.randomUUID().toString()).put("minimaxApiKey", UUID.randomUUID().toString());
    private final List<HttpRequest> requests = new ArrayList<>();
    private final ArrayDeque<String> responses = new ArrayDeque<>();
    @TempDir Path root;

    @BeforeEach
    void useInMemoryTransport() throws Exception {
        HttpClient client = mock(HttpClient.class);
        ReflectionTestUtils.setField(engine, "httpClient", client);
        when(client.<byte[]>send(any(), any())).thenAnswer(call -> {
            requests.add(call.getArgument(0));
            @SuppressWarnings("unchecked")
            HttpResponse<byte[]> response = mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            when(response.headers()).thenReturn(java.net.http.HttpHeaders.of(java.util.Map.of(), (k, v) -> true));
            when(response.body()).thenReturn(responses.remove().getBytes(StandardCharsets.UTF_8));
            return response;
        });
    }

    private void generate(String id, String type, String model, String extra) throws Exception {
        generate(id, type, model, extra, null);
    }

    private void generate(String id, String type, String model, String extra, Runnable beforeDispatch) throws Exception {
        String source = Files.readString(Path.of("../../packages/providers/src/media", id + ".json"));
        AiMediaProvider provider = new AiMediaProvider();
        provider.setSourceCode(source);
        provider.setModels(engine.validateTemplate(source).models());
        provider.setConfig(config);
        provider.setEnabled(true);
        when(providers.selectOne(any())).thenReturn(provider);
        ObjectNode request = (ObjectNode) json.readTree(extra);
        request.put("providerId", id).put("modelId", model).put("prompt", "春日").put("ratio", "16:9");
        responses.add("media");
        MediaGenerationTask task = new MediaGenerationTask();
        task.setProjectId(7L);
        List<String> outputs = engine.executeGeneration(1, root, type, request, task, List.of(), null, null, null, beforeDispatch);
        assertEquals("media", Files.readString(root.resolve(outputs.getFirst())));
        assertTrue(responses.isEmpty());
    }

    private JsonNode body(int index) throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        requests.get(index).bodyPublisher().orElseThrow().subscribe(new java.util.concurrent.Flow.Subscriber<>() {
            public void onSubscribe(java.util.concurrent.Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(java.nio.ByteBuffer item) {
                byte[] data = new byte[item.remaining()];
                item.get(data);
                bytes.writeBytes(data);
            }
            public void onError(Throwable error) { throw new AssertionError(error); }
            public void onComplete() {}
        });
        return json.readTree(bytes.toByteArray());
    }

    @Test
    void debugReferencesUseUploadedBytesAndCannotReadProjectPaths() throws Exception {
        var vars = new java.util.HashMap<String, Object>();
        var debug = new CloudMediaInputs(files, 1, null);
        debug.prepare("mediaContent", "video", json.readTree("""
                {"images":[{"type":"base64","data":"iVBORw0KGgo="}]}
                """), vars, null);
        assertTrue(vars.get("mediaContent").toString().contains("data:image/png;base64,iVBORw0KGgo="));
        org.junit.jupiter.api.Assertions.assertThrows(com.toonflow.server.common.BusinessException.class,
                () -> debug.prepare("mediaContent", "video", json.readTree("""
                        {"images":[{"path":"private.png"}]}
                        """), vars, null));
        org.mockito.Mockito.verifyNoInteractions(files);
    }

    @Test
    void h3RoutesBothRequestsToTheSelectedProvidersVideoService() throws Exception {
        config.put("baseUrl", "https://gateway.example/h3");
        for (String id : List.of("compshare", "metaso")) {
            requests.clear();
            responses.add("""
                    {"task_id":"vid-1"}
                    """);
            responses.add("""
                    {"task":{"status":"succeeded","content":{"url":"https://cdn.example/out.mp4"}}}
                    """);
            generate(id, "video", "MiniMax-H3", """
                    {"duration":8,"resolution":"768P"}
                    """);
            boolean dedicated = id.equals("compshare");
            String base = dedicated ? "https://cp.compshare.cn/minimax/v2" : "https://gateway.example/h3/v2";
            assertEquals(base + "/video_generation", requests.get(0).uri().toString());
            assertEquals(base + "/query/video_generation/vid-1", requests.get(1).uri().toString());
            String key = config.path(dedicated ? "minimaxApiKey" : "apiKey").asText();
            for (HttpRequest request : requests.subList(0, 2)) {
                assertEquals("Bearer " + key, request.headers().firstValue("Authorization").orElseThrow());
            }
            assertTrue(requests.getLast().headers().firstValue("Authorization").isEmpty());
            assertEquals("春日", body(0).at("/content/0/text").asText());
            assertEquals(8, body(0).path("duration").asInt());
        }
    }

    @Test
    void h3NeverFallsBackToTheGeneralKeyOrRequestFields() {
        config.remove("minimaxApiKey");
        org.junit.jupiter.api.Assertions.assertThrows(com.toonflow.server.common.BusinessException.class,
                () -> generate("compshare", "video", "MiniMax-H3", """
                        {"minimaxApiKey":"not-from-settings"}
                        """));
        assertTrue(requests.isEmpty());
    }

    @Test
    void rejectsExcessAndMixedReferenceClaimsBeforeUploadingAnything() {
        for (String payload : List.of(
                "{\"images\":[{\"path\":\"assets/frame.png\"}]}",
                "{\"images\":[{},{}],\"mode\":[\"imageReference:100\"]}",
                "{\"images\":[{},{},{},{},{},{},{},{},{},{}]}",
                "{\"images\":[{}],\"firstFrame\":{}}",
                "{\"videos\":[{}],\"mode\":\"text\"}",
                "{\"audios\":[{}]}")) {
            org.junit.jupiter.api.Assertions.assertThrows(com.toonflow.server.common.BusinessException.class,
                    () -> generate("apiMart", "video", "seedance-2.5", payload));
        }
        assertTrue(requests.isEmpty());
        org.mockito.Mockito.verifyNoInteractions(files);
    }

    @Test
    void seedanceUsesReviewedPrivateReferences() throws Exception {
        mockImage();
        responses.add("""
                {"url":"https://cdn.example/frame.png"}
                """);
        responses.add("""
                {"data":{"id":"review-1"}}
                """);
        responses.add("""
                {"data":{"status":"completed","result":{"usable_assets":[{"asset_url":"asset://abc"}]}}}
                """);
        responses.add("""
                {"data":[{"task_id":"video-2"}]}
                """);
        responses.add("""
                {"data":{"status":"completed","result":{"videos":[{"url":["https://cdn.example/out.mp4"]}]}}}
                """);
        generate("apiMart", "video", "seedance-2.5", """
                {"images":[{"path":"assets/frame.png"}],"mode":["imageReference:9"]}
                """);
        assertEquals("/v1/seedance2/private-avatar", requests.get(1).uri().getPath());
        assertEquals("asset://abc", body(3).at("/image_with_roles/0/url").asText());
    }

    @Test
    void stoppingDuringAnUploadPreventsBothMoreUploadsAndSeedanceReview() throws Exception {
        for (int count : List.of(1, 2)) {
            mockImage();
            requests.clear();
            responses.clear();
            responses.add("{\"url\":\"https://cdn.example/frame.png\"}");
            responses.add("{\"url\":\"https://cdn.example/frame2.png\"}");
            var item = "{\"path\":\"assets/frame.png\"}";
            String body = "{\"images\":[" + item + (count == 2 ? "," + item : "") + "],\"mode\":[\"imageReference:9\"]}";
            var failure = org.junit.jupiter.api.Assertions.assertThrows(com.toonflow.server.common.BusinessException.class,
                    () -> generate("apiMart", "video", "seedance-2.5", body, () -> {
                        if (!requests.isEmpty()) throw new com.toonflow.server.common.BusinessException(499, "已停止", null);
                    }));
            assertEquals(1, requests.size());
            assertEquals("已停止", failure.getMessage());
        }
    }

    @Test
    void apimartUploadsProjectFramesAndReadsTopLevelStatus() throws Exception {
        config.put("isOverseas", "2");
        mockImage();
        responses.add("""
                {"url":"https://cdn.example/frame.png"}
                """);
        responses.add("""
                {"data":[{"task_id":"video-1"}]}
                """);
        responses.add("""
                {"status":"completed","data":{"result":{"videos":[{"url":["https://cdn.example/out.mp4"]}]}}}
                """);
        generate("apiMart", "video", "MiniMax-H3", """
                {"firstFrame":{"path":"assets/frame.png"},"duration":5}
                """);
        assertEquals("https://api.apimart.ai/v1/uploads/images", requests.getFirst().uri().toString());
        assertEquals("first_frame", body(1).at("/image_with_roles/0/role").asText());
        assertEquals("https://cdn.example/frame.png", body(1).at("/image_with_roles/0/url").asText());
    }

    private void mockImage() throws Exception {
        byte[] image = java.util.Base64.getDecoder().decode("iVBORw0KGgo=");
        when(files.open(7L, "assets/frame.png", 1L)).thenAnswer(call -> new WorkspaceFileService.OpenedFile(
                new java.io.ByteArrayInputStream(image), image.length, "image/png", "", 1L, "file"));
    }

    @Test
    void seedanceUsesModelVerseTaskProtocol() throws Exception {
        mockImage();
        responses.add("""
                {"output":{"task_id":"vid-2"}}
                """);
        responses.add("""
                {"output":{"task_status":"Success","urls":["https://cdn.example/out.mp4"]}}
                """);
        generate("compshare", "video", "doubao-seedance-2-0-260128", """
                {"duration":7,"resolution":"720p","generateAudio":false,"images":[{"path":"assets/frame.png"}]}
                """);
        assertEquals("https://api.modelverse.cn/v1/tasks/submit", requests.getFirst().uri().toString());
        assertEquals("https://api.modelverse.cn/v1/tasks/status?task_id=vid-2", requests.get(1).uri().toString());
        assertEquals("春日", body(0).at("/input/content/0/text").asText());
        assertEquals("data:image/png;base64,iVBORw0KGgo=", body(0).at("/input/content/1/image_url/url").asText());
        assertEquals("720p", body(0).at("/parameters/resolution").asText());
        assertEquals(false, body(0).at("/parameters/generate_audio").booleanValue());
    }

    @Test
    void apimartImagePollsBeforeDownloadingAndRespectsRegion() throws Exception {
        config.put("isOverseas", "1");
        responses.add("""
                {"data":[{"task_id":"image-1"}]}
                """);
        responses.add("""
                {"data":{"status":"completed","result":{"images":[{"url":["https://cdn.example/out.png"]}]}}}
                """);
        generate("apiMart", "image", "gpt-image-2", """
                {"size":"2K"}
                """);
        assertEquals("https://api.apib.ai/v1/images/generations", requests.getFirst().uri().toString());
        assertEquals("https://api.apib.ai/v1/tasks/image-1", requests.get(1).uri().toString());
        assertEquals("https://cdn.example/out.png", requests.getLast().uri().toString());
        assertEquals("2K", body(0).path("resolution").asText());
        assertEquals("16:9", body(0).path("size").asText());
    }
}
