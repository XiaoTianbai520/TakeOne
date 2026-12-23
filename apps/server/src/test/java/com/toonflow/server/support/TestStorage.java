package com.toonflow.server.support;

import com.toonflow.server.storage.StorageProperties;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.CORSConfiguration;
import software.amazon.awssdk.services.s3.model.CORSRule;
import software.amazon.awssdk.services.s3.model.CreateBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteBucketRequest;
import software.amazon.awssdk.services.s3.model.DeleteObjectRequest;
import software.amazon.awssdk.services.s3.model.GetBucketCorsRequest;
import software.amazon.awssdk.services.s3.model.HeadBucketRequest;
import software.amazon.awssdk.services.s3.model.ListObjectsV2Request;
import software.amazon.awssdk.services.s3.model.PutBucketCorsRequest;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;
import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * 集成测试对象存储配置与隔离桶生命周期。
 *
 * <p>每个测试类独占一个由本类创建的专用测试桶（名称由 schema 派生并严格校验），测试结束先删除
 * {@code tests/<schema>/} 前缀，再删除该测试桶。共享业务桶只读探测 CORS 快照，用于证明测试前后
 * 桶级配置未被改写；任何清理都不会指向非测试桶。凭据只存在于内存中，不打印、不写日志、不落盘。</p>
 */
public final class TestStorage {
    private static final Logger LOGGER = Logger.getLogger(TestStorage.class.getName());
    private static final String BUCKET_SUFFIX = "-it-";
    private static final int MAX_BUCKET_LENGTH = 63;

    private TestStorage() {
    }

    /** 解析后的 RustFS / S3 配置。注意：不要把它整体写入日志或异常消息。 */
    public record Config(String endpoint, String accessKey, String secretKey, String bucket, String region) {
        public boolean configured() {
            return notBlank(endpoint) && notBlank(accessKey) && notBlank(secretKey) && notBlank(bucket);
        }
    }

    /** 已准备的隔离测试桶；{@code cors} 是应用写入前的桶级 CORS 快照。 */
    public record TestBucket(String bucket, String cors) {
    }

    public static Config resolve() {
        Map<String, String> dotEnv = TestDatabase.dotEnv();
        return new Config(
                pick("TOONFLOW_STORAGE_ENDPOINT", dotEnv),
                pick("TOONFLOW_STORAGE_ACCESS_KEY", dotEnv),
                pick("TOONFLOW_STORAGE_SECRET_KEY", dotEnv),
                pick("TOONFLOW_STORAGE_BUCKET", dotEnv),
                pick("TOONFLOW_STORAGE_REGION", dotEnv));
    }

    /**
     * 为本次测试创建专用桶并写入受控 CORS（仅本地开发与 E2E 随机端口的精确来源）。
     * 失败时返回 null，由调用方降级为「共享桶 + 只读桶配置」；降级路径不会执行任何桶级写操作。
     */
    public static TestBucket provision(Config config, String schema, List<String> extraOrigins) {
        String bucket = testBucketName(config.bucket(), schema);
        boolean created = false;
        try (S3Client s3 = client(config)) {
            try {
                s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
                LOGGER.warning("拒绝复用已存在的测试派生桶，降级为共享桶只读模式");
                return null;
            } catch (S3Exception exception) {
                if (exception.statusCode() != 404) {
                    throw exception;
                }
            }
            s3.createBucket(CreateBucketRequest.builder().bucket(bucket).build());
            created = true;
            List<String> candidates = new ArrayList<>(List.of(
                    "http://localhost:5173", "http://127.0.0.1:5173",
                    "http://localhost:3000", "http://127.0.0.1:3000"));
            for (String origin : extraOrigins) {
                if (origin != null && !origin.isBlank()) {
                    candidates.add(origin.trim());
                }
            }
            // 只允许精确来源；测试夹具同样拒绝通配 *，不会把宽泛授权写进隔离测试桶。
            List<String> origins = StorageProperties.exactCorsOrigins(candidates);
            s3.putBucketCors(PutBucketCorsRequest.builder()
                    .bucket(bucket)
                    .corsConfiguration(CORSConfiguration.builder()
                            .corsRules(CORSRule.builder()
                                    .allowedOrigins(origins.toArray(String[]::new))
                                    .allowedMethods("GET", "PUT", "HEAD")
                                    .allowedHeaders("Content-Type", "Content-Length", "Range", "If-Range", "Accept")
                                    .exposeHeaders("ETag", "Content-Range", "Accept-Ranges", "Content-Length")
                                    .maxAgeSeconds(3600)
                                    .build())
                            .build())
                    .build());
            return new TestBucket(bucket, corsSnapshot(config, bucket));
        } catch (RuntimeException exception) {
            if (created) {
                deleteBucket(config, bucket, schema);
            }
            LOGGER.log(Level.WARNING, "集成测试专用桶准备失败，降级为共享桶只读模式 errorType="
                    + exception.getClass().getSimpleName());
            return null;
        }
    }

    /** 严格按 schema 校验桶名后删除测试桶及其残留对象；共享业务桶永远不会匹配。 */
    public static void deleteBucket(Config config, String bucket, String schema) {
        if (schema == null || !schema.matches("test_v11_[a-f0-9]{12}")) {
            LOGGER.warning("拒绝清理非测试 Schema 派生桶");
            return;
        }
        String expected = testBucketName(config.bucket(), schema);
        if (bucket == null || !bucket.equals(expected) || bucket.equals(config.bucket())) {
            LOGGER.warning("拒绝删除非本测试派生桶");
            return;
        }
        try (S3Client s3 = client(config)) {
            for (String key : listKeys(config, bucket)) {
                s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
            }
            s3.deleteBucket(DeleteBucketRequest.builder().bucket(bucket).build());
        } catch (RuntimeException exception) {
            LOGGER.log(Level.WARNING, "集成测试专用桶清理失败 errorType=" + exception.getClass().getSimpleName());
        }
    }

    /** 桶级 CORS 的稳定快照；没有配置时返回 {@code none}。只读。 */
    public static String corsSnapshot(Config config, String bucket) {
        try (S3Client s3 = client(config)) {
            return canonical(s3.getBucketCors(GetBucketCorsRequest.builder().bucket(bucket).build()).corsRules());
        } catch (S3Exception exception) {
            String code = exception.awsErrorDetails() == null ? "" : exception.awsErrorDetails().errorCode();
            if (exception.statusCode() == 404 || "NoSuchCORSConfiguration".equals(code)) {
                return "none";
            }
            throw exception;
        }
    }

    public static void putObject(Config config, String bucket, String key, String content) {
        try (S3Client s3 = client(config)) {
            s3.putObject(PutObjectRequest.builder().bucket(bucket).key(key).build(), RequestBody.fromString(content));
        }
    }

    public static void deleteObject(Config config, String bucket, String key) {
        try (S3Client s3 = client(config)) {
            s3.deleteObject(DeleteObjectRequest.builder().bucket(bucket).key(key).build());
        }
    }

    public static boolean objectExists(Config config, String bucket, String key) {
        try (S3Client s3 = client(config)) {
            s3.headObject(builder -> builder.bucket(bucket).key(key));
            return true;
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404) {
                return false;
            }
            throw exception;
        }
    }

    public static boolean bucketExists(Config config, String bucket) {
        try (S3Client s3 = client(config)) {
            s3.headBucket(HeadBucketRequest.builder().bucket(bucket).build());
            return true;
        } catch (S3Exception exception) {
            if (exception.statusCode() == 404) {
                return false;
            }
            throw exception;
        }
    }

    public static List<String> listKeys(Config config, String bucket) {
        List<String> keys = new ArrayList<>();
        try (S3Client s3 = client(config)) {
            for (var page : s3.listObjectsV2Paginator(ListObjectsV2Request.builder().bucket(bucket).build())) {
                page.contents().forEach(object -> keys.add(object.key()));
            }
        }
        return keys;
    }

    /** 由 schema 派生的测试桶名：仅小写字母、数字和连字符，且不超过 63 字符。 */
    public static String testBucketName(String baseBucket, String schema) {
        String base = (baseBucket == null ? "takeone" : baseBucket).toLowerCase().replaceAll("[^a-z0-9-]", "-");
        String suffix = schema == null ? "" : schema.toLowerCase().replaceAll("[^a-z0-9-]", "-");
        int keep = Math.max(3, MAX_BUCKET_LENGTH - BUCKET_SUFFIX.length() - suffix.length());
        if (base.length() > keep) {
            base = base.substring(0, keep);
        }
        String name = base + BUCKET_SUFFIX + suffix;
        while (name.length() > MAX_BUCKET_LENGTH) {
            name = name.substring(0, MAX_BUCKET_LENGTH);
        }
        return name;
    }

    private static String canonical(List<CORSRule> rules) {
        List<String> rows = new ArrayList<>();
        for (CORSRule rule : rules) {
            rows.add("id=" + nullToEmpty(rule.id())
                    + "|origins=" + sorted(rule.allowedOrigins())
                    + "|methods=" + sorted(rule.allowedMethods())
                    + "|headers=" + sorted(rule.allowedHeaders())
                    + "|expose=" + sorted(rule.exposeHeaders())
                    + "|maxAge=" + (rule.maxAgeSeconds() == null ? "" : rule.maxAgeSeconds()));
        }
        rows.sort(Comparator.naturalOrder());
        return String.join("\n", rows);
    }

    private static List<String> sorted(List<String> values) {
        List<String> copy = new ArrayList<>(values == null ? List.of() : values);
        copy.sort(Comparator.naturalOrder());
        return copy;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static S3Client client(Config config) {
        return S3Client.builder()
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(config.accessKey(), config.secretKey())))
                .region(Region.of(notBlank(config.region()) ? config.region() : "us-east-1"))
                .endpointOverride(URI.create(config.endpoint()))
                .forcePathStyle(true)
                .build();
    }

    private static String pick(String key, Map<String, String> dotEnv) {
        String env = System.getenv(key);
        if (env != null && !env.isBlank()) {
            return env.trim();
        }
        String fileValue = dotEnv.get(key);
        return fileValue == null || fileValue.isBlank() ? null : fileValue.trim();
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
