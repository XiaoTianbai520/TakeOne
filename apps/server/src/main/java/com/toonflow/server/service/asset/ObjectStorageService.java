package com.toonflow.server.service.asset;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.StorageObject;
import com.toonflow.server.mapper.StorageObjectMapper;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.imageio.ImageIO;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpRange;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 受管对象存储服务（Spec §3）：
 * - 按 ${TOONFLOW_DATA_DIR}/objects/<sha256[0..1]>/<sha256[2..3]>/<sha256> 原子落盘
 * - 基于 SHA-256 去重并原子维护 ref_count
 * - 支持 HTTP Range (206) 与 ETag (304) 流式读取
 */
@Service
public class ObjectStorageService {
    private static final Logger LOG = LoggerFactory.getLogger(ObjectStorageService.class);
    private static final int HEADER_SAMPLE_BYTES = 128;
    private static final long DEFAULT_RANGE_CHUNK = 2L * 1024 * 1024;

    private final StorageObjectMapper objectMapper;
    private final Path objectsRoot;
    private final long maxImageBytes;
    private final long maxMediaBytes;

    public ObjectStorageService(StorageObjectMapper objectMapper,
            @Value("${toonflow.data-dir}") String dataDirectory,
            @Value("${toonflow.assets.max-image-bytes:52428800}") long maxImageBytes,
            @Value("${toonflow.assets.max-media-bytes:524288000}") long maxMediaBytes) {
        this.objectMapper = objectMapper;
        this.objectsRoot = Path.of(dataDirectory).toAbsolutePath().normalize().resolve("objects");
        this.maxImageBytes = Math.max(1L, maxImageBytes);
        this.maxMediaBytes = Math.max(1L, maxMediaBytes);
    }

    public long limitFor(String mediaType) {
        return "image".equals(mediaType) ? maxImageBytes : maxMediaBytes;
    }

    public Path objectsRoot() {
        return objectsRoot;
    }

    public record StoredResult(StorageObject object, String mediaType) {
    }

    /** 校验并存储上传的 MultipartFile，基于 SHA-256 去重并递增 ref_count。 */
    public StoredResult storeUpload(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new BusinessException(400, "上传文件不能为空", null);
        }
        MediaFormatDetector.DetectedFormat declared = MediaFormatDetector.validateExtension(file.getOriginalFilename());
        long maxBytes = limitFor(declared.mediaType());
        long declaredSize = file.getSize();
        if (declaredSize > maxBytes) {
            throw payloadTooLarge(declared.mediaType(), maxBytes);
        }
        try (InputStream input = file.getInputStream()) {
            return storeStream(input, declared);
        }
    }

    /** 校验并存储字节流，供上传与 M2 AI/FFmpeg 自动入库复用。 */
    public StoredResult storeStream(InputStream input, MediaFormatDetector.DetectedFormat declared) throws IOException {
        long maxBytes = limitFor(declared.mediaType());
        Path tmpDir = objectsRoot.resolve(".tmp");
        Files.createDirectories(tmpDir);
        Path tempFile = Files.createTempFile(tmpDir, "upload-", ".part");
        byte[] header = new byte[HEADER_SAMPLE_BYTES];
        int headerLen = 0;
        long totalBytes = 0;
        MessageDigest digest = sha256Digest();
        try {
            try (OutputStream output = Files.newOutputStream(tempFile)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = input.read(buffer)) != -1) {
                    totalBytes += read;
                    if (totalBytes > maxBytes) {
                        throw payloadTooLarge(declared.mediaType(), maxBytes);
                    }
                    if (headerLen < HEADER_SAMPLE_BYTES) {
                        int copy = Math.min(read, HEADER_SAMPLE_BYTES - headerLen);
                        System.arraycopy(buffer, 0, header, headerLen, copy);
                        headerLen += copy;
                    }
                    digest.update(buffer, 0, read);
                    output.write(buffer, 0, read);
                }
            }
            if (totalBytes <= 0) {
                throw new BusinessException(400, "上传文件不能为空", null);
            }
            MediaFormatDetector.validateMagicBytes(declared, header, headerLen);

            String sha256 = HexFormat.of().formatHex(digest.digest());
            String storageKey = sha256.substring(0, 2) + "/" + sha256.substring(2, 4) + "/" + sha256;

            StorageObject existing = findBySha256(sha256);
            if (existing != null) {
                // 确保物理文件存在（防御历史手动清理）
                Path target = resolveObjectPath(existing.getStorageKey());
                if (!Files.isRegularFile(target)) {
                    moveAtomically(tempFile, target);
                } else {
                    Files.deleteIfExists(tempFile);
                }
                objectMapper.incrementRefCount(existing.getId());
                existing.setRefCount((existing.getRefCount() == null ? 0 : existing.getRefCount()) + 1);
                return new StoredResult(existing, declared.mediaType());
            }

            Integer width = null;
            Integer height = null;
            if ("image".equals(declared.mediaType())) {
                int[] dims = probeImageDimensions(tempFile);
                if (dims != null) {
                    width = dims[0];
                    height = dims[1];
                }
            }

            Path target = resolveObjectPath(storageKey);
            moveAtomically(tempFile, target);

            StorageObject created = new StorageObject();
            created.setId(UUID.randomUUID().toString());
            created.setContentSha256(sha256);
            created.setStorageKey(storageKey);
            created.setMimeType(declared.mimeType());
            created.setExtension(declared.extension());
            created.setByteSize(totalBytes);
            created.setWidth(width);
            created.setHeight(height);
            created.setRefCount(1);
            created.setCreatedAt(OffsetDateTime.now());
            try {
                objectMapper.insert(created);
                return new StoredResult(created, declared.mediaType());
            } catch (DuplicateKeyException conflict) {
                // 并发上传相同内容：回查并原子递增 ref_count
                StorageObject raced = findBySha256(sha256);
                if (raced == null) {
                    throw conflict;
                }
                objectMapper.incrementRefCount(raced.getId());
                raced.setRefCount((raced.getRefCount() == null ? 0 : raced.getRefCount()) + 1);
                return new StoredResult(raced, declared.mediaType());
            }
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(tempFile);
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        }
    }

    public void incrementRef(String objectId) {
        objectMapper.incrementRefCount(objectId);
    }

    /**
     * 递减引用计数；若归零则删除 storage_object 记录并在事务提交后异步清理物理文件。
     */
    public void decrementAndCleanup(String objectId) {
        StorageObject obj = objectMapper.selectById(objectId);
        if (obj == null) {
            return;
        }
        objectMapper.decrementRefCount(objectId);
        int deleted = objectMapper.deleteIfUnreferenced(objectId);
        if (deleted > 0) {
            schedulePhysicalDelete(obj.getStorageKey(), obj.getThumbnailKey());
        }
    }

    public Path resolveObjectPath(String storageKey) {
        Path resolved = objectsRoot.resolve(storageKey).normalize();
        if (!resolved.startsWith(objectsRoot)) {
            throw new BusinessException(400, "对象存储键无效", null);
        }
        return resolved;
    }

    /**
     * 构造支持 ETag (304) 与 HTTP Range (206 / 416) 的媒体流响应。
     */
    public ResponseEntity<StreamingResponseBody> streamObject(StorageObject object, boolean thumbnail,
            String rangeHeader, String ifNoneMatch, boolean deletedInTrash) throws IOException {
        String key = (thumbnail && object.getThumbnailKey() != null && !object.getThumbnailKey().isBlank())
                ? object.getThumbnailKey()
                : object.getStorageKey();
        Path file = resolveObjectPath(key);
        if (!Files.isRegularFile(file)) {
            throw new BusinessException(404, "资产内容不存在", Map.of("code", "ENOENT"));
        }
        String etag = "\"" + object.getContentSha256() + (thumbnail && !key.equals(object.getStorageKey()) ? "-thumb" : "") + "\"";
        HttpHeaders common = new HttpHeaders();
        common.setETag(etag);
        common.set(HttpHeaders.CACHE_CONTROL, "private, max-age=3600");
        common.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        if (deletedInTrash) {
            common.set("X-TakeOne-Asset-Deleted", "true");
        }

        if (ifNoneMatch != null && matchesEtag(ifNoneMatch, etag)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).headers(common).build();
        }

        long contentLength = Files.size(file);
        MediaType mediaType = parseMediaType(
                thumbnail && !key.equals(object.getStorageKey()) ? "image/webp" : object.getMimeType());

        if (rangeHeader == null || rangeHeader.isBlank()) {
            return ResponseEntity.ok()
                    .headers(common)
                    .contentType(mediaType)
                    .contentLength(contentLength)
                    .body(streamSlice(file, 0, contentLength));
        }

        List<HttpRange> ranges;
        try {
            ranges = HttpRange.parseRanges(rangeHeader);
        } catch (IllegalArgumentException invalid) {
            common.set(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength);
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).headers(common).build();
        }
        if (ranges.isEmpty()) {
            return ResponseEntity.ok()
                    .headers(common)
                    .contentType(mediaType)
                    .contentLength(contentLength)
                    .body(streamSlice(file, 0, contentLength));
        }
        HttpRange range = ranges.get(0);
        long start = range.getRangeStart(contentLength);
        long end = range.getRangeEnd(contentLength);
        if (start >= contentLength || start < 0 || end < start) {
            common.set(HttpHeaders.CONTENT_RANGE, "bytes */" + contentLength);
            return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).headers(common).build();
        }
        long length = Math.min(end - start + 1, contentLength - start);
        if (!rangeHeader.contains("-") || rangeHeader.trim().endsWith("-")) {
            // 开放尾部请求（如 bytes=0-）：按 2MB 分片流式返回，避免大视频一次性拉满缓冲
            length = Math.min(length, DEFAULT_RANGE_CHUNK);
        }
        long actualEnd = start + length - 1;
        common.set(HttpHeaders.CONTENT_RANGE, "bytes " + start + "-" + actualEnd + "/" + contentLength);
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT)
                .headers(common)
                .contentType(mediaType)
                .contentLength(length)
                .body(streamSlice(file, start, length));
    }

    private static StreamingResponseBody streamSlice(Path file, long start, long length) {
        return outputStream -> {
            try (InputStream in = Files.newInputStream(file)) {
                if (start > 0) {
                    in.skipNBytes(start);
                }
                byte[] buffer = new byte[64 * 1024];
                long remaining = length;
                while (remaining > 0) {
                    int read = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
                    if (read == -1) {
                        break;
                    }
                    outputStream.write(buffer, 0, read);
                    remaining -= read;
                }
            }
        };
    }

    private StorageObject findBySha256(String sha256) {
        return objectMapper.selectOne(Wrappers.<StorageObject>lambdaQuery()
                .eq(StorageObject::getContentSha256, sha256));
    }

    private void moveAtomically(Path source, Path target) throws IOException {
        Files.createDirectories(target.getParent());
        // 先在目标同目录创建临时文件，确保 ATOMIC_MOVE 位于同一挂载点
        Path staging = Files.createTempFile(target.getParent(), ".stage-", ".tmp");
        try {
            Files.move(source, staging, StandardCopyOption.REPLACE_EXISTING);
            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(staging, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            try {
                Files.deleteIfExists(staging);
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        }
    }

    private void schedulePhysicalDelete(String storageKey, String thumbnailKey) {
        Runnable task = () -> CompletableFuture.runAsync(() -> {
            deleteQuietly(storageKey);
            if (thumbnailKey != null && !thumbnailKey.isBlank()) {
                deleteQuietly(thumbnailKey);
            }
        });
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private void deleteQuietly(String key) {
        try {
            Files.deleteIfExists(resolveObjectPath(key));
        } catch (IOException exception) {
            LOG.warn("event=object_physical_delete_failed key={} errorType={}", key, exception.getClass().getSimpleName());
        }
    }

    private int[] probeImageDimensions(Path file) {
        try {
            BufferedImage image = ImageIO.read(file.toFile());
            if (image != null && image.getWidth() > 0 && image.getHeight() > 0) {
                return new int[] {image.getWidth(), image.getHeight()};
            }
        } catch (IOException | RuntimeException ignored) {
            // 部分格式（如 avif/webp）JDK 默认无 ImageIO 插件，忽略宽高探测
        }
        return null;
    }

    private static boolean matchesEtag(String ifNoneMatch, String etag) {
        for (String token : ifNoneMatch.split(",")) {
            String trimmed = token.trim();
            if ("*".equals(trimmed) || etag.equals(trimmed) || ("W/" + etag).equals(trimmed)) {
                return true;
            }
        }
        return false;
    }

    private static MediaType parseMediaType(String value) {
        try {
            return value == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(value);
        } catch (IllegalArgumentException exception) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("JDK 缺少 SHA-256 实现", exception);
        }
    }

    private static BusinessException payloadTooLarge(String mediaType, long maxBytes) {
        String limit = maxBytes >= 1024 * 1024
                ? (maxBytes / (1024 * 1024)) + "MB"
                : maxBytes + "B";
        return new BusinessException(413, "文件超过体积上限（最大 " + limit + "）", Map.of("code", "PAYLOAD_TOO_LARGE"));
    }

    public void updateMediaMetadata(String objectId, String thumbnailKey, Integer width, Integer height,
            Long durationMs) {
        if (thumbnailKey == null && width == null && height == null && durationMs == null) {
            return;
        }
        var update = Wrappers.<StorageObject>lambdaUpdate().eq(StorageObject::getId, objectId);
        if (thumbnailKey != null) {
            update.set(StorageObject::getThumbnailKey, thumbnailKey);
        }
        if (width != null) {
            update.set(StorageObject::getWidth, width);
        }
        if (height != null) {
            update.set(StorageObject::getHeight, height);
        }
        if (durationMs != null) {
            update.set(StorageObject::getDurationMs, durationMs);
        }
        objectMapper.update(null, update);
    }
}
