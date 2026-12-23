package com.toonflow.server.media.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.media.service.ComfyUiInstanceService.ResolvedComfyUiInstance;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferenceItem;
import com.toonflow.server.media.service.ComfyUiWorkflowCompiler.UploadedReferences;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * ComfyUI 多参考素材授权校验与上传助手。
 * 严格经由 PathSandbox 校验项目内路径（杜绝路径穿越与跨项目读取），
 * 验证文件魔数、体积与可选时长上限后，通过 POST /upload/image 上传至目标 ComfyUI 实例。
 */
@Component
public class ComfyUiReferenceAssetUploader {

    /**
     * 逻辑工作区参考素材解析器：由上层按用户与项目授权从逻辑文件层读取字节。
     * 返回 null 表示逻辑工作区未命中，允许回退到旧本地工作区目录读取（兼容旧数据）。
     */
    @FunctionalInterface
    public interface ReferenceResolver {
        ResolvedReference read(String pathText, long maxBytes) throws IOException;
    }

    /** 解析后的参考素材字节与原始文件名。 */
    public record ResolvedReference(byte[] bytes, String fileName) {}

    private static final long MAX_IMAGE_UPLOAD_BYTES = 20L * 1024 * 1024;
    private static final long MAX_MEDIA_UPLOAD_BYTES = 100L * 1024 * 1024;
    private static final Duration UPLOAD_TIMEOUT = Duration.ofMinutes(2);

    private final PathSandbox pathSandbox;
    private final ObjectMapper objectMapper;
    private final ComfyUiHttpSupport httpSupport;

    public ComfyUiReferenceAssetUploader(
            PathSandbox pathSandbox,
            MediaNetworkGuard networkGuard,
            ObjectMapper objectMapper) {
        this(pathSandbox, objectMapper, new ComfyUiHttpSupport(networkGuard));
    }

    @Autowired
    public ComfyUiReferenceAssetUploader(
            PathSandbox pathSandbox,
            ObjectMapper objectMapper,
            ComfyUiHttpSupport httpSupport) {
        this.pathSandbox = pathSandbox;
        this.objectMapper = objectMapper;
        this.httpSupport = httpSupport;
    }

    /**
     * 仅执行参考素材声明、授权路径、魔数与时长预校验（不发起任何网络上传），供任务入队前快速失败。
     */
    public void validateOnly(JsonNode definition, JsonNode requestPayload, Path workspaceRoot) {
        validateOnly(definition, requestPayload, workspaceRoot, null);
    }

    /** 仅校验：路径优先从逻辑工作区解析（resolver 可为 null，仅兼容旧本地目录）。 */
    public void validateOnly(JsonNode definition, JsonNode requestPayload, Path workspaceRoot,
            ReferenceResolver resolver) {
        prepareAll(definition, requestPayload, workspaceRoot, resolver);
    }

    /**
     * 校验参考素材声明与授权路径，验证魔数/时长后逐一上传到 ComfyUI 并返回远端文件名集合。
     */
    public UploadedReferences uploadAll(
            ResolvedComfyUiInstance instance,
            JsonNode definition,
            JsonNode requestPayload,
            Path workspaceRoot) {
        return uploadAll(instance, definition, requestPayload, workspaceRoot, null);
    }

    /** 校验并上传：路径优先从逻辑工作区解析（resolver 可为 null，仅兼容旧本地目录）。 */
    public UploadedReferences uploadAll(
            ResolvedComfyUiInstance instance,
            JsonNode definition,
            JsonNode requestPayload,
            Path workspaceRoot,
            ReferenceResolver resolver) {
        PreparedBatch batch = prepareAll(definition, requestPayload, workspaceRoot, resolver);
        if (batch == null) {
            return UploadedReferences.empty();
        }

        // 4. 全部通过后执行 ComfyUI /upload/image 上传
        HttpClient client = httpSupport.selectClient(instance);

        UploadedReferenceItem uploadedFirst = batch.firstFrame() == null
                ? null : uploadSingle(client, instance, batch.firstFrame());
        UploadedReferenceItem uploadedLast = batch.lastFrame() == null
                ? null : uploadSingle(client, instance, batch.lastFrame());
        List<UploadedReferenceItem> uploadedImages = uploadList(client, instance, batch.images());
        List<UploadedReferenceItem> uploadedVideos = uploadList(client, instance, batch.videos());
        List<UploadedReferenceItem> uploadedAudios = uploadList(client, instance, batch.audios());

        return new UploadedReferences(uploadedFirst, uploadedLast, uploadedImages, uploadedVideos, uploadedAudios);
    }

    private PreparedBatch prepareAll(JsonNode definition, JsonNode requestPayload, Path workspaceRoot,
            ReferenceResolver resolver) {
        JsonNode payload = requestPayload == null || !requestPayload.isObject()
                ? objectMapper.createObjectNode()
                : requestPayload;
        JsonNode refInputsSpec = definition == null ? null : definition.path("inputs").path("referenceInputs");

        // 1. 先按符号占位执行槽位数量与组合约束校验，早失败不触发磁盘或网络 I/O
        UploadedReferences symbolic = ComfyUiWorkflowCompiler.extractSymbolicReferences(refInputsSpec, payload);
        ComfyUiWorkflowCompiler.validateReferenceConstraints(refInputsSpec, symbolic);
        if (symbolic.totalCount() == 0) {
            return null;
        }

        // 2. 提取原始节点并解析回退语义（firstFrame.fallbackFromImages）
        JsonNode firstFrameNode = payload.get("firstFrame");
        JsonNode lastFrameNode = payload.get("lastFrame");
        List<JsonNode> imageNodes = extractObjectArray(payload.get("images"));
        List<JsonNode> videoNodes = extractObjectArray(payload.get("videos"));
        List<JsonNode> audioNodes = extractObjectArray(payload.get("audios"));

        if (isNullOrMissing(firstFrameNode)
                && imageNodes.size() == 1
                && refInputsSpec != null && refInputsSpec.isObject()
                && refInputsSpec.path("firstFrame").path("enabled").asBoolean(false)
                && refInputsSpec.path("firstFrame").path("fallbackFromImages").asBoolean(false)
                && !refInputsSpec.path("images").path("enabled").asBoolean(false)) {
            firstFrameNode = imageNodes.get(0);
            imageNodes = List.of();
        }

        // 3. 在发起任何上传请求前，全部完成 PathSandbox 授权读取、魔数检测与时长校验
        PreparedAsset preparedFirstFrame = isNullOrMissing(firstFrameNode)
                ? null
                : prepareSingleAsset("firstFrame", "image", firstFrameNode,
                        refInputsSpec == null ? null : refInputsSpec.get("firstFrame"), workspaceRoot, resolver);
        PreparedAsset preparedLastFrame = isNullOrMissing(lastFrameNode)
                ? null
                : prepareSingleAsset("lastFrame", "image", lastFrameNode,
                        refInputsSpec == null ? null : refInputsSpec.get("lastFrame"), workspaceRoot, resolver);
        List<PreparedAsset> preparedImages = prepareListAssets("images", "image", imageNodes,
                refInputsSpec == null ? null : refInputsSpec.get("images"), workspaceRoot, resolver);
        List<PreparedAsset> preparedVideos = prepareListAssets("videos", "video", videoNodes,
                refInputsSpec == null ? null : refInputsSpec.get("videos"), workspaceRoot, resolver);
        List<PreparedAsset> preparedAudios = prepareListAssets("audios", "audio", audioNodes,
                refInputsSpec == null ? null : refInputsSpec.get("audios"), workspaceRoot, resolver);

        return new PreparedBatch(preparedFirstFrame, preparedLastFrame, preparedImages, preparedVideos, preparedAudios);
    }

    private List<PreparedAsset> prepareListAssets(
            String slot,
            String expectedCategory,
            List<JsonNode> nodes,
            JsonNode slotSpec,
            Path workspaceRoot,
            ReferenceResolver resolver) {
        if (nodes.isEmpty()) {
            return List.of();
        }
        List<PreparedAsset> list = new ArrayList<>(nodes.size());
        double totalDuration = 0.0;
        boolean hasTotalCap = slotSpec != null && slotSpec.has("maxTotalDurationSec")
                && slotSpec.get("maxTotalDurationSec").isNumber();
        double maxTotalDuration = hasTotalCap ? slotSpec.get("maxTotalDurationSec").asDouble() : Double.MAX_VALUE;

        for (JsonNode item : nodes) {
            PreparedAsset asset = prepareSingleAsset(slot, expectedCategory, item, slotSpec, workspaceRoot, resolver);
            if (asset.durationSec() != null) {
                totalDuration += asset.durationSec();
            }
            list.add(asset);
        }
        if (hasTotalCap && totalDuration > maxTotalDuration) {
            throw new BusinessException(400,
                    slotLabel(slot) + "总时长（" + formatSec(totalDuration) + " 秒）超过上限（" + formatSec(maxTotalDuration) + " 秒）",
                    null);
        }
        return list;
    }

    private PreparedAsset prepareSingleAsset(
            String slot,
            String expectedCategory,
            JsonNode item,
            JsonNode slotSpec,
            Path workspaceRoot,
            ReferenceResolver resolver) {
        long maxBytes = "image".equals(expectedCategory) ? MAX_IMAGE_UPLOAD_BYTES : MAX_MEDIA_UPLOAD_BYTES;
        byte[] bytes;
        String fileName;
        String transcript = ComfyUiWorkflowCompiler.extractTranscript(item);

        String pathText = item.isTextual() ? item.textValue().trim() : item.path("path").asText("").trim();
        String dataUrl = item.isObject() ? item.path("dataUrl").asText("").trim() : "";

        if (!pathText.isEmpty()) {
            ResolvedReference resolvedReference = resolver == null ? null : resolveLogical(resolver, pathText, maxBytes, slot);
            if (resolvedReference != null) {
                bytes = resolvedReference.bytes();
                fileName = resolvedReference.fileName();
            } else {
                if (workspaceRoot == null) {
                    throw new BusinessException(403, "使用项目参考素材时必须提供已授权的项目目录", null);
                }
                try {
                    Path resolved = pathSandbox.resolve(workspaceRoot, pathText);
                    if (!Files.exists(resolved) || !Files.isRegularFile(resolved)) {
                        throw new BusinessException(404, slotLabel(slot) + "文件不存在：" + pathText, null);
                    }
                    long size = Files.size(resolved);
                    if (size <= 0) {
                        throw new BusinessException(400, slotLabel(slot) + "文件为空", null);
                    }
                    if (size > maxBytes) {
                        throw new BusinessException(413, slotLabel(slot) + "文件超过体积上限", null);
                    }
                    bytes = Files.readAllBytes(resolved);
                    fileName = resolved.getFileName().toString();
                } catch (BusinessException ex) {
                    throw ex;
                } catch (IOException ex) {
                    throw new BusinessException(500, "读取" + slotLabel(slot) + "文件失败", null);
                }
            }
        } else if (!dataUrl.isEmpty()) {
            DecodedDataUrl decoded = decodeDataUrl(dataUrl, maxBytes, slot);
            bytes = decoded.bytes();
            fileName = slot + "_" + UUID.randomUUID().toString().substring(0, 8) + decoded.extension();
        } else {
            throw new BusinessException(400, slotLabel(slot) + "缺少有效的文件路径", null);
        }

        String detectedMime = detectMediaMime(bytes, expectedCategory);
        if (detectedMime == null) {
            throw new BusinessException(400, slotLabel(slot) + "文件格式不受支持或文件内容已损坏", null);
        }

        Set<String> allowedMimes = extractAllowedMimes(slotSpec);
        if (!allowedMimes.isEmpty() && !mimeMatchesAllowed(detectedMime, allowedMimes)) {
            throw new BusinessException(400,
                    slotLabel(slot) + "格式「" + detectedMime + "」不受当前工作流允许", null);
        }

        Double durationSec = null;
        boolean needsDuration = slotSpec != null && (slotSpec.has("minDurationSec")
                || slotSpec.has("maxDurationSec")
                || slotSpec.has("maxTotalDurationSec"));
        if (needsDuration) {
            durationSec = parseDurationSeconds(bytes, detectedMime);
            if (durationSec == null) {
                throw new BusinessException(400, "无法解析" + slotLabel(slot) + "的媒体时长，请提供标准封装格式", null);
            }
            if (slotSpec.has("minDurationSec") && slotSpec.get("minDurationSec").isNumber()) {
                double minSec = slotSpec.get("minDurationSec").asDouble();
                if (durationSec < minSec) {
                    throw new BusinessException(400,
                            slotLabel(slot) + "时长（" + formatSec(durationSec) + " 秒）短于最小时长限制（" + formatSec(minSec) + " 秒）",
                            null);
                }
            }
            if (slotSpec.has("maxDurationSec") && slotSpec.get("maxDurationSec").isNumber()) {
                double maxSec = slotSpec.get("maxDurationSec").asDouble();
                if (durationSec > maxSec) {
                    throw new BusinessException(400,
                            slotLabel(slot) + "时长（" + formatSec(durationSec) + " 秒）超过最大时长限制（" + formatSec(maxSec) + " 秒）",
                            null);
                }
            }
        }

        String uniqueFileName = "toonflow_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8)
                + "_" + sanitizeFileName(fileName);
        return new PreparedAsset(uniqueFileName, detectedMime, bytes, transcript, durationSec);
    }

    /** 从逻辑工作区解析参考素材；未命中返回 null 由调用方回退旧本地目录，其余错误原样抛出。 */
    private ResolvedReference resolveLogical(ReferenceResolver resolver, String pathText, long maxBytes, String slot) {
        try {
            ResolvedReference reference = resolver.read(pathText, maxBytes);
            if (reference == null) {
                return null;
            }
            if (reference.bytes() == null || reference.bytes().length == 0) {
                throw new BusinessException(400, slotLabel(slot) + "文件为空", null);
            }
            if (reference.bytes().length > maxBytes) {
                throw new BusinessException(413, slotLabel(slot) + "文件超过体积上限", null);
            }
            return reference;
        } catch (BusinessException ex) {
            throw ex;
        } catch (IOException ex) {
            throw new BusinessException(500, "读取" + slotLabel(slot) + "文件失败", null);
        }
    }

    private List<UploadedReferenceItem> uploadList(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            List<PreparedAsset> assets) {
        if (assets.isEmpty()) {
            return List.of();
        }
        List<UploadedReferenceItem> out = new ArrayList<>(assets.size());
        for (PreparedAsset asset : assets) {
            out.add(uploadSingle(client, instance, asset));
        }
        return out;
    }

    private UploadedReferenceItem uploadSingle(
            HttpClient client,
            ResolvedComfyUiInstance instance,
            PreparedAsset asset) {
        String boundary = "----TakeOneBoundary" + UUID.randomUUID().toString().replace("-", "");
        byte[] multipartBody = buildMultipartPayload(boundary, asset);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(instance.endpointUrl() + "/upload/image"))
                .timeout(UPLOAD_TIMEOUT)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(multipartBody));
        ComfyUiHttpSupport.applyAuthHeaders(builder, instance.authHeaders());
        try {
            HttpResponse<byte[]> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                throw new BusinessException(502, "ComfyUI 实例认证失败（HTTP " + status + "），无法上传参考素材", null);
            }
            if (status >= 300 && status < 400) {
                throw new BusinessException(502, "ComfyUI /upload/image 返回重定向（HTTP " + status + "），已拒绝跟随跳转", null);
            }
            if (status < 200 || status >= 300) {
                String body = sanitize(new String(resp.body(), StandardCharsets.UTF_8), instance.secretValues());
                throw new BusinessException(502, "上传参考素材至 ComfyUI 失败（HTTP " + status + "）：" + truncate(body, 200), null);
            }
            JsonNode tree = objectMapper.readTree(resp.body());
            String name = tree == null ? "" : tree.path("name").asText("").trim();
            if (name.isEmpty()) {
                throw new BusinessException(502, "ComfyUI /upload/image 未返回有效文件名", null);
            }
            String subfolder = tree.path("subfolder").asText("").trim().replace('\\', '/').replaceAll("^/+|/+$", "");
            String remoteName = subfolder.isEmpty() ? name : (subfolder + "/" + name);
            return new UploadedReferenceItem(remoteName, asset.transcript(), asset.mimeType(), asset.durationSec());
        } catch (BusinessException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BusinessException(499, "上传参考素材已取消", null);
        } catch (IOException ex) {
            throw new BusinessException(502, "上传参考素材至 ComfyUI 网络异常", null);
        }
    }

    private static byte[] buildMultipartPayload(String boundary, PreparedAsset asset) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(asset.bytes().length + 512);
        String headerPart = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"" + asset.fileName() + "\"\r\n"
                + "Content-Type: " + asset.mimeType() + "\r\n\r\n";
        out.writeBytes(headerPart.getBytes(StandardCharsets.UTF_8));
        out.writeBytes(asset.bytes());
        String tailParts = "\r\n--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"type\"\r\n\r\n"
                + "input\r\n"
                + "--" + boundary + "--\r\n";
        out.writeBytes(tailParts.getBytes(StandardCharsets.UTF_8));
        return out.toByteArray();
    }

    /** 魔数检测（图片 / 视频 / 音频），可被执行服务复用做输出校验。 */
    public static String detectMediaMime(byte[] bytes, String expectedCategory) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        return switch (expectedCategory) {
            case "image" -> detectImageMime(bytes);
            case "video" -> detectVideoMime(bytes);
            case "audio" -> detectAudioMime(bytes);
            default -> null;
        };
    }

    public static String detectImageMime(byte[] bytes) {
        if (bytes.length >= 8
                && (bytes[0] & 0xFF) == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
                && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A) {
            return "image/png";
        }
        if (bytes.length >= 3
                && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF) {
            return "image/jpeg";
        }
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P') {
            return "image/webp";
        }
        if (bytes.length >= 6
                && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
                && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') {
            return "image/gif";
        }
        if (bytes.length >= 2 && bytes[0] == 'B' && bytes[1] == 'M') {
            return "image/bmp";
        }
        return null;
    }

    public static String detectVideoMime(byte[] bytes) {
        if (bytes.length >= 12
                && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') {
            String brand = new String(bytes, 8, 4, StandardCharsets.US_ASCII);
            if ("qt  ".equals(brand)) {
                return "video/quicktime";
            }
            return "video/mp4";
        }
        if (bytes.length >= 4
                && (bytes[0] & 0xFF) == 0x1A && (bytes[1] & 0xFF) == 0x45
                && (bytes[2] & 0xFF) == 0xDF && (bytes[3] & 0xFF) == 0xA3) {
            return "video/webm";
        }
        if (bytes.length >= 6
                && bytes[0] == 'G' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == '8'
                && (bytes[4] == '7' || bytes[4] == '9') && bytes[5] == 'a') {
            return "image/gif";
        }
        return null;
    }

    public static String detectAudioMime(byte[] bytes) {
        if (bytes.length >= 12
                && bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                && bytes[8] == 'W' && bytes[9] == 'A' && bytes[10] == 'V' && bytes[11] == 'E') {
            return "audio/wav";
        }
        if (bytes.length >= 4
                && bytes[0] == 'f' && bytes[1] == 'L' && bytes[2] == 'a' && bytes[3] == 'C') {
            return "audio/flac";
        }
        if (bytes.length >= 4
                && bytes[0] == 'O' && bytes[1] == 'g' && bytes[2] == 'g' && bytes[3] == 'S') {
            return "audio/ogg";
        }
        if (bytes.length >= 3 && bytes[0] == 'I' && bytes[1] == 'D' && bytes[2] == '3') {
            return "audio/mpeg";
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xE0) == 0xE0) {
            return "audio/mpeg";
        }
        if (bytes.length >= 12
                && bytes[4] == 'f' && bytes[5] == 't' && bytes[6] == 'y' && bytes[7] == 'p') {
            return "audio/mp4";
        }
        return null;
    }

    public static Double parseDurationSeconds(byte[] bytes, String mimeType) {
        if ("audio/wav".equals(mimeType) || "audio/x-wav".equals(mimeType)) {
            return parseWavDurationSeconds(bytes);
        }
        if ("video/mp4".equals(mimeType) || "video/quicktime".equals(mimeType) || "audio/mp4".equals(mimeType)) {
            return parseMp4DurationSeconds(bytes);
        }
        return null;
    }

    private static Double parseWavDurationSeconds(byte[] bytes) {
        if (bytes.length < 44) {
            return null;
        }
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int offset = 12;
        int byteRate = 0;
        long dataSize = -1;
        while (offset + 8 <= bytes.length) {
            String chunkId = new String(bytes, offset, 4, StandardCharsets.US_ASCII);
            long chunkSize = Integer.toUnsignedLong(buf.getInt(offset + 4));
            int bodyStart = offset + 8;
            if ("fmt ".equals(chunkId) && bodyStart + 12 <= bytes.length) {
                byteRate = buf.getInt(bodyStart + 8);
            } else if ("data".equals(chunkId)) {
                dataSize = Math.min(chunkSize, bytes.length - bodyStart);
                break;
            }
            long next = bodyStart + chunkSize + (chunkSize & 1L);
            if (next <= offset || next > bytes.length) {
                break;
            }
            offset = (int) next;
        }
        if (byteRate <= 0 || dataSize <= 0) {
            return null;
        }
        return (double) dataSize / byteRate;
    }

    private static Double parseMp4DurationSeconds(byte[] bytes) {
        return findMvhdDuration(bytes, 0, bytes.length);
    }

    private static Double findMvhdDuration(byte[] bytes, int start, int end) {
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
        int pos = start;
        while (pos + 8 <= end) {
            long boxSize = Integer.toUnsignedLong(buf.getInt(pos));
            String boxType = new String(bytes, pos + 4, 4, StandardCharsets.US_ASCII);
            int headerLen = 8;
            if (boxSize == 1 && pos + 16 <= end) {
                boxSize = buf.getLong(pos + 8);
                headerLen = 16;
            } else if (boxSize == 0) {
                boxSize = end - pos;
            }
            if (boxSize < headerLen || pos + boxSize > end) {
                break;
            }
            int bodyStart = pos + headerLen;
            int bodyEnd = (int) (pos + boxSize);
            if ("moov".equals(boxType)) {
                Double found = findMvhdDuration(bytes, bodyStart, bodyEnd);
                if (found != null) {
                    return found;
                }
            } else if ("mvhd".equals(boxType) && bodyStart + 4 <= bodyEnd) {
                int version = bytes[bodyStart] & 0xFF;
                if (version == 0 && bodyStart + 20 <= bodyEnd) {
                    long timescale = Integer.toUnsignedLong(buf.getInt(bodyStart + 12));
                    long duration = Integer.toUnsignedLong(buf.getInt(bodyStart + 16));
                    if (timescale > 0) {
                        return (double) duration / timescale;
                    }
                } else if (version == 1 && bodyStart + 32 <= bodyEnd) {
                    long timescale = Integer.toUnsignedLong(buf.getInt(bodyStart + 20));
                    long duration = buf.getLong(bodyStart + 24);
                    if (timescale > 0 && duration >= 0) {
                        return (double) duration / timescale;
                    }
                }
            }
            pos = bodyEnd;
        }
        return null;
    }

    private static DecodedDataUrl decodeDataUrl(String dataUrl, long maxBytes, String slot) {
        int comma = dataUrl.indexOf(',');
        if (!dataUrl.startsWith("data:") || comma <= 5) {
            throw new BusinessException(400, slotLabel(slot) + "数据 URL 格式无效", null);
        }
        String header = dataUrl.substring(5, comma);
        if (!header.endsWith(";base64")) {
            throw new BusinessException(400, slotLabel(slot) + "仅支持 base64 编码的 data URL", null);
        }
        String mime = header.substring(0, header.length() - ";base64".length()).trim().toLowerCase(Locale.ROOT);
        String encoded = dataUrl.substring(comma + 1).trim();
        if (encoded.isEmpty()) {
            throw new BusinessException(400, slotLabel(slot) + "文件内容为空", null);
        }
        // 在 Base64 解码分配内存前预检编码长度上限，防止超大载荷触发 JVM 堆溢出
        long maxEncodedLength = ((maxBytes + 2L) / 3L) * 4L;
        if (encoded.length() > maxEncodedLength) {
            throw new BusinessException(413, slotLabel(slot) + "文件超过体积上限", null);
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, slotLabel(slot) + " base64 内容无效", null);
        }
        if (bytes.length == 0) {
            throw new BusinessException(400, slotLabel(slot) + "文件内容为空", null);
        }
        if (bytes.length > maxBytes) {
            throw new BusinessException(413, slotLabel(slot) + "文件超过体积上限", null);
        }
        String ext = switch (mime) {
            case "image/jpeg" -> ".jpg";
            case "image/webp" -> ".webp";
            case "video/mp4" -> ".mp4";
            case "audio/wav", "audio/x-wav" -> ".wav";
            case "audio/flac" -> ".flac";
            case "audio/mpeg" -> ".mp3";
            case "audio/ogg" -> ".ogg";
            default -> ".png";
        };
        return new DecodedDataUrl(bytes, ext);
    }

    private static List<JsonNode> extractObjectArray(JsonNode node) {
        if (node == null || !node.isArray() || node.isEmpty()) {
            return List.of();
        }
        List<JsonNode> list = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (item != null && !item.isNull()) {
                list.add(item);
            }
        }
        return list;
    }

    private static Set<String> extractAllowedMimes(JsonNode slotSpec) {
        if (slotSpec == null || !slotSpec.isObject()) {
            return Set.of();
        }
        JsonNode arr = slotSpec.get("acceptMimeTypes");
        if (arr == null || !arr.isArray() || arr.isEmpty()) {
            return Set.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (JsonNode n : arr) {
            String t = n.asText("").trim().toLowerCase(Locale.ROOT);
            if (!t.isEmpty()) {
                set.add(t);
            }
        }
        return set;
    }

    private static boolean mimeMatchesAllowed(String detected, Set<String> allowed) {
        if (allowed.contains(detected)) {
            return true;
        }
        if ("audio/wav".equals(detected) && allowed.contains("audio/x-wav")) {
            return true;
        }
        return false;
    }

    private static boolean isNullOrMissing(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode();
    }

    private static String sanitizeFileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "asset.bin";
        }
        return raw.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private static String slotLabel(String slot) {
        return switch (slot) {
            case "firstFrame" -> "首帧图片";
            case "lastFrame" -> "尾帧图片";
            case "images" -> "参考图";
            case "videos" -> "参考视频";
            case "audios" -> "参考音频";
            default -> "参考素材";
        };
    }

    private static String formatSec(double sec) {
        return String.format(Locale.ROOT, "%.2f", sec);
    }

    private static String sanitize(String message, Set<String> secretValues) {
        return ComfyUiHttpSupport.sanitize(message, secretValues);
    }

    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...";
    }

    private record PreparedBatch(
            PreparedAsset firstFrame,
            PreparedAsset lastFrame,
            List<PreparedAsset> images,
            List<PreparedAsset> videos,
            List<PreparedAsset> audios) {
    }

    private record PreparedAsset(
            String fileName,
            String mimeType,
            byte[] bytes,
            String transcript,
            Double durationSec) {
    }

    private record DecodedDataUrl(byte[] bytes, String extension) {
    }
}
