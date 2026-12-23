package com.toonflow.server.service.composition;

import com.toonflow.server.storage.ObjectStorage;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * #53 合成输入版本与引用保护（同时作为 #54 素材原件内容更新/副本同步的公开保护检查接口）。
 *
 * <p>活跃引用以 {@code composition_job.status IN ('queued', 'running')} 为准：提交事务持久化
 * {@code composition_input(asset_id, asset_version, object_key)} 快照，终态切换与 {@code released_at}
 * 标记在同一事务内完成。素材删除/更新在持有对应 {@code asset_item} 行锁时调用本服务：</p>
 * <ul>
 *   <li>删除：{@link #isAssetInUse(String)} / {@link #countActiveReferencesForAsset(String)} 阻止活跃引用期间删除；</li>
 *   <li>更新：{@link #isVersionProtected(String, long, String)} 判断旧版本内容是否仍被占用；若被占用，
 *       在更新事务内调用 {@link #deferReplacedObjects(String, long, String, String, String, String)}
 *       登记延迟清理，避免清理活跃合成仍需读取的旧对象。</li>
 * </ul>
 *
 * <p>延迟对象由 {@link #cleanupEligibleObjects()} 在作业终态释放、素材删除或并发补偿时清理：仅删除
 * 已不再被任何 queued/running 合成按 object_key 或 asset_id+asset_version 引用、且不再是任何活动
 * {@code asset_item} 当前内容/缩略图/预览指针的对象，失败保留行以便重试。</p>
 */
@Service
public class CompositionInputGuard {
    private static final Logger log = LoggerFactory.getLogger(CompositionInputGuard.class);

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectStorage storage;
    private final TransactionTemplate transactionTemplate;

    public CompositionInputGuard(NamedParameterJdbcTemplate jdbc, ObjectStorage storage,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.storage = storage;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    // ------------------------------------------------------------------ #54 可复用保护检查接口

    /** 指定素材（任意版本）是否正被 queued/running 合成作业引用。 */
    public boolean isAssetInUse(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return false;
        }
        return countActive("ci.asset_id = :value", new MapSqlParameterSource().addValue("value", assetId)) > 0;
    }

    /** 指定素材的精确版本是否正被 queued/running 合成作业引用。 */
    public boolean isAssetVersionInUse(String assetId, long assetVersion) {
        if (assetId == null || assetId.isBlank() || assetVersion < 1) {
            return false;
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("assetId", assetId)
                .addValue("version", assetVersion);
        return countActive("ci.asset_id = :assetId AND ci.asset_version = :version", params) > 0;
    }

    /** 指定对象键是否正被 queued/running 合成作业作为输入快照引用。 */
    public boolean isObjectKeyInUse(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return false;
        }
        return countActive("ci.object_key = :value", new MapSqlParameterSource().addValue("value", objectKey)) > 0;
    }

    /**
     * 旧版本内容（资产 ID + 版本号 + 对象键）是否受活跃合成保护。
     * 素材更新服务在切换当前内容指针前/持锁事务中调用，为 true 时应改用延迟清理而非立即删除旧对象。
     */
    public boolean isVersionProtected(String assetId, long assetVersion, String objectKey) {
        return isAssetVersionInUse(assetId, assetVersion) || isObjectKeyInUse(objectKey);
    }

    /** 指定素材+版本的活跃合成引用数量。 */
    public long countActiveReferences(String assetId, long assetVersion) {
        if (assetId == null || assetId.isBlank() || assetVersion < 1) {
            return 0L;
        }
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("assetId", assetId)
                .addValue("version", assetVersion);
        return countActive("ci.asset_id = :assetId AND ci.asset_version = :version", params);
    }

    /** 指定素材（任意版本）的活跃合成引用数量。 */
    public long countActiveReferencesForAsset(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return 0L;
        }
        return countActive("ci.asset_id = :value", new MapSqlParameterSource().addValue("value", assetId));
    }

    /** 指定素材的历史（含终态）合成引用总数。 */
    public long countAllReferencesForAsset(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return 0L;
        }
        Long count = jdbc.queryForObject("SELECT count(*) FROM composition_input ci WHERE ci.asset_id = :value",
                Map.of("value", assetId), Long.class);
        return count == null ? 0L : count;
    }

    /** 指定素材正被哪些版本占用（升序，供 #54 同步/提示决策）。 */
    public List<Long> activeVersionsForAsset(String assetId) {
        if (assetId == null || assetId.isBlank()) {
            return List.of();
        }
        return jdbc.queryForList("""
                SELECT DISTINCT ci.asset_version
                FROM composition_input ci
                JOIN composition_job cj ON cj.id = ci.job_id
                WHERE cj.status IN ('queued', 'running') AND ci.asset_id = :value
                ORDER BY ci.asset_version
                """, Map.of("value", assetId), Long.class);
    }

    // ------------------------------------------------------------------ 延迟清理登记与收敛

    /**
     * 在当前更新事务内登记被替换的旧版本对象。必须由已持有 {@code asset_item} 行锁的调用方在同一事务调用，
     * 以便保护检查与登记原子生效；{@code ON CONFLICT DO NOTHING} 保证幂等重试不重复登记。
     */
    public void deferReplacedObjects(String assetId, long assetVersion, String originalKey, String thumbnailKey,
            String previewKey, String reason) {
        String safeReason = "deleted".equals(reason) ? "deleted" : "updated";
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        deferOne(assetId, assetVersion, originalKey, "original", safeReason, now);
        deferOne(assetId, assetVersion, thumbnailKey, "thumbnail", safeReason, now);
        deferOne(assetId, assetVersion, previewKey, "preview", safeReason, now);
    }

    private void deferOne(String assetId, long assetVersion, String objectKey, String role, String reason,
            OffsetDateTime now) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        jdbc.update("""
                INSERT INTO asset_stale_object (object_key, asset_id, asset_version, role, reason, created_at)
                VALUES (:objectKey, :assetId, :assetVersion, :role, :reason, :now)
                ON CONFLICT (object_key) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("objectKey", objectKey)
                .addValue("assetId", assetId)
                .addValue("assetVersion", assetVersion)
                .addValue("role", role)
                .addValue("reason", reason)
                .addValue("now", now));
    }

    /**
     * 清理当前满足条件的延迟旧对象：不再被 queued/running 合成引用（按精确对象键或资产版本），
     * 且不再是活动 ready 素材的当前原件/缩略图/预览对象。逐行尽力删除，存储失败保留登记供后续重试；
     * 本方法永不向调用方抛出存储/数据库异常，避免清理影响作业终态或更新主流程。
     */
    public void cleanupEligibleObjects() {
        try {
            List<String> skippedKeys = new ArrayList<>();
            while (true) {
                String exclusion = skippedKeys.isEmpty() ? "" : "\n AND s.object_key NOT IN (:skippedKeys)";
                // 短事务只查询一批可清理对象并立刻结束，远程存储删除不在数据库事务内执行，避免拖垮连接池。
                MapSqlParameterSource params = new MapSqlParameterSource();
                if (!skippedKeys.isEmpty()) {
                    params.addValue("skippedKeys", skippedKeys);
                }
                List<StaleObjectRow> rows = transactionTemplate.execute(status -> jdbc.query("""
                        SELECT s.object_key, s.asset_id, s.asset_version
                        FROM asset_stale_object s
                        WHERE NOT EXISTS (
                            SELECT 1 FROM composition_input ci
                            JOIN composition_job cj ON cj.id = ci.job_id
                            WHERE cj.status IN ('queued', 'running')
                              AND (ci.object_key = s.object_key
                                   OR (ci.asset_id = s.asset_id AND ci.asset_version = s.asset_version))
                        )
                        AND NOT EXISTS (
                            SELECT 1 FROM asset_item a
                            WHERE a.status = 'ready' AND a.deleted_at IS NULL
                              AND (a.object_key = s.object_key
                                   OR a.thumbnail_key = s.object_key
                                   OR a.preview_key = s.object_key)
                        )""" + exclusion + """

                        ORDER BY s.object_key
                        LIMIT 100
                        FOR UPDATE OF s SKIP LOCKED
                        """, params, (rs, rowNum) -> new StaleObjectRow(rs.getString("object_key"),
                        rs.getString("asset_id"), rs.getLong("asset_version"))));
                if (rows == null || rows.isEmpty()) {
                    return;
                }
                for (StaleObjectRow row : rows) {
                    try {
                        storage.delete(row.objectKey());
                        // 删除对象成功后再用短事务条件删行；删除前再次确认未被活跃合成或活动素材重新引用。
                        transactionTemplate.executeWithoutResult(status -> jdbc.update("""
                                DELETE FROM asset_stale_object s
                                WHERE s.object_key = :key
                                  AND NOT EXISTS (
                                      SELECT 1 FROM composition_input ci
                                      JOIN composition_job cj ON cj.id = ci.job_id
                                      WHERE cj.status IN ('queued', 'running')
                                        AND (ci.object_key = s.object_key
                                             OR (ci.asset_id = s.asset_id AND ci.asset_version = s.asset_version))
                                  )
                                  AND NOT EXISTS (
                                      SELECT 1 FROM asset_item a
                                      WHERE a.status = 'ready' AND a.deleted_at IS NULL
                                        AND (a.object_key = s.object_key
                                             OR a.thumbnail_key = s.object_key
                                             OR a.preview_key = s.object_key)
                                  )
                                """, Map.of("key", row.objectKey())));
                    } catch (RuntimeException exception) {
                        skippedKeys.add(row.objectKey());
                        log.warn("延迟清理旧对象失败 assetId={} version={}: {}", row.assetId(), row.assetVersion(),
                                exception.getClass().getSimpleName());
                    }
                }
            }
        } catch (RuntimeException exception) {
            log.warn("延迟清理旧对象批次失败: {}", exception.getClass().getSimpleName());
        }
    }

    private long countActive(String condition, MapSqlParameterSource params) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM composition_input ci
                JOIN composition_job cj ON cj.id = ci.job_id
                WHERE cj.status IN ('queued', 'running') AND """ + " " + condition, params, Long.class);
        return count == null ? 0L : count;
    }

    private record StaleObjectRow(String objectKey, String assetId, long assetVersion) {
    }
}
