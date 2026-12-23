package com.toonflow.server.storage;

import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 对象存储配置（前缀 {@code toonflow.storage}）。
 *
 * <p>凭据默认留空：未配置时服务照常启动，只有真正调用存储层时才报「存储不可用」，
 * 保证不触碰存储的既有测试与本地开发无需 RustFS 也能起 Spring 上下文。</p>
 */
@ConfigurationProperties(prefix = "toonflow.storage")
public class StorageProperties {
    private String endpoint = "http://127.0.0.1:9000";
    private String accessKey = "";
    private String secretKey = "";
    private String bucket = "takeone-assets";
    private String region = "us-east-1";
    private boolean pathStyle = true;
    /**
     * 是否允许服务端创建桶并写入桶级 CORS。部署与本地开发保持 true；
     * 集成测试连接共享桶时必须为 false，避免改写既有业务桶配置。
     */
    private boolean manageBucket = true;
    private String keyPrefix = "";
    private long presignTtlSeconds = 300;
    private long maxUploadBytes = 2L * 1024 * 1024 * 1024;
    private long uploadSessionTtlSeconds = 3600;
    private long multipartThresholdBytes = 16L * 1024 * 1024;
    private long multipartPartSizeBytes = 8L * 1024 * 1024;
    private List<String> corsOrigins = new ArrayList<>(List.of(
            "http://localhost:5173", "http://127.0.0.1:5173",
            "http://localhost:3000", "http://127.0.0.1:3000"));

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getAccessKey() {
        return accessKey;
    }

    public void setAccessKey(String accessKey) {
        this.accessKey = accessKey;
    }

    public String getSecretKey() {
        return secretKey;
    }

    public void setSecretKey(String secretKey) {
        this.secretKey = secretKey;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public String getRegion() {
        return region;
    }

    public void setRegion(String region) {
        this.region = region;
    }

    public boolean isPathStyle() {
        return pathStyle;
    }

    public void setPathStyle(boolean pathStyle) {
        this.pathStyle = pathStyle;
    }

    public boolean isManageBucket() {
        return manageBucket;
    }

    public void setManageBucket(boolean manageBucket) {
        this.manageBucket = manageBucket;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public long getPresignTtlSeconds() {
        return presignTtlSeconds;
    }

    public void setPresignTtlSeconds(long presignTtlSeconds) {
        this.presignTtlSeconds = presignTtlSeconds;
    }

    public long getMaxUploadBytes() {
        return maxUploadBytes;
    }

    public void setMaxUploadBytes(long maxUploadBytes) {
        this.maxUploadBytes = maxUploadBytes;
    }

    public long getUploadSessionTtlSeconds() {
        return uploadSessionTtlSeconds;
    }

    public void setUploadSessionTtlSeconds(long uploadSessionTtlSeconds) {
        this.uploadSessionTtlSeconds = uploadSessionTtlSeconds;
    }

    public long getMultipartThresholdBytes() {
        return multipartThresholdBytes;
    }

    public void setMultipartThresholdBytes(long multipartThresholdBytes) {
        this.multipartThresholdBytes = multipartThresholdBytes;
    }

    public long getMultipartPartSizeBytes() {
        return multipartPartSizeBytes;
    }

    public void setMultipartPartSizeBytes(long multipartPartSizeBytes) {
        this.multipartPartSizeBytes = multipartPartSizeBytes;
    }

    public List<String> getCorsOrigins() {
        return corsOrigins;
    }

    public void setCorsOrigins(List<String> corsOrigins) {
        this.corsOrigins = exactCorsOrigins(corsOrigins);
    }

    /**
     * 只保留精确来源（协议 + 主机 + 端口）；空白、通配 {@code *}、通配子域及带路径/查询的来源一律剔除。
     *
     * <p>浏览器直传的桶级 CORS 严禁宽泛通配授权，避免任意站点借浏览器 cookie 或预签名地址读取/写入对象。</p>
     */
    public static List<String> exactCorsOrigins(List<String> rawOrigins) {
        List<String> exact = new ArrayList<>();
        if (rawOrigins == null) {
            return exact;
        }
        for (String raw : rawOrigins) {
            String origin = normalizeExactOrigin(raw);
            if (origin != null && !exact.contains(origin)) {
                exact.add(origin);
            }
        }
        return exact;
    }

    private static String normalizeExactOrigin(String raw) {
        if (raw == null) {
            return null;
        }
        String origin = raw.trim();
        if (origin.isEmpty() || origin.contains("*")) {
            return null;
        }
        if (!origin.startsWith("http://") && !origin.startsWith("https://")) {
            return null;
        }
        while (origin.endsWith("/")) {
            origin = origin.substring(0, origin.length() - 1);
        }
        int authorityStart = origin.indexOf("://") + 3;
        String authority = origin.substring(authorityStart);
        if (authority.isEmpty() || authority.contains("/") || authority.contains("?") || authority.contains("#")
                || authority.contains("@")) {
            return null;
        }
        return origin;
    }

    /** 凭据与桶是否齐全；endpoint 为空也视为未配置。 */
    public boolean isConfigured() {
        return notBlank(endpoint) && notBlank(accessKey) && notBlank(secretKey) && notBlank(bucket);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
