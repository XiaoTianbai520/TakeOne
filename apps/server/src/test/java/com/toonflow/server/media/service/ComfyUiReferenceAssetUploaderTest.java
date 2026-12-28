package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferences;
import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComfyUiReferenceAssetUploaderTest {

    private static final byte[] TINY_PNG = new byte[]{
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, (byte) 0xC4, (byte) 0x89
    };

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static ComfyUiReferenceAssetUploader.ReferenceResolver resolverFor(Path root) {
        Path normalizedRoot = root.toAbsolutePath().normalize();
        return (pathText, maxBytes) -> {
            Path file = normalizedRoot.resolve(pathText).normalize();
            if (!file.startsWith(normalizedRoot) || !Files.isRegularFile(file)) {
                return null;
            }
            return new ComfyUiReferenceAssetUploader.ResolvedReference(
                    Files.readAllBytes(file), file.getFileName().toString());
        };
    }

    private static byte[] buildWavBytes(double durationSec) {
        int sampleRate = 16000;
        int channels = 1;
        int bitsPerSample = 16;
        int byteRate = sampleRate * channels * (bitsPerSample / 8);
        int dataSize = Math.max(2, (int) Math.round(durationSec * byteRate));
        if ((dataSize & 1) == 1) {
            dataSize++;
        }
        ByteBuffer buf = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN);
        buf.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(36 + dataSize);
        buf.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        buf.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(16);
        buf.putShort((short) 1);
        buf.putShort((short) channels);
        buf.putInt(sampleRate);
        buf.putInt(byteRate);
        buf.putShort((short) (channels * (bitsPerSample / 8)));
        buf.putShort((short) bitsPerSample);
        buf.put("data".getBytes(StandardCharsets.US_ASCII));
        buf.putInt(dataSize);
        return buf.array();
    }

    private static byte[] buildMp4Bytes(double durationSec) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // ftyp box (20 bytes)
        ByteBuffer ftyp = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
        ftyp.putInt(20);
        ftyp.put("ftyp".getBytes(StandardCharsets.US_ASCII));
        ftyp.put("isom".getBytes(StandardCharsets.US_ASCII));
        ftyp.putInt(512);
        ftyp.put("isom".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(ftyp.array());

        // mvhd v0 box (32 bytes header + fields through duration)
        int timescale = 1000;
        int duration = (int) Math.round(durationSec * timescale);
        ByteBuffer mvhd = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN);
        mvhd.putInt(32);
        mvhd.put("mvhd".getBytes(StandardCharsets.US_ASCII));
        mvhd.put((byte) 0); // version 0
        mvhd.put(new byte[3]); // flags
        mvhd.putInt(0); // creation_time
        mvhd.putInt(0); // modification_time
        mvhd.putInt(timescale);
        mvhd.putInt(duration);
        mvhd.putInt(0);

        // moov box wrapping mvhd
        ByteBuffer moov = ByteBuffer.allocate(8 + mvhd.capacity()).order(ByteOrder.BIG_ENDIAN);
        moov.putInt(8 + mvhd.capacity());
        moov.put("moov".getBytes(StandardCharsets.US_ASCII));
        moov.put(mvhd.array());
        out.writeBytes(moov.array());
        return out.toByteArray();
    }

    @Test
    void uploadsAuthorizedProjectReferencesViaMultipartWithAuthHeaders(@TempDir Path tempDir) throws Exception {
        Path projectDir = tempDir.resolve("projA");
        Files.createDirectories(projectDir.resolve("refs"));
        Files.write(projectDir.resolve("refs/char.png"), TINY_PNG);
        Files.write(projectDir.resolve("refs/clip.mp4"), buildMp4Bytes(4.0));
        Files.write(projectDir.resolve("refs/voice.wav"), buildWavBytes(3.5));

        List<String> uploadedBodies = new ArrayList<>();
        AtomicInteger seq = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/upload/image", exchange -> {
                assertEquals("Bearer ref-secret-001", exchange.getRequestHeaders().getFirst("Authorization"));
                String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
                assertNotNull(contentType);
                assertTrue(contentType.startsWith("multipart/form-data; boundary="));
                byte[] body = exchange.getRequestBody().readAllBytes();
                uploadedBodies.add(new String(body, StandardCharsets.ISO_8859_1));
                int n = seq.incrementAndGet();
                String respJson = "{\"name\":\"remote_" + n + ".bin\",\"subfolder\":\"takeone\",\"type\":\"input\"}";
                byte[] resp = respJson.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, resp.length);
                exchange.getResponseBody().write(resp);
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_ref", "参考上传实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of("Authorization", "Bearer ref-secret-001"), Set.of("ref-secret-001"));

            ComfyUiReferenceAssetUploader uploader = new ComfyUiReferenceAssetUploader(
                    new MediaNetworkGuard(true), objectMapper);

            JsonNode def = objectMapper.readTree("""
                    {
                      "inputs": {
                        "referenceInputs": {
                          "images": { "enabled": true, "minCount": 1, "maxCount": 4 },
                          "videos": { "enabled": true, "minCount": 0, "maxCount": 2, "minDurationSec": 2.0, "maxDurationSec": 15.05, "maxTotalDurationSec": 15.05 },
                          "audios": { "enabled": true, "minCount": 0, "maxCount": 2, "acceptsTranscript": true, "minDurationSec": 2.0, "maxDurationSec": 15.05 }
                        }
                      }
                    }
                    """);
            JsonNode payload = objectMapper.readTree("""
                    {
                      "images": [{ "path": "refs/char.png", "mimeType": "image/png" }],
                      "videos": [{ "path": "refs/clip.mp4", "mimeType": "video/mp4" }],
                      "audios": [{ "path": "refs/voice.wav", "mimeType": "audio/wav", "text": "台词转写" }]
                    }
                    """);

            UploadedReferences uploaded = uploader.uploadAll(instance, def, payload, resolverFor(projectDir), null);
            assertEquals(3, uploadedBodies.size());
            assertEquals("takeone/remote_1.bin", uploaded.images().get(0).remoteFilename());
            assertEquals("takeone/remote_2.bin", uploaded.videos().get(0).remoteFilename());
            assertEquals("takeone/remote_3.bin", uploaded.audios().get(0).remoteFilename());
            assertEquals("台词转写", uploaded.audios().get(0).transcript());
            assertTrue(uploadedBodies.get(0).matches("(?s).*name=\"image\"; filename=\"toonflow_[0-9a-f]{8}_char\\.png\".*"));
            assertTrue(uploadedBodies.get(1).matches("(?s).*name=\"image\"; filename=\"toonflow_[0-9a-f]{8}_clip\\.mp4\".*"));
            assertTrue(uploadedBodies.get(2).matches("(?s).*name=\"image\"; filename=\"toonflow_[0-9a-f]{8}_voice\\.wav\".*"));
            for (String body : uploadedBodies) {
                assertTrue(!body.contains("name=\"overwrite\""), "上传参考素材不得发送 overwrite=true");
            }
            assertThrows(IllegalStateException.class, () -> uploader.uploadAll(instance, def, payload,
                    resolverFor(projectDir), () -> {
                        if (seq.get() > 3) throw new IllegalStateException("对话已停止");
                    }));
            assertEquals(4, seq.get(), "只应发出停止前的第一份参考");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsPathTraversalInvalidMagicAndOutOfRangeDurationBeforeUpload(@TempDir Path tempDir) throws Exception {
        Path projectA = tempDir.resolve("projA");
        Path projectB = tempDir.resolve("projB");
        Files.createDirectories(projectA.resolve("refs"));
        Files.createDirectories(projectB);
        Files.write(projectB.resolve("secret.png"), TINY_PNG);
        Files.write(projectA.resolve("refs/short.wav"), buildWavBytes(0.5));
        Files.write(projectA.resolve("refs/fake.png"), "not-a-png-file".getBytes(StandardCharsets.UTF_8));

        AtomicInteger uploadCalls = new AtomicInteger(0);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/upload/image", exchange -> {
                uploadCalls.incrementAndGet();
                exchange.sendResponseHeaders(200, 2);
                exchange.getResponseBody().write("{}".getBytes(StandardCharsets.UTF_8));
                exchange.close();
            });
            server.start();

            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
            ResolvedComfyUiInstance instance = new ResolvedComfyUiInstance(
                    "cui_sec", "安全校验实例", "personal", 1L, baseUrl, baseUrl, "comfyui:" + baseUrl,
                    Map.of(), Set.of());
            ComfyUiReferenceAssetUploader uploader = new ComfyUiReferenceAssetUploader(
                    new MediaNetworkGuard(true), objectMapper);

            JsonNode def = objectMapper.readTree("""
                    {
                      "inputs": {
                        "referenceInputs": {
                          "images": { "enabled": true, "minCount": 0, "maxCount": 4 },
                          "audios": { "enabled": true, "minCount": 0, "maxCount": 2, "minDurationSec": 2.0, "maxDurationSec": 15.0 }
                        }
                      }
                    }
                    """);

            // 1. 跨项目路径穿越必须被 PathSandbox 拦截
            JsonNode traversalPayload = objectMapper.readTree("""
                    { "images": [{ "path": "../projB/secret.png", "mimeType": "image/png" }] }
                    """);
            assertThrows(BusinessException.class,
                    () -> uploader.uploadAll(instance, def, traversalPayload, resolverFor(projectA), null));

            // 2. 伪造图片魔数必须被拦截
            JsonNode fakeImgPayload = objectMapper.readTree("""
                    { "images": [{ "path": "refs/fake.png", "mimeType": "image/png" }] }
                    """);
            BusinessException fakeEx = assertThrows(BusinessException.class,
                    () -> uploader.uploadAll(instance, def, fakeImgPayload, resolverFor(projectA), null));
            assertEquals(400, fakeEx.getStatus());

            // 3. 音频时长短于 2.0s 必须在上传前拦截
            JsonNode shortAudioPayload = objectMapper.readTree("""
                    { "audios": [{ "path": "refs/short.wav", "mimeType": "audio/wav" }] }
                    """);
            BusinessException durEx = assertThrows(BusinessException.class,
                    () -> uploader.uploadAll(instance, def, shortAudioPayload, resolverFor(projectA), null));
            assertEquals(400, durEx.getStatus());
            assertTrue(durEx.getMessage().contains("时长"));

            assertEquals(0, uploadCalls.get(), "前置安全与时长校验失败时不应向 ComfyUI 发起任何上传请求");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsEmptyDataUrlWith400AndOversizedBase64With413BeforeDecode() throws Exception {
        ComfyUiReferenceAssetUploader uploader = new ComfyUiReferenceAssetUploader(
                new MediaNetworkGuard(true), objectMapper);
        JsonNode def = objectMapper.readTree("""
                {
                  "inputs": {
                    "referenceInputs": {
                      "images": { "enabled": true, "minCount": 1, "maxCount": 1 }
                    }
                  }
                }
                """);

        // 空 base64 载荷返回 400（而非 413）
        JsonNode emptyPayload = objectMapper.readTree("""
                { "images": [{ "dataUrl": "data:image/png;base64," }] }
                """);
        BusinessException emptyEx = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(def, emptyPayload, null));
        assertEquals(400, emptyEx.getStatus());

        // 超大 base64（超过 20MB 对应编码长度，含非法字符证明解码前即被拦截返回 413）
        String oversized = "data:image/png;base64," + "!".repeat(28 * 1024 * 1024);
        JsonNode oversizedPayload = objectMapper.createObjectNode()
                .set("images", objectMapper.createArrayNode()
                        .add(objectMapper.createObjectNode().put("dataUrl", oversized)));
        BusinessException tooLargeEx = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(def, oversizedPayload, null));
        assertEquals(413, tooLargeEx.getStatus());
    }

    @Test
    void rejectsMissingLogicalReferenceWithoutFallingBackToLegacyLocalDirectory(@TempDir Path tempDir) throws Exception {
        Path localProject = tempDir.resolve("projA");
        Files.createDirectories(localProject.resolve("refs"));
        Files.write(localProject.resolve("refs/local-only.png"), TINY_PNG);

        ComfyUiReferenceAssetUploader uploader = new ComfyUiReferenceAssetUploader(
                new MediaNetworkGuard(true), objectMapper);
        JsonNode def = objectMapper.readTree("""
                {
                  "inputs": {
                    "referenceInputs": {
                      "images": { "enabled": true, "minCount": 1, "maxCount": 1 }
                    }
                  }
                }
                """);
        JsonNode payload = objectMapper.readTree("""
                { "images": [{ "path": "refs/local-only.png", "mimeType": "image/png" }] }
                """);

        BusinessException missing = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(def, payload, (pathText, maxBytes) -> null));
        assertEquals(404, missing.getStatus());
        BusinessException noResolver = assertThrows(BusinessException.class,
                () -> uploader.validateOnly(def, payload, null));
        assertEquals(403, noResolver.getStatus());
    }
}
