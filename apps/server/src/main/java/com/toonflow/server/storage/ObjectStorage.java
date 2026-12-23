package com.toonflow.server.storage;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 对象存储统一接口（RustFS / S3 兼容）。
 *
 * <p>所有 key 都是「逻辑 key」（不含部署前缀）；实现统一拼接 {@code toonflow.storage.key-prefix}。
 * 业务层绝不信任客户端传入的 key，只通过 {@link StorageObjectKeys} 由服务端生成。</p>
 */
public interface ObjectStorage {
    /** 对象元数据。 */
    record StoredObject(long size, String contentType, String etag) {
    }

    /** 列举结果中单个对象（key 已去除部署前缀，为逻辑 key）。 */
    record StoredObjectEntry(String key, long size, String etag) {
    }

    /** 预签名上传 URL 及其要求的请求头。 */
    record PresignedUpload(String url, Instant expiresAt, Map<String, String> headers) {
    }

    /** 预签名 GET URL。 */
    record PresignedUrl(String url, Instant expiresAt) {
    }

    /** 预签名分片上传 URL。 */
    record PresignedPart(int partNumber, String url, Instant expiresAt) {
    }

    /** 已上传分片（complete 时提交）。 */
    record UploadedPart(int partNumber, String etag) {
    }

    /** 创建桶（不存在时）并尽力配置 CORS。幂等。 */
    void bootstrap();

    void put(String key, InputStream input, long contentLength, String contentType);

    void putBytes(String key, byte[] bytes, String contentType);

    /** HEAD 对象元数据；不存在抛 {@link StorageExceptions.StorageObjectNotFoundException}。 */
    StoredObject head(String key);

    boolean exists(String key);

    /** 打开完整对象流（调用方负责关闭）。 */
    InputStream open(String key);

    /** 打开 [offset, offset+length) 的 Range 流（调用方负责关闭）。 */
    InputStream openRange(String key, long offset, long length);

    /** 读取 [offset, offset+length)，长度不足时返回实际可用字节。 */
    byte[] readRange(String key, long offset, long length);

    /** 读取整个对象，但最多 maxBytes 字节；超出抛 {@link StorageExceptions.StorageObjectTooLargeException}。 */
    byte[] readAll(String key, long maxBytes);

    /** 服务端拷贝；目标 content-type 覆盖为给定值。 */
    void copy(String srcKey, String dstKey, String contentType);

    /** 删除单个对象（幂等）。 */
    void delete(String key);

    /** 列举逻辑 key 以 prefix 开头的对象（限定在部署前缀内）。 */
    List<StoredObjectEntry> list(String prefix);

    /** 删除逻辑 key 以 prefix 开头的全部对象（限定在部署前缀内），返回删除数量。 */
    int deletePrefix(String prefix);

    /** 预签名 GET：fileNameOrNull 非空时以 attachment 下发该文件名，空则为 inline。 */
    PresignedUrl presignGet(String key, Duration ttl, String fileNameOrNull);

    /** 预签名 GET：可显式指定 inline/attachment 与文件名。 */
    PresignedUrl presignGet(String key, Duration ttl, String fileNameOrNull, boolean attachment);

    /** 预签名 HEAD：只返回对象元数据，不暴露对象字节。 */
    PresignedUrl presignHead(String key, Duration ttl);

    /** 预签名 PUT（单文件直传）：签名包含 Content-Type 头。 */
    PresignedUpload presignPut(String key, Duration ttl, String contentType);

    /** 预签名 PUT，额外固定 Content-Length（用于直传体量校验）。 */
    PresignedUpload presignPut(String key, Duration ttl, String contentType, Long contentLength);

    String createMultipart(String key, String contentType);

    PresignedUrl presignUploadPart(String key, String uploadId, int partNumber, Duration ttl);

    void completeMultipart(String key, String uploadId, List<UploadedPart> parts);

    void abortMultipart(String key, String uploadId);
}
