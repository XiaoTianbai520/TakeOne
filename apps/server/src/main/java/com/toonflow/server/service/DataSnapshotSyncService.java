package com.toonflow.server.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PathSandbox;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.entity.AiLanguageProvider;
import com.toonflow.server.entity.AiMediaProvider;
import com.toonflow.server.entity.SkillMeta;
import com.toonflow.server.entity.SysPersonalization;
import com.toonflow.server.entity.SysSetting;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.mapper.AiLanguageProviderMapper;
import com.toonflow.server.mapper.AiMediaProviderMapper;
import com.toonflow.server.mapper.SkillMetaMapper;
import com.toonflow.server.mapper.SysPersonalizationMapper;
import com.toonflow.server.mapper.SysSettingMapper;
import com.toonflow.server.mapper.SysUserMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 数据库始终是权威源；按用户把派生快照同步到 data/users/&lt;userId&gt;/（PRD 7.5 · DEC-11）。
 * 恢复队列只保存「待对账的用户 ID」，不保存可能过期的文件内容；
 * 磁盘根目录不再存放任何用户快照，避免多用户互相覆盖。
 */
@Service
public class DataSnapshotSyncService implements ApplicationRunner {
    private static final Logger LOG = LoggerFactory.getLogger(DataSnapshotSyncService.class);
    private final SysUserMapper userMapper;
    private final SysSettingMapper settingMapper;
    private final SysPersonalizationMapper personalizationMapper;
    private final AiLanguageProviderMapper languageProviderMapper;
    private final AiMediaProviderMapper mediaProviderMapper;
    private final SkillMetaMapper skillMapper;
    private final ObjectMapper json;
    private final PathSandbox sandbox;
    private final TransactionTemplate readTransaction;
    private final Path configuredRoot;
    private final int maxAttempts;
    private final long initialBackoffMs;
    private final boolean enabled;
    // ACT: MVP 规模小，对账串行执行；用户量显著增长后再按 userId 分片。
    private final ReentrantLock syncLock = new ReentrantLock(true);
    /** 待对账用户（-1 表示全量巡检），按 userId 去重。 */
    private final ConcurrentSkipListSet<Long> pendingUsers = new ConcurrentSkipListSet<>();
    /** 单用户快照写入串行锁：账号删除与快照写入互斥，避免删除后又被并发对账重建。 */
    private final java.util.concurrent.ConcurrentHashMap<Long, ReentrantLock> userLocks =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** 已删除（或正在删除）的用户：其快照一律不再写回。 */
    private final java.util.Set<Long> frozenUsers = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final AtomicLong requested = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final LongAdder attempts = new LongAdder();
    private final LongAdder failures = new LongAdder();
    private final LongAdder repairedFiles = new LongAdder();
    private volatile Instant lastSuccessfulReconciliation;
    private volatile Instant lastFailureAt;
    private volatile String lastErrorType;
    private volatile List<String> pendingItems = List.of();
    private volatile boolean started;

    public DataSnapshotSyncService(SysUserMapper userMapper, SysSettingMapper settingMapper,
            SysPersonalizationMapper personalizationMapper, AiLanguageProviderMapper languageProviderMapper,
            AiMediaProviderMapper mediaProviderMapper, SkillMetaMapper skillMapper, ObjectMapper json,
            PathSandbox sandbox, PlatformTransactionManager transactionManager,
            @Value("${toonflow.data-dir}") String dataDirectory,
            @Value("${toonflow.snapshot.max-attempts}") int maxAttempts,
            @Value("${toonflow.snapshot.initial-backoff-ms}") long initialBackoffMs,
            @Value("${toonflow.snapshot.enabled:false}") boolean enabled) {
        if (maxAttempts < 1 || maxAttempts > 10 || initialBackoffMs < 1 || initialBackoffMs > 5000) {
            throw new IllegalArgumentException("快照重试次数须为 1~10，初始退避须为 1~5000ms");
        }
        this.enabled = enabled;
        this.userMapper = userMapper;
        this.settingMapper = settingMapper;
        this.personalizationMapper = personalizationMapper;
        this.languageProviderMapper = languageProviderMapper;
        this.mediaProviderMapper = mediaProviderMapper;
        this.skillMapper = skillMapper;
        this.json = json;
        this.sandbox = sandbox;
        this.configuredRoot = Path.of(dataDirectory).toAbsolutePath().normalize();
        this.maxAttempts = maxAttempts;
        this.initialBackoffMs = initialBackoffMs;
        this.readTransaction = new TransactionTemplate(transactionManager);
        // afterCommit 回调时原事务资源可能尚未释放，必须开启独立事务读取已提交状态。
        this.readTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        // 快照读取必须看到调用前已提交的最新数据（如账号删除）；REPEATABLE_READ 会沿用旧快照写出已删用户的数据。
        this.readTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.readTransaction.setReadOnly(true);
    }

    public static Path userDirectory(Path dataRoot, long userId) {
        return dataRoot.resolve("users").resolve(Long.toString(userId));
    }

    /**
     * 事务内调用：提交后同步该用户快照；回滚不会触发磁盘同步。
     *
     * <p>同步在保存请求内完成（afterCommit 时 flush），因此保存成功后紧随其后的请求即可读到新配置；
     * 失败自动重试，最终进入后台恢复队列，不静默忽略。</p>
     */
    public UserSync synchronousAfterCommit(long userId) {
        UserSync sync = new UserSync(userId);
        if (!enabled) {
            return sync;
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(sync);
        } else {
            sync.flush();
        }
        return sync;
    }

    /** 兼容既有调用点：保存事务提交后同步该用户快照。 */
    public void syncAfterCommit(long userId) {
        synchronousAfterCommit(userId);
    }

    /** 事务提交后的磁盘迁移等场景使用：只登记意图，下次对账统一处理。 */
    public void requestUserSync(long userId) {
        if (!enabled) {
            return;
        }
        requested.incrementAndGet();
        pendingUsers.add(userId);
        recoverPending();
    }

    /**
     * 单用户快照写入与账号删除必须串行：删除期间冻结该用户的快照写入。
     *
     * <p>锁序固定为「用户锁 → 对账锁」：本方法只获取用户锁，事务提交后由 {@link #synchronizeWithRetry()}
     * 在对账锁内再次取用户锁完成清理；对账线程从不反向获取用户锁，因此不会死锁。</p>
     */
    public <T> T withUserFrozen(long userId, java.util.concurrent.Callable<T> operation) {
        ReentrantLock lock = userLock(userId);
        lock.lock();
        try {
            frozenUsers.add(userId);
            return operation.call();
        } catch (RuntimeException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IllegalStateException("账号删除过程中发生异常", exception);
        } finally {
            try {
                // 账号已不存在时保留冻结标记，后续任何对账都不会再为其写回个人空间。
                if (userMapper.selectById(userId) != null) {
                    frozenUsers.remove(userId);
                }
            } finally {
                lock.unlock();
            }
        }
    }

    /**
     * 删除账号的个人空间目录。调用方必须已持有该用户锁（见 {@link #withUserFrozen}），
     * 因此不会与任何快照写入并发；目录不存在时幂等返回。
     */
    public void removeUserDirectory(long userId) throws IOException {
        Path users = configuredRoot.resolve("users");
        Path target = users.resolve(Long.toString(userId));
        if (!java.nio.file.Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        deleteDirectory(target);
        LOG.info("event=snapshot_user_dir_removed userId={}", userId);
    }

    private ReentrantLock userLock(long userId) {
        return userLocks.computeIfAbsent(userId, key -> new ReentrantLock(true));
    }

    /** 立即同步单个用户（供测试/运维入口复用）。 */
    public void syncUser(long userId) {
        requested.incrementAndGet();
        pendingUsers.add(userId);
        synchronizeWithRetry();
    }

    /**
     * 保存请求的提交后同步：直接对该用户重试并返回结果。
     * 不经过「队列 + 发现性重试」，避免其它线程恰好成功的轮次掩盖本次失败，
     * 也避免多线程同时消费同一批待对账用户。失败时异常原样抛给调用方。
     */
    private void flushUserNow(long userId) {
        ReentrantLock lock = userLock(userId);
        lock.lock();
        try {
            if (frozenUsers.contains(userId)) {
                // 账号正在被删除或已删除：绝不写回个人空间。
                LOG.info("event=snapshot_user_flush_skipped userId={} reason=frozen", userId);
                return;
            }
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                attempts.increment();
                try {
                    reconcile(List.of(userId));
                    lastSuccessfulReconciliation = Instant.now();
                    lastErrorType = null;
                    LOG.info("event=snapshot_user_flushed userId={} repairedFiles={}", userId,
                            repairedFiles.sum());
                    return;
                } catch (IOException | RuntimeException exception) {
                    failures.increment();
                    lastFailureAt = Instant.now();
                    lastErrorType = exception.getClass().getSimpleName();
                    pendingItems = List.of("users:" + userId);
                    // 不打印底层 message、SQL 或快照正文，防止 apiKey / 数据库凭据泄露。
                    LOG.error("event=snapshot_user_flush_failed userId={} attempt={} errorType={}", userId,
                            attempt, lastErrorType);
                    if (attempt >= maxAttempts || !pauseBeforeRetry(attempt)) {
                        // 数据库已提交；保留恢复意图，由后台队列继续对账。
                        requested.incrementAndGet();
                        pendingUsers.add(userId);
                        throw new BusinessException(500, "数据库已提交，但文件快照同步失败，已加入后台恢复队列",
                                Map.of("partial", true, "code", "SNAPSHOT_SYNC_PENDING"));
                    }
                }
            }
        } finally {
            lock.unlock();
        }
    }

    /**
     * 单用户提交后同步句柄：afterCommit 时在保存请求内完成磁盘写入，使「保存成功即可读」成立。
     * 失败已由 flushUserNow 重试并转入后台恢复队列，这里不再向 HTTP 层扩散异常。
     */
    public final class UserSync implements TransactionSynchronization {
        private final long userId;
        private volatile boolean flushed;

        private UserSync(long userId) {
            this.userId = userId;
        }

        @Override
        public void afterCommit() {
            flush();
        }

        /** 幂等：显式调用与 afterCommit 重复触发时只执行一次。 */
        public synchronized void flush() {
            if (flushed) {
                return;
            }
            flushed = true;
            try {
                flushUserNow(userId);
            } catch (RuntimeException exception) {
                // 已记录结构化日志并进入恢复队列；保存接口保持既有语义，由后台完成恢复。
                LOG.warn("event=snapshot_flush_deferred userId={} errorType={}", userId,
                        exception.getClass().getSimpleName());
            }
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            started = true;
            LOG.info("event=snapshot_sync_disabled reason=java_native_engine");
            return;
        }
        requested.incrementAndGet();
        pendingUsers.add(-1L);
        try {
            recoverPending();
        } finally {
            started = true;
        }
    }

    /** 周期全量对账同时覆盖提交后回调遗漏、快照外部修改及进程中断后的恢复。 */
    @Scheduled(initialDelayString = "${toonflow.snapshot.reconciliation-delay-ms}",
            fixedDelayString = "${toonflow.snapshot.reconciliation-delay-ms}")
    public void reconcilePeriodically() {
        if (enabled && started) {
            requested.incrementAndGet();
            pendingUsers.add(-1L);
            recoverPending();
        }
    }

    @Scheduled(initialDelayString = "${toonflow.snapshot.recovery-delay-ms}",
            fixedDelayString = "${toonflow.snapshot.recovery-delay-ms}")
    public void recoverContinuously() {
        if (enabled && started && (!pendingUsers.isEmpty() || requested.get() > completed.get())) {
            recoverPending();
        }
    }

    public SyncStatus getStatus() {
        return new SyncStatus(requested.get(), completed.get(), attempts.sum(), failures.sum(), repairedFiles.sum(),
                !pendingUsers.isEmpty() || requested.get() > completed.get(), pendingItems,
                lastSuccessfulReconciliation, lastFailureAt, lastErrorType);
    }

    private void recoverPending() {
        try {
            synchronizeWithRetry();
        } catch (BusinessException exception) {
            LOG.warn("event=snapshot_recovery_pending requested={} completed={} pendingItems={}",
                    requested.get(), completed.get(), pendingItems);
        }
    }

    private synchronized void synchronizeWithRetry() {
        syncLock.lock();
        try {
            if (requested.get() <= completed.get() && pendingUsers.isEmpty()) {
                return;
            }
            for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                long generation = requested.get();
                attempts.increment();
                List<Long> batch = drain();
                try {
                    reconcile(batch);
                    completed.set(generation);
                    pendingItems = List.of();
                    lastErrorType = null;
                    lastSuccessfulReconciliation = Instant.now();
                    LOG.info("event=snapshot_reconciliation_succeeded generation={} users={} repairedFiles={} pending={}",
                            generation, batch, repairedFiles.sum(), !pendingUsers.isEmpty());
                    return;
                } catch (IOException | RuntimeException exception) {
                    // 失败批次放回队列，下个周期继续恢复。
                    pendingUsers.addAll(batch);
                    failures.increment();
                    lastFailureAt = Instant.now();
                    lastErrorType = exception.getClass().getSimpleName();
                    pendingItems = batch.isEmpty() ? List.of("reconciliation") : List.of("users:" + batch.size());
                    // 不打印底层 message、SQL 或快照正文，防止 apiKey / 数据库凭据泄露。
                    LOG.error("event=snapshot_sync_failed attempt={} maxAttempts={} errorType={} pendingItems={}",
                            attempt, maxAttempts, lastErrorType, pendingItems);
                    if (attempt < maxAttempts && !pauseBeforeRetry(attempt)) {
                        break;
                    }
                }
            }
            throw new BusinessException(500, "数据库已提交，但文件快照同步失败，已加入后台恢复队列",
                    Map.of("partial", true, "code", "SNAPSHOT_SYNC_PENDING"));
        } finally {
            syncLock.unlock();
        }
    }

    private List<Long> drain() {
        List<Long> batch = new ArrayList<>();
        for (Long userId : pendingUsers) {
            if (pendingUsers.remove(userId)) {
                batch.add(userId);
            }
        }
        if (batch.contains(-1L)) {
            batch.clear();
            batch.add(-1L);
            pendingUsers.clear();
        }
        return batch;
    }

    private boolean pauseBeforeRetry(int attempt) {
        try {
            Thread.sleep(Math.min(5000, initialBackoffMs * (1L << (attempt - 1))));
            return true;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            LOG.warn("event=snapshot_retry_interrupted pendingItems={}", pendingItems);
            return false;
        }
    }

    private void reconcile(List<Long> batch) throws IOException {
        pendingItems = List.of("database");
        boolean all = batch.contains(-1L);
        List<Long> userIds = all ? loadActiveUsers() : batch;
        // 事务回调内必须返回 JSON 可读结构，因此以 Object 承载再转回。
        @SuppressWarnings("unchecked")
        Map<Long, Map<String, byte[]>> snapshots = (Map<Long, Map<String, byte[]>>) Objects.requireNonNull(
                readTransaction.execute(status -> loadSnapshots(userIds)), "快照读取事务尚未返回结果");
        pendingItems = List.of("dataRoot");
        Path root = sandbox.initializeRoot(configuredRoot);
        // 单用户对账不得创建/重建 data/users 本身：账号删除后这里若「确保存在」，会把已删除的个人空间重新建出来。
        Path usersRoot = all
                ? sandbox.createDirectories(root, "users")
                : root.resolve("users");
        if (!all && !java.nio.file.Files.isDirectory(usersRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            LOG.info("event=snapshot_users_root_absent skipped={}", userIds);
            return;
        }
        for (Long userId : userIds) {
            Map<String, byte[]> files = snapshots.get(userId);
            if (files == null) {
                // 账号已不存在（或非 active）：对账只负责删除残留个人目录，绝不重建。
                if (!all && java.nio.file.Files.isDirectory(usersRoot, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    Path stale = usersRoot.resolve(Long.toString(userId));
                    if (java.nio.file.Files.exists(stale, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                        deleteDirectory(stale);
                        LOG.info("event=snapshot_orphan_user_removed userId={}", userId);
                    }
                }
                continue;
            }
            if (!frozenUsers.contains(userId)) {
                reconcileUser(usersRoot, userId, files);
            }
        }
        // 清理范围必须与对账范围一致：
        // 单用户对账只允许动该用户目录；只有全量对账才扫描 data/users，且依据权威有效用户集合判定孤儿。
        if (all) {
            java.util.Set<Long> valid = new HashSet<>(userIds);
            try (var stream = java.nio.file.Files.newDirectoryStream(usersRoot)) {
                for (Path entry : stream) {
                    String name = entry.getFileName().toString();
                    if (name.matches("\\d+") && !valid.contains(Long.parseLong(name))) {
                        deleteDirectory(entry);
                    }
                }
            }
        }
    }

    private void reconcileUser(Path usersRoot, long userId, Map<String, byte[]> snapshots) throws IOException {
        // 写入前的存在性二次检查：与删除并发时，即使本批数据来自旧快照，也不再重建目录。
        List<SysUser> current = userMapper.selectBatchIds(List.of(userId));
        if (current.isEmpty() || !"active".equals(current.getFirst().getStatus())
                || frozenUsers.contains(userId)) {
            LOG.info("event=snapshot_user_write_skipped userId={} reason=gone", userId);
            return;
        }
        Path userRoot = sandbox.createDirectories(usersRoot, Long.toString(userId));
        sandbox.createDirectories(userRoot, "providers");
        sandbox.createDirectories(userRoot, "memories");
        List<String> pending = new ArrayList<>(snapshots.keySet());
        for (String document : List.of("memories/memory.md", "AGENTS.md")) {
            if (!snapshots.containsKey(document)) {
                pending.add(document);
            }
        }
        for (String fileName : sandbox.listFiles(userRoot, "providers")) {
            if (fileName.endsWith(".ts") && !snapshots.containsKey("providers/" + fileName)) {
                pending.add("providers/" + fileName);
            }
        }
        pendingItems = pending.stream().map(path -> userId + "/" + path).toList();
        for (String path : List.copyOf(pending)) {
            byte[] bytes = snapshots.get(path);
            Path target = sandbox.resolve(userRoot, path);
            boolean exists = java.nio.file.Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS);
            boolean changed = false;
            if (bytes == null) {
                if (exists) {
                    sandbox.deleteFile(userRoot, path);
                }
            } else if (!exists) {
                // 新建快照：目标文件尚不存在，使用基于父目录的原子写入。
                sandbox.writeNewFileAtomic(userRoot, path, bytes);
                changed = true;
            } else {
                changed = sandbox.synchronizeFile(userRoot, path, bytes);
            }
            if (changed) {
                repairedFiles.increment();
                LOG.info("event=snapshot_file_repaired userId={} file={} revision={}", userId, path,
                        RevisionUtils.sha256(bytes));
            }
        }
    }

    private void deleteDirectory(Path target) throws IOException {
        if (java.nio.file.Files.isSymbolicLink(target)) {
            java.nio.file.Files.delete(target);
            return;
        }
        java.nio.file.Files.walkFileTree(target, new java.nio.file.SimpleFileVisitor<>() {
            @Override
            public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                    throws IOException {
                java.nio.file.Files.delete(file);
                return java.nio.file.FileVisitResult.CONTINUE;
            }

            @Override
            public java.nio.file.FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                java.nio.file.Files.delete(dir);
                return java.nio.file.FileVisitResult.CONTINUE;
            }
        });
    }

    private List<Long> loadActiveUsers() {
        return userMapper.selectList(null).stream().filter(user -> "active".equals(user.getStatus()))
                .map(SysUser::getId).sorted().toList();
    }

    private Map<Long, Map<String, byte[]>> loadSnapshots(List<Long> userIds) {
        Map<Long, Map<String, byte[]>> result = new LinkedHashMap<>();
        if (userIds.isEmpty()) {
            return result;
        }
        Map<Long, ObjectNode> settings = new LinkedHashMap<>();
        for (Long userId : userIds) {
            ObjectNode node = json.createObjectNode();
            settings.put(userId, node);
        }
        // 以当前时刻的账号存在性为准：并发删除提交后，本批即便拿到旧请求也会被判定为用户已不存在而跳过。
        java.util.Set<Long> existing = new HashSet<>();
        for (SysUser user : userMapper.selectBatchIds(userIds)) {
            if ("active".equals(user.getStatus())) {
                existing.add(user.getId());
            }
        }
        for (Long userId : userIds) {
            if (!existing.contains(userId)) {
                result.put(userId, null);
            }
        }
        if (existing.isEmpty()) {
            return result;
        }
        settingMapper.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.<SysSetting>lambdaQuery()
                        .in(SysSetting::getUserId, userIds))
                .stream().sorted(java.util.Comparator.comparing(SysSetting::getSettingKey))
                .filter(setting -> !excludedSetting(setting.getSettingKey()))
                .forEach(setting -> settings.get(setting.getUserId())
                        .set(setting.getSettingKey(), setting.getSettingValue()));
        for (ObjectNode node : settings.values()) {
            if (node.path("personalization").isObject()) {
                ((ObjectNode) node.get("personalization")).remove(List.of("memory", "agents"));
            }
        }
        Map<Long, List<AiLanguageProvider>> languages = new LinkedHashMap<>();
        for (AiLanguageProvider provider : languageProviderMapper.selectList(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<AiLanguageProvider>lambdaQuery()
                        .in(AiLanguageProvider::getUserId, userIds)
                        .orderByAsc(AiLanguageProvider::getProviderId))) {
            languages.computeIfAbsent(provider.getUserId(), id -> new ArrayList<>()).add(provider);
        }
        for (Long userId : userIds) {
            ObjectNode settingsNode = settings.get(userId);
            List<AiLanguageProvider> providers = languages.getOrDefault(userId, List.of());
            ArrayNode array = json.createArrayNode();
            ArrayNode enabled = json.createArrayNode();
            for (AiLanguageProvider provider : providers) {
                ObjectNode value = array.addObject();
                value.put("id", provider.getProviderId());
                value.put("label", provider.getLabel());
                value.put("apiUrl", provider.getApiUrl());
                value.put("protocol", provider.getProtocol());
                value.put("apiKey", provider.getApiKey());
                value.set("models", provider.getModels());
                value.put("enabled", provider.getEnabled());
                if (Boolean.TRUE.equals(provider.getEnabled())) {
                    enabled.add(value.deepCopy());
                }
            }
            if (!array.isEmpty()) {
                settingsNode.set("providers", array);
            } else {
                settingsNode.remove("providers");
            }
            // 兼容 Bun 配置读取路径；供应商数据始终由独立权威表派生。
            settingsNode.set("customProviders", enabled);
        }

        Map<Long, Map<String, byte[]>> snapshots = new LinkedHashMap<>();
        for (Long userId : userIds) {
            snapshots.put(userId, new LinkedHashMap<>(buildUserSnapshots(userId, settings.get(userId))));
        }
        return snapshots;
    }

    private Map<String, byte[]> buildUserSnapshots(long userId, ObjectNode settings) {
        Map<String, byte[]> snapshots = new LinkedHashMap<>();
        ObjectNode mediaProviders = json.createObjectNode();
        ObjectNode mediaConfigs = json.createObjectNode();
        Set<String> fileNames = new HashSet<>();
        for (AiMediaProvider provider : mediaProviderMapper.selectList(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<AiMediaProvider>lambdaQuery()
                        .eq(AiMediaProvider::getUserId, userId)
                        .orderByAsc(AiMediaProvider::getProviderId))) {
            String fileName = provider.getFileName();
            if (fileName == null || !fileName.matches("[a-z][a-zA-Z0-9]{0,95}\\.ts")
                    || fileName.matches("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])\\.ts")
                    || !fileNames.add(fileName.toLowerCase(Locale.ROOT))) {
                throw new IllegalStateException("数据库媒体供应商文件名无效或重复");
            }
            addDocument(snapshots, "providers/" + fileName, provider.getSourceCode(), provider.getRevision());
            ObjectNode value = mediaProviders.putObject(provider.getProviderId());
            value.set("config", provider.getConfig());
            value.put("enabled", provider.getEnabled());
            value.set("models", provider.getModels());
            mediaConfigs.set(provider.getProviderId(), provider.getConfig());
        }
        settings.remove(List.of("mediaProviders", "mediaProviderConfigs"));
        if (!mediaProviders.isEmpty()) {
            settings.set("mediaProviders", mediaProviders);
            settings.set("mediaProviderConfigs", mediaConfigs);
        }
        for (SysPersonalization document : personalizationMapper.selectList(
                com.baomidou.mybatisplus.core.toolkit.Wrappers.<SysPersonalization>lambdaQuery()
                        .eq(SysPersonalization::getUserId, userId))) {
            String path = switch (document.getDocType()) {
                case "memory" -> "memories/memory.md";
                case "agents" -> "AGENTS.md";
                default -> throw new IllegalStateException("数据库个性化文档类型无效");
            };
            addDocument(snapshots, path, document.getContent(), document.getRevision());
        }
        ObjectNode envelope = json.createObjectNode();
        envelope.set("settings", settings);
        envelope.set("toolConfigs", settings.path("toolConfigs").isMissingNode()
                ? json.createObjectNode() : settings.get("toolConfigs"));
        ArrayNode disabledSkills = envelope.putArray("disabledSkills");
        skillMapper.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.<SkillMeta>lambdaQuery()
                        .eq(SkillMeta::getUserId, userId))
                .stream().filter(skill -> Boolean.FALSE.equals(skill.getEnabled()))
                .map(SkillMeta::getSkillName).sorted().forEach(disabledSkills::add);
        try {
            snapshots.put("settings.json", json.writerWithDefaultPrettyPrinter().writeValueAsBytes(envelope));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("配置快照序列化失败");
        }
        return snapshots;
    }

    private boolean excludedSetting(String key) {
        return key.equals("memory") || key.equals("agents") || key.startsWith("desktopUpdate") || key.equals("mcp")
                || key.equals("ffmpeg") || key.equals("ffmpegMode");
    }

    private void addDocument(Map<String, byte[]> snapshots, String path, String content, String revision) {
        if (content == null || revision == null || !RevisionUtils.sha256(content).equals(revision)) {
            throw new IllegalStateException("数据库文档正文与 revision 不一致");
        }
        snapshots.put(path, content.getBytes(StandardCharsets.UTF_8));
    }

    /** 单用户快照目标目录：data/users/&lt;userId&gt;。 */
    public Path userRoot(long userId) throws IOException {
        Path data = sandbox.initializeRoot(configuredRoot);
        Path users = sandbox.createDirectories(data, "users");
        return sandbox.createDirectories(users, Long.toString(userId));
    }

    public record SyncStatus(long requestedGeneration, long completedGeneration, long attempts, long failures,
            long repairedFiles, boolean recoveryPending, List<String> pendingItems,
            Instant lastSuccessfulReconciliation, Instant lastFailureAt, String lastErrorType) {
    }
}
