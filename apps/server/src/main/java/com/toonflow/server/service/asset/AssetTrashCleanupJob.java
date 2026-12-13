package com.toonflow.server.service.asset;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.toonflow.server.entity.AssetItem;
import com.toonflow.server.mapper.AssetItemMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 回收站 30 天过期资产定时彻底清理任务（Spec §3.5 / PRD §2.4.2）。
 * 事务内删除过期 asset_item 并原子扣减 storage_object.ref_count，归零后异步清理物理文件与缩略图。
 */
@Component
public class AssetTrashCleanupJob {
    private static final Logger LOG = LoggerFactory.getLogger(AssetTrashCleanupJob.class);
    private static final int DEFAULT_RETENTION_DAYS = 30;
    private static final int BATCH_SIZE = 200;

    private final AssetItemMapper itemMapper;
    private final ObjectStorageService objectStorage;
    private final TransactionTemplate transaction;

    public AssetTrashCleanupJob(AssetItemMapper itemMapper, ObjectStorageService objectStorage,
            PlatformTransactionManager transactionManager) {
        this.itemMapper = itemMapper;
        this.objectStorage = objectStorage;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @Scheduled(cron = "${toonflow.assets.trash-cleanup-cron:0 0 3 * * *}")
    public void runDailyCleanup() {
        int purged = purgeExpiredTrash(DEFAULT_RETENTION_DAYS);
        if (purged > 0) {
            LOG.info("event=asset_trash_cleanup_completed purgedCount={}", purged);
        }
    }

    /** 清理超过 retentionDays 天的回收站资产（同时供集成测试直接调用验证）。 */
    public int purgeExpiredTrash(int retentionDays) {
        OffsetDateTime cutoff = OffsetDateTime.now().minusDays(Math.max(0, retentionDays));
        int totalPurged = 0;
        while (true) {
            Integer batchPurged = transaction.execute(status -> {
                List<AssetItem> expired = itemMapper.selectList(Wrappers.<AssetItem>lambdaQuery()
                        .isNotNull(AssetItem::getDeletedAt)
                        .lt(AssetItem::getDeletedAt, cutoff)
                        .orderByAsc(AssetItem::getDeletedAt)
                        .last("LIMIT " + BATCH_SIZE));
                if (expired.isEmpty()) {
                    return 0;
                }
                for (AssetItem item : expired) {
                    itemMapper.deleteById(item.getId());
                    objectStorage.decrementAndCleanup(item.getObjectId());
                }
                return expired.size();
            });
            int count = batchPurged == null ? 0 : batchPurged;
            totalPurged += count;
            if (count < BATCH_SIZE) {
                break;
            }
        }
        return totalPurged;
    }
}
