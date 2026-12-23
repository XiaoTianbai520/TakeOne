package com.toonflow.server.storage;

import com.toonflow.server.storage.StorageExceptions.StorageObjectNotFoundException;
import com.toonflow.server.storage.StorageExceptions.StorageObjectTooLargeException;
import com.toonflow.server.storage.StorageExceptions.StorageRangeNotSatisfiableException;
import com.toonflow.server.storage.StorageExceptions.StorageUnavailableException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;
import software.amazon.awssdk.services.s3.model.AbortMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.BucketAlreadyExistsException;
import software.amazon.awssdk.services.s3.model.BucketAlreadyOwnedByYouException;
import software.amazon.awssdk.services.s3.model.CORSConfiguration;
import software.amazon.awssdk.services.s3.model.CORSRule;
import software.amazon.awssdk.services.s3.model.CompleteMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.CompletedMultipartUpload;
import software.amazon.awssdk.services.s3.model.CompletedPart;
import software.amazon.awssdk.services.s3.model.CopyObjectRequest;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.CreateMultipartUploadRequest;
import software.amazon.awssdk.services.s3.model.Delete;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectsResponse;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Response;
import software.amazon.awssdk.services.s3.model.MetadataDirective;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.s3.model.NoSuchUploadException;
import software.amazon.awssdk.services.s3.model.ObjectIdentifier;
import software.amazon.awssdk.services.s3.model.PutBucketCorsRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.S3Object;
import software.amazon.awssdk.services.s3.model.UploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.HeadObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedHeadObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedPutObjectRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedUploadPartRequest;
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.UploadPartPresignRequest;

/**
 * 基于 AWS SDK v2 S3 的 RustFS 实现。
 *
 * <p>客户端与预签名器都延迟到第一次真正访问存储时才初始化；凭据缺失时直接抛
 * {@link StorageUnavailableException}，不影响应用启动。日志只记录操作名与异常类型，
 * 不记录预签名 URL、SDK 原文或任何凭据。</p>
 */
public class RustFsObjectStorage implements ObjectStorage {
    private static final Logger LOG = LoggerFactory.getLogger(RustFsObjectStorage.class);
    private static final int DELETE_BATCH = 1000;

    private final StorageProperties properties;
    private final String keyRoot;
    private volatile S3Client client;
    private volatile S3Presigner presigner;
    private volatile boolean bootstrapped;

    public RustFsObjectStorage(StorageProperties properties) {
        this.properties = properties;
        this.keyRoot = normalizePrefix(properties.getKeyPrefix());
    }

    /** 规范化部署前缀：去掉首尾斜杠，非空时以 '/' 结尾。 */
    static String normalizePrefix(String raw) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim().replace('\\', '/');
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return "";
        }
        if (trimmed.contains("..") || trimmed.contains("//")) {
            throw new IllegalArgumentException("toonflow.storage.key-prefix 非法");
        }
        return trimmed + "/";
    }

    /** 逻辑 key → 桶内完整 key（自动加部署前缀）。 */
    String fullKey(String key) {
        if (key == null) {
            throw new IllegalArgumentException("key 不能为空");
        }
        String logical = key;
        while (logical.startsWith("/")) {
            logical = logical.substring(1);
        }
        if (logical.isEmpty() || logical.contains("\\") || logical.contains("..") || logical.contains("//")) {
            throw new IllegalArgumentException("对象 key 非法");
        }
        return keyRoot + logical;
    }

    private String toLogical(String fullKey) {
        return keyRoot.isEmpty() ? fullKey : fullKey.substring(keyRoot.length());
    }

    private synchronized S3Client client() {
        if (client != null) {
            return client;
        }
        if (!properties.isConfigured()) {
            throw new StorageUnavailableException("STORAGE_NOT_CONFIGURED");
        }
        try {
            AwsBasicCredentials credentials =
                    AwsBasicCredentials.create(properties.getAccessKey(), properties.getSecretKey());
            client = S3Client.builder()
                    .credentialsProvider(StaticCredentialsProvider.create(credentials))
                    .region(Region.of(properties.getRegion()))
                    .endpointOverride(URI.create(properties.getEndpoint()))
                    .forcePathStyle(properties.isPathStyle())
                    .httpClientBuilder(UrlConnectionHttpClient.builder()
                            .connectionTimeout(Duration.ofSeconds(10))
                            .socketTimeout(Duration.ofSeconds(120)))
                    .build();
            return client;
        } catch (RuntimeException exception) {
            LOG.warn("event=storage_client_init_failed errorType={}", exception.getClass().getSimpleName());
            throw new StorageUnavailableException("STORAGE_NOT_CONFIGURED");
        }
    }

    private synchronized S3Presigner presigner() {
        if (presigner != null) {
            return presigner;
        }
        // 先确保配置有效，配置错误统一表现为 STORAGE_NOT_CONFIGURED。
        client();
        try {
            AwsBasicCredentials credentials =
                    AwsBasicCredentials.create(properties.getAccessKey(), properties.getSecretKey());
            presigner = S3Presigner.builder()
                    .credentialsProvider(StaticCredentialsProvider.create(credentials))
                    .region(Region.of(properties.getRegion()))
                    .endpointOverride(URI.create(properties.getEndpoint()))
                    .serviceConfiguration(S3Configuration.builder()
                            .pathStyleAccessEnabled(properties.isPathStyle())
                            .build())
                    .build();
            return presigner;
        } catch (RuntimeException exception) {
            LOG.warn("event=storage_presigner_init_failed errorType={}", exception.getClass().getSimpleName());
            throw new StorageUnavailableException("STORAGE_NOT_CONFIGURED");
        }
    }

    /** 关闭底层客户端与预签名器；容器销毁时调用。 */
    public void close() {
        synchronized (this) {
            try {
                if (presigner != null) {
                    presigner.close();
                }
            } catch (RuntimeException ignored) {
                // 关闭失败不影响进程退出
            } finally {
                presigner = null;
                try {
                    if (client != null) {
                        client.close();
                    }
                } catch (RuntimeException ignored) {
                    // 同上
                } finally {
                    client = null;
                    bootstrapped = false;
                }
            }
        }
    }

    @Override
    public void bootstrap() {
        if (bootstrapped) {
            return;
        }
        synchronized (this) {
            if (bootstrapped) {
                return;
            }
            S3Client s3 = client();
            try {
                if (properties.isManageBucket()) {
                    try {
                        s3.headBucket(HeadBucketRequest.builder().bucket(properties.getBucket()).build());
                    } catch (S3Exception exception) {
                        if (exception.statusCode() != 404) {
                            throw exception;
                        }
                        try {
                            s3.createBucket(CreateBucketRequest.builder().bucket(properties.getBucket()).build());
                        } catch (BucketAlreadyOwnedByYouException | BucketAlreadyExistsException ignored) {
                            // 并发 bootstrap 或他人已建桶：幂等成功。
                        }
                    }
                    try {
                        applyCors(s3);
                    } catch (RuntimeException exception) {
                        // CORS 不是所有 S3 兼容实现都支持；失败只记录类型，不阻塞上传（直传失败可由后端代传兜底）。
                        LOG.warn("event=storage_cors_setup_skipped errorType={}", exception.getClass().getSimpleName());
                    }
                } else {
                    // 外部管理的桶（集成测试共享桶/预置桶）：只验证可访问，绝不创建桶或改写 CORS 等桶级配置。
                    s3.headBucket(HeadBucketRequest.builder().bucket(properties.getBucket()).build());
                }
                bootstrapped = true;
            } catch (S3Exception exception) {
                throw map("bootstrap", exception);
            } catch (RuntimeException exception) {
                if (exception instanceof StorageUnavailableException) {
                    throw exception;
                }
                throw map("bootstrap", exception);
            }
        }
    }

    private void applyCors(S3Client s3) {
        List<String> configured = properties.getCorsOrigins();
        List<String> origins = StorageProperties.exactCorsOrigins(configured);
        if (origins.size() != (configured == null ? 0 : configured.size())) {
            // 即使配置被外部覆盖为通配来源，也绝不把 * 写入业务桶 CORS。
            LOG.warn("event=storage_cors_origin_filtered configuredCount={} acceptedCount={}",
                    configured == null ? 0 : configured.size(), origins.size());
        }
        if (origins.isEmpty()) {
            LOG.warn("event=storage_cors_setup_skipped reason=no_exact_origins");
            return;
        }
        PutBucketCorsRequest request = PutBucketCorsRequest.builder()
                .bucket(properties.getBucket())
                .corsConfiguration(CORSConfiguration.builder()
                        .corsRules(CORSRule.builder()
                                .allowedOrigins(origins.toArray(String[]::new))
                                .allowedMethods("GET", "PUT", "HEAD")
                                .allowedHeaders("Content-Type", "Content-Length", "Range", "If-Range", "Accept")
                                .exposeHeaders("ETag", "Content-Range", "Accept-Ranges", "Content-Length")
                                .maxAgeSeconds(3600)
                                .build())
                        .build())
                .build();
        s3.putBucketCors(request);
    }

    @Override
    public void put(String key, InputStream input, long contentLength, String contentType) {
        if (contentLength < 0) {
            throw new IllegalArgumentException("contentLength 不能为负");
        }
        try {
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .contentLength(contentLength)
                    .build();
            client().putObject(request, RequestBody.fromInputStream(input, contentLength));
        } catch (RuntimeException exception) {
            throw map("put", exception);
        }
    }

    @Override
    public void putBytes(String key, byte[] bytes, String contentType) {
        try {
            PutObjectRequest request = PutObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .build();
            client().putObject(request, RequestBody.fromBytes(bytes));
        } catch (RuntimeException exception) {
            throw map("putBytes", exception);
        }
    }

    @Override
    public StoredObject head(String key) {
        try {
            HeadObjectResponse response = client().headObject(HeadObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .build());
            long size = response.contentLength() == null ? 0L : response.contentLength();
            return new StoredObject(size, response.contentType(), response.eTag());
        } catch (RuntimeException exception) {
            throw map("head", exception);
        }
    }

    @Override
    public boolean exists(String key) {
        try {
            head(key);
            return true;
        } catch (StorageObjectNotFoundException exception) {
            return false;
        }
    }

    @Override
    public InputStream open(String key) {
        try {
            GetObjectRequest request = GetObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .build();
            return client().getObject(request);
        } catch (RuntimeException exception) {
            throw map("open", exception);
        }
    }

    @Override
    public InputStream openRange(String key, long offset, long length) {
        if (offset < 0 || length <= 0) {
            throw new IllegalArgumentException("Range 参数非法");
        }
        try {
            GetObjectRequest request = GetObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .range("bytes=" + offset + "-" + (offset + length - 1))
                    .build();
            return client().getObject(request);
        } catch (RuntimeException exception) {
            throw map("openRange", exception);
        }
    }

    @Override
    public byte[] readRange(String key, long offset, long length) {
        if (length > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("单次读取长度过大");
        }
        try (InputStream input = openRange(key, offset, length)) {
            return input.readNBytes((int) length);
        } catch (IOException exception) {
            throw new StorageUnavailableException("STORAGE_IO_ERROR");
        } catch (StorageRangeNotSatisfiableException exception) {
            return new byte[0];
        } catch (RuntimeException exception) {
            throw map("readRange", exception);
        }
    }

    @Override
    public byte[] readAll(String key, long maxBytes) {
        if (maxBytes < 0 || maxBytes > Integer.MAX_VALUE - 8) {
            throw new IllegalArgumentException("maxBytes 超出范围");
        }
        try (InputStream input = open(key)) {
            byte[] bytes = input.readNBytes((int) maxBytes + 1);
            if (bytes.length > maxBytes) {
                throw new StorageObjectTooLargeException();
            }
            return bytes;
        } catch (IOException exception) {
            throw new StorageUnavailableException("STORAGE_IO_ERROR");
        } catch (RuntimeException exception) {
            throw map("readAll", exception);
        }
    }

    @Override
    public void copy(String srcKey, String dstKey, String contentType) {
        try {
            CopyObjectRequest request = CopyObjectRequest.builder()
                    .sourceBucket(properties.getBucket())
                    .sourceKey(fullKey(srcKey))
                    .destinationBucket(properties.getBucket())
                    .destinationKey(fullKey(dstKey))
                    .metadataDirective(MetadataDirective.REPLACE)
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .build();
            client().copyObject(request);
        } catch (RuntimeException exception) {
            throw map("copy", exception);
        }
    }

    @Override
    public void delete(String key) {
        try {
            client().deleteObject(DeleteObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .build());
        } catch (RuntimeException exception) {
            throw map("delete", exception);
        }
    }

    @Override
    public List<StoredObjectEntry> list(String prefix) {
        try {
            List<StoredObjectEntry> entries = new ArrayList<>();
            String fullPrefix = fullKey(prefix == null ? "" : prefix);
            if (prefix == null || prefix.isEmpty()) {
                fullPrefix = keyRoot;
            }
            ListObjectsV2Request request = ListObjectsV2Request.builder()
                    .bucket(properties.getBucket())
                    .prefix(fullPrefix)
                    .build();
            for (ListObjectsV2Response page : client().listObjectsV2Paginator(request)) {
                for (S3Object object : page.contents()) {
                    String key = object.key();
                    if (!key.startsWith(keyRoot)) {
                        continue;
                    }
                    entries.add(new StoredObjectEntry(toLogical(key),
                            object.size() == null ? 0L : object.size(), object.eTag()));
                }
            }
            return entries;
        } catch (RuntimeException exception) {
            throw map("list", exception);
        }
    }

    @Override
    public int deletePrefix(String prefix) {
        try {
            String fullPrefix = (prefix == null || prefix.isEmpty()) ? keyRoot : fullKey(prefix);
            if (fullPrefix.isEmpty()) {
                // 无部署前缀时 deletePrefix("") 等价于清空桶：拒绝隐式清桶，调用方必须显式给出前缀。
                throw new IllegalArgumentException("deletePrefix 需要非空前缀（或配置 key-prefix）");
            }
            List<String> keys = new ArrayList<>();
            ListObjectsV2Request request = ListObjectsV2Request.builder()
                    .bucket(properties.getBucket())
                    .prefix(fullPrefix)
                    .build();
            for (ListObjectsV2Response page : client().listObjectsV2Paginator(request)) {
                for (S3Object object : page.contents()) {
                    if (object.key().startsWith(keyRoot)) {
                        keys.add(object.key());
                    }
                }
            }
            int deleted = 0;
            for (int start = 0; start < keys.size(); start += DELETE_BATCH) {
                List<String> batch = keys.subList(start, Math.min(start + DELETE_BATCH, keys.size()));
                List<ObjectIdentifier> identifiers = batch.stream()
                        .map(k -> ObjectIdentifier.builder().key(k).build())
                        .toList();
                DeleteObjectsResponse response = client().deleteObjects(DeleteObjectsRequest.builder()
                        .bucket(properties.getBucket())
                        .delete(Delete.builder().objects(identifiers).quiet(true).build())
                        .build());
                verifyDeleteResponse(response);
                deleted += identifiers.size();
            }
            return deleted;
        } catch (IllegalArgumentException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw map("deletePrefix", exception);
        }
    }

    /** 批量删除必须逐键检查错误响应；任一条目失败都视为未完成并交给上层重试，绝不假报成功。 */
    static void verifyDeleteResponse(DeleteObjectsResponse response) {
        if (response != null && response.errors() != null && !response.errors().isEmpty()) {
            LOG.warn("event=storage_batch_delete_failed failureCount={}", response.errors().size());
            throw new StorageUnavailableException("STORAGE_PARTIAL_DELETE");
        }
    }

    @Override
    public PresignedUrl presignGet(String key, Duration ttl, String fileNameOrNull) {
        return presignGet(key, ttl, fileNameOrNull, fileNameOrNull != null);
    }

    @Override
    public PresignedUrl presignGet(String key, Duration ttl, String fileNameOrNull, boolean attachment) {
        try {
            GetObjectRequest.Builder builder = GetObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key));
            if (fileNameOrNull != null && !fileNameOrNull.isBlank()) {
                builder.responseContentDisposition(disposition(attachment, fileNameOrNull));
            }
            GetObjectPresignRequest presignRequest = GetObjectPresignRequest.builder()
                    .signatureDuration(ttl)
                    .getObjectRequest(builder.build())
                    .build();
            PresignedGetObjectRequest presigned = presigner().presignGetObject(presignRequest);
            return new PresignedUrl(presigned.url().toString(), presigned.expiration());
        } catch (RuntimeException exception) {
            throw map("presignGet", exception);
        }
    }

    @Override
    public PresignedUpload presignPut(String key, Duration ttl, String contentType) {
        return presignPut(key, ttl, contentType, null);
    }

    @Override
    public PresignedUrl presignHead(String key, Duration ttl) {
        try {
            HeadObjectRequest headRequest = HeadObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .build();
            HeadObjectPresignRequest presignRequest = HeadObjectPresignRequest.builder()
                    .signatureDuration(ttl)
                    .headObjectRequest(headRequest)
                    .build();
            PresignedHeadObjectRequest presigned = presigner().presignHeadObject(presignRequest);
            return new PresignedUrl(presigned.url().toString(), presigned.expiration());
        } catch (RuntimeException exception) {
            throw map("presignHead", exception);
        }
    }

    @Override
    public PresignedUpload presignPut(String key, Duration ttl, String contentType, Long contentLength) {
        try {
            String effectiveType = contentType == null ? "application/octet-stream" : contentType;
            PutObjectRequest.Builder builder = PutObjectRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .contentType(effectiveType);
            if (contentLength != null) {
                builder.contentLength(contentLength);
            }
            PutObjectPresignRequest presignRequest = PutObjectPresignRequest.builder()
                    .signatureDuration(ttl)
                    .putObjectRequest(builder.build())
                    .build();
            PresignedPutObjectRequest presigned = presigner().presignPutObject(presignRequest);
            Map<String, String> headers = new HashMap<>();
            headers.put("Content-Type", effectiveType);
            if (contentLength != null) {
                headers.put("Content-Length", Long.toString(contentLength));
            }
            return new PresignedUpload(presigned.url().toString(), presigned.expiration(), Map.copyOf(headers));
        } catch (RuntimeException exception) {
            throw map("presignPut", exception);
        }
    }

    @Override
    public String createMultipart(String key, String contentType) {
        try {
            CreateMultipartUploadRequest request = CreateMultipartUploadRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .contentType(contentType == null ? "application/octet-stream" : contentType)
                    .build();
            return client().createMultipartUpload(request).uploadId();
        } catch (RuntimeException exception) {
            throw map("createMultipart", exception);
        }
    }

    @Override
    public PresignedUrl presignUploadPart(String key, String uploadId, int partNumber, Duration ttl) {
        try {
            UploadPartRequest part = UploadPartRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .uploadId(uploadId)
                    .partNumber(partNumber)
                    .build();
            UploadPartPresignRequest presignRequest = UploadPartPresignRequest.builder()
                    .signatureDuration(ttl)
                    .uploadPartRequest(part)
                    .build();
            PresignedUploadPartRequest presigned = presigner().presignUploadPart(presignRequest);
            return new PresignedUrl(presigned.url().toString(), presigned.expiration());
        } catch (RuntimeException exception) {
            throw map("presignUploadPart", exception);
        }
    }

    @Override
    public void completeMultipart(String key, String uploadId, List<UploadedPart> parts) {
        try {
            List<CompletedPart> completed = new ArrayList<>();
            for (UploadedPart part : parts) {
                completed.add(CompletedPart.builder()
                        .partNumber(part.partNumber())
                        .eTag(normalizeEtag(part.etag()))
                        .build());
            }
            CompleteMultipartUploadRequest request = CompleteMultipartUploadRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .uploadId(uploadId)
                    .multipartUpload(CompletedMultipartUpload.builder().parts(completed).build())
                    .build();
            client().completeMultipartUpload(request);
        } catch (RuntimeException exception) {
            throw map("completeMultipart", exception);
        }
    }

    static String normalizeEtag(String etag) {
        if (etag == null) {
            return null;
        }
        String trimmed = etag.trim();
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed;
    }

    @Override
    public void abortMultipart(String key, String uploadId) {
        try {
            client().abortMultipartUpload(AbortMultipartUploadRequest.builder()
                    .bucket(properties.getBucket())
                    .key(fullKey(key))
                    .uploadId(uploadId)
                    .build());
        } catch (RuntimeException exception) {
            if (exception instanceof NoSuchUploadException) {
                return;
            }
            if (exception instanceof S3Exception s3 && s3.statusCode() == 404) {
                return;
            }
            throw map("abortMultipart", exception);
        }
    }

    private static String disposition(boolean attachment, String fileName) {
        String encoded = URLEncoder.encode(fileName, StandardCharsets.UTF_8).replace("+", "%20");
        return (attachment ? "attachment" : "inline") + "; filename*=UTF-8''" + encoded;
    }

    /** 把 SDK 异常翻译为固定内部错误码，绝不透传 SDK 文本。 */
    private static RuntimeException map(String operation, RuntimeException exception) {
        if (exception instanceof StorageObjectNotFoundException
                || exception instanceof StorageRangeNotSatisfiableException
                || exception instanceof StorageObjectTooLargeException
                || exception instanceof StorageUnavailableException) {
            return exception;
        }
        if (exception instanceof IllegalArgumentException illegal) {
            return illegal;
        }
        if (exception instanceof NoSuchKeyException) {
            return new StorageObjectNotFoundException();
        }
        if (exception instanceof S3Exception s3) {
            int status = s3.statusCode();
            if (status == 404) {
                return new StorageObjectNotFoundException();
            }
            if (status == 416 || "InvalidRange".equals(s3.awsErrorDetails() == null ? null
                    : s3.awsErrorDetails().errorCode())) {
                return new StorageRangeNotSatisfiableException();
            }
            LOG.warn("event=storage_operation_failed op={} status={} errorType={}", operation, status,
                    exception.getClass().getSimpleName());
            return new StorageUnavailableException("STORAGE_IO_ERROR");
        }
        LOG.warn("event=storage_operation_failed op={} errorType={}", operation,
                exception.getClass().getSimpleName());
        return new StorageUnavailableException("STORAGE_IO_ERROR");
    }
}
