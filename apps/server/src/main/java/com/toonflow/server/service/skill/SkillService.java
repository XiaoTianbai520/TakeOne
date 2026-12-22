package com.toonflow.server.service.skill;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.common.PerPathMutexQueue;
import com.toonflow.server.entity.SkillMeta;
import com.toonflow.server.mapper.SkillMetaMapper;
import com.toonflow.server.service.DataSnapshotSyncService;
import com.toonflow.server.service.skill.SkillRepository.SkillFileRow;
import com.toonflow.server.service.skill.SkillRepository.SkillItemRow;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 技能服务（#20）：自定义技能（个人 / 项目）的元数据与资源清单持久化在 PostgreSQL（skill_item / skill_file），
 * 技能内容与资源文件写入对象存储（RustFS），对象键按「作用域 + skillId + 不可变版本号」生成。
 * 每次更新发布一个新的不可变版本并原子切换当前版本，失败时旧版本保持可用。
 * 内置只读技能仍来自 packages/skills；本地不保存任何技能真源，清空本地缓存不影响技能可用性。
 */
@Service
public class SkillService {
    private static final Logger LOG = LoggerFactory.getLogger(SkillService.class);
    public static final String SCOPE_PERSONAL = "personal";
    public static final String SCOPE_PROJECT = "project";
    public static final String SCOPE_BUILTIN = "builtin";
    private static final String JSON = "application/json; charset=utf-8";

    private final SkillPackage packages;
    private final SkillMetaMapper metaMapper;
    private final ObjectMapper json;
    private final TransactionTemplate transaction;
    private final SkillRepository repository;
    private final ObjectStorage storage;
    private final ProjectAccessService projectAccess;
    private final PerPathMutexQueue mutex;
    private final DataSnapshotSyncService snapshots;
    /** 只读内置技能根目录（packages/skills），由配置提供、默认相对仓库根。 */
    private final List<Path> builtinDirectories;

    public SkillService(SkillPackage packages, SkillMetaMapper metaMapper, ObjectMapper json,
            PlatformTransactionManager transactionManager, SkillRepository repository, ObjectStorage storage,
            ProjectAccessService projectAccess, PerPathMutexQueue mutex, DataSnapshotSyncService snapshots,
            @Value("${toonflow.skills.builtin-dir:../../packages/skills}") String builtinDirectory) {
        this.packages = packages;
        this.metaMapper = metaMapper;
        this.json = json;
        this.transaction = new TransactionTemplate(transactionManager);
        this.repository = repository;
        this.storage = storage;
        this.projectAccess = projectAccess;
        this.mutex = mutex;
        this.snapshots = snapshots;
        List<Path> configured = java.util.Arrays.stream(builtinDirectory.split(","))
                .map(String::trim).filter(value -> !value.isEmpty())
                .map(value -> Path.of(value).toAbsolutePath().normalize()).toList();
        boolean hasExisting = configured.stream().anyMatch(Files::isDirectory);
        if (!hasExisting && "../../packages/skills".equals(builtinDirectory.trim())) {
            Path repoRootFallback = Path.of("packages/skills").toAbsolutePath().normalize();
            if (Files.isDirectory(repoRootFallback)) {
                configured = List.of(repoRootFallback);
            }
        }
        this.builtinDirectories = configured;
    }

    // ------------------------------------------------------------------ 查询 / 发现

    /** 个人自定义技能 + 内置只读技能（同名时个人优先）。 */
    public List<SkillSummary> get(long userId) throws IOException {
        return getVisible(userId, null);
    }

    /**
     * 助手可见技能：指定 projectId 时在个人 + 内置之上叠加项目技能（同名时项目技能优先），
     * 并校验当前用户仍是该项目成员。
     */
    public List<SkillSummary> get(long userId, Long projectId) throws IOException {
        if (projectId == null) {
            return get(userId);
        }
        return getVisible(userId, projectId);
    }

    /**
     * 指定项目的项目作用域技能（不含个人与内置技能），并校验当前用户仍是该项目成员。
     * 供助手工具按 workspace / global 两个独立作用域列举，避免项目与个人同名技能互相遮蔽。
     */
    public List<SkillSummary> getProject(long userId, Long projectId) throws IOException {
        if (projectId == null || projectId <= 0) {
            throw invalid("项目技能必须指定 projectId");
        }
        ProjectAccess access = projectAccess.access(projectId, userId);
        List<SkillSummary> summaries = new ArrayList<>();
        for (SkillItemRow skill : repository.listProject(access.projectId())) {
            SkillSummary summary = customSummary(skill, SCOPE_PROJECT);
            if (summary != null) {
                summaries.add(summary);
            }
        }
        summaries.sort(Comparator.comparing(SkillSummary::name));
        return summaries;
    }

    private List<SkillSummary> getVisible(long userId, Long projectId) throws IOException {
        if (projectId != null) {
            ProjectAccess access = projectAccess.access(projectId, userId);
            projectId = access.projectId();
        }
        Map<String, SkillMeta> metadata = metadata(userId);
        List<SkillSummary> summaries = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (projectId != null) {
            for (SkillItemRow skill : repository.listProject(projectId)) {
                SkillSummary summary = customSummary(skill, SCOPE_PROJECT);
                if (summary != null) {
                    summaries.add(summary);
                    seen.add(summary.name());
                }
            }
        }
        for (SkillItemRow skill : repository.listPersonal(userId)) {
            if (seen.contains(skill.skillName())) {
                continue;
            }
            SkillSummary summary = customSummary(skill, SCOPE_PERSONAL);
            if (summary != null) {
                summaries.add(summary);
                seen.add(summary.name());
            }
        }
        for (Path builtin : builtinRoots()) {
            try (var children = Files.newDirectoryStream(builtin)) {
                for (Path entry : children) {
                    String name = entry.getFileName().toString();
                    if (name.startsWith(".") || seen.contains(name)) {
                        continue;
                    }
                    SkillSummary summary = builtinSummary(entry, name, metadata);
                    if (summary != null) {
                        summaries.add(summary);
                        seen.add(summary.name());
                    }
                }
            }
        }
        summaries.sort(Comparator.comparing(SkillSummary::name));
        return summaries;
    }

    private SkillSummary customSummary(SkillItemRow row, String scope) {
        try {
            List<SkillFileRow> files = repository.files(row.id());
            SkillFileRow main = files.stream().filter(file -> SkillPaths.MAIN_FILE.equals(file.path())).findFirst()
                    .orElse(null);
            if (main == null) {
                LOG.warn("event=invalid_skill_skipped skill={} reason=missing_main", row.skillName());
                return null;
            }
            byte[] bytes = storage.readAll(main.objectKey(), SkillPackage.MAX_BYTES);
            var manifest = packages.manifest(SkillPackage.utf8(bytes), null);
            return summary(manifest, row.enabled(), scope);
        } catch (BusinessException exception) {
            if (exception.getStatus() >= 500) {
                throw exception;
            }
            LOG.warn("event=invalid_skill_skipped skill={} status={}", row.skillName(), exception.getStatus());
            return null;
        } catch (RuntimeException exception) {
            if (exception instanceof BusinessException business && business.getStatus() >= 500) {
                throw business;
            }
            LOG.warn("event=skill_unavailable skill={} errorType={}", row.skillName(),
                    exception.getClass().getSimpleName());
            return null;
        }
    }

    private SkillSummary builtinSummary(Path directory, String name, Map<String, SkillMeta> metadata) {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            Path main = directory.resolve(SkillPaths.MAIN_FILE);
            if (!Files.isRegularFile(main, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            var manifest = packages.manifest(SkillPackage.utf8(Files.readAllBytes(main)), name);
            SkillMeta meta = metadata.get(name);
            return summary(manifest, meta == null || !Boolean.FALSE.equals(meta.getEnabled()), SCOPE_BUILTIN);
        } catch (BusinessException exception) {
            if (exception.getStatus() >= 500) {
                throw exception;
            }
            LOG.warn("event=invalid_skill_skipped skill={} status={}", name, exception.getStatus());
            return null;
        } catch (IOException | RuntimeException exception) {
            LOG.warn("event=skill_unavailable skill={} errorType={}", name, exception.getClass().getSimpleName());
            return null;
        }
    }

    private static SkillSummary summary(SkillPackage.Manifest manifest, boolean enabled, String scope) {
        return new SkillSummary(manifest.name(), manifest.version(), manifest.displayName(), manifest.description(),
                manifest.author(), manifest.github(), enabled, scope);
    }

    private Map<String, SkillMeta> metadata(long userId) {
        Map<String, SkillMeta> metadata = new HashMap<>();
        for (SkillMeta meta : metaMapper.selectList(new LambdaQueryWrapper<SkillMeta>()
                .eq(SkillMeta::getUserId, userId))) {
            metadata.put(meta.getSkillName(), meta);
        }
        return metadata;
    }

    // ------------------------------------------------------------------ 安装 / 卸载 / 启用

    public SkillSummary install(long userId, String fileName, String base64, String url, boolean force)
            throws IOException {
        return install(userId, null, null, fileName, base64, url, force);
    }

    /** 安装技能包（.zip 或 SKILL.md）：scope=project 时写入当前项目，否则写入个人技能。 */
    public SkillSummary install(long userId, Long projectId, String scope, String fileName, String base64,
            String url, boolean force) throws IOException {
        Target target = requireTarget(userId, projectId, scope, true);
        boolean remote = url != null;
        if (remote ? fileName != null || base64 != null : fileName == null || base64 == null) {
            throw invalid("url 与 fileName + base64 必须二选一");
        }
        byte[] bytes;
        if (remote) {
            var download = packages.download(url);
            fileName = download.fileName();
            bytes = download.bytes();
        } else {
            SkillPackage.validateExtension(fileName);
            if (base64.length() > ((SkillPackage.MAX_BYTES + 2L) / 3) * 4) {
                throw new BusinessException(413, "技能包超过 20MB", null);
            }
            try {
                bytes = Base64.getDecoder().decode(base64);
            } catch (IllegalArgumentException exception) {
                throw invalid("Base64 技能包非法");
            }
        }
        if (bytes.length == 0) {
            throw invalid("技能包不能为空");
        }
        if (bytes.length > SkillPackage.MAX_BYTES) {
            throw new BusinessException(413, "技能包超过 20MB", null);
        }
        boolean markdown = fileName.toLowerCase(Locale.ROOT).endsWith(".md");
        return installPackage(target, bytes, markdown, force);
    }

    private SkillSummary installPackage(Target target, byte[] bytes, boolean markdown, boolean force)
            throws IOException {
        Path stage = Files.createTempDirectory("takeone-skill-install-");
        try {
            if (markdown) {
                Files.write(stage.resolve(SkillPaths.MAIN_FILE), bytes);
            } else {
                packages.extract(bytes, stage);
            }
            Path source = packages.packageRoot(stage);
            Map<String, byte[]> packageFiles = readPackageTree(source);
            byte[] mainBytes = packageFiles.get(SkillPaths.MAIN_FILE);
            if (mainBytes == null) {
                throw invalid("技能包缺少唯一的 SKILL.md 入口文件");
            }
            var manifest = packages.manifest(SkillPackage.utf8(mainBytes), null);
            String name = SkillPaths.validateSkillName(manifest.name());

            return locked(target, name, () -> {
                SkillItemRow existing = find(target, name);
                if (existing != null && !force) {
                    throw invalid("同名技能已存在，请使用 force 覆盖安装");
                }
                long revision = existing == null ? 1 : existing.revision() + 1;
                String skillId = existing == null ? UUID.randomUUID().toString() : existing.id();
                LinkedHashMap<String, PlannedFile> plan = new LinkedHashMap<>();
                for (Map.Entry<String, byte[]> entry : packageFiles.entrySet()) {
                    plan.put(entry.getKey(), PlannedFile.fresh(entry.getKey(), entry.getValue()));
                }
                String fileOrder = existing == null ? "[]" : existing.fileOrderJson();
                boolean enabled = existing == null || existing.enabled();
                publish(target, existing, skillId, name, revision, manifest.description(), fileOrder, enabled, plan);
                return summary(manifest, enabled, target.scope());
            });
        } finally {
            deleteRecursively(stage);
        }
    }

    public void uninstall(long userId, String name) throws IOException {
        uninstall(userId, null, null, name);
    }

    public void uninstall(long userId, Long projectId, String scope, String name) throws IOException {
        Target target = requireTarget(userId, projectId, scope, true);
        if (SCOPE_PROJECT.equals(target.scope())) {
            ProjectAccess access = projectAccess.access(target.projectId(), userId);
            access.requireManager();
        }
        SkillPaths.validateSkillName(name);
        locked(target, name, () -> {
            SkillItemRow existing = find(target, name);
            if (existing == null) {
                if (isBuiltin(name)) {
                    throw invalid("内置技能为只读，不能卸载");
                }
                throw new BusinessException(404, "技能不存在", Map.of("code", "ENOENT"));
            }
            transact(() -> {
                int rows = repository.softDelete(existing.id(), userId);
                if (rows != 1) {
                    throw conflict();
                }
                if (SCOPE_PERSONAL.equals(target.scope())) {
                    deleteMeta(userId, name);
                }
                return null;
            });
            try {
                storage.deletePrefix(StorageObjectKeys.skillPrefix(target.scope(), target.userId(),
                        target.projectId(), existing.id()));
            } catch (RuntimeException exception) {
                LOG.warn("event=skill_object_cleanup_failed skill={} errorType={}", name,
                        exception.getClass().getSimpleName());
            }
            syncSnapshot(target);
            return null;
        });
    }

    public Map<String, Object> setEnabled(long userId, String name, boolean enabled) throws IOException {
        return setEnabled(userId, null, null, name, enabled);
    }

    public Map<String, Object> setEnabled(long userId, Long projectId, String scope, String name, boolean enabled)
            throws IOException {
        Target target = requireTarget(userId, projectId, scope, true);
        if (SCOPE_PROJECT.equals(target.scope())) {
            projectAccess.access(target.projectId(), userId).requireManager();
        }
        SkillPaths.validateSkillName(name);
        return locked(target, name, () -> {
            SkillItemRow existing = find(target, name);
            if (existing != null) {
                int rows = repository.updateEnabled(existing.id(), enabled, userId);
                if (rows != 1) {
                    throw conflict();
                }
                if (SCOPE_PERSONAL.equals(target.scope())) {
                    mirrorMeta(userId, name, existing.description(), enabled, parseOrder(existing.fileOrderJson()));
                    syncSnapshot(target);
                }
                return Map.of("name", name, "enabled", enabled, "scope", target.scope());
            }
            if (SCOPE_PROJECT.equals(target.scope())) {
                throw new BusinessException(404, "技能不存在", Map.of("code", "ENOENT"));
            }
            // 内置只读技能允许个人开关：只写入 skill_meta。
            var manifest = manifest(builtinDirectory(name), name);
            transact(() -> {
                mirrorMeta(userId, name, manifest.description(), enabled, null);
                return null;
            });
            syncSnapshot(target);
            return Map.of("name", name, "enabled", enabled, "scope", SCOPE_BUILTIN);
        });
    }

    // ------------------------------------------------------------------ 技能内文件

    public Map<String, Object> list(long userId, String name) throws IOException {
        return list(userId, null, null, name);
    }

    public Map<String, Object> list(long userId, Long projectId, String scope, String name) throws IOException {
        Target target = requireTarget(userId, projectId, scope, false);
        SkillPaths.validateSkillName(name);
        if (SCOPE_PROJECT.equals(target.scope())) {
            SkillItemRow skill = requireRow(target, name);
            return fileListing(skill);
        }
        SkillItemRow own = repository.findPersonal(userId, name);
        if (own != null) {
            return fileListing(own);
        }
        Path directory = builtinDirectory(name);
        List<String> known = builtinFileNames(directory);
        JsonNode order = builtinOrder(directory);
        return listingResult(known, order);
    }

    private Map<String, Object> fileListing(SkillItemRow skill) {
        List<String> known = repository.files(skill.id()).stream().map(SkillFileRow::path).toList();
        return listingResult(known, parseOrder(skill.fileOrderJson()));
    }

    private Map<String, Object> listingResult(List<String> known, JsonNode order) {
        Set<String> sorted = new LinkedHashSet<>();
        sorted.add(SkillPaths.MAIN_FILE);
        if (order != null && order.isArray()) {
            for (JsonNode item : order) {
                if (item.isTextual() && known.contains(item.textValue())) {
                    sorted.add(item.textValue());
                }
            }
        }
        known.stream().sorted().forEach(sorted::add);
        sorted.retainAll(new HashSet<>(withMain(known)));
        return Map.of("mainPath", SkillPaths.MAIN_FILE, "files", List.copyOf(sorted));
    }

    private static List<String> withMain(List<String> known) {
        List<String> all = new ArrayList<>(known);
        if (!all.contains(SkillPaths.MAIN_FILE)) {
            all.add(SkillPaths.MAIN_FILE);
        }
        return all;
    }

    public Map<String, String> read(long userId, String name, String path) throws IOException {
        return read(userId, null, null, name, path);
    }

    public Map<String, String> read(long userId, Long projectId, String scope, String name, String path)
            throws IOException {
        Target target = requireTarget(userId, projectId, scope, false);
        SkillPaths.validateSkillName(name);
        String filePath = SkillPaths.normalizeFilePath(path, false);
        if (SCOPE_PROJECT.equals(target.scope())) {
            SkillItemRow skill = requireRow(target, name);
            byte[] bytes = readObject(skill, filePath);
            return Map.of("content", SkillPackage.utf8(bytes));
        }
        SkillItemRow own = repository.findPersonal(userId, name);
        if (own != null) {
            byte[] bytes = readObject(own, filePath);
            return Map.of("content", SkillPackage.utf8(bytes));
        }
        Path directory = builtinDirectory(name);
        Path file = directory.resolve(filePath).normalize();
        if (!file.startsWith(directory) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException(404, "技能文件不存在", Map.of("code", "ENOENT"));
        }
        return Map.of("content", SkillPackage.utf8(Files.readAllBytes(file)));
    }

    public void save(long userId, String name, String path, String content) throws IOException {
        save(userId, null, null, name, path, content);
    }

    public void save(long userId, Long projectId, String scope, String name, String path, String content)
            throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > SkillPackage.MAX_BYTES) {
            throw new BusinessException(413, "技能文件超过 20MB", null);
        }
        SkillPackage.utf8(bytes);
        Target target = requireTarget(userId, projectId, scope, true);
        SkillPaths.validateSkillName(name);
        String filePath = SkillPaths.normalizeFilePath(path, false);
        boolean mainFile = SkillPaths.MAIN_FILE.equals(filePath);
        var manifest = mainFile ? packages.manifest(content, name) : null;
        locked(target, name, () -> {
            SkillItemRow existing = requireWritableRow(target, name);
            LinkedHashMap<String, PlannedFile> plan = planFromExisting(existing);
            if (!mainFile && !plan.containsKey(filePath)) {
                throw new BusinessException(404, "技能文件不存在", Map.of("code", "ENOENT"));
            }
            plan.put(filePath, PlannedFile.fresh(filePath, bytes));
            String description = mainFile ? manifest.description() : existing.description();
            publish(target, existing, existing.id(), name, existing.revision() + 1, description,
                    existing.fileOrderJson(), existing.enabled(), plan);
            return null;
        });
    }

    public void create(long userId, String name, String path) throws IOException {
        create(userId, null, null, name, path);
    }

    public void create(long userId, Long projectId, String scope, String name, String path) throws IOException {
        Target target = requireTarget(userId, projectId, scope, true);
        SkillPaths.validateSkillName(name);
        String filePath = SkillPaths.normalizeFilePath(path, true);
        locked(target, name, () -> {
            SkillItemRow existing = requireWritableRow(target, name);
            LinkedHashMap<String, PlannedFile> plan = planFromExisting(existing);
            if (plan.containsKey(filePath)) {
                throw new BusinessException(409, "技能文件已存在", Map.of("code", "EEXIST"));
            }
            plan.put(filePath, PlannedFile.fresh(filePath, new byte[0]));
            publish(target, existing, existing.id(), name, existing.revision() + 1, existing.description(),
                    existing.fileOrderJson(), existing.enabled(), plan);
            return null;
        });
    }

    public void move(long userId, String name, String path, String targetPath) throws IOException {
        move(userId, null, null, name, path, targetPath);
    }

    public void move(long userId, Long projectId, String scope, String name, String path, String targetPath)
            throws IOException {
        Target target = requireTarget(userId, projectId, scope, true);
        SkillPaths.validateSkillName(name);
        String sourcePath = SkillPaths.normalizeFilePath(path, true);
        String destinationPath = SkillPaths.normalizeFilePath(targetPath, true);
        if (sourcePath.equals(destinationPath)) {
            throw invalid("目标路径与源路径相同");
        }
        locked(target, name, () -> {
            SkillItemRow existing = requireWritableRow(target, name);
            LinkedHashMap<String, PlannedFile> plan = planFromExisting(existing);
            PlannedFile source = plan.get(sourcePath);
            if (source == null) {
                throw new BusinessException(404, "技能文件不存在", Map.of("code", "ENOENT"));
            }
            if (plan.containsKey(destinationPath)) {
                throw new BusinessException(409, "目标文件已存在", Map.of("code", "EEXIST"));
            }
            byte[] bytes = source.content() != null ? source.content()
                    : storage.readAll(source.copyFrom().objectKey(), SkillPackage.MAX_BYTES);
            plan.remove(sourcePath);
            plan.put(destinationPath, PlannedFile.fresh(destinationPath, bytes));
            publish(target, existing, existing.id(), name, existing.revision() + 1, existing.description(),
                    existing.fileOrderJson(), existing.enabled(), plan);
            return null;
        });
    }

    public void order(long userId, String name, List<String> order) throws IOException {
        order(userId, null, null, name, order);
    }

    public void order(long userId, Long projectId, String scope, String name, List<String> order)
            throws IOException {
        Target target = requireTarget(userId, projectId, scope, true);
        SkillPaths.validateSkillName(name);
        if (order == null) {
            throw invalid("排序列表不能为空");
        }
        locked(target, name, () -> {
            SkillItemRow existing = requireWritableRow(target, name);
            Set<String> known = new HashSet<>(repository.files(existing.id()).stream()
                    .map(SkillFileRow::path).toList());
            List<String> normalized = new ArrayList<>();
            for (String entry : order) {
                String relative = SkillPaths.normalizeFilePath(entry, true);
                if (!known.contains(relative) || normalized.contains(relative)) {
                    throw invalid("排序列表包含重复路径或不存在的附属文件");
                }
                normalized.add(relative);
            }
            String orderJson = json.writeValueAsString(normalized);
            transact(() -> {
                int rows = repository.updateOrder(existing.id(), orderJson, userId);
                if (rows != 1) {
                    throw conflict();
                }
                if (SCOPE_PERSONAL.equals(target.scope())) {
                    mirrorMeta(userId, name, existing.description(), existing.enabled(), json.valueToTree(normalized));
                }
                return null;
            });
            syncSnapshot(target);
            return null;
        });
    }

    public byte[] export(long userId, String type, String name) throws IOException {
        return export(userId, null, null, type, name);
    }

    public byte[] export(long userId, Long projectId, String scope, String type, String name) throws IOException {
        if (!"skill".equals(type) || name == null || !name.matches("[a-zA-Z0-9][a-zA-Z0-9-]{0,95}")) {
            throw invalid("仅允许导出 skill，且名称必须为 1..96 位字母、数字或短横线");
        }
        Target target = requireTarget(userId, projectId, scope, false);
        Path temp = Files.createTempDirectory("takeone-skill-export-");
        try {
            if (SCOPE_PROJECT.equals(target.scope())) {
                SkillItemRow skill = requireRow(target, name);
                materialize(skill, temp);
            } else {
                SkillItemRow own = repository.findPersonal(userId, name);
                if (own != null) {
                    materialize(own, temp);
                } else {
                    Path directory = builtinDirectory(name);
                    for (String relative : builtinFileNames(directory)) {
                        Path destination = temp.resolve(relative).normalize();
                        if (!destination.startsWith(temp)) {
                            throw invalid("资源路径非法");
                        }
                        Files.createDirectories(destination.getParent());
                        Files.write(destination, Files.readAllBytes(directory.resolve(relative)));
                    }
                }
            }
            return packages.export(temp);
        } finally {
            deleteRecursively(temp);
        }
    }

    // ------------------------------------------------------------------ 内部实现：发布与回滚

    private record Target(String scope, Long projectId, long userId) {
    }

    private record PlannedFile(String path, byte[] content, SkillFileRow copyFrom) {
        static PlannedFile fresh(String path, byte[] content) {
            return new PlannedFile(path, content, null);
        }
    }

    private LinkedHashMap<String, PlannedFile> planFromExisting(SkillItemRow existing) {
        LinkedHashMap<String, PlannedFile> plan = new LinkedHashMap<>();
        for (SkillFileRow row : repository.files(existing.id())) {
            plan.put(row.path(), new PlannedFile(row.path(), null, row));
        }
        return plan;
    }

    private byte[] readObject(SkillItemRow skill, String filePath) {
        SkillFileRow file = repository.files(skill.id()).stream().filter(row -> row.path().equals(filePath))
                .findFirst().orElse(null);
        if (file == null) {
            throw new BusinessException(404, "技能文件不存在", Map.of("code", "ENOENT"));
        }
        return storage.readAll(file.objectKey(), SkillPackage.MAX_BYTES);
    }

    /**
     * 发布新版本：先把全部文件写到新的不可变版本前缀（未变化的文件复制旧对象），
     * 再在单个数据库事务内以乐观锁切换 skill_item.revision 与 skill_file 清单；
     * 数据库切换失败或冲突时清理新前缀，旧版本对象与清单保持不变。
     */
    private void publish(Target target, SkillItemRow existing, String skillId, String name, long revision,
            String description, String fileOrderJson, boolean enabled, LinkedHashMap<String, PlannedFile> plan)
            throws IOException {
        String attempt = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        String prefix = StorageObjectKeys.skillAttemptPrefix(target.scope(), target.userId(), target.projectId(),
                skillId, revision, attempt);
        try {
            List<SkillFileRow> rows = new ArrayList<>();
            int ordinal = 0;
            for (PlannedFile file : plan.values()) {
                String key = StorageObjectKeys.skillAttemptObject(target.scope(), target.userId(), target.projectId(),
                        skillId, revision, attempt, file.path());
                if (file.content() != null) {
                    storage.putBytes(key, file.content(), contentType(file.path()));
                    rows.add(new SkillFileRow(skillId, file.path(), ordinal++, file.content().length,
                            sha256(file.content()), key));
                } else {
                    SkillFileRow source = file.copyFrom();
                    storage.copy(source.objectKey(), key, contentType(file.path()));
                    rows.add(new SkillFileRow(skillId, file.path(), ordinal++, source.sizeBytes(), source.sha256(),
                            key));
                }
            }
            transact(() -> {
                if (existing == null) {
                    repository.insert(new SkillItemRow(skillId, target.scope(),
                            SCOPE_PERSONAL.equals(target.scope()) ? target.userId() : null,
                            SCOPE_PROJECT.equals(target.scope()) ? target.projectId() : null,
                            name, description == null ? "" : description, enabled, revision, fileOrderJson,
                            target.userId(), target.userId(), null, null));
                    repository.insertFiles(skillId, rows);
                } else {
                    int updated = repository.updateVersionCas(skillId, existing.revision(), revision, description,
                            target.userId());
                    if (updated != 1) {
                        throw conflict();
                    }
                    repository.deleteFiles(skillId);
                    repository.insertFiles(skillId, rows);
                }
                if (SCOPE_PERSONAL.equals(target.scope())) {
                    mirrorMeta(target.userId(), name, description, enabled, parseOrder(fileOrderJson));
                }
                return null;
            });
        } catch (RuntimeException exception) {
            try {
                storage.deletePrefix(prefix);
            } catch (RuntimeException cleanup) {
                LOG.warn("event=skill_version_cleanup_failed skill={} errorType={}", name,
                        cleanup.getClass().getSimpleName());
            }
            if (exception instanceof DuplicateKeyException) {
                throw new BusinessException(409, "技能已存在或已变更，请重试", Map.of("code", "SKILL_VERSION_CONFLICT"));
            }
            throw exception;
        }
        syncSnapshot(target);
    }

    private void materialize(SkillItemRow skill, Path root) throws IOException {
        for (SkillFileRow file : repository.files(skill.id())) {
            Path destination = root.resolve(file.path()).normalize();
            if (!destination.startsWith(root)) {
                throw invalid("资源路径非法");
            }
            Files.createDirectories(destination.getParent());
            Files.write(destination, storage.readAll(file.objectKey(), SkillPackage.MAX_BYTES));
        }
    }

    private Map<String, byte[]> readPackageTree(Path source) throws IOException {
        LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
        long total = 0;
        try (Stream<Path> stream = Files.walk(source)) {
            List<Path> entries = stream.sorted().toList();
            for (Path entry : entries) {
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String relative = source.relativize(entry).toString().replace('\\', '/');
                String leaf = entry.getFileName().toString();
                if (leaf.equalsIgnoreCase(SkillPaths.ORDER_FILE)) {
                    continue;
                }
                String normalized = SkillPaths.normalizeFilePath(relative, false);
                byte[] bytes = Files.readAllBytes(entry);
                total += bytes.length;
                if (total > SkillPackage.MAX_BYTES) {
                    throw new BusinessException(413, "技能包超过 20MB", null);
                }
                files.put(normalized, bytes);
            }
        }
        return files;
    }

    private static String contentType(String path) {
        String lower = path.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".md") || lower.endsWith(".txt")) {
            return "text/plain; charset=utf-8";
        }
        if (lower.endsWith(".json")) {
            return JSON;
        }
        return "application/octet-stream";
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用", exception);
        }
    }

    // ------------------------------------------------------------------ 内部实现：作用域、权限与元数据

    private Target requireTarget(long userId, Long projectId, String scope, boolean write) throws IOException {
        String resolved = scope == null || scope.isBlank()
                ? (projectId != null ? SCOPE_PROJECT : SCOPE_PERSONAL) : scope;
        if (SCOPE_PROJECT.equals(resolved)) {
            if (projectId == null || projectId <= 0) {
                throw invalid("项目技能必须指定 projectId");
            }
            ProjectAccess access = projectAccess.access(projectId, userId);
            return new Target(SCOPE_PROJECT, access.projectId(), userId);
        }
        if (SCOPE_PERSONAL.equals(resolved) || SCOPE_BUILTIN.equals(resolved)) {
            return new Target(SCOPE_PERSONAL, null, userId);
        }
        throw invalid("scope 只能是 personal 或 project");
    }

    private SkillItemRow find(Target target, String name) {
        return SCOPE_PROJECT.equals(target.scope())
                ? repository.findProject(target.projectId(), name)
                : repository.findPersonal(target.userId(), name);
    }

    private SkillItemRow requireRow(Target target, String name) {
        SkillItemRow row = find(target, name);
        if (row == null) {
            throw new BusinessException(404, "技能不存在", Map.of("code", "ENOENT"));
        }
        return row;
    }

    private SkillItemRow requireWritableRow(Target target, String name) {
        SkillItemRow row = find(target, name);
        if (row != null) {
            return row;
        }
        if (SCOPE_PERSONAL.equals(target.scope()) && isBuiltin(name)) {
            throw invalid("内置技能为只读，不能修改");
        }
        throw new BusinessException(404, "技能不存在", Map.of("code", "ENOENT"));
    }

    private static BusinessException conflict() {
        return new BusinessException(409, "技能已变更，请重试", Map.of("code", "SKILL_VERSION_CONFLICT"));
    }

    private JsonNode parseOrder(String fileOrderJson) {
        try {
            return fileOrderJson == null || fileOrderJson.isBlank() ? json.createArrayNode()
                    : json.readTree(fileOrderJson);
        } catch (IOException exception) {
            return json.createArrayNode();
        }
    }

    private SkillMeta findMeta(long userId, String name) {
        return metaMapper.selectOne(new LambdaQueryWrapper<SkillMeta>()
                .eq(SkillMeta::getUserId, userId).eq(SkillMeta::getSkillName, name));
    }

    /** 个人自定义技能元数据镜像到 skill_meta（快照 / 旧接口兼容）；author 为当前写入者。 */
    private void mirrorMeta(long userId, String name, String description, boolean enabled, JsonNode fileOrder) {
        SkillMeta previous = findMeta(userId, name);
        SkillMeta meta = new SkillMeta();
        meta.setUserId(userId);
        meta.setSkillName(name);
        meta.setDescription(description == null ? "" : description);
        meta.setEnabled(enabled);
        meta.setUpdatedAt(OffsetDateTime.now());
        meta.setFileOrder(fileOrder != null ? fileOrder
                : (previous != null && previous.getFileOrder() != null ? previous.getFileOrder()
                        : json.createArrayNode()));
        if (previous == null) {
            metaMapper.insert(meta);
        } else {
            metaMapper.update(meta, new LambdaUpdateWrapper<SkillMeta>()
                    .eq(SkillMeta::getUserId, userId).eq(SkillMeta::getSkillName, name));
        }
    }

    private void deleteMeta(long userId, String name) {
        metaMapper.delete(new LambdaQueryWrapper<SkillMeta>()
                .eq(SkillMeta::getUserId, userId).eq(SkillMeta::getSkillName, name));
    }

    private void syncSnapshot(Target target) {
        if (!SCOPE_PERSONAL.equals(target.scope())) {
            return;
        }
        try {
            snapshots.syncAfterCommit(target.userId());
        } catch (RuntimeException exception) {
            LOG.warn("event=skill_snapshot_sync_failed errorType={}", exception.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ 内部实现：内置只读技能

    private List<Path> builtinRoots() {
        return builtinDirectories.stream().filter(Files::isDirectory).toList();
    }

    private boolean isBuiltin(String name) {
        for (Path builtin : builtinRoots()) {
            if (Files.isDirectory(builtin.resolve(name), LinkOption.NOFOLLOW_LINKS)) {
                return true;
            }
        }
        return false;
    }

    private Path builtinDirectory(String name) {
        for (Path builtin : builtinRoots()) {
            Path candidate = builtin.resolve(name);
            if (Files.isDirectory(candidate, LinkOption.NOFOLLOW_LINKS)) {
                return candidate;
            }
        }
        throw new BusinessException(404, "技能不存在", Map.of("code", "ENOENT"));
    }

    private SkillPackage.Manifest manifest(Path directory, String name) throws IOException {
        Path main = directory.resolve(SkillPaths.MAIN_FILE);
        if (!Files.isRegularFile(main, LinkOption.NOFOLLOW_LINKS)) {
            throw new BusinessException(404, "技能不存在", Map.of("code", "ENOENT"));
        }
        return packages.manifest(SkillPackage.utf8(Files.readAllBytes(main)), name);
    }

    private List<String> builtinFileNames(Path directory) throws IOException {
        List<String> names = new ArrayList<>();
        try (Stream<Path> stream = Files.walk(directory)) {
            for (Path entry : stream.toList()) {
                if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                String name = entry.getFileName().toString();
                if (name.equalsIgnoreCase(SkillPaths.ORDER_FILE)) {
                    continue;
                }
                names.add(directory.relativize(entry).toString().replace('\\', '/'));
            }
        }
        names.sort(String::compareTo);
        return names;
    }

    private JsonNode builtinOrder(Path directory) {
        Path order = directory.resolve(SkillPaths.ORDER_FILE);
        if (!Files.isRegularFile(order, LinkOption.NOFOLLOW_LINKS)) {
            return json.createArrayNode();
        }
        try {
            return json.readTree(Files.readAllBytes(order));
        } catch (IOException exception) {
            LOG.warn("event=invalid_skill_order skill={}", directory.getFileName());
            return json.createArrayNode();
        }
    }

    // ------------------------------------------------------------------ 内部实现：锁、事务与清理

    private <T> T transact(java.util.function.Supplier<T> operation) {
        return transaction.execute(status -> operation.get());
    }

    private <T> T locked(Target target, String name, PerPathMutexQueue.IoOperation<T> operation) throws IOException {
        String hash = Base64.getUrlEncoder().withoutPadding()
                .encodeToString(name.getBytes(StandardCharsets.UTF_8));
        String owner = SCOPE_PROJECT.equals(target.scope()) ? "p" + target.projectId() : "u" + target.userId();
        Path key = Path.of("/skill-locks", target.scope(), owner, hash);
        return mutex.execute(key, operation);
    }

    private static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try (Stream<Path> stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时目录清理失败不影响主流程
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    private static BusinessException invalid(String message) {
        return new BusinessException(400, message, null);
    }

    public record SkillSummary(String name, String version, String displayName, String description, String author,
            String github, boolean enabled, String scope) {
        /** 兼容旧调用与既有测试的 7 参构造（scope 缺省为个人技能）。 */
        public SkillSummary(String name, String version, String displayName, String description, String author,
                String github, boolean enabled) {
            this(name, version, displayName, description, author, github, enabled, SCOPE_PERSONAL);
        }
    }
}
