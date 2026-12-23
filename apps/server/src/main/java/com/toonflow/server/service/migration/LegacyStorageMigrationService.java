package com.toonflow.server.service.migration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.auth.CurrentUser;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.agent.runtime.MentionSourceService;
import com.toonflow.server.service.asset.AssetDtos;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.skill.SkillPackage;
import com.toonflow.server.service.skill.SkillPaths;
import com.toonflow.server.service.skill.SkillRepository;
import com.toonflow.server.service.workspacefile.WorkspaceFileKinds;
import com.toonflow.server.service.workspacefile.WorkspaceFileRepository;
import com.toonflow.server.service.workspacefile.WorkspacePaths;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.service.migration.LegacyMigrationContentRules.Blocked;
import com.toonflow.server.service.migration.LegacyMigrationContentRules.ContentCheck;
import com.toonflow.server.service.migration.LegacyMigrationContentRules.ParseResult;
import com.toonflow.server.storage.StorageObjectKeys;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Issue #40：存量本地目录到对象存储 + 逻辑元数据的迁移、校验清单与一次性切换。
 *
 * <p>设计约束：</p>
 * <ul>
 *   <li>只读旧目录，绝不移动/覆盖/删除旧文件；对象写入 {@code migrations/<jobId>/} 独立命名空间，不覆盖既有对象。</li>
 *   <li>入库 ID 由「迁移版本 + 稳定来源键」派生，重试同一任务复用同一 ID/对象键；先 PUT 对象并读回校验，再事务写元数据。</li>
 *   <li>所有文件访问不跟随符号链接；路径逐段校验；报告/错误信息不回显磁盘绝对路径、URL 或凭据。</li>
 *   <li>失败按条目保留并继续其它条目；重试同一任务会重新扫描旧目录、清理已解决的阻断项、修复缺失对象后复核。</li>
 *   <li>切换前强制复核对象存在性/校验和与权威表；回滚只改开关，不删除新数据也不动旧目录。</li>
 * </ul>
 */
@Service
public class LegacyStorageMigrationService {
    public static final String KIND_ASSET = "personal_asset";
    public static final String KIND_ASSET_FOLDER = "personal_asset_folder";
    public static final String KIND_SKILL = "personal_skill";
    public static final String KIND_SKILL_FILE = "personal_skill_file";
    public static final String KIND_WORKSPACE_FILE = "workspace_file";
    public static final String KIND_WORKSPACE_DIR = "workspace_directory";
    public static final String KIND_MENTION = "assistant_mention";

    private static final long MAX_ASSET_BYTES = 256L * 1024 * 1024;
    private static final long MAX_WORKSPACE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_MENTION_TEXT_BYTES = 400_000L;
    private static final int MAX_MENTION_TEXT_CHARS = 100_000;
    private static final Pattern NUMERIC = Pattern.compile("^[0-9]{1,19}$");
    private static final Pattern CONTROL = Pattern.compile("[\\x00-\\x1F\\x7F]");

    private final LegacyStorageMigrationRepository repo;
    private final ObjectStorage storage;
    private final AssetRepository assets;
    private final AssetLibraryService assetLibraryService;
    private final MentionSourceService mentionSourceService;
    private final SkillRepository skills;
    private final WorkspaceFileRepository workspaceFiles;
    private final ObjectMapper json;
    private final LegacyMigrationContentRules contentRules;
    private final Path dataRoot;
    private final ReentrantLock lock = new ReentrantLock();

    public LegacyStorageMigrationService(LegacyStorageMigrationRepository repo, ObjectStorage storage,
            AssetRepository assets, AssetLibraryService assetLibraryService,
            MentionSourceService mentionSourceService, SkillRepository skills, WorkspaceFileRepository workspaceFiles,
            ObjectMapper json, @Value("${toonflow.data-dir:./data}") String dataDir) {
        this.repo = repo;
        this.storage = storage;
        this.assets = assets;
        this.assetLibraryService = assetLibraryService;
        this.mentionSourceService = mentionSourceService;
        this.skills = skills;
        this.workspaceFiles = workspaceFiles;
        this.json = json;
        this.contentRules = new LegacyMigrationContentRules(json);
        this.dataRoot = Paths.get(dataDir).toAbsolutePath().normalize();
    }

    // ==================== 对外操作 ====================

    /** 迁移与切换状态（管理员）。 */
    public Map<String, Object> status() {
        return buildStatus(repo.state(), null);
    }

    public boolean legacyEndpointsDisabled() {
        return "cutover".equals(repo.state().phase());
    }

    public Map<String, Object> createJob(CurrentUser current) {
        current.requireAdmin();
        lock.lock();
        try {
            LegacyStorageMigrationRepository.StateRow state = repo.state();
            if ("cutover".equals(state.phase())) {
                throw conflict("CUTOVER_ACTIVE", "已切换为对象存储主读路径，如需重新迁移请先回滚", state.jobId());
            }
            LegacyStorageMigrationRepository.JobRow active = repo.activeJob();
            if (active != null) {
                throw conflict("MIGRATION_ALREADY_ACTIVE", "已存在迁移任务，请继续该任务或先回滚", active.id());
            }
            String jobId = UUID.randomUUID().toString();
            String namespace = "migrations/" + jobId + "/";
            repo.insertJob(jobId, dataRoot.toString(), namespace, current.id());
            runLocked(jobId, current.id());
            return jobView(repo.findJob(jobId));
        } finally {
            lock.unlock();
        }
    }

    /** 重试/续跑同一任务：failed / verified / rolled_back 均可。 */
    public Map<String, Object> runJob(String jobId, CurrentUser current) {
        current.requireAdmin();
        lock.lock();
        try {
            LegacyStorageMigrationRepository.StateRow state = repo.state();
            if ("cutover".equals(state.phase())) {
                throw conflict("CUTOVER_ACTIVE", "当前处于已切换状态，请先回滚再重跑迁移", state.jobId());
            }
            LegacyStorageMigrationRepository.JobRow job = requireJob(jobId);
            if ("running".equals(job.status())) {
                throw conflict("JOB_RUNNING", "迁移任务正在执行", jobId);
            }
            if ("cutover".equals(job.status())) {
                throw conflict("CUTOVER_ACTIVE", "任务已切换，请先回滚", jobId);
            }
            runLocked(jobId, current.id());
            return jobDetail(jobId);
        } finally {
            lock.unlock();
        }
    }

    public Map<String, Object> jobDetail(String jobId) {
        return jobView(requireJob(jobId));
    }

    public List<Map<String, Object>> entries(String jobId) {
        requireJob(jobId);
        List<Map<String, Object>> result = new ArrayList<>();
        for (LegacyStorageMigrationRepository.EntryRow row : repo.entries(jobId)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("itemKind", row.itemKind());
            item.put("sourceRef", row.sourceRef());
            item.put("ownerUserId", row.ownerUserId());
            item.put("projectId", row.projectId());
            item.put("targetId", row.targetId());
            item.put("status", row.status());
            item.put("sizeBytes", row.sizeBytes());
            item.put("sha256", row.sha256());
            result.add(item);
        }
        return result;
    }

    /** 一次性切换：要求任务已校验通过，并再次对对象存储与权威表做只读复核。 */
    public Map<String, Object> cutover(String jobId, CurrentUser current) {
        current.requireAdmin();
        lock.lock();
        try {
            LegacyStorageMigrationRepository.StateRow state = repo.state();
            if ("cutover".equals(state.phase())) {
                if (jobId.equals(state.jobId())) {
                    return buildStatus(state, null);
                }
                throw conflict("CUTOVER_ACTIVE", "已由其它迁移任务完成切换", state.jobId());
            }
            LegacyStorageMigrationRepository.JobRow job = requireJob(jobId);
            if (!"verified".equals(job.status())) {
                throw cutoverBlocked(jobId, "任务尚未通过校验，不能切换");
            }
            // 切换前重新只读复核（对象可能被删除/篡改，元数据可能被改动）。
            repo.clearIssues(jobId);
            List<LegacyStorageMigrationRepository.EntryRow> entries = repo.entries(jobId);
            Verification verification = verifyEntries(jobId, entries);
            if (!verification.blockingFree()) {
                persistReport(jobId, "failed", entries, "校验复核未通过");
                throw cutoverBlocked(jobId, "切换前复核未通过，已保留原运行路径");
            }
            repo.markCutover(jobId, current.id());
            repo.updateJobStatus(jobId, "verified", "cutover");
            repo.clearIssues(jobId);
            List<LegacyStorageMigrationRepository.EntryRow> after = repo.entries(jobId);
            verifyEntries(jobId, after);
            persistReport(jobId, "cutover", after, "已切换");
            LegacyStorageMigrationRepository.StateRow next = repo.state();
            return buildStatus(next, null);
        } finally {
            lock.unlock();
        }
    }

    /** 回滚切换开关：旧目录与旧读接口立即恢复；新数据与对象保留，供再次切换。 */
    public Map<String, Object> rollback(String jobId, CurrentUser current) {
        current.requireAdmin();
        lock.lock();
        try {
            LegacyStorageMigrationRepository.StateRow state = repo.state();
            if (!"cutover".equals(state.phase())) {
                throw conflict("NOT_IN_CUTOVER", "当前未处于已切换状态，无需回滚", state.jobId());
            }
            if (!jobId.equals(state.jobId())) {
                throw conflict("JOB_MISMATCH", "只能回滚当前生效的迁移任务", state.jobId());
            }
            int updated = repo.markRolledBack(jobId, current.id());
            if (updated != 1) {
                throw conflict("NOT_IN_CUTOVER", "切换状态已变化，请刷新后重试", jobId);
            }
            repo.updateJobStatus(jobId, "cutover", "rolled_back");
            repo.clearIssues(jobId);
            List<LegacyStorageMigrationRepository.EntryRow> entries = repo.entries(jobId);
            Verification verification = verifyEntries(jobId, entries);
            persistReport(jobId, "rolled_back", entries, "已回滚到旧目录运行路径" + (verification.blockingFree() ? "" : "（复核存在不一致，可重试迁移修复）"));
            return buildStatus(repo.state(), null);
        } finally {
            lock.unlock();
        }
    }

    // ==================== 核心执行 ====================

    private void runLocked(String jobId, long actorId) {
        repo.updateJobRunning(jobId);
        repo.clearIssues(jobId);
        LegacyStorageMigrationRepository.JobRow job = repo.findJob(jobId);
        String namespace = job.targetNamespace();
        if (!Files.isDirectory(dataRoot)) {
            repo.addIssue(jobId, null, "blocking", "SOURCE_ROOT_MISSING", "data", "旧数据目录不存在或不可读", "{}");
            persistReport(jobId, "failed", repo.entries(jobId), "旧数据目录不可用");
            return;
        }
        Set<String> planned = new HashSet<>();
        Inventory inventory = new Inventory(jobId, namespace, planned);
        try {
            inventory.scanAssets();
            inventory.scanSkills();
            inventory.scanWorkspaces();
            inventory.scanMentions();
        } catch (RuntimeException e) {
            repo.addIssue(jobId, null, "blocking", "SCAN_FAILED", "data", "扫描旧数据失败：" + sanitize(e), "{}");
        }
        // 清理旧轮次遗留、当前扫描已不存在的未迁移条目（例如已从旧目录移除的损坏文件）。
        for (LegacyStorageMigrationRepository.EntryRow row : repo.entries(jobId)) {
            if (!"migrated".equals(row.status())
                    && !planned.contains(planKey(row.itemKind(), row.sourceRef(), row.ownerUserId(), row.projectId()))) {
                repo.deleteEntry(row.id());
            }
        }
        // 依赖顺序：目录先于子项，素材先于技能与助手历史引用，避免新补入的素材条目 id 较大而被引用条目抢先处理。
        // 自愈：已迁移条目的对象在对象存储中丢失时，退回 pending 从旧源文件原位重建（幂等重跑）。
        for (LegacyStorageMigrationRepository.EntryRow row : repo.entries(jobId)) {
            boolean objectKind = KIND_ASSET.equals(row.itemKind()) || KIND_SKILL_FILE.equals(row.itemKind())
                    || KIND_WORKSPACE_FILE.equals(row.itemKind());
            if ("migrated".equals(row.status()) && objectKind && row.targetObjectKey() != null) {
                boolean exists;
                try {
                    exists = storage.exists(row.targetObjectKey());
                } catch (RuntimeException e) {
                    exists = true;
                }
                if (!exists) {
                    repo.setEntryStatus(row.id(), "pending", row.detailJson());
                }
            }
            // 助手历史引用每次重试都按最新运行时契约重新归一化：兼容旧迁移器写入的 assetLibrary 复本，
            // 并在素材删除/撤权后重新校验阻断，且规范化结果幂等。
            if ("migrated".equals(row.status()) && KIND_MENTION.equals(row.itemKind())) {
                repo.setEntryStatus(row.id(), "pending", row.detailJson());
            }
        }
        List<String> processingOrder = List.of(KIND_ASSET_FOLDER, KIND_ASSET, KIND_WORKSPACE_DIR, KIND_WORKSPACE_FILE,
                KIND_SKILL, KIND_SKILL_FILE, KIND_MENTION);
        for (String kind : processingOrder) {
            for (LegacyStorageMigrationRepository.EntryRow row : repo.entries(jobId)) {
                if (kind.equals(row.itemKind()) && "pending".equals(row.status())) {
                    processEntry(jobId, row);
                }
            }
        }
        List<LegacyStorageMigrationRepository.EntryRow> entries = repo.entries(jobId);
        Verification verification = verifyEntries(jobId, entries);
        boolean ok = verification.blockingFree() && verification.checklist.values().stream().allMatch(Boolean.TRUE::equals);
        persistReport(jobId, ok ? "verified" : "failed", entries, ok ? "校验通过" : "存在阻断项或校验失败");
    }

    private void processEntry(String jobId, LegacyStorageMigrationRepository.EntryRow row) {
        try {
            switch (row.itemKind()) {
                case KIND_ASSET_FOLDER -> processAssetFolder(jobId, row);
                case KIND_ASSET -> processAsset(jobId, row);
                case KIND_SKILL -> processSkill(jobId, row);
                case KIND_SKILL_FILE -> processSkillFile(jobId, row);
                case KIND_WORKSPACE_DIR -> processWorkspaceDir(jobId, row);
                case KIND_WORKSPACE_FILE -> processWorkspaceFile(jobId, row);
                case KIND_MENTION -> processMention(jobId, row);
                default -> block(jobId, row, "UNKNOWN_ITEM_KIND", "未知迁移条目类型");
            }
        } catch (Blocked e) {
            block(jobId, row, e.code, e.getMessage());
        } catch (Exception e) {
            fail(jobId, row, e instanceof IOException ? "SOURCE_READ_FAILED" : "MIGRATION_ENTRY_FAILED",
                    "条目迁移失败：" + sanitize(e));
        }
    }

    private void processAssetFolder(String jobId, LegacyStorageMigrationRepository.EntryRow row) throws IOException {
        if (repo.assetFolderExists(row.targetId())) {
            markMigrated(row, row.sizeBytes(), null, row.detailJson());
            return;
        }
        JsonNode detail = readTree(row.detailJson());
        String parentId = textOrNull(detail, "parentId");
        if (parentId != null && !repo.assetFolderExists(parentId)) {
            throw new Blocked("FOLDER_PARENT_MISSING", "上级目录尚未迁移");
        }
        OffsetDateTime now = now();
        assets.insertFolder(new AssetRepository.FolderRow(row.targetId(), "personal", row.ownerUserId(), null, parentId,
                row.sourceRef().substring(row.sourceRef().lastIndexOf('/') + 1), row.ownerUserId(), now, now));
        markMigrated(row, 0, null, row.detailJson());
    }

    private void processAsset(String jobId, LegacyStorageMigrationRepository.EntryRow row) throws IOException {
        JsonNode detail = readTree(row.detailJson());
        String parentId = textOrNull(detail, "parentId");
        if (parentId != null && !repo.assetFolderExists(parentId)) {
            throw new Blocked("FOLDER_PARENT_MISSING", "上级目录尚未迁移");
        }
        Path source = resolveAssetSource(row.ownerUserId(), row.sourceRef());
        byte[] bytes = readBounded(source, MAX_ASSET_BYTES);
        ContentCheck check = contentRules.inspectAsset(row.sourceRef(), bytes, true);
        if (!check.ok()) {
            throw new Blocked(check.code(), check.message());
        }
        String sha = sha256(bytes);
        String key = row.targetObjectKey();
        putAndVerifyObject(key, bytes, check.mime());
        LegacyStorageMigrationRepository.CanonicalRow existing = repo.asset(row.targetId());
        if (existing == null) {
            OffsetDateTime now = now();
            assets.insertAsset(new AssetRepository.AssetRow(row.targetId(), "personal", row.ownerUserId(), null,
                    "imported", check.mediaType(), fileName(row.sourceRef()), check.mime(), bytes.length, key, null, null,
                    null, null, null, null, parentId, "[]", false, true, "uploading", 1, null, null, null, null, null, null,
                    null, null, null, false, row.ownerUserId(), now, now, null, null));
            assets.markAssetReady(row.targetId(), bytes.length, check.mime(), check.mediaType(), sha, null, null, null,
                    null, now());
        } else {
            requireCanonical(row, existing, true);
            if (!"ready".equals(existing.status())) {
                assets.markAssetReady(row.targetId(), bytes.length, check.mime(), check.mediaType(), sha, null, null,
                        null, null, now());
            }
        }
        markMigrated(row, bytes.length, sha, row.detailJson());
    }

    private void processSkill(String jobId, LegacyStorageMigrationRepository.EntryRow row) throws IOException {
        JsonNode detail = readTree(row.detailJson());
        String skillName = row.sourceRef();
        String other = repo.skillIdByOwnerAndName(row.ownerUserId(), skillName);
        if (other != null && !other.equals(row.targetId())) {
            throw new Blocked("SKILL_NAME_CONFLICT", "已存在同名技能");
        }
        LegacyStorageMigrationRepository.CanonicalRow existing = repo.skill(row.targetId());
        if (existing == null) {
            Path manifest = skillRoot(row.ownerUserId(), skillName).resolve(SkillPaths.MAIN_FILE);
            String content = new String(readBounded(manifest, SkillPackage.MAX_BYTES), StandardCharsets.UTF_8);
            ParseResult parsed = contentRules.parseSkillManifest(content);
            if (!parsed.ok()) {
                throw new Blocked("SKILL_MANIFEST_INVALID", parsed.message());
            }
            boolean enabled = detail.path("enabled").asBoolean(true);
            String fileOrder = detail.hasNonNull("fileOrder") ? json.writeValueAsString(detail.get("fileOrder")) : "[]";
            OffsetDateTime now = now();
            skills.insert(new SkillRepository.SkillItemRow(row.targetId(), "personal", row.ownerUserId(), null, skillName,
                    parsed.description(), enabled, 1, fileOrder, row.ownerUserId(), row.ownerUserId(), now, now));
        } else {
            if (!"personal".equals(existing.scope()) || !row.ownerUserId().equals(existing.ownerUserId())
                    || existing.projectId() != null || !skillName.equals(existing.displayName())) {
                throw new Blocked("CANONICAL_CONFLICT", "目标技能已被其它来源占用");
            }
        }
        markMigrated(row, 0, null, row.detailJson());
    }

    private void processSkillFile(String jobId, LegacyStorageMigrationRepository.EntryRow row) throws IOException {
        JsonNode detail = readTree(row.detailJson());
        String skillId = textOrNull(detail, "skillId");
        String skillName = textOrNull(detail, "skillName");
        String path = textOrNull(detail, "path");
        if (skillId == null || skillName == null || path == null || repo.skill(skillId) == null) {
            throw new Blocked("SKILL_PARENT_MISSING", "技能主体尚未迁移");
        }
        Path source = skillRoot(row.ownerUserId(), skillName).resolve(path.replace('/', java.io.File.separatorChar));
        byte[] bytes = readBounded(source, SkillPackage.MAX_BYTES);
        String sha = sha256(bytes);
        String key = row.targetObjectKey();
        putAndVerifyObject(key, bytes, WorkspaceFileKinds.mimeType(fileName(path)));
        LegacyStorageMigrationRepository.CanonicalRow existing = repo.skillFile(skillId, path);
        if (existing == null) {
            int ordinal = detail.path("ordinal").asInt(0);
            skills.insertFiles(skillId, List.of(new SkillRepository.SkillFileRow(skillId, path, ordinal, bytes.length, sha,
                    key)));
        } else {
            if (!key.equals(existing.objectKey()) || existing.sizeBytes() != bytes.length
                    || (existing.sha256() != null && !existing.sha256().equals(sha))) {
                throw new Blocked("CANONICAL_CONFLICT", "技能文件元数据与来源不一致");
            }
        }
        markMigrated(row, bytes.length, sha, row.detailJson());
    }

    private void processWorkspaceDir(String jobId, LegacyStorageMigrationRepository.EntryRow row) {
        if (!repo.workspaceDirectoryExists(row.projectId(), row.sourceRef())) {
            OffsetDateTime now = now();
            workspaceFiles.insertDirectory(new WorkspaceFileRepository.DirectoryRow(row.targetId(), row.projectId(),
                    row.sourceRef(), fileName(row.sourceRef()), row.ownerUserId(), row.ownerUserId(), now, now));
        }
        markMigrated(row, 0, null, row.detailJson());
    }

    private void processWorkspaceFile(String jobId, LegacyStorageMigrationRepository.EntryRow row) throws IOException {
        JsonNode detail = readTree(row.detailJson());
        String directory = textOrNull(detail, "projectDirectory");
        if (directory == null) {
            throw new Blocked("WORKSPACE_PROJECT_MISSING", "旧工作区目录未映射到项目");
        }
        Path source = dataRoot.resolve("workspaces").resolve(directory)
                .resolve(row.sourceRef().replace('/', java.io.File.separatorChar));
        byte[] bytes = readBounded(source, MAX_WORKSPACE_BYTES);
        String name = fileName(row.sourceRef());
        String mime = WorkspaceFileKinds.mimeType(name);
        String kind = WorkspaceFileKinds.detect(name, mime, bytes);
        contentRules.validateWorkspaceContent(row.sourceRef(), kind, bytes);
        String sha = sha256(bytes);
        String key = row.targetObjectKey();
        putAndVerifyObject(key, bytes, mime);
        LegacyStorageMigrationRepository.CanonicalRow existing = repo.workspaceFile(row.projectId(), row.sourceRef());
        if (existing == null) {
            OffsetDateTime now = now();
            workspaceFiles.insertFile(new WorkspaceFileRepository.FileRow(row.targetId(), row.projectId(), row.sourceRef(),
                    kind, name, mime, key, bytes.length, 1, sha, null, row.ownerUserId(), row.ownerUserId(), now, now));
            workspaceFiles.insertRevision(new WorkspaceFileRepository.RevisionRow(row.targetId(), row.projectId(), 1, key,
                    bytes.length, sha, mime, null, row.ownerUserId(), now));
        } else {
            if (!row.targetId().equals(existing.id()) || !key.equals(existing.objectKey())
                    || existing.sizeBytes() != bytes.length || (existing.sha256() != null && !existing.sha256().equals(sha))) {
                throw new Blocked("PATH_CONFLICT", "项目内该逻辑路径已被其它来源占用");
            }
            if (existing.revision() == 1 && repo.workspaceRevision(row.targetId(), 1) == null) {
                OffsetDateTime now = now();
                workspaceFiles.insertRevision(new WorkspaceFileRepository.RevisionRow(row.targetId(), row.projectId(), 1,
                        key, bytes.length, sha, mime, null, row.ownerUserId(), now));
            }
        }
        markMigrated(row, bytes.length, sha, row.detailJson());
    }

    private void processMention(String jobId, LegacyStorageMigrationRepository.EntryRow row) throws IOException {
        JsonNode detail = readTree(row.detailJson());
        String messageId = textOrNull(detail, "messageId");
        int index = detail.path("index").asInt(-1);
        String raw = repo.mentionsOf(messageId);
        if (raw == null) {
            throw new Blocked("MENTION_CHANGED", "助手消息不存在或 mentions 已被清空");
        }
        JsonNode mentions = readTree(raw);
        if (!mentions.isArray() || index < 0 || index >= mentions.size()) {
            throw new Blocked("MENTION_CHANGED", "助手消息引用列表已变化，请重新扫描");
        }
        JsonNode mentionNode = mentions.get(index);
        if (!mentionNode.isObject()) {
            throw new Blocked("MENTION_CHANGED", "助手消息引用结构异常");
        }
        ObjectNode mention = (ObjectNode) mentionNode;
        JsonNode source = mention.path("source");
        String kind = source.path("kind").asText("");
        String targetAssetId = row.targetId();
        if (targetAssetId == null || targetAssetId.isBlank()) {
            throw new Blocked("UNRESOLVED_REFERENCE", "引用的历史素材未迁移");
        }
        if ("assetLibrary".equals(kind)) {
            if (!targetAssetId.equals(stableAssetId(source))) {
                throw new Blocked("MENTION_CHANGED", "助手消息引用已被改写为其它素材");
            }
        } else if ("asset".equals(kind) && hasStableAssetId(source)) {
            // 已符合运行时稳定身份契约（kind=asset + assetId）的引用：绝不误判为旧磁盘路径。
            if (!targetAssetId.equals(stableAssetId(source))) {
                throw new Blocked("MENTION_CHANGED", "助手消息引用已被改写为其它素材");
            }
        } else if ("asset".equals(kind)) {
            String legacyPath = textOrNull(source, "path");
            String detailAssetId = textOrNull(detail, "assetId");
            String detailLegacyPath = textOrNull(detail, "legacyPath");
            if (legacyPath == null || detailLegacyPath == null || detailAssetId == null
                    || !detailLegacyPath.equals(legacyPath) || !targetAssetId.equals(detailAssetId)
                    || !targetAssetId.equals(uuid("takeone:migration:v1:personal-asset:" + row.ownerUserId() + ":"
                            + legacyPath))) {
                throw new Blocked("MENTION_CHANGED", "引用的历史素材路径或目标已变化");
            }
            String problem = contentRules.validateSegmentPath(legacyPath);
            if (problem != null) {
                throw new Blocked("UNRESOLVED_REFERENCE", "历史引用路径不合法：" + problem);
            }
        } else {
            throw new Blocked("MENTION_CHANGED", "助手消息引用类型已变化");
        }
        AssetDtos.AssetView view = readableMentionAsset(row, targetAssetId);
        normalizeMention(mention, row, view);
        repo.updateMentions(messageId, json.writeValueAsString(mentions));
        markMigrated(row, 0, null, row.detailJson());
    }

    private AssetDtos.AssetView readableMentionAsset(LegacyStorageMigrationRepository.EntryRow row, String assetId) {
        if (assetId == null || assetId.isBlank()) {
            throw new Blocked("UNRESOLVED_REFERENCE", "助手引用缺少稳定素材标识");
        }
        LegacyStorageMigrationRepository.CanonicalRow canonical = repo.asset(assetId);
        if (canonical == null) {
            throw new Blocked("UNRESOLVED_REFERENCE", "引用的素材尚未迁移或不存在");
        }
        if (!"ready".equals(canonical.status())) {
            throw new Blocked("UNRESOLVED_REFERENCE", "引用的素材尚未就绪");
        }
        requireMentionOwnership(row, canonical);
        try {
            AssetDtos.AssetView view = assetLibraryService.getAsset(row.ownerUserId(), assetId);
            if (!"ready".equals(view.status())) {
                throw new Blocked("UNRESOLVED_REFERENCE", "引用的素材尚未就绪");
            }
            if (!Objects.equals(canonical.scope(), view.scope())
                    || !Objects.equals(canonical.projectId(), view.projectId())) {
                throw new Blocked("UNRESOLVED_REFERENCE", "引用的素材归属或作用域已变化");
            }
            return view;
        } catch (BusinessException exception) {
            if (exception.getStatus() == 403) {
                throw new Blocked("FORBIDDEN_REFERENCE", "引用的素材无权访问");
            }
            throw new Blocked("UNRESOLVED_REFERENCE", "引用的素材不存在、已删除或无权访问");
        }
    }

    private void requireMentionOwnership(LegacyStorageMigrationRepository.EntryRow row,
            LegacyStorageMigrationRepository.CanonicalRow canonical) {
        String scope = canonical.scope();
        if ("personal".equals(scope)) {
            if (canonical.ownerUserId() == null || row.ownerUserId() == null
                    || !row.ownerUserId().equals(canonical.ownerUserId()) || canonical.projectId() != null) {
                throw new Blocked("FORBIDDEN_REFERENCE", "引用的素材归属不一致或无权访问");
            }
        } else if ("project".equals(scope)) {
            if (canonical.projectId() == null || !Objects.equals(canonical.projectId(), row.projectId())) {
                throw new Blocked("FORBIDDEN_REFERENCE", "引用的项目素材归属不一致或无权访问");
            }
        } else {
            throw new Blocked("FORBIDDEN_REFERENCE", "引用的素材作用域不合法");
        }
    }

    private void normalizeMention(ObjectNode mention, LegacyStorageMigrationRepository.EntryRow row,
            AssetDtos.AssetView view) {
        String dataType = mentionDataType(view.mediaType());
        JsonNode value = canonicalMentionValue(row, view, dataType);
        ObjectNode source = json.createObjectNode();
        source.put("kind", "asset");
        source.put("assetId", view.id());
        source.put("scope", view.scope());
        if (view.projectId() != null) {
            source.put("projectId", view.projectId());
        } else {
            source.putNull("projectId");
        }
        if (view.folderId() != null) {
            source.put("folderId", view.folderId());
        } else {
            source.putNull("folderId");
        }
        source.put("version", view.version());
        mention.set("source", source);
        mention.put("label", view.name());
        mention.put("dataType", dataType);
        mention.set("value", value);
    }

    private JsonNode canonicalMentionValue(LegacyStorageMigrationRepository.EntryRow row, AssetDtos.AssetView view,
            String dataType) {
        if ("STRING".equals(dataType)) {
            if (view.sizeBytes() <= 0 || view.sizeBytes() > MAX_MENTION_TEXT_BYTES) {
                throw new Blocked("UNRESOLVED_REFERENCE", "文本素材为空或超过助手引用上限");
            }
            AssetDtos.TextContent text;
            try {
                text = assetLibraryService.readText(row.ownerUserId(), view.id(), view.sizeBytes());
            } catch (BusinessException exception) {
                throw new Blocked("UNRESOLVED_REFERENCE", "引用的文本素材不可读或无权访问");
            }
            if (text.truncated() || text.text().length() > MAX_MENTION_TEXT_CHARS) {
                throw new Blocked("UNRESOLVED_REFERENCE", "文本素材超过助手引用长度上限");
            }
            return json.getNodeFactory().textNode(text.text());
        }
        if (view.sizeBytes() <= 0) {
            throw new Blocked("UNRESOLVED_REFERENCE", "引用的素材内容为空");
        }
        ObjectNode value = json.createObjectNode();
        value.put("url", "/api/asset-library/assets/" + view.id() + "/raw");
        value.put("mimeType", view.mimeType());
        return value;
    }

    // ==================== 校验 ====================

    private Verification verifyEntries(String jobId, List<LegacyStorageMigrationRepository.EntryRow> entries) {
        Verification v = new Verification();
        Map<String, String> issueCodes = new LinkedHashMap<>();
        for (LegacyStorageMigrationRepository.EntryRow row : entries) {
            if (!"migrated".equals(row.status())) {
                v.issue(jobId, row.id(), "ENTRY_NOT_MIGRATED", row.sourceRef(), "条目尚未成功迁移（状态：" + row.status() + "）",
                        Map.of("status", row.status()));
                continue;
            }
            try {
                boolean hasObject = KIND_ASSET.equals(row.itemKind()) || KIND_SKILL_FILE.equals(row.itemKind())
                        || KIND_WORKSPACE_FILE.equals(row.itemKind());
                if (hasObject) {
                    v.objectsTotal++;
                    String key = row.targetObjectKey();
                    if (key == null || !key.startsWith("migrations/" + jobId + "/") || key.contains("..")) {
                        v.issue(jobId, row.id(), "VERIFY_OBJECT_KEY_INVALID", row.sourceRef(), "对象键不在迁移命名空间内", Map.of());
                        continue;
                    }
                    if (!storage.exists(key)) {
                        v.issue(jobId, row.id(), "VERIFY_OBJECT_MISSING", row.sourceRef(), "对象存储中缺少已迁移对象", Map.of());
                        continue;
                    }
                    var head = storage.head(key);
                    if (head.size() != row.sizeBytes()) {
                        v.issue(jobId, row.id(), "VERIFY_SIZE_MISMATCH", row.sourceRef(), "对象大小与迁移条目不一致", Map.of());
                        continue;
                    }
                    byte[] stored = storage.readAll(key, Math.max(row.sizeBytes(), 1) + 16);
                    if (stored.length != row.sizeBytes() || !sha256(stored).equals(row.sha256())) {
                        v.issue(jobId, row.id(), "VERIFY_CHECKSUM_MISMATCH", row.sourceRef(), "对象校验和与迁移条目不一致", Map.of());
                        continue;
                    }
                    v.objectsVerified++;
                }
                verifyCanonical(jobId, row, v);
                if (!v.failedFor(row.id())) {
                    v.metadataVerified++;
                    v.permissionsVerified++;
                }
            } catch (RuntimeException e) {
                v.issue(jobId, row.id(), "VERIFY_READ_FAILED", row.sourceRef(), "校验读取失败：" + sanitize(e), Map.of());
            }
        }
        // 扫描/处理阶段留下的阻断项。
        for (LegacyStorageMigrationRepository.IssueRow issue : repo.issues(jobId)) {
            issueCodes.put(issue.code(), issue.severity());
        }
        boolean inventoryComplete = !hasAny(issueCodes, Set.of("SOURCE_ROOT_MISSING", "SCAN_FAILED", "OWNER_NOT_FOUND",
                "INVALID_PATH", "INVALID_SKILL_NAME", "SYMLINK_NOT_FOLLOWED", "PROJECT_NOT_FOUND", "PROJECT_OWNER_MISSING",
                "SOURCE_UNREADABLE"));
        boolean contentValid = !hasAny(issueCodes, Set.of("CONTENT_CORRUPT", "UNSUPPORTED_MEDIA", "EMPTY_CONTENT",
                "CONTENT_TOO_LARGE", "SKILL_MANIFEST_MISSING", "SKILL_MANIFEST_INVALID", "SOURCE_READ_FAILED",
                "INVALID_PATH", "INVALID_SKILL_NAME", "SCAN_FAILED"));
        boolean referencesResolved = !hasAny(issueCodes, Set.of("UNRESOLVED_REFERENCE", "MENTION_CHANGED",
                "FORBIDDEN_REFERENCE", "VERIFY_REFERENCE_UNRESOLVED", "VERIFY_REFERENCE_MISMATCH",
                "VERIFY_OWNERSHIP_MISMATCH"));
        boolean metadataVerified = !hasAny(issueCodes, Set.of("VERIFY_CANONICAL_MISSING", "VERIFY_CANONICAL_MISMATCH",
                "CANONICAL_CONFLICT", "PATH_CONFLICT", "SKILL_NAME_CONFLICT", "FOLDER_PARENT_MISSING",
                "SKILL_PARENT_MISSING", "WORKSPACE_PROJECT_MISSING", "MIGRATION_ENTRY_FAILED", "ENTRY_NOT_MIGRATED"));
        boolean permissionsVerified = !hasAny(issueCodes, Set.of("OWNER_NOT_FOUND", "PROJECT_OWNER_MISSING",
                "VERIFY_OWNERSHIP_MISMATCH", "FORBIDDEN_REFERENCE", "PROJECT_NOT_FOUND"));
        boolean objectsVerified = !hasAny(issueCodes, Set.of("VERIFY_OBJECT_MISSING", "VERIFY_SIZE_MISMATCH",
                "VERIFY_CHECKSUM_MISMATCH", "VERIFY_OBJECT_KEY_INVALID", "VERIFY_READ_FAILED", "OBJECT_WRITE_FAILED",
                "VERIFY_READBACK_FAILED", "SOURCE_READ_FAILED", "MIGRATION_ENTRY_FAILED"));
        v.checklist.put("inventoryComplete", inventoryComplete);
        v.checklist.put("contentValid", contentValid);
        v.checklist.put("objectsVerified", objectsVerified);
        v.checklist.put("metadataVerified", metadataVerified);
        v.checklist.put("permissionsVerified", permissionsVerified);
        v.checklist.put("referencesResolved", referencesResolved);
        return v;
    }

    private void verifyCanonical(String jobId, LegacyStorageMigrationRepository.EntryRow row, Verification v) {
        switch (row.itemKind()) {
            case KIND_ASSET -> {
                var asset = repo.asset(row.targetId());
                if (asset == null) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "素材元数据不存在", Map.of());
                    return;
                }
                if (!row.ownerUserId().equals(asset.ownerUserId()) || !"personal".equals(asset.scope())
                        || asset.projectId() != null) {
                    v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "素材归属或作用域不一致", Map.of());
                    return;
                }
                if (!row.targetObjectKey().equals(asset.objectKey()) || asset.sizeBytes() != row.sizeBytes()
                        || !row.sha256().equals(asset.sha256()) || !"ready".equals(asset.status())) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISMATCH", row.sourceRef(), "素材元数据对象指针或校验和与条目不一致", Map.of());
                }
            }
            case KIND_ASSET_FOLDER -> {
                if (!repo.assetFolderExists(row.targetId())) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "素材目录元数据不存在", Map.of());
                }
            }
            case KIND_SKILL -> {
                var skill = repo.skill(row.targetId());
                if (skill == null) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "技能元数据不存在", Map.of());
                    return;
                }
                if (!row.ownerUserId().equals(skill.ownerUserId()) || !"personal".equals(skill.scope())
                        || skill.projectId() != null) {
                    v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "技能归属或作用域不一致", Map.of());
                }
            }
            case KIND_SKILL_FILE -> {
                JsonNode detail = readTree(row.detailJson());
                String skillId = textOrNull(detail, "skillId");
                String path = textOrNull(detail, "path");
                var file = skillId == null || path == null ? null : repo.skillFile(skillId, path);
                if (file == null) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "技能文件元数据不存在", Map.of());
                    return;
                }
                if (!row.targetObjectKey().equals(file.objectKey()) || file.sizeBytes() != row.sizeBytes()
                        || !row.sha256().equals(file.sha256())) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISMATCH", row.sourceRef(), "技能文件对象指针或校验和与条目不一致", Map.of());
                }
            }
            case KIND_WORKSPACE_DIR -> {
                if (!repo.workspaceDirectoryExists(row.projectId(), row.sourceRef())) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "工作区目录元数据不存在", Map.of());
                }
            }
            case KIND_WORKSPACE_FILE -> {
                Long owner = repo.projectOwner(row.projectId());
                if (owner == null) {
                    v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "项目缺少归属人", Map.of());
                    return;
                }
                var file = repo.workspaceFile(row.projectId(), row.sourceRef());
                if (file == null) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "工作区文件元数据不存在", Map.of());
                    return;
                }
                if (!row.targetId().equals(file.id()) || !row.targetObjectKey().equals(file.objectKey())
                        || file.sizeBytes() != row.sizeBytes() || !row.sha256().equals(file.sha256())
                        || file.revision() != 1) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISMATCH", row.sourceRef(), "工作区文件元数据与迁移条目不一致", Map.of());
                    return;
                }
                var revision = repo.workspaceRevision(row.targetId(), 1);
                if (revision == null) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISSING", row.sourceRef(), "工作区文件首个修订缺失", Map.of());
                } else if (!row.targetObjectKey().equals(revision.objectKey()) || revision.sizeBytes() != row.sizeBytes()
                        || !row.sha256().equals(revision.sha256())) {
                    v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISMATCH", row.sourceRef(), "工作区文件修订与迁移条目不一致", Map.of());
                }
            }
            case KIND_MENTION -> {
                verifyMention(jobId, row, v);
            }
            default -> v.issue(jobId, row.id(), "VERIFY_CANONICAL_MISMATCH", row.sourceRef(), "未知条目类型", Map.of());
        }
    }

    private void verifyMention(String jobId, LegacyStorageMigrationRepository.EntryRow row, Verification v) {
        JsonNode detail = readTree(row.detailJson());
        String messageId = textOrNull(detail, "messageId");
        int index = detail.path("index").asInt(-1);
        String raw = messageId == null ? null : repo.mentionsOf(messageId);
        if (raw == null) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "助手消息已不存在", Map.of());
            return;
        }
        JsonNode mentions = readTree(raw);
        if (!mentions.isArray() || index < 0 || index >= mentions.size() || !mentions.get(index).isObject()) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "助手消息引用已被修改", Map.of());
            return;
        }
        JsonNode mention = mentions.get(index);
        JsonNode source = mention.path("source");
        String kind = source.path("kind").asText("");
        String assetId = stableAssetId(source);
        if (!"asset".equals(kind) || assetId == null) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(),
                    "助手引用未使用运行时稳定素材身份契约", Map.of());
            return;
        }
        if (!row.targetId().equals(assetId)) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "助手引用目标与迁移条目不一致",
                    Map.of());
            return;
        }
        LegacyStorageMigrationRepository.CanonicalRow canonical = repo.asset(assetId);
        if (canonical == null) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "助手引用素材不存在或已删除",
                    Map.of());
            return;
        }
        if (!"ready".equals(canonical.status())) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "助手引用素材尚未就绪", Map.of());
            return;
        }
        boolean personal = "personal".equals(canonical.scope());
        if (!canonical.scope().equals(source.path("scope").asText(""))) {
            v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "助手引用作用域与素材归属不一致",
                    Map.of());
            return;
        }
        if (personal) {
            if (canonical.ownerUserId() == null || !row.ownerUserId().equals(canonical.ownerUserId())
                    || canonical.projectId() != null) {
                v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "助手引用素材归属不一致", Map.of());
                return;
            }
        } else if ("project".equals(canonical.scope())) {
            if (canonical.projectId() == null || !Objects.equals(canonical.projectId(), row.projectId())
                    || !source.hasNonNull("projectId")
                    || source.path("projectId").asLong(-1) != canonical.projectId()) {
                v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "助手引用项目归属不一致", Map.of());
                return;
            }
        } else {
            v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "助手引用素材作用域不合法", Map.of());
            return;
        }
        if (!mention.path("label").isTextual() || mention.path("label").asText("").isBlank()) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "助手引用缺少可展示标签", Map.of());
            return;
        }
        try {
            AssetDtos.AssetView view = assetLibraryService.getAsset(row.ownerUserId(), assetId);
            String dataType = mentionDataType(view.mediaType());
            if ((view.ownerUserId() != null && personal && !row.ownerUserId().equals(view.ownerUserId()))
                    || !view.scope().equals(source.path("scope").asText(""))) {
                v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "助手引用当前无权限访问该素材",
                        Map.of());
                return;
            }
            if (!dataType.equals(mention.path("dataType").asText(""))) {
                v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "助手引用 dataType 与素材不一致",
                        Map.of());
                return;
            }
            JsonNode value = mention.get("value");
            if (value != null && value.isObject()
                    && value.path("url").asText("").contains("/api/assets/read")) {
                v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "助手引用值仍包含旧本地读地址",
                        Map.of());
                return;
            }
            if ("STRING".equals(dataType)) {
                if (value == null || !value.isTextual() || view.sizeBytes() <= 0
                        || view.sizeBytes() > MAX_MENTION_TEXT_BYTES) {
                    v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "文本引用值或大小不符合契约",
                            Map.of());
                    return;
                }
                AssetDtos.TextContent text = assetLibraryService.readText(row.ownerUserId(), assetId,
                        view.sizeBytes());
                if (text.truncated() || text.text().length() > MAX_MENTION_TEXT_CHARS
                        || !value.textValue().equals(text.text())) {
                    v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "文本引用不可解析或与素材文本不一致",
                            Map.of());
                    return;
                }
            } else {
                String expectedUrl = "/api/asset-library/assets/" + assetId + "/raw";
                if (value == null || !value.isObject() || !expectedUrl.equals(value.path("url").asText(""))
                        || view.mimeType() == null || !view.mimeType().equals(value.path("mimeType").asText(""))) {
                    v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "媒体引用地址或类型不符合稳定身份契约",
                            Map.of());
                    return;
                }
            }
            verifyMentionRawRead(jobId, row, assetId, view, v);
            if (v.failedFor(row.id())) {
                return;
            }
            verifyMentionRuntimeConsumption(jobId, row, assetId, canonical.scope(), canonical.projectId(), dataType,
                    value, v);
        } catch (BusinessException exception) {
            Object data = exception.getData();
            String code = data instanceof Map<?, ?> map && map.get("code") != null ? String.valueOf(map.get("code"))
                    : "";
            if (exception.getStatus() == 403 || "ASSET_NOT_FOUND".equals(code) || "FORBIDDEN_ROLE".equals(code)) {
                v.issue(jobId, row.id(), "VERIFY_OWNERSHIP_MISMATCH", row.sourceRef(), "助手引用当前无权限访问该素材",
                        Map.of());
            } else {
                v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(),
                        "助手引用实际读取或解析失败：" + sanitize(exception), Map.of());
            }
        } catch (Exception exception) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(),
                    "助手引用实际读取或解析失败：" + sanitize(exception), Map.of());
        }
    }

    private void verifyMentionRawRead(String jobId, LegacyStorageMigrationRepository.EntryRow row, String assetId,
            AssetDtos.AssetView view, Verification v) throws Exception {
        AssetLibraryService.RawContent raw = assetLibraryService.openRaw(row.ownerUserId(), assetId);
        long total = 0;
        String digest;
        try (InputStream stream = raw.stream()) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = stream.read(buffer)) > 0) {
                total += read;
                if (total > MAX_ASSET_BYTES) {
                    v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "引用素材对象超过读取上限",
                            Map.of());
                    return;
                }
                md.update(buffer, 0, read);
            }
            digest = HexFormat.of().formatHex(md.digest());
        }
        if (total != view.sizeBytes() || view.sha256() == null || !digest.equals(view.sha256())) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "引用素材公开读取内容校验失败",
                    Map.of());
        }
    }

    private void verifyMentionRuntimeConsumption(String jobId, LegacyStorageMigrationRepository.EntryRow row,
            String assetId, String expectedScope, Long expectedProjectId, String dataType, JsonNode expectedValue,
            Verification v) throws IOException {
        Object consumed = mentionSourceService.query(row.ownerUserId(), null, "selectAsset", null, null, null, null,
                null, null, null, null, null, assetId);
        if (!(consumed instanceof Map<?, ?> consumedMap)) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_UNRESOLVED", row.sourceRef(), "助手运行时无法解析该引用",
                    Map.of());
            return;
        }
        Object consumedSourceObj = consumedMap.get("source");
        if (!(consumedSourceObj instanceof Map<?, ?> consumedSource)
                || !"asset".equals(String.valueOf(consumedSource.get("kind")))
                || !assetId.equals(String.valueOf(consumedSource.get("assetId")))
                || !expectedScope.equals(String.valueOf(consumedSource.get("scope")))
                || !Objects.equals(expectedProjectId, consumedSource.get("projectId"))
                || !dataType.equals(String.valueOf(consumedMap.get("dataType")))) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "助手运行时解析出的稳定身份不一致",
                    Map.of());
            return;
        }
        Object consumedValue = consumedMap.get("value");
        if ("STRING".equals(dataType)) {
            if (!(consumedValue instanceof String text) || !expectedValue.isTextual()
                    || !expectedValue.textValue().equals(text)) {
                v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "助手运行时解析出的文本内容不一致",
                        Map.of());
            }
        } else if (!(consumedValue instanceof Map<?, ?> media)
                || !String.valueOf(media.get("url")).equals(expectedValue.path("url").asText(""))
                || !String.valueOf(media.get("mimeType")).equals(expectedValue.path("mimeType").asText(""))) {
            v.issue(jobId, row.id(), "VERIFY_REFERENCE_MISMATCH", row.sourceRef(), "助手运行时解析出的媒体地址不一致",
                    Map.of());
        }
    }

    private void persistReport(String jobId, String status, List<LegacyStorageMigrationRepository.EntryRow> entries,
            String outcomeMessage) {
        List<LegacyStorageMigrationRepository.IssueRow> issues = repo.issues(jobId);
        Map<Long, String> kindByEntry = new HashMap<>();
        Map<String, Integer> byKind = new LinkedHashMap<>();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        byStatus.put("pending", 0);
        byStatus.put("migrated", 0);
        byStatus.put("failed", 0);
        byStatus.put("blocked", 0);
        long totalBytes = 0;
        for (var row : entries) {
            kindByEntry.put(row.id(), row.itemKind());
            byKind.merge(row.itemKind(), 1, Integer::sum);
            byStatus.merge(row.status(), 1, Integer::sum);
            if ("migrated".equals(row.status())) {
                totalBytes += row.sizeBytes();
            }
        }
        int blocking = 0;
        int warnings = 0;
        List<Map<String, Object>> issueViews = new ArrayList<>();
        for (var issue : issues) {
            if ("blocking".equals(issue.severity())) {
                blocking++;
            } else {
                warnings++;
            }
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("severity", issue.severity());
            view.put("code", issue.code());
            view.put("itemKind", issue.entryId() == null ? null : kindByEntry.get(issue.entryId()));
            view.put("sourceRef", issue.sourceRef());
            view.put("message", issue.message());
            issueViews.add(view);
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("jobId", jobId);
        report.put("status", status);
        report.put("outcome", outcomeMessage);
        report.put("blockingCount", blocking);
        report.put("warningCount", warnings);
        report.put("checklist", checklistFrom(jobId, status, entries, issues, blocking));
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("total", entries.size());
        summary.put("migrated", byStatus.get("migrated"));
        summary.put("failed", byStatus.get("failed"));
        summary.put("blocked", byStatus.get("blocked"));
        summary.put("pending", byStatus.get("pending"));
        summary.put("bytes", totalBytes);
        summary.put("objectsVerified", entries.stream().filter(e -> "migrated".equals(e.status())
                && (KIND_ASSET.equals(e.itemKind()) || KIND_SKILL_FILE.equals(e.itemKind())
                        || KIND_WORKSPACE_FILE.equals(e.itemKind()))).count());
        summary.put("byKind", byKind);
        report.put("summary", summary);
        report.put("issues", issueViews);
        try {
            repo.finishJob(jobId, status, json.writeValueAsString(summary), json.writeValueAsString(report));
        } catch (IOException e) {
            throw new IllegalStateException("迁移报告序列化失败", e);
        }
    }

    private Map<String, Object> checklistFrom(String jobId, String status,
            List<LegacyStorageMigrationRepository.EntryRow> entries, List<LegacyStorageMigrationRepository.IssueRow> issues,
            int blocking) {
        Map<String, Object> checklist = new LinkedHashMap<>();
        boolean allMigrated = entries.stream().allMatch(e -> "migrated".equals(e.status()));
        boolean noIssues = blocking == 0;
        List<String> objectErrors = List.of("VERIFY_OBJECT_MISSING", "VERIFY_SIZE_MISMATCH", "VERIFY_CHECKSUM_MISMATCH",
                "VERIFY_OBJECT_KEY_INVALID", "VERIFY_READ_FAILED", "OBJECT_WRITE_FAILED", "VERIFY_READBACK_FAILED",
                "SOURCE_READ_FAILED", "MIGRATION_ENTRY_FAILED");
        boolean objectsOk = noIssues && issues.stream().noneMatch(i -> objectErrors.contains(i.code()));
        List<String> contentErrors = List.of("CONTENT_CORRUPT", "UNSUPPORTED_MEDIA", "EMPTY_CONTENT", "CONTENT_TOO_LARGE",
                "SKILL_MANIFEST_MISSING", "SKILL_MANIFEST_INVALID", "SCAN_FAILED");
        boolean contentOk = noIssues && issues.stream().noneMatch(i -> contentErrors.contains(i.code()));
        List<String> referenceErrors = List.of("UNRESOLVED_REFERENCE", "FORBIDDEN_REFERENCE", "MENTION_CHANGED",
                "VERIFY_REFERENCE_UNRESOLVED", "VERIFY_REFERENCE_MISMATCH", "VERIFY_OWNERSHIP_MISMATCH");
        boolean referencesOk = noIssues && issues.stream().noneMatch(i -> referenceErrors.contains(i.code()));
        List<String> ownershipErrors = List.of("OWNER_NOT_FOUND", "PROJECT_OWNER_MISSING", "VERIFY_OWNERSHIP_MISMATCH",
                "FORBIDDEN_REFERENCE", "PROJECT_NOT_FOUND");
        boolean permissionsOk = noIssues && issues.stream().noneMatch(i -> ownershipErrors.contains(i.code()));
        boolean metadataOk = noIssues && allMigrated && issues.stream().noneMatch(
                i -> i.code().startsWith("VERIFY_CANONICAL") || i.code().equals("CANONICAL_CONFLICT")
                        || i.code().equals("PATH_CONFLICT") || i.code().equals("SKILL_NAME_CONFLICT")
                        || i.code().equals("MIGRATION_ENTRY_FAILED") || i.code().equals("ENTRY_NOT_MIGRATED"));
        boolean inventoryOk = noIssues && issues.stream().noneMatch(i -> i.code().equals("SOURCE_ROOT_MISSING")
                || i.code().equals("SCAN_FAILED") || i.code().equals("OWNER_NOT_FOUND")
                || i.code().equals("SYMLINK_NOT_FOLLOWED") || i.code().equals("INVALID_PATH"));
        checklist.put("inventoryComplete", inventoryOk);
        checklist.put("contentValid", contentOk);
        checklist.put("objectsVerified", objectsOk);
        checklist.put("metadataVerified", metadataOk);
        checklist.put("permissionsVerified", permissionsOk);
        checklist.put("referencesResolved", referencesOk);
        if ("rolled_back".equals(status)) {
            // 回滚态下仍展示真实复核结果，不伪造通过。
            return checklist;
        }
        return checklist;
    }

    // ==================== 库存扫描 ====================

    private final class Inventory {
        private final String jobId;
        private final String namespace;
        private final Set<String> planned;

        private Inventory(String jobId, String namespace, Set<String> planned) {
            this.jobId = jobId;
            this.namespace = namespace;
            this.planned = planned;
        }

        void scanAssets() {
            Path usersRoot = dataRoot.resolve("users");
            if (!Files.isDirectory(usersRoot) || Files.isSymbolicLink(usersRoot)) {
                return;
            }
            List<Path> userDirs = listDirectories(usersRoot);
            for (Path userDir : userDirs) {
                String name = userDir.getFileName().toString();
                if (!NUMERIC.matcher(name).matches()) {
                    issue(null, "OWNER_NOT_FOUND", "users/" + name, "用户目录名不是合法用户 ID，无法确定归属");
                    continue;
                }
                long owner = Long.parseLong(name);
                Path assetsRoot = userDir.resolve("assets");
                if (!Files.isDirectory(assetsRoot) || Files.isSymbolicLink(assetsRoot)) {
                    continue;
                }
                boolean ownerExists = repo.userExists(owner);
                walk(assetsRoot, attrs -> attrs.isDirectory(), jobId, new TreeHandler() {
                    @Override
                    public void directory(Path dir, Path relative) {
                        if (relative == null) {
                            return;
                        }
                        String rel = slash(relative);
                        String problem = contentRules.validateSegmentPath(rel);
                        String folderId = uuid("takeone:migration:v1:personal-asset-folder:" + owner + ":" + rel);
                        String parentRel = parentOf(rel);
                        String parentId = parentRel == null ? null : uuid("takeone:migration:v1:personal-asset-folder:" + owner + ":" + parentRel);
                        Map<String, Object> detail = new LinkedHashMap<>();
                        detail.put("parentId", parentId);
                        long id = upsert(KIND_ASSET_FOLDER, rel, owner, null, folderId, null, 0, null, detail);
                        if (!ownerExists) {
                            blockRow(id, "OWNER_NOT_FOUND", "用户不存在，无法确定归属");
                        } else if (problem != null) {
                            failRow(id, "INVALID_PATH", problem);
                        }
                    }

                    @Override
                    public void file(Path file, Path relative) {
                        String rel = slash(relative);
                        String assetId = uuid("takeone:migration:v1:personal-asset:" + owner + ":" + rel);
                        String key = namespace + StorageObjectKeys.original("personal", owner, null,
                                UUID.fromString(assetId), 1);
                        String problem = contentRules.validateSegmentPath(rel);
                        Map<String, Object> detail = new LinkedHashMap<>();
                        detail.put("displayName", file.getFileName().toString());
                        detail.put("parentId", parentIdForAsset(owner, rel));
                        byte[] bytes = null;
                        ContentCheck check = null;
                        if (ownerExists && problem == null) {
                            try {
                                bytes = readBounded(file, MAX_ASSET_BYTES);
                                check = contentRules.inspectAsset(rel, bytes, false);
                            } catch (Exception e) {
                                problem = "读取旧素材失败：" + sanitize(e);
                            }
                        }
                        if (check != null && check.ok()) {
                            detail.put("mediaType", check.mediaType());
                            detail.put("mimeType", check.mime());
                        }
                        long size = bytes == null ? 0 : bytes.length;
                        String sha = bytes == null ? null : sha256(bytes);
                        long id = upsert(KIND_ASSET, rel, owner, null, assetId, key, size, sha, detail);
                        if (!ownerExists) {
                            blockRow(id, "OWNER_NOT_FOUND", "用户不存在，无法确定归属");
                        } else if (problem != null) {
                            failRow(id, check != null && !check.ok() ? check.code() : "INVALID_PATH",
                                    check != null && !check.ok() ? check.message() : problem);
                        } else if (check != null && !check.ok()) {
                            failRow(id, check.code(), check.message());
                        }
                    }

                    @Override
                    public void blocked(Path path, Path relative, String code, String message) {
                        String rel = relative == null ? "" : slash(relative);
                        if (rel.isEmpty()) {
                            issue(null, code, "users/" + owner + "/assets", message);
                            return;
                        }
                        long id;
                        if (code.equals("SYMLINK_NOT_FOLLOWED")) {
                            // 符号链接不读取、不跟随，仅阻断。
                            id = upsert(KIND_ASSET, rel, owner, null,
                                    uuid("takeone:migration:v1:personal-asset:" + owner + ":" + rel),
                                    namespace + StorageObjectKeys.original("personal", owner, null,
                                            UUID.fromString(uuid("takeone:migration:v1:personal-asset:" + owner + ":" + rel)), 1),
                                    0, null, Map.of("displayName", path.getFileName().toString()));
                        } else {
                            id = upsert(KIND_ASSET, rel, owner, null,
                                    uuid("takeone:migration:v1:personal-asset:" + owner + ":" + rel), null, 0, null,
                                    Map.of("displayName", path.getFileName().toString()));
                        }
                        failRow(id, code, message);
                    }
                });
            }
        }

        private String parentIdForAsset(long owner, String rel) {
            String parent = parentOf(rel);
            return parent == null ? null : uuid("takeone:migration:v1:personal-asset-folder:" + owner + ":" + parent);
        }

        void scanSkills() {
            Path usersRoot = dataRoot.resolve("users");
            if (!Files.isDirectory(usersRoot) || Files.isSymbolicLink(usersRoot)) {
                return;
            }
            for (Path userDir : listDirectories(usersRoot)) {
                String name = userDir.getFileName().toString();
                if (!NUMERIC.matcher(name).matches()) {
                    continue;
                }
                long owner = Long.parseLong(name);
                Path skillsRoot = userDir.resolve("skills");
                if (!Files.isDirectory(skillsRoot) || Files.isSymbolicLink(skillsRoot)) {
                    continue;
                }
                boolean ownerExists = repo.userExists(owner);
                for (Path skillDir : listDirectories(skillsRoot)) {
                    if (Files.isSymbolicLink(skillDir)) {
                        issue(null, "SYMLINK_NOT_FOLLOWED", "users/" + owner + "/skills/" + skillDir.getFileName(),
                                "技能目录是符号链接，不跟随");
                        continue;
                    }
                    String skillName = skillDir.getFileName().toString();
                    String skillId = uuid("takeone:migration:v1:personal-skill:" + owner + ":" + skillName);
                    try {
                        SkillPaths.validateSkillName(skillName);
                    } catch (RuntimeException e) {
                        upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, Map.of("skillName", skillName));
                        failRowAt(KIND_SKILL, skillName, owner, null, "INVALID_SKILL_NAME", "技能目录名不合法");
                        continue;
                    }
                    Path manifest = skillDir.resolve(SkillPaths.MAIN_FILE);
                    if (!Files.isRegularFile(manifest) || Files.isSymbolicLink(manifest)) {
                        Map<String, Object> detail = new LinkedHashMap<>();
                        detail.put("skillName", skillName);
                        long id = upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, detail);
                        if (!ownerExists) {
                            blockRow(id, "OWNER_NOT_FOUND", "用户不存在，无法确定归属");
                        } else {
                            blockRow(id, "SKILL_MANIFEST_MISSING", "技能目录缺少 SKILL.md");
                        }
                        continue;
                    }
                    // 先只收集常规文件（不跟随符号链接），再按 file_order 计算 ordinal。
                    List<String> relFiles = new ArrayList<>();
                    List<String> problems = new ArrayList<>();
                    TreeWalkOutcome outcome = walkSkillFiles(skillDir, relFiles, problems);
                    if (!ownerExists) {
                        long id = upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, Map.of("skillName", skillName));
                        blockRow(id, "OWNER_NOT_FOUND", "用户不存在，无法确定归属");
                        continue;
                    }
                    if (!outcome.hardProblem.isEmpty()) {
                        long id = upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, Map.of("skillName", skillName));
                        failRow(id, "SOURCE_READ_FAILED", outcome.hardProblem);
                        continue;
                    }
                    byte[] manifestBytes;
                    ParseResult parsed;
                    try {
                        manifestBytes = readBounded(manifest, SkillPackage.MAX_BYTES);
                        parsed = contentRules.parseSkillManifest(new String(manifestBytes, StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        long id = upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, Map.of("skillName", skillName));
                        failRow(id, "SOURCE_READ_FAILED", "读取技能清单失败：" + sanitize(e));
                        continue;
                    }
                    if (!parsed.ok()) {
                        long id = upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, Map.of("skillName", skillName));
                        failRow(id, "SKILL_MANIFEST_INVALID", parsed.message());
                        continue;
                    }
                    List<String> ordered = orderFiles(skillName, owner, relFiles);
                    Map<String, Integer> ordinals = new HashMap<>();
                    for (int i = 0; i < ordered.size(); i++) {
                        ordinals.put(ordered.get(i), i);
                    }
                    Boolean enabledRow = repo.skillEnabled(owner, skillName);
                    boolean enabled = enabledRow == null || enabledRow;
                    Map<String, Object> skillDetail = new LinkedHashMap<>();
                    skillDetail.put("skillName", skillName);
                    skillDetail.put("description", parsed.description());
                    skillDetail.put("enabled", enabled);
                    skillDetail.put("fileOrder", new ArrayList<>(ordered));
                    long skillEntry = upsert(KIND_SKILL, skillName, owner, null, skillId, null, 0, null, skillDetail);
                    if (outcome.relSymlink != null) {
                        failRow(skillEntry, "SYMLINK_NOT_FOLLOWED", "技能目录包含符号链接，不跟随：" + outcome.relSymlink);
                        continue;
                    }
                    for (String rel : ordered) {
                        Path file = skillDir.resolve(rel.replace('/', java.io.File.separatorChar));
                        String fileKey = namespace + StorageObjectKeys.skillObject("personal", owner, null, skillId, 1, rel);
                        Map<String, Object> fd = new LinkedHashMap<>();
                        fd.put("skillId", skillId);
                        fd.put("skillName", skillName);
                        fd.put("path", rel);
                        fd.put("ordinal", ordinals.get(rel));
                        long fsize = 0;
                        String fsha = null;
                        String problem = null;
                        try {
                            byte[] bytes = readBounded(file, SkillPackage.MAX_BYTES);
                            fsize = bytes.length;
                            fsha = sha256(bytes);
                            if (SkillPaths.MAIN_FILE.equals(rel) && bytes.length == 0) {
                                problem = "SKILL.md 为空";
                            }
                        } catch (Exception e) {
                            problem = "读取技能文件失败：" + sanitize(e);
                        }
                        long fid = upsert(KIND_SKILL_FILE, skillName + "/" + rel, owner, null, skillId, fileKey, fsize, fsha, fd);
                        if (problem != null) {
                            failRow(fid, "CONTENT_CORRUPT", problem);
                        }
                    }
                }
            }
        }

        void scanWorkspaces() {
            Path wsRoot = dataRoot.resolve("workspaces");
            if (!Files.isDirectory(wsRoot) || Files.isSymbolicLink(wsRoot)) {
                return;
            }
            for (Path projectDir : listDirectories(wsRoot)) {
                String directory = projectDir.getFileName().toString();
                if (Files.isSymbolicLink(projectDir)) {
                    issue(null, "SYMLINK_NOT_FOLLOWED", "workspaces/" + directory, "工作区目录是符号链接，不跟随");
                    continue;
                }
                Long projectId = repo.projectIdByDirectory(directory);
                if (projectId == null) {
                    issue(null, "PROJECT_NOT_FOUND", "workspaces/" + directory, "旧工作区目录未关联任何项目，无法确定归属");
                    continue;
                }
                Long owner = repo.projectOwner(projectId);
                if (owner == null) {
                    issue(null, "PROJECT_OWNER_MISSING", "workspaces/" + directory, "项目缺少归属人");
                    continue;
                }
                List<String> files = new ArrayList<>();
                List<String> dirs = new ArrayList<>();
                List<String[]> canvasCandidates = new ArrayList<>();
                List<String> hardProblems = new ArrayList<>();
                walkWorkspace(projectDir, files, dirs, hardProblems, projectId, owner, directory);
                Set<String> fileSet = new LinkedHashSet<>(files);
                // 仅无文件的目录写显式目录行（含空目录与只含空子目录的父目录），避免与派生目录重复。
                for (String dir : dirs) {
                    boolean hasFile = fileSet.stream().anyMatch(f -> f.startsWith(dir + "/"));
                    if (hasFile) {
                        continue;
                    }
                    String dirId = uuid("takeone:migration:v1:workspace-dir:" + projectId + ":" + dir);
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("projectDirectory", directory);
                    upsert(KIND_WORKSPACE_DIR, dir, owner, projectId, dirId, null, 0, null, detail);
                }
                for (String rel : files) {
                    Path file = projectDir.resolve(rel.replace('/', java.io.File.separatorChar));
                    String fileId = uuid("takeone:migration:v1:workspace-file:" + projectId + ":" + rel);
                    String key = namespace + StorageObjectKeys.workspaceFile(projectId, UUID.fromString(fileId), 1);
                    String name = fileName(rel);
                    String mime = WorkspaceFileKinds.mimeType(name);
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("projectDirectory", directory);
                    detail.put("kind", WorkspaceFileKinds.detect(name, mime, new byte[0]));
                    long size = 0;
                    String sha = null;
                    String problem = null;
                    byte[] bytes = null;
                    try {
                        bytes = readBounded(file, MAX_WORKSPACE_BYTES);
                        size = bytes.length;
                        sha = sha256(bytes);
                        String kind = WorkspaceFileKinds.detect(name, mime, bytes);
                        detail.put("kind", kind);
                        contentRules.validateWorkspaceContent(rel, kind, bytes);
                        if (WorkspaceFileKinds.CANVAS.equals(kind)) {
                            canvasCandidates.add(new String[] {rel, new String(bytes, StandardCharsets.UTF_8)});
                        }
                    } catch (Blocked b) {
                        problem = b.code + "\u0000" + b.getMessage();
                    } catch (Exception e) {
                        problem = "CONTENT_CORRUPT\u0000读取或校验工作区文件失败：" + sanitize(e);
                    }
                    long id = upsert(KIND_WORKSPACE_FILE, rel, owner, projectId, fileId, key, size, sha, detail);
                    if (problem != null) {
                        String[] parts = problem.split("\u0000", 2);
                        failRow(id, parts[0], parts.length > 1 ? parts[1] : "内容校验失败");
                    }
                }
                // 画布引用校验：所有 node.data 中指向工作区相对路径/以 assets/ 开头的字符串必须能解析到已迁移文件。
                for (String[] candidate : canvasCandidates) {
                    String rel = candidate[0];
                    List<String> missing = contentRules.unresolvedCanvasRefs(candidate[1], fileSet, dirs);
                    if (!missing.isEmpty()) {
                        var entry = repo.findEntry(jobId, KIND_WORKSPACE_FILE, rel, owner, projectId);
                        if (entry != null) {
                            failRow(entry.id(), "UNRESOLVED_REFERENCE", "画布引用的文件不存在：" + String.join(", ", missing));
                        }
                    }
                }
            }
        }

        private void walkWorkspace(Path projectDir, List<String> files, List<String> dirs, List<String> hardProblems,
                long projectId, long owner, String directory) {
            try {
                Files.walkFileTree(projectDir, new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (attrs.isSymbolicLink()) {
                            String rel = rel(projectDir, dir);
                            String ref = "workspaces/" + directory + "/" + rel;
                            issue(null, "SYMLINK_NOT_FOLLOWED", ref, "工作区目录是符号链接，不跟随");
                            hardProblems.add(rel);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        if (!dir.equals(projectDir)) {
                            String rel = rel(projectDir, dir);
                            if (rel.equals(".agent") || rel.startsWith(".agent/")) {
                                issue(null, "warning", "LEGACY_RUNTIME_SKIPPED",
                                        "workspaces/" + directory + "/" + rel, "旧 Agent 运行时会话目录不迁移，保留在旧目录", Map.of());
                                return FileVisitResult.SKIP_SUBTREE;
                            }
                            try {
                                String normalized = WorkspacePaths.requireDirectoryOrRoot(rel);
                                dirs.add(normalized);
                            } catch (RuntimeException e) {
                            String id = uuid("takeone:migration:v1:workspace-dir:" + projectId + ":" + rel);
                            upsert(KIND_WORKSPACE_DIR, rel, owner, projectId, id, null, 0, null,
                                    Map.of("projectDirectory", directory));
                            failRowAt(KIND_WORKSPACE_DIR, rel, owner, projectId, "INVALID_PATH", "工作区目录路径不合法");
                        }
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        String rel = rel(projectDir, file);
                        String name = file.getFileName().toString();
                        if (attrs.isSymbolicLink()) {
                            String id = uuid("takeone:migration:v1:workspace-file:" + projectId + ":" + rel);
                            long entryId = upsert(KIND_WORKSPACE_FILE, rel, owner, projectId, id, null, 0, null,
                                    Map.of("projectDirectory", directory));
                            failRow(entryId, "SYMLINK_NOT_FOLLOWED", "符号链接不迁移，不跟随");
                            return FileVisitResult.CONTINUE;
                        }
                        if (!attrs.isRegularFile()) {
                            issue(null, "SOURCE_UNREADABLE", "workspaces/" + directory + "/" + rel, "非常规文件，无法迁移");
                            hardProblems.add(rel);
                            return FileVisitResult.CONTINUE;
                        }
                        String normalized;
                        try {
                            normalized = WorkspacePaths.requireFile(rel);
                        } catch (RuntimeException e) {
                            String id = uuid("takeone:migration:v1:workspace-file:" + projectId + ":" + rel);
                            long entryId = upsert(KIND_WORKSPACE_FILE, rel, owner, projectId, id, null, 0, null,
                                    Map.of("projectDirectory", directory));
                            failRow(entryId, "INVALID_PATH", "工作区文件路径不合法");
                            return FileVisitResult.CONTINUE;
                        }
                        files.add(normalized);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        String rel = rel(projectDir, file);
                        issue(null, "SOURCE_UNREADABLE", "workspaces/" + directory + "/" + rel,
                                "无法读取旧工作区条目：" + sanitize(exc));
                        hardProblems.add(rel);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                issue(null, "SOURCE_UNREADABLE", "workspaces/" + directory, "无法遍历旧工作区：" + sanitize(e));
                hardProblems.add("");
            }
        }

        void scanMentions() {
            for (Map<String, Object> message : repo.mentionMessages()) {
                String messageId = (String) message.get("id");
                long userId = (Long) message.get("userId");
                long projectId = (Long) message.get("projectId");
                JsonNode mentions;
                try {
                    mentions = json.readTree((String) message.get("mentions"));
                } catch (IOException e) {
                    issue(null, "INVALID_MENTIONS", "message/" + messageId, "助手消息 mentions JSON 无法解析");
                    continue;
                }
                if (!mentions.isArray()) {
                    continue;
                }
                for (int i = 0; i < mentions.size(); i++) {
                    JsonNode mention = mentions.get(i);
                    if (!mention.isObject()) {
                        continue;
                    }
                    JsonNode source = mention.path("source");
                    String kind = source.path("kind").asText("");
                    String ref = messageId + "#" + i;
                    if ("assetLibrary".equals(kind) || ("asset".equals(kind) && hasStableAssetId(source))) {
                        Map<String, Object> detail = new LinkedHashMap<>();
                        detail.put("messageId", messageId);
                        detail.put("index", i);
                        detail.put("sourceKind", kind);
                        String legacyPath = textOrNull(source, "path");
                        if (legacyPath != null) {
                            detail.put("legacyPath", legacyPath);
                        }
                        String assetId = stableAssetId(source);
                        if (assetId == null) {
                            long id = upsert(KIND_MENTION, ref, userId, projectId, null, null, 0, null, detail);
                            blockRow(id, "UNRESOLVED_REFERENCE", "助手引用缺少稳定素材标识");
                            continue;
                        }
                        // 已符合稳定身份契约或旧版迁移格式：目标存在性、归属与真实读取交由处理与校验阶段核验。
                        upsert(KIND_MENTION, ref, userId, projectId, assetId, null, 0, null, detail);
                        continue;
                    }
                    if (!"asset".equals(kind)) {
                        continue;
                    }
                    String legacyPath = source.path("path").asText("");
                    String uuid = "takeone:migration:v1:personal-asset:" + userId + ":" + legacyPath;
                    String assetId = uuid(uuid);
                    String problem = contentRules.validateSegmentPath(legacyPath);
                    String key = namespace + StorageObjectKeys.original("personal", userId, null, UUID.fromString(assetId), 1);
                    Map<String, Object> detail = new LinkedHashMap<>();
                    detail.put("messageId", messageId);
                    detail.put("index", i);
                    detail.put("legacyPath", legacyPath);
                    detail.put("assetId", assetId);
                    detail.put("mimeType", mimeForMention(legacyPath));
                    if (problem != null) {
                        long id = upsert(KIND_MENTION, ref, userId, projectId, assetId, null, 0, null, detail);
                        blockRow(id, "UNRESOLVED_REFERENCE", "历史引用路径不合法：" + problem);
                        continue;
                    }
                    long id = upsert(KIND_MENTION, ref, userId, projectId, assetId, null, 0, null, detail);
                    // 依赖的素材条目是否成功规划/迁移，由处理阶段读取权威表判断。
                    LegacyStorageMigrationRepository.EntryRow assetEntry = repo.findEntry(jobId, KIND_ASSET, legacyPath,
                            userId, null);
                    if (assetEntry == null || assetEntry.ownerUserId() == null || assetEntry.ownerUserId() != userId) {
                        blockRow(id, "UNRESOLVED_REFERENCE", "助手历史引用指向不存在的个人素材：" + legacyPath);
                    } else if (!assetId.equals(assetEntry.targetId())) {
                        blockRow(id, "UNRESOLVED_REFERENCE", "助手历史引用素材目标不一致：" + legacyPath);
                    }
                }
            }
        }

        private String mimeForMention(String path) {
            String ext = extensionOf(path);
            return LegacyMigrationContentRules.mimeOf(ext);
        }

        private void issue(Long entryId, String code, String ref, String message) {
            repo.addIssue(jobId, entryId, "blocking", code, ref, message, "{}");
        }

        private void issue(Long entryId, String severity, String code, String ref, String message, Map<String, Object> detail) {
            try {
                repo.addIssue(jobId, entryId, severity, code, ref, message, json.writeValueAsString(detail));
            } catch (IOException e) {
                throw new IllegalStateException("issue detail 序列化失败", e);
            }
        }

        private long upsert(String kind, String ref, Long owner, Long project, String targetId, String key, long size,
                String sha, Map<String, Object> detail) {
            planned.add(planKey(kind, ref, owner, project));
            String detailJson;
            try {
                detailJson = json.writeValueAsString(detail);
            } catch (IOException e) {
                throw new IllegalStateException("entry detail 序列化失败", e);
            }
            long id = repo.upsertEntry(jobId, kind, ref, owner, project, targetId, key, size, sha, detailJson);
            // 非 migrated 条目上一轮可能被标为 failed/blocked；重新扫描后先恢复 pending，随后按本轮校验重新落状态。
            LegacyStorageMigrationRepository.EntryRow current = repo.entries(jobId).stream()
                    .filter(e -> e.id() == id).findFirst().orElse(null);
            if (current != null && !"migrated".equals(current.status()) && !"pending".equals(current.status())) {
                repo.setEntryStatus(id, "pending", detailJson);
            }
            return id;
        }

        private void blockRow(long entryId, String code, String message) {
            LegacyStorageMigrationRepository.EntryRow row = repo.entries(jobId).stream().filter(e -> e.id() == entryId)
                    .findFirst().orElse(null);
            if (row != null && "migrated".equals(row.status())) {
                return;
            }
            repo.setEntryStatus(entryId, "blocked", row == null ? "{}" : row.detailJson());
            repo.addIssue(jobId, entryId, "blocking", code, row == null ? "" : row.sourceRef(), message, "{}");
        }

        private void failRow(long entryId, String code, String message) {
            LegacyStorageMigrationRepository.EntryRow row = repo.entries(jobId).stream().filter(e -> e.id() == entryId)
                    .findFirst().orElse(null);
            if (row != null && "migrated".equals(row.status())) {
                return;
            }
            repo.setEntryStatus(entryId, "failed", row == null ? "{}" : row.detailJson());
            repo.addIssue(jobId, entryId, "blocking", code, row == null ? "" : row.sourceRef(), message, "{}");
        }

        private void failRowAt(String kind, String ref, Long owner, Long project, String code, String message) {
            var row = repo.findEntry(jobId, kind, ref, owner, project);
            if (row != null) {
                failRow(row.id(), code, message);
            } else {
                issue(null, code, ref, message);
            }
        }

        private void blockRowAt(String kind, String ref, Long owner, Long project, String code, String message) {
            var row = repo.findEntry(jobId, kind, ref, owner, project);
            if (row != null) {
                blockRow(row.id(), code, message);
            } else {
                issue(null, code, ref, message);
            }
        }

        private TreeWalkOutcome walkSkillFiles(Path skillDir, List<String> relFiles, List<String> problems) {
            TreeWalkOutcome outcome = new TreeWalkOutcome();
            try {
                Files.walkFileTree(skillDir, new java.nio.file.SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                        if (!dir.equals(skillDir) && attrs.isSymbolicLink()) {
                            outcome.relSymlink = rel(skillDir, dir);
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                        String r = rel(skillDir, file);
                        if (attrs.isSymbolicLink()) {
                            if (outcome.relSymlink == null) {
                                outcome.relSymlink = r;
                            }
                            return FileVisitResult.CONTINUE;
                        }
                        if (!attrs.isRegularFile()) {
                            outcome.hardProblem = "技能目录包含非常规文件：" + r;
                            return FileVisitResult.CONTINUE;
                        }
                        if (r.equals(SkillPaths.ORDER_FILE)) {
                            return FileVisitResult.CONTINUE;
                        }
                        try {
                            String normalized = SkillPaths.normalizeFilePath(r, false);
                            relFiles.add(normalized);
                        } catch (RuntimeException e) {
                            outcome.hardProblem = "技能文件路径不合法：" + r;
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFileFailed(Path file, IOException exc) {
                        outcome.hardProblem = "无法读取技能文件：" + rel(skillDir, file);
                        return FileVisitResult.CONTINUE;
                    }
                });
            } catch (IOException e) {
                outcome.hardProblem = "无法遍历技能目录：" + sanitize(e);
            }
            return outcome;
        }
    }

    private static final class TreeWalkOutcome {
        String relSymlink;
        String hardProblem = "";
    }

    private List<String> orderFiles(String skillName, long owner, List<String> files) {
        List<String> sorted = new ArrayList<>(files);
        sorted.sort(Comparator.naturalOrder());
        LinkedHashSet<String> ordered = new LinkedHashSet<>();
        List<String> desired = new ArrayList<>();
        String metaOrder = repo.skillFileOrder(owner, skillName);
        JsonNode array = null;
        if (metaOrder != null) {
            try {
                array = json.readTree(metaOrder);
            } catch (IOException ignored) {
                array = null;
            }
        }
        if (array == null || !array.isArray()) {
            Path orderFile = skillRoot(owner, skillName).resolve(SkillPaths.ORDER_FILE);
            if (Files.isRegularFile(orderFile) && !Files.isSymbolicLink(orderFile)) {
                try {
                    array = json.readTree(readBounded(orderFile, 64 * 1024));
                } catch (Exception ignored) {
                    array = null;
                }
            }
        }
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                if (node.isTextual() && sorted.contains(node.asText())) {
                    desired.add(node.asText());
                }
            }
        }
        ordered.addAll(desired);
        ordered.addAll(sorted);
        return new ArrayList<>(ordered);
    }

    // ==================== 通用工具 ====================

    private static boolean hasStableAssetId(JsonNode source) {
        return stableAssetId(source) != null;
    }

    private static String stableAssetId(JsonNode source) {
        String kind = source.path("kind").asText("");
        if (!"asset".equals(kind) && !"assetLibrary".equals(kind)) {
            return null;
        }
        JsonNode assetId = source.path("assetId");
        if (!assetId.isTextual()) {
            return null;
        }
        String trimmed = assetId.textValue().trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String mentionDataType(String mediaType) {
        if (mediaType == null) {
            return "FILE";
        }
        return switch (mediaType) {
            case "image" -> "IMAGE";
            case "video" -> "VIDEO";
            case "audio" -> "AUDIO";
            case "text" -> "STRING";
            default -> "FILE";
        };
    }

    private static String planKey(String kind, String ref, Long owner, Long project) {
        return kind + "\u0000" + ref + "\u0000" + (owner == null ? "" : owner) + "\u0000"
                + (project == null ? "" : project);
    }

    private final class Verification {
        final Map<String, Boolean> checklist = new LinkedHashMap<>();
        final Set<Long> failedEntryIds = new HashSet<>();
        int objectsTotal;
        int objectsVerified;
        int metadataVerified;
        int permissionsVerified;

        void issue(String jobId, long entryId, String code, String sourceRef, String message, Map<String, Object> detail) {
            failedEntryIds.add(entryId);
            repo.addIssue(jobId, entryId, "blocking", code, sourceRef, message, detailJson(detail));
        }

        boolean failedFor(long entryId) {
            return failedEntryIds.contains(entryId);
        }

        boolean blockingFree() {
            return failedEntryIds.isEmpty();
        }
    }

    private static boolean hasAny(Map<String, String> codes, Set<String> candidates) {
        return codes.keySet().stream().anyMatch(candidates::contains);
    }

    private String detailJson(Map<String, Object> detail) {
        try {
            return json.writeValueAsString(detail == null ? Map.of() : detail);
        } catch (IOException e) {
            return "{}";
        }
    }

    private interface TreeHandler {
        void directory(Path dir, Path relative);

        void file(Path file, Path relative);

        void blocked(Path path, Path relative, String code, String message);
    }

    private void walk(Path root, java.util.function.Predicate<BasicFileAttributes> dirPred, String jobId,
            TreeHandler handler) {
        try {
            Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) {
                        return FileVisitResult.CONTINUE;
                    }
                    if (attrs.isSymbolicLink()) {
                        handler.blocked(dir, root.relativize(dir), "SYMLINK_NOT_FOLLOWED", "符号链接不跟随");
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    handler.directory(dir, root.relativize(dir));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink()) {
                        handler.blocked(file, root.relativize(file), "SYMLINK_NOT_FOLLOWED", "符号链接不跟随");
                    } else if (!attrs.isRegularFile()) {
                        handler.blocked(file, root.relativize(file), "SOURCE_UNREADABLE", "非常规文件，无法迁移");
                    } else {
                        handler.file(file, root.relativize(file));
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    handler.blocked(file, root.relativize(file), "SOURCE_READ_FAILED", "读取旧文件失败");
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            repo.addIssue(jobId, null, "blocking", "SOURCE_UNREADABLE", "users", "无法遍历素材目录：" + sanitize(e), "{}");
        }
    }

    private void markMigrated(LegacyStorageMigrationRepository.EntryRow row, long size, String sha, String detailJson) {
        repo.setEntryVerified(row.id(), size, sha, detailJson == null ? "{}" : detailJson);
    }

    private void block(String jobId, LegacyStorageMigrationRepository.EntryRow row, String code, String message) {
        repo.setEntryStatus(row.id(), "blocked", row.detailJson());
        repo.addIssue(jobId, row.id(), "blocking", code, row.sourceRef(), message, "{}");
    }

    private void fail(String jobId, LegacyStorageMigrationRepository.EntryRow row, String code, String message) {
        repo.setEntryStatus(row.id(), "failed", row.detailJson());
        repo.addIssue(jobId, row.id(), "blocking", code, row.sourceRef(), message, "{}");
    }

    private void putAndVerifyObject(String key, byte[] bytes, String contentType) throws IOException {
        if (key == null || !key.startsWith("migrations/") || key.contains("..")) {
            throw new Blocked("OBJECT_KEY_INVALID", "对象键不在迁移命名空间内");
        }
        try {
            storage.putBytes(key, bytes, contentType);
            var head = storage.head(key);
            if (head.size() != bytes.length) {
                throw new Blocked("VERIFY_READBACK_FAILED", "对象写入后大小校验失败");
            }
            byte[] readBack = storage.readAll(key, bytes.length + 16L);
            if (readBack.length != bytes.length || !sha256(readBack).equals(sha256(bytes))) {
                throw new Blocked("VERIFY_READBACK_FAILED", "对象写入后校验和复核失败");
            }
        } catch (Blocked b) {
            throw b;
        } catch (RuntimeException e) {
            throw new IOException("对象存储写入失败：" + sanitize(e), e);
        }
    }

    private byte[] readBounded(Path file, long maxBytes) throws IOException {
        long size = Files.size(file);
        if (size > maxBytes) {
            throw new Blocked("CONTENT_TOO_LARGE", "文件超过迁移体积上限");
        }
        return Files.readAllBytes(file);
    }

    private Path resolveAssetSource(long owner, String rel) throws IOException {
        Path assetsRoot = dataRoot.resolve("users").resolve(Long.toString(owner)).resolve("assets").normalize();
        Path source = assetsRoot.resolve(rel.replace('/', java.io.File.separatorChar)).normalize();
        if (!source.startsWith(assetsRoot)) {
            throw new Blocked("INVALID_PATH", "素材路径越界");
        }
        if (!Files.isRegularFile(source) || Files.isSymbolicLink(source)) {
            throw new IOException("旧素材文件不存在或不是常规文件");
        }
        return source;
    }

    private Path skillRoot(long owner, String skillName) {
        return dataRoot.resolve("users").resolve(Long.toString(owner)).resolve("skills").resolve(skillName);
    }

    private void requireCanonical(LegacyStorageMigrationRepository.EntryRow row,
            LegacyStorageMigrationRepository.CanonicalRow existing, boolean personalAsset) {
        if (!row.ownerUserId().equals(existing.ownerUserId()) || !row.targetObjectKey().equals(existing.objectKey())
                || (personalAsset && !"personal".equals(existing.scope()))) {
            throw new Blocked("CANONICAL_CONFLICT", "目标 ID 已被其它来源占用");
        }
        if ("ready".equals(existing.status()) && existing.sha256() != null && !existing.sha256().equals(row.sha256())) {
            throw new Blocked("CANONICAL_CONFLICT", "目标素材已存在且内容校验和不一致");
        }
    }

    private LegacyStorageMigrationRepository.JobRow requireJob(String jobId) {
        LegacyStorageMigrationRepository.JobRow job = repo.findJob(jobId);
        if (job == null) {
            throw new BusinessException(404, "迁移任务不存在", Map.of("code", "JOB_NOT_FOUND"));
        }
        return job;
    }

    private BusinessException conflict(String code, String message, String jobId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", code);
        if (jobId != null) {
            data.put("jobId", jobId);
        }
        return new BusinessException(409, message, data);
    }

    private BusinessException cutoverBlocked(String jobId, String message) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("code", "CUTOVER_BLOCKED");
        data.put("jobId", jobId);
        LegacyStorageMigrationRepository.JobRow job = repo.findJob(jobId);
        data.put("status", job == null ? null : job.status());
        data.put("blockingCount", repo.issues(jobId).stream().filter(i -> "blocking".equals(i.severity())).count());
        return new BusinessException(409, message, data);
    }

    private Map<String, Object> buildStatus(LegacyStorageMigrationRepository.StateRow state, String ignored) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("phase", state.phase());
        result.put("jobId", state.jobId());
        result.put("updatedAt", state.updatedAt());
        result.put("cutoverAt", state.cutoverAt());
        result.put("rolledBackAt", state.rolledBackAt());
        result.put("legacyEndpointsEnabled", !"cutover".equals(state.phase()));
        LegacyStorageMigrationRepository.JobRow job = state.jobId() != null ? repo.findJob(state.jobId()) : repo.activeJob();
        Map<String, Object> view = job == null ? null : jobView(job);
        result.put("activeJob", view);
        result.put("job", job == null ? null : jobView(job));
        return result;
    }

    private Map<String, Object> jobView(LegacyStorageMigrationRepository.JobRow job) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", job.id());
        view.put("status", job.status());
        view.put("startedAt", job.startedAt());
        view.put("finishedAt", job.finishedAt());
        view.put("summary", parseJson(job.summaryJson()));
        view.put("report", parseJson(job.reportJson()));
        return view;
    }

    private JsonNode parseJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return json.createObjectNode();
        }
        try {
            return json.readTree(raw);
        } catch (IOException e) {
            return json.createObjectNode();
        }
    }

    private JsonNode readTree(String raw) {
        try {
            return json.readTree(raw == null ? "{}" : raw);
        } catch (IOException e) {
            throw new IllegalStateException("JSON 解析失败", e);
        }
    }

    private String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private String sanitize(Throwable e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        String root = dataRoot.toString();
        message = message.replace(root, "<data>").replace(root.replace('\\', '/'), "<data>");
        message = message.replaceAll("(?i)https?://\\S+", "<storage>");
        message = CONTROL.matcher(message).replaceAll(" ");
        return message.length() > 240 ? message.substring(0, 240) + "…" : message;
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC);
    }

    private static String uuid(String key) {
        return UUID.nameUUIDFromBytes(key.getBytes(StandardCharsets.UTF_8)).toString();
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String fileName(String path) {
        int idx = path.lastIndexOf('/');
        return idx < 0 ? path : path.substring(idx + 1);
    }

    private static String parentOf(String rel) {
        int idx = rel.lastIndexOf('/');
        return idx < 0 ? null : rel.substring(0, idx);
    }

    private static String extensionOf(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        int idx = lower.lastIndexOf('.');
        return idx < 0 || idx == lower.length() - 1 ? "" : lower.substring(idx + 1);
    }

    private static String slash(Path relative) {
        return relative.toString().replace(java.io.File.separatorChar, '/');
    }

    private static String rel(Path root, Path child) {
        return slash(root.relativize(child));
    }

    private static List<Path> listDirectories(Path root) {
        List<Path> result = new ArrayList<>();
        try (var stream = Files.list(root)) {
            stream.filter(p -> Files.isDirectory(p, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p))
                    .sorted().forEach(result::add);
        } catch (IOException ignored) {
            // 目录不可读由后续阻断项或空扫描体现。
        }
        return result;
    }
}
