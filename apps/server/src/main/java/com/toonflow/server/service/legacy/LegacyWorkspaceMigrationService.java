package com.toonflow.server.service.legacy;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.BooleanNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.RevisionUtils;
import com.toonflow.server.entity.AssetCanvasRef;
import com.toonflow.server.entity.AssetFolder;
import com.toonflow.server.entity.AssetItem;
import com.toonflow.server.entity.SysSystemConfig;
import com.toonflow.server.entity.SysUser;
import com.toonflow.server.entity.WorkspaceCanvas;
import com.toonflow.server.entity.WorkspaceDocument;
import com.toonflow.server.entity.WorkspaceProject;
import com.toonflow.server.mapper.AssetCanvasRefMapper;
import com.toonflow.server.mapper.AssetFolderMapper;
import com.toonflow.server.mapper.AssetItemMapper;
import com.toonflow.server.mapper.SysSystemConfigMapper;
import com.toonflow.server.mapper.SysUserMapper;
import com.toonflow.server.mapper.WorkspaceCanvasMapper;
import com.toonflow.server.mapper.WorkspaceDocumentMapper;
import com.toonflow.server.mapper.WorkspaceProjectMapper;
import com.toonflow.server.service.asset.AssetOrganizationService;
import com.toonflow.server.service.asset.MediaFormatDetector;
import com.toonflow.server.service.asset.ObjectStorageService;
import com.toonflow.server.service.asset.VideoThumbnailService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 存量物理工作区与个人素材一次性幂等迁移器（Spec §6.2）：
 * - 扫描 workspace_project 物理目录：媒体 -> storage_object + asset_item(migrated) + asset_folder（>5层截断并入第5层）；
 *   .md/.txt -> workspace_document；含 toonflowCanvas 标记的 .json -> workspace_canvas（重写相对路径引用为 assetId 并回填 asset_canvas_ref）；
 * - 扫描 data/users/&lt;userId&gt;/assets/ -> 个人资产库 storage_object + asset_item(personal, migrated) + asset_folder；
 * - 迁移过程全程只读源目录不删除原文件以便回滚，完成后在 sys_system_config 记录 assetLibraryMigrationV1Completed=true。
 */
@Service
public class LegacyWorkspaceMigrationService {
    public static final String CONFIG_KEY = "assetLibraryMigrationV1Completed";
    private static final Logger LOG = LoggerFactory.getLogger(LegacyWorkspaceMigrationService.class);
    private static final Set<String> LEGACY_PATH_KEYS = Set.of(
            "url", "path", "src", "filePath", "imagePath", "videoPath", "audioPath", "relativePath");

    private final WorkspaceProjectMapper projectMapper;
    private final SysUserMapper userMapper;
    private final SysSystemConfigMapper configMapper;
    private final WorkspaceCanvasMapper canvasMapper;
    private final WorkspaceDocumentMapper documentMapper;
    private final AssetFolderMapper folderMapper;
    private final AssetItemMapper assetItemMapper;
    private final AssetCanvasRefMapper canvasRefMapper;
    private final ObjectStorageService objectStorage;
    private final VideoThumbnailService thumbnailService;
    private final ObjectMapper json;
    private final ObjectMapper canonicalJson;
    private final TransactionTemplate transaction;
    private final Path dataDir;

    public LegacyWorkspaceMigrationService(
            WorkspaceProjectMapper projectMapper,
            SysUserMapper userMapper,
            SysSystemConfigMapper configMapper,
            WorkspaceCanvasMapper canvasMapper,
            WorkspaceDocumentMapper documentMapper,
            AssetFolderMapper folderMapper,
            AssetItemMapper assetItemMapper,
            AssetCanvasRefMapper canvasRefMapper,
            ObjectStorageService objectStorage,
            VideoThumbnailService thumbnailService,
            ObjectMapper json,
            PlatformTransactionManager transactionManager,
            @Value("${toonflow.data-dir}") String dataDirectory) {
        this.projectMapper = projectMapper;
        this.userMapper = userMapper;
        this.configMapper = configMapper;
        this.canvasMapper = canvasMapper;
        this.documentMapper = documentMapper;
        this.folderMapper = folderMapper;
        this.assetItemMapper = assetItemMapper;
        this.canvasRefMapper = canvasRefMapper;
        this.objectStorage = objectStorage;
        this.thumbnailService = thumbnailService;
        this.json = json;
        this.canonicalJson = json.copy().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);
        this.transaction = new TransactionTemplate(transactionManager);
        this.dataDir = Path.of(dataDirectory).toAbsolutePath().normalize();
    }

    public record MigrationReport(
            boolean skipped,
            int projectsScanned,
            int canvasesMigrated,
            int documentsMigrated,
            int projectAssetsMigrated,
            int personalAssetsMigrated,
            int canvasRefsBackfilled
    ) {
    }

    public boolean isCompleted() {
        SysSystemConfig cfg = configMapper.selectById(CONFIG_KEY);
        return cfg != null && cfg.getConfigValue() != null && cfg.getConfigValue().asBoolean(false);
    }

    public MigrationReport migrateIfNeeded() {
        return migrateAll(false);
    }

    /** 执行存量迁移；force=true 时忽略已完成标记执行幂等重跑（不产生重复记录）。 */
    public MigrationReport migrateAll(boolean force) {
        if (!force && isCompleted()) {
            return new MigrationReport(true, 0, 0, 0, 0, 0, 0);
        }
        int projectsScanned = 0;
        int canvasesMigrated = 0;
        int documentsMigrated = 0;
        int projectAssetsMigrated = 0;
        int personalAssetsMigrated = 0;
        int canvasRefsBackfilled = 0;

        Path workspacesRoot = dataDir.resolve("workspaces");
        List<WorkspaceProject> projects = projectMapper.selectList(null);
        for (WorkspaceProject project : projects) {
            Path projectRoot = resolveLegacyProjectRoot(workspacesRoot, project.getDirectory());
            if (projectRoot == null || !Files.isDirectory(projectRoot, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            projectsScanned++;
            ProjectStats stats = migrateProjectDirectory(project, projectRoot);
            canvasesMigrated += stats.canvases();
            documentsMigrated += stats.documents();
            projectAssetsMigrated += stats.assets();
            canvasRefsBackfilled += stats.refs();
        }

        Path usersRoot = dataDir.resolve("users");
        if (Files.isDirectory(usersRoot, LinkOption.NOFOLLOW_LINKS)) {
            for (SysUser user : userMapper.selectList(null)) {
                Path userAssetsDir = usersRoot.resolve(Long.toString(user.getId())).resolve("assets");
                if (Files.isDirectory(userAssetsDir, LinkOption.NOFOLLOW_LINKS)) {
                    personalAssetsMigrated += migratePersonalAssetsDirectory(user.getId(), userAssetsDir);
                }
            }
        }

        markCompleted();
        LOG.info("event=legacy_workspace_migration_completed projects={} canvases={} docs={} projectAssets={} personalAssets={} refs={}",
                projectsScanned, canvasesMigrated, documentsMigrated, projectAssetsMigrated, personalAssetsMigrated,
                canvasRefsBackfilled);
        return new MigrationReport(false, projectsScanned, canvasesMigrated, documentsMigrated,
                projectAssetsMigrated, personalAssetsMigrated, canvasRefsBackfilled);
    }

    private ProjectStats migrateProjectDirectory(WorkspaceProject project, Path projectRoot) {
        List<Path> mediaFiles = new ArrayList<>();
        List<Path> docFiles = new ArrayList<>();
        List<Path> jsonFiles = new ArrayList<>();
        walkRegularFiles(projectRoot, file -> {
            String ext = MediaFormatDetector.extractExtension(file.getFileName().toString());
            if (ext == null) {
                return;
            }
            if ("md".equals(ext) || "txt".equals(ext)) {
                docFiles.add(file);
            } else if ("json".equals(ext)) {
                jsonFiles.add(file);
            } else if (isSupportedMediaExt(ext)) {
                mediaFiles.add(file);
            }
        });

        Map<String, String> relPathToAssetId = new HashMap<>();
        int assetsMigrated = 0;
        for (Path mediaFile : mediaFiles) {
            String relPath = toRelativePosix(projectRoot, mediaFile);
            try {
                MigratedAssetResult res = migrateMediaFile(
                        "project", project.getId(), null, project.getOwnerUserId(), projectRoot, mediaFile);
                if (res != null) {
                    relPathToAssetId.put(relPath, res.assetId());
                    relPathToAssetId.put("./" + relPath, res.assetId());
                    relPathToAssetId.put("/" + relPath, res.assetId());
                    if (res.newlyCreated()) {
                        assetsMigrated++;
                    }
                }
            } catch (Exception ex) {
                LOG.debug("event=migrate_project_media_skipped projectId={} file={} errorType={}",
                        project.getId(), relPath, ex.getClass().getSimpleName());
            }
        }

        int docsMigrated = 0;
        for (Path docFile : docFiles) {
            if (migrateDocumentFile(project, projectRoot, docFile)) {
                docsMigrated++;
            }
        }

        int canvasesMigrated = 0;
        int refsBackfilled = 0;
        for (Path jsonFile : jsonFiles) {
            CanvasMigrationResult res = migrateCanvasFile(project, projectRoot, jsonFile, relPathToAssetId);
            if (res.migrated()) {
                canvasesMigrated++;
            }
            refsBackfilled += res.refsInserted();
        }

        return new ProjectStats(canvasesMigrated, docsMigrated, assetsMigrated, refsBackfilled);
    }

    private int migratePersonalAssetsDirectory(long userId, Path assetsRoot) {
        List<Path> mediaFiles = new ArrayList<>();
        walkRegularFiles(assetsRoot, file -> {
            String ext = MediaFormatDetector.extractExtension(file.getFileName().toString());
            if (ext != null && isSupportedMediaExt(ext)) {
                mediaFiles.add(file);
            }
        });
        int migrated = 0;
        for (Path mediaFile : mediaFiles) {
            try {
                MigratedAssetResult res = migrateMediaFile(
                        "personal", null, userId, userId, assetsRoot, mediaFile);
                if (res != null && res.newlyCreated()) {
                    migrated++;
                }
            } catch (Exception ex) {
                LOG.debug("event=migrate_personal_media_skipped userId={} errorType={}",
                        userId, ex.getClass().getSimpleName());
            }
        }
        return migrated;
    }

    private MigratedAssetResult migrateMediaFile(String scope, Long projectId, Long ownerUserId, Long createdBy,
            Path rootDir, Path file) throws IOException {
        MediaFormatDetector.DetectedFormat declared = MediaFormatDetector.validateExtension(file.getFileName().toString());
        String folderId = ensureFolderChain(scope, projectId, ownerUserId, createdBy, rootDir, file.getParent());
        String displayName = MediaFormatDetector.stripExtension(file.getFileName().toString());
        if (displayName.length() > 160) {
            displayName = displayName.substring(0, 160);
        }
        String finalName = displayName;

        return transaction.execute(status -> {
            try {
                // 先计算内容 SHA-256 查重，避免幂等重跑时重复增加 ref_count
                String sha256 = sha256File(file);
                AssetItem existing = findExistingMigratedAsset(scope, projectId, ownerUserId, folderId, finalName, sha256);
                if (existing != null) {
                    return new MigratedAssetResult(existing.getId(), false);
                }
                ObjectStorageService.StoredResult stored;
                try (InputStream in = Files.newInputStream(file)) {
                    stored = objectStorage.storeStream(in, declared);
                }
                thumbnailService.enrichIfPossible(stored.object(), stored.mediaType());

                OffsetDateTime now = OffsetDateTime.now();
                AssetItem item = new AssetItem();
                item.setId(UUID.randomUUID().toString());
                item.setScope(scope);
                item.setProjectId(projectId);
                item.setOwnerUserId(ownerUserId);
                item.setFolderId(folderId);
                item.setObjectId(stored.object().getId());
                item.setMediaType(stored.mediaType());
                item.setName(finalName);
                item.setSourceType("migrated");
                item.setGenerationMeta(json.createObjectNode());
                item.setCreatedBy(createdBy);
                item.setCreatedAt(now);
                item.setUpdatedAt(now);
                assetItemMapper.insert(item);
                return new MigratedAssetResult(item.getId(), true);
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        });
    }

    private AssetItem findExistingMigratedAsset(String scope, Long projectId, Long ownerUserId, String folderId,
            String name, String sha256) {
        var wrapper = Wrappers.<AssetItem>lambdaQuery()
                .eq(AssetItem::getScope, scope)
                .eq(AssetItem::getName, name)
                .eq(AssetItem::getSourceType, "migrated")
                .isNull(AssetItem::getDeletedAt);
        if ("project".equals(scope)) {
            wrapper.eq(AssetItem::getProjectId, projectId);
        } else {
            wrapper.eq(AssetItem::getOwnerUserId, ownerUserId);
        }
        if (folderId == null) {
            wrapper.isNull(AssetItem::getFolderId);
        } else {
            wrapper.eq(AssetItem::getFolderId, folderId);
        }
        wrapper.apply("EXISTS (SELECT 1 FROM storage_object so WHERE so.id = asset_item.object_id AND so.content_sha256 = {0})",
                sha256);
        wrapper.last("LIMIT 1");
        return assetItemMapper.selectOne(wrapper);
    }

    /** 将相对目录层级映射为 asset_folder；超过 5 层截断并入第 5 层（Spec §6.2）。 */
    private String ensureFolderChain(String scope, Long projectId, Long ownerUserId, Long createdBy,
            Path rootDir, Path targetDir) {
        if (targetDir == null || targetDir.equals(rootDir)) {
            return null;
        }
        Path rel = rootDir.relativize(targetDir);
        List<String> segments = new ArrayList<>();
        for (Path part : rel) {
            String seg = part.toString().trim();
            if (!seg.isEmpty() && !seg.startsWith(".")) {
                segments.add(seg.length() > 80 ? seg.substring(0, 80) : seg);
            }
        }
        if (segments.isEmpty()) {
            return null;
        }
        int limit = Math.min(AssetOrganizationService.MAX_FOLDER_DEPTH, segments.size());
        String parentId = null;
        for (int i = 0; i < limit; i++) {
            String name = segments.get(i);
            int depth = i + 1;
            parentId = findOrCreateFolder(scope, projectId, ownerUserId, createdBy, parentId, name, depth);
        }
        return parentId;
    }

    private String findOrCreateFolder(String scope, Long projectId, Long ownerUserId, Long createdBy,
            String parentId, String name, int depth) {
        var query = Wrappers.<AssetFolder>lambdaQuery()
                .eq(AssetFolder::getScope, scope)
                .eq(AssetFolder::getName, name);
        if ("project".equals(scope)) {
            query.eq(AssetFolder::getProjectId, projectId);
        } else {
            query.eq(AssetFolder::getOwnerUserId, ownerUserId);
        }
        if (parentId == null) {
            query.isNull(AssetFolder::getParentId);
        } else {
            query.eq(AssetFolder::getParentId, parentId);
        }
        query.last("LIMIT 1");
        AssetFolder existing = folderMapper.selectOne(query);
        if (existing != null) {
            return existing.getId();
        }
        OffsetDateTime now = OffsetDateTime.now();
        AssetFolder created = new AssetFolder();
        created.setId(UUID.randomUUID().toString());
        created.setScope(scope);
        created.setProjectId(projectId);
        created.setOwnerUserId(ownerUserId);
        created.setParentId(parentId);
        created.setName(name);
        created.setDepth(depth);
        created.setCreatedBy(createdBy);
        created.setCreatedAt(now);
        created.setUpdatedAt(now);
        folderMapper.insert(created);
        return created.getId();
    }

    private boolean migrateDocumentFile(WorkspaceProject project, Path projectRoot, Path file) {
        try {
            String ext = MediaFormatDetector.extractExtension(file.getFileName().toString());
            String docType = "txt".equals(ext) ? "text" : "markdown";
            String rel = toRelativePosix(projectRoot, file);
            String title = rel.endsWith("." + ext) ? rel.substring(0, rel.length() - ext.length() - 1) : rel;
            if (title.length() > 160) {
                title = title.substring(0, 160);
            }
            String content = Files.readString(file, StandardCharsets.UTF_8);
            String finalTitle = title;
            Boolean created = transaction.execute(status -> {
                long exists = documentMapper.selectCount(Wrappers.<WorkspaceDocument>lambdaQuery()
                        .eq(WorkspaceDocument::getProjectId, project.getId())
                        .eq(WorkspaceDocument::getTitle, finalTitle));
                if (exists > 0) {
                    return false;
                }
                OffsetDateTime now = OffsetDateTime.now();
                WorkspaceDocument doc = new WorkspaceDocument();
                doc.setId(UUID.randomUUID().toString());
                doc.setProjectId(project.getId());
                doc.setTitle(finalTitle);
                doc.setDocType(docType);
                doc.setContent(content);
                doc.setRevision(RevisionUtils.sha256(content));
                doc.setCreatedBy(project.getOwnerUserId());
                doc.setUpdatedBy(project.getOwnerUserId());
                doc.setCreatedAt(now);
                doc.setUpdatedAt(now);
                documentMapper.insert(doc);
                return true;
            });
            return Boolean.TRUE.equals(created);
        } catch (IOException | RuntimeException ex) {
            LOG.debug("event=migrate_document_skipped projectId={} errorType={}",
                    project.getId(), ex.getClass().getSimpleName());
            return false;
        }
    }

    private CanvasMigrationResult migrateCanvasFile(WorkspaceProject project, Path projectRoot, Path file,
            Map<String, String> relPathToAssetId) {
        try {
            JsonNode root = json.readTree(file.toFile());
            if (root == null || !root.isObject() || !root.path("toonflowCanvas").asBoolean(false)) {
                return new CanvasMigrationResult(false, 0);
            }
            String name = MediaFormatDetector.stripExtension(file.getFileName().toString());
            if (name.length() > 120) {
                name = name.substring(0, 120);
            }
            ObjectNode rewritten = root.deepCopy();
            List<NodeAssetPair> refs = new ArrayList<>();
            rewriteCanvasNodePaths(rewritten, relPathToAssetId, refs);
            String revision = RevisionUtils.sha256(canonicalJson.writeValueAsBytes(rewritten));
            String finalName = name;

            return transaction.execute(status -> {
                WorkspaceCanvas existing = canvasMapper.selectOne(Wrappers.<WorkspaceCanvas>lambdaQuery()
                        .eq(WorkspaceCanvas::getProjectId, project.getId())
                        .eq(WorkspaceCanvas::getName, finalName)
                        .last("LIMIT 1"));
                String canvasId;
                boolean newlyCreated = false;
                if (existing != null) {
                    canvasId = existing.getId();
                } else {
                    OffsetDateTime now = OffsetDateTime.now();
                    WorkspaceCanvas canvas = new WorkspaceCanvas();
                    canvas.setId(UUID.randomUUID().toString());
                    canvas.setProjectId(project.getId());
                    canvas.setName(finalName);
                    canvas.setContent(rewritten);
                    canvas.setRevision(revision);
                    canvas.setSortOrder((int) canvasMapper.selectCount(Wrappers.<WorkspaceCanvas>lambdaQuery()
                            .eq(WorkspaceCanvas::getProjectId, project.getId())).longValue());
                    canvas.setCreatedBy(project.getOwnerUserId());
                    canvas.setUpdatedBy(project.getOwnerUserId());
                    canvas.setCreatedAt(now);
                    canvas.setUpdatedAt(now);
                    canvasMapper.insert(canvas);
                    canvasId = canvas.getId();
                    newlyCreated = true;
                }

                int insertedRefs = 0;
                if (newlyCreated && !refs.isEmpty()) {
                    Set<String> seen = new LinkedHashSet<>();
                    for (NodeAssetPair pair : refs) {
                        String key = pair.nodeId() + "\u0000" + pair.assetId();
                        if (seen.add(key)) {
                            canvasRefMapper.insert(new AssetCanvasRef(project.getId(), canvasId, pair.nodeId(), pair.assetId()));
                            insertedRefs++;
                        }
                    }
                }
                return new CanvasMigrationResult(newlyCreated, insertedRefs);
            });
        } catch (IOException | RuntimeException ex) {
            LOG.debug("event=migrate_canvas_skipped projectId={} errorType={}",
                    project.getId(), ex.getClass().getSimpleName());
            return new CanvasMigrationResult(false, 0);
        }
    }

    private void rewriteCanvasNodePaths(ObjectNode canvasRoot, Map<String, String> relPathToAssetId,
            List<NodeAssetPair> collectedRefs) {
        JsonNode nodes = canvasRoot.get("nodes");
        if (nodes == null || !nodes.isArray()) {
            return;
        }
        for (JsonNode node : nodes) {
            if (!node.isObject()) {
                continue;
            }
            String nodeId = node.path("id").asText("").trim();
            if (nodeId.isEmpty() || nodeId.length() > 128) {
                continue;
            }
            rewriteSubtree(node, nodeId, relPathToAssetId, collectedRefs);
        }
    }

    private void rewriteSubtree(JsonNode current, String nodeId, Map<String, String> relPathToAssetId,
            List<NodeAssetPair> collectedRefs) {
        if (current == null || current.isNull()) {
            return;
        }
        if (current instanceof ObjectNode obj) {
            List<String> keysToRewrite = new ArrayList<>();
            Iterator<Map.Entry<String, JsonNode>> fields = obj.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode val = entry.getValue();
                if ("assetId".equals(key) && val.isTextual() && !val.asText().isBlank()) {
                    collectedRefs.add(new NodeAssetPair(nodeId, val.asText().trim()));
                } else if (LEGACY_PATH_KEYS.contains(key) && val.isTextual()) {
                    String normalized = val.asText().trim().replace('\\', '/');
                    String mapped = relPathToAssetId.get(normalized);
                    if (mapped != null) {
                        keysToRewrite.add(key);
                        collectedRefs.add(new NodeAssetPair(nodeId, mapped));
                    }
                } else {
                    rewriteSubtree(val, nodeId, relPathToAssetId, collectedRefs);
                }
            }
            for (String key : keysToRewrite) {
                String normalized = obj.get(key).asText().trim().replace('\\', '/');
                String mapped = relPathToAssetId.get(normalized);
                if (mapped != null) {
                    obj.put("assetId", mapped);
                    obj.remove(key);
                }
            }
        } else if (current instanceof ArrayNode arr) {
            for (JsonNode elem : arr) {
                rewriteSubtree(elem, nodeId, relPathToAssetId, collectedRefs);
            }
        }
    }

    private void markCompleted() {
        OffsetDateTime now = OffsetDateTime.now();
        SysSystemConfig existing = configMapper.selectById(CONFIG_KEY);
        if (existing == null) {
            SysSystemConfig record = new SysSystemConfig();
            record.setConfigKey(CONFIG_KEY);
            record.setConfigValue(BooleanNode.TRUE);
            record.setUpdatedAt(now);
            configMapper.insert(record);
        } else {
            existing.setConfigValue(BooleanNode.TRUE);
            existing.setUpdatedAt(now);
            configMapper.updateById(existing);
        }
    }

    private Path resolveLegacyProjectRoot(Path workspacesRoot, String storedDir) {
        if (storedDir == null || storedDir.isBlank()) {
            return null;
        }
        Path candidate = Path.of(storedDir.trim());
        if (!candidate.isAbsolute()) {
            candidate = workspacesRoot.resolve(candidate);
        }
        return candidate.toAbsolutePath().normalize();
    }

    private static void walkRegularFiles(Path root, java.util.function.Consumer<Path> consumer) {
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (!dir.equals(root)) {
                        String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                        if (name.startsWith(".")) {
                            return FileVisitResult.SKIP_SUBTREE;
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && !attrs.isSymbolicLink()) {
                        String name = file.getFileName() == null ? "" : file.getFileName().toString();
                        if (!name.startsWith(".")) {
                            consumer.accept(file);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException ignored) {
            // 源目录不可读时跳过
        }
    }

    private static boolean isSupportedMediaExt(String ext) {
        try {
            MediaFormatDetector.validateExtension("probe." + ext.toLowerCase(Locale.ROOT));
            return true;
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private static String toRelativePosix(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }

    private static String sha256File(Path file) throws IOException {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[64 * 1024];
                int read;
                while ((read = in.read(buf)) != -1) {
                    digest.update(buf, 0, read);
                }
            }
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private record NodeAssetPair(String nodeId, String assetId) {
    }

    private record MigratedAssetResult(String assetId, boolean newlyCreated) {
    }

    private record CanvasMigrationResult(boolean migrated, int refsInserted) {
    }

    private record ProjectStats(int canvases, int documents, int assets, int refs) {
    }
}
