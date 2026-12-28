package com.toonflow.server.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.toonflow.server.storage.ObjectStorage;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * 工单 #42：集成测试存储隔离与桶级配置边界。
 *
 * <p>每个测试类使用专用桶，桶 CORS 只包含开发来源与本测试精确来源；应用以
 * {@code manage-bucket=false} 启动，绝不创建桶或改写 CORS。清理只删除 {@code tests/<schema>/}
 * 前缀和本测试派生桶，业务桶与其 CORS 在测试前后保持一致。</p>
 */
@Tag("integration")
class StorageIsolationIntegrationTest extends AbstractServerIntegrationTest {

    @Test
    void isolatedBucketKeepsBucketConfigurationAndCleansOnlyOwnPrefix() throws Exception {
        assumeTrue(storageConfigured(), "未配置 RustFS，跳过真实存储隔离验收");
        assertThat(storageBucket()).isNotEqualTo(storageConfig().bucket());
        assertThat(storageBucket()).isEqualTo(TestStorage.testBucketName(storageConfig().bucket(), schema));
        assertThat(testBucketCorsBefore()).isNotNull();
        assertThat(TestStorage.corsSnapshot(storageConfig(), storageBucket())).isEqualTo(testBucketCorsBefore());
        // 业务桶配置在应用启动前只读快照，应用使用存储后必须逐字一致。
        assertThat(TestStorage.corsSnapshot(storageConfig(), storageConfig().bucket()))
                .isEqualTo(businessBucketCorsBefore());

        // 邻居前缀哨兵：证明清理不越界到 tests/<other>/。
        String sentinel = "tests/" + schema + "-neighbor/sentinel.txt";
        TestStorage.putObject(storageConfig(), storageBucket(), sentinel, "keep");
        try {
            TestHttp owner = register("storage_isolation_owner", "Storage-Pass-123");
            TestHttp.Response project = owner.request("POST", "/api/workspaces/projects",
                    Map.of("name", "存储隔离项目"));
            assertThat(project.status()).isEqualTo(200);
            long projectId = project.data().path("id").asLong();
            assertThat(owner.putBytes("/api/workspaces/files/write?projectId=" + projectId + "&path=note.json",
                    CanvasFiles.document("isolated").getBytes(StandardCharsets.UTF_8)).status()).isEqualTo(200);
            assertThat(owner.request("GET", "/api/workspaces/files/read?projectId=" + projectId + "&path=note.json",
                    null).raw()).isEqualTo(CanvasFiles.document("isolated"));

            // 所有写入都落在本次 schema 专属前缀内。
            List<String> keys = TestStorage.listKeys(storageConfig(), storageBucket()).stream()
                    .filter(key -> key.startsWith(storageKeyPrefix()))
                    .toList();
            assertThat(keys).isNotEmpty();
            assertThat(TestStorage.objectExists(storageConfig(), storageBucket(), sentinel)).isTrue();

            // 清理只作用于专属前缀：本测试对象消失，邻居前缀保持不变。
            assertThat(bean(ObjectStorage.class).deletePrefix("")).isPositive();
            assertThat(TestStorage.listKeys(storageConfig(), storageBucket()))
                    .noneMatch(key -> key.startsWith(storageKeyPrefix()));
            assertThat(TestStorage.objectExists(storageConfig(), storageBucket(), sentinel)).isTrue();

            // 清理与读写之后桶配置仍与启动前一致，业务桶从未被写入。
            assertThat(TestStorage.corsSnapshot(storageConfig(), storageBucket())).isEqualTo(testBucketCorsBefore());
            assertThat(TestStorage.corsSnapshot(storageConfig(), storageConfig().bucket()))
                    .isEqualTo(businessBucketCorsBefore());
        } finally {
            TestStorage.deleteObject(storageConfig(), storageBucket(), sentinel);
        }
    }
}
