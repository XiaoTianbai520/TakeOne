package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.TextSource;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.io.IOException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.TreeSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class PersonalMediaService {
    public record Item(String id, long version, String displayName, String folderId, String folderName,
            String savedAt, String fileName, String mediaType, String mimeType, long sizeBytes, Integer width,
            Integer height, Long durationMs, Integer sampleRateHz, boolean hasThumbnail,
            String origin, Integer fps, String format, String exportedAt) {}
    public record Detail(@JsonUnwrapped Item item, @JsonUnwrapped GenerationHistoryService.Snapshot snapshot) {}
    public record Page(List<Item> items, long total, int page, int size) {}
    public record Source(String id, long version, String name) implements AssetDtos.StrictAssetRequest {}
    public record SaveReference(GenerationReferences.Selection reference, String folderId, String name)
            implements AssetDtos.StrictAssetRequest {}
    public record Save(String folderId, String idempotencyKey, List<Source> sources) implements AssetDtos.StrictAssetRequest {}

    private static final String FIELDS = """
            SELECT a.id, a.version, a.display_name, a.folder_id, f.name, a.created_at, a.original_file_name,
                a.media_type, a.mime_type, a.size_bytes, a.width, a.height, a.duration_ms, a.sample_rate_hz,
                a.thumbnail_key IS NOT NULL AS thumbnail, a.origin,
                CASE WHEN a.origin='composed' THEN (a.generation_metadata->>'fps')::int END AS fps,
                CASE WHEN a.origin='composed' THEN a.generation_metadata->>'format' END AS format,
                CASE WHEN a.origin='composed' THEN a.generation_metadata->>'exportedAt' END AS exported_at
            """;
    static final String PERSONAL = """
            FROM asset_item a
            LEFT JOIN asset_folder f ON f.id = a.folder_id AND f.owner_user_id = :user
            WHERE a.scope = 'personal' AND a.owner_user_id = :user AND a.status = 'ready'
              AND a.deleted_at IS NULL AND a.media_type IN ('image', 'video', 'audio')
            """;
    private static final RowMapper<Item> ITEM = (rs, index) -> new Item(
            rs.getString("id"), rs.getLong("version"), rs.getString("display_name"),
            rs.getString("folder_id"), rs.getString("name"),
            AssetLibraryCodec.iso(rs.getObject("created_at", OffsetDateTime.class)),
            rs.getString("original_file_name"), rs.getString("media_type"), rs.getString("mime_type"),
            rs.getLong("size_bytes"), rs.getObject("width", Integer.class), rs.getObject("height", Integer.class),
            rs.getObject("duration_ms", Long.class), rs.getObject("sample_rate_hz", Integer.class),
            rs.getBoolean("thumbnail"), "composed".equals(rs.getString("origin")) ? "composed" : null,
            rs.getObject("fps", Integer.class), rs.getString("format"), rs.getString("exported_at"));

    private final NamedParameterJdbcTemplate jdbc;
    private final AssetLibraryService library;
    private final AssetRepository assets;
    private final GenerationHistoryService history;
    private final GenerationReferences references;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;
    private final WorkspaceFileService files;
    private final CanvasMedia media;
    private final ProjectAccessService projects;

    public PersonalMediaService(NamedParameterJdbcTemplate jdbc, AssetLibraryService library, AssetRepository assets,
            GenerationHistoryService history, GenerationReferences references, ObjectMapper mapper,
            PlatformTransactionManager manager, WorkspaceFileService files, CanvasMedia media,
            ProjectAccessService projects) {
        this.files = files;
        this.media = media;
        this.projects = projects;
        this.transactions = new TransactionTemplate(manager);
        this.jdbc = jdbc;
        this.library = library;
        this.assets = assets;
        this.history = history;
        this.references = references;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long user, String folderId, String type, int page, int size, String q) {
        if (page < 0 || size < 1 || size > 100) throw be(400, "无效的分页范围", "INVALID_PAGINATION");
        var params = new MapSqlParameterSource("user", user);
        String where = PERSONAL;
        if (folderId != null && !"all".equals(folderId)) {
            String folder = library.resolveFolderForWrite(library.authorizeScope(user, "personal", null), folderId);
            where += folder == null ? " AND a.folder_id IS NULL" : " AND a.folder_id = :folder";
            params.addValue("folder", folder);
        }
        if (type != null) {
            if (!Set.of("image", "video", "audio").contains(type)) {
                throw be(400, "无效的媒体类型", "INVALID_MEDIA_TYPE");
            }
            where += " AND a.media_type = :type";
            params.addValue("type", type);
        }
        where += AssetLibraryCodec.filterName(params, "a.display_name", q);
        Long total = jdbc.queryForObject("SELECT count(*) " + where, params, Long.class);
        params.addValue("size", size).addValue("offset", (long) page * size);
        List<Item> items = jdbc.query(FIELDS + where + " ORDER BY a.created_at DESC, a.id DESC LIMIT :size OFFSET :offset",
                params, ITEM);
        return new Page(items, total == null ? 0 : total, page, size);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Detail detail(long user, String id) {
        return jdbc.query(FIELDS + ", a.generation_metadata " + PERSONAL + " AND a.id = :id",
                Map.of("user", user, "id", id), (rs, index) -> {
                    Item item = ITEM.mapRow(rs, index);
                    String metadata = rs.getString("generation_metadata");
                    return new Detail(item, metadata == null || "composed".equals(item.origin()) ? null
                            : history.snapshot(user, id, item.version(), metadata));
                }).stream().findFirst().orElseThrow(() -> be(404, "个人素材不存在", "ASSET_NOT_FOUND"));
    }

    private Item item(long user, String id) {
        var results = jdbc.query(FIELDS + PERSONAL + " AND a.id = :id", Map.of("user", user, "id", id), ITEM);
        if (results.isEmpty()) throw be(404, "个人素材不存在", "ASSET_NOT_FOUND");
        return results.getFirst();
    }

    public record SaveCanvas(TextSource.Canvas canvas, String nodeId, String resultId, long version,
                             String idempotencyKey) implements AssetDtos.StrictAssetRequest {}

    /** 当前画布持有即可独立另存，不能借此取得私人原件或原任务及其输入。 */
    @Transactional(rollbackFor = Exception.class)
    public Item saveCanvas(long user, SaveCanvas request) throws IOException {
        var canvas = request.canvas();
        String key = AssetLibraryCodec.normalizeIdempotencyKey(request.idempotencyKey());
        if (canvas == null || canvas.revision() == null || key == null || request.version() < 1
                || request.nodeId() == null || request.nodeId().isBlank() || request.resultId() == null
                || request.resultId().isBlank()) throw be(400, "请选择当前画布作品", "INVALID_SAVE");
        long project = canvas.projectId();
        projects.authorizeCanvas(project, user);
        projects.lockMembership(project, user);
        var params = new MapSqlParameterSource("user", user).addValue("key", key)
                .addValue("body", mapper.valueToTree(request).toString());
        assets.lockAssetName("personal-save|" + user + "|" + key);
        var prior = replay(user, params);
        if (!prior.isEmpty()) return prior.getFirst();
        media.lockFile(canvas.fileId(), project, canvas.path(), Long.valueOf(canvas.revision()));
        var snapshot = files.readSnapshot(project, canvas.path(), null, user, canvas.fileId(), canvas.revision());
        var document = CanvasMedia.requireDocument(mapper.readTree(snapshot.text()));
        var node = document.path("nodes").valueStream()
                .filter(item -> request.nodeId().equals(item.path("id").textValue())).findFirst()
                .orElseThrow(() -> be(409, "节点已变化，请刷新后再保存", "RESULT_VERSION_CONFLICT"));
        media.resolve(project, canvas.fileId(), request.nodeId(), request.resultId(), request.version());
        String name = AssetMediaTypes.normalizeFileName(CanvasMedia.label(node));
        var access = library.authorizeScope(user, "personal", null);
        library.lockAssetName(access, null, name);
        library.assertNoAssetNameConflict(access, null, name, null, OffsetDateTime.now());
        String id = UUID.randomUUID().toString();
        int written = jdbc.getJdbcTemplate().update("""
                INSERT INTO asset_item (id,scope,owner_user_id,origin,media_type,display_name,mime_type,size_bytes,
                    object_key,sha256,duration_ms,width,height,sample_rate_hz,original_file_name,curated,status,created_by)
                SELECT ?,'personal',?,CASE WHEN composed THEN 'composed' ELSE 'copied' END,
                    split_part(mime_type,'/',1),?,mime_type,size_bytes,object_key,sha256,duration_ms,
                    width,height,sample_rate_hz,original_file_name,false,'ready',?
                FROM canvas_media WHERE file_id=? AND media_id=? AND result_version=? AND undo_until IS NULL
                """, id, user, name, user, canvas.fileId(), request.resultId(), request.version());
        if (written != 1) throw changed();
        copyVisibleSnapshot(user, request, id);
        jdbc.update("""
                INSERT INTO personal_save_operation (user_id,operation_key,request_body,saved_ids)
                VALUES (:user,:key,:body,:ids)
                """, params.addValue("ids", id));
        return item(user, id);
    }

    // 画布副本本身不授予历史读取权。仅当前项目仍可见、身份与版本一致的生成作品携带公开快照。
    private void copyVisibleSnapshot(long user, SaveCanvas request, String target) throws IOException {
        var canvas = request.canvas();
        var results = jdbc.query("SELECT a.id, coalesce(a.generation_metadata,'{}'::jsonb) AS metadata "
                + GenerationHistoryService.VISIBLE + """
                AND a.project_id=:project AND a.origin='generated' AND a.version=:version
                AND EXISTS (
                    SELECT 1 FROM canvas_media c
                    WHERE c.file_id=:file AND c.media_id=:result AND c.undo_until IS NULL
                      AND c.source_asset_id=a.id AND c.result_version=a.version
                      AND c.object_key=a.object_key AND c.sha256=a.sha256
                ) FOR SHARE OF a,m
                """, Map.of("userId", user, "project", canvas.projectId(), "version", request.version(),
                "file", canvas.fileId(), "result", request.resultId()),
                (rs, row) -> Map.entry(rs.getString("id"), rs.getString("metadata")));
        if (results.isEmpty()) return;
        var source = results.getFirst();
        var metadata = mapper.readTree(source.getValue());
        var snapshot = mapper.createObjectNode();
        for (String field : List.of("originalPrompt", "modelLabel", "mentions")) {
            if (metadata.has(field)) snapshot.set(field, metadata.get(field));
        }
        snapshot.set("params", GenerationHistoryService.publicParameters(metadata.path("params")));
        jdbc.getJdbcTemplate().update("UPDATE asset_item SET generation_metadata=?::jsonb WHERE id=?", snapshot.toString(), target);
        references.copyToPersonal(user, source.getKey(), request.version(), target);
    }

    public List<Item> save(long user, Save request) {
        String key = AssetLibraryCodec.normalizeIdempotencyKey(request.idempotencyKey());
        if (key == null || request.sources() == null || request.sources().isEmpty() || request.sources().size() > 100) {
            throw be(400, "请提供保存标识并选择 1 至 100 份素材", "INVALID_SAVE");
        }
        var versions = new HashMap<String, Long>();
        var names = new TreeSet<String>();
        for (Source source : request.sources()) {
            if (source == null || source.id() == null || !source.id().equals(AssetLibraryCodec.normalizeUuidOrNull(source.id()))
                    || source.version() < 1
                    || versions.put(source.id(), source.version()) != null) {
                throw be(400, "来源重复或版本无效", "INVALID_SOURCE");
            }
            String name = AssetMediaTypes.normalizeFileName(source.name()).toLowerCase(Locale.ROOT);
            if (!names.add(name)) throw be(409, "所选素材中有重名，请分别改名", "ASSET_NAME_EXISTS");
        }
        var params = new MapSqlParameterSource("user", user).addValue("key", key)
                .addValue("body", mapper.valueToTree(request).toString());
        var prior = replay(user, params);
        if (!prior.isEmpty()) return prior;

        // 先用本人可见的记录探测对象，避免在数据库行锁内等待远端存储。
        var generated = checkSources(user, versions, false);
        for (String id : versions.keySet()) {
            var row = library.loadReadyAsset(id);
            if (row.version() != versions.get(id)) throw changed();
            library.verifySourceObjects(row);
            if (generated.contains(id)) references.verify(references.list(user, id, row.version()));
        }

        return transactions.execute(status -> {
            assets.lockAssetName("personal-save|" + user + "|" + key);
            var concurrent = replay(user, params);
            if (!concurrent.isEmpty()) return concurrent;
            assets.lockAssetsForShare(versions.keySet());
            if (!generated.equals(checkSources(user, versions, true))) throw changed();
            return persist(user, request, params, names, generated);
        });
    }

    private static BusinessException changed() {
        return be(409, "来源记录已变更，请重新选择", "SOURCE_VERSION_CONFLICT");
    }

    // 两类来源分别沿用列表可见范围。整批锁定来源后再复查版本、上传完成状态以及项目成员身份。
    private Set<String> checkSources(long user, Map<String, Long> versions, boolean lock) {
        var params = Map.of("userId", user, "ids", versions.keySet());
        String select = "SELECT a.id, a.version, a.origin ";
        var generated = new java.util.HashSet<String>();
        String filter = " AND a.id IN (:ids) ORDER BY a.id";
        RowMapper<String> check = (rs, index) -> {
            String id = rs.getString("id");
            if (versions.get(id) != rs.getLong("version")) throw changed();
            if ("generated".equals(rs.getString("origin"))) generated.add(id);
            return id;
        };
        var works = jdbc.query(select + GenerationHistoryService.VISIBLE + filter
                + (lock ? " FOR SHARE OF a,m" : ""), params, check);
        var uploads = jdbc.query(select + UploadHistoryService.VISIBLE + filter
                + (lock ? " FOR SHARE OF a,m,u" : ""), params, check);
        if (uploads.size() + works.size() != versions.size()) throw be(404, "来源记录不存在", "ASSET_NOT_FOUND");
        return Set.copyOf(generated);
    }

    private List<Item> replay(long user, MapSqlParameterSource params) {
        var prior = jdbc.query("""
                SELECT request_body = :body AS matches, saved_ids FROM personal_save_operation
                WHERE user_id = :user AND operation_key = :key
                """, params, (rs, i) -> {
                    if (!rs.getBoolean("matches")) throw be(409, "保存标识已用于其他请求", "IDEMPOTENCY_KEY_CONFLICT");
                    return rs.getString("saved_ids");
                });
        if (prior.isEmpty()) return List.of();
        return Arrays.stream(prior.getFirst().split(",")).map(id -> item(user, id)).toList();
    }

    private List<Item> persist(long user, Save request, MapSqlParameterSource params,
            TreeSet<String> names, Set<String> generated) {
        String folder = lockFolder(user, request.folderId());
        var access = library.authorizeScope(user, "personal", null);
        names.forEach(name -> library.lockAssetName(access, folder, name));
        List<String> ids = new ArrayList<>();
        for (var source : request.sources()) {
            var name = AssetMediaTypes.normalizeFileName(source.name());
            library.assertNoAssetNameConflict(access, folder, name, null, OffsetDateTime.now());
            String target = copy(user, folder, name, source.id());
            if (generated.contains(source.id())) references.copyToPersonal(user, source.id(), source.version(), target);
            ids.add(target);
        }
        jdbc.update("""
                INSERT INTO personal_save_operation (user_id, operation_key, request_body, saved_ids)
                VALUES (:user, :key, :body, :ids)
                """, params.addValue("ids", String.join(",", ids)));
        return ids.stream().map(id -> item(user, id)).toList();
    }

    @Transactional
    public Item saveReference(long user, SaveReference request) {
        var ref = references.select(user, request.reference(), true);
        if (ref.parts().size() != 1) {
            throw be(400, "请选择一份媒体参考", "INVALID_REFERENCE");
        }
        var part = ref.parts().getFirst();
        String name = AssetMediaTypes.normalizeFileName(request.name());
        String folder = lockFolder(user, request.folderId());
        var access = library.authorizeScope(user, "personal", null);
        library.lockAssetName(access, folder, name);
        library.assertNoAssetNameConflict(access, folder, name, null, OffsetDateTime.now());
        String id = UUID.randomUUID().toString();
        jdbc.getJdbcTemplate().update("""
                INSERT INTO asset_item (id, scope, owner_user_id, origin, media_type, display_name, mime_type,
                    size_bytes, object_key, sha256, duration_ms, folder_id, curated, status, created_by)
                VALUES (?, 'personal', ?, 'copied', ?, ?, ?, ?, ?, ?, ?, ?, false, 'ready', ?)
                """, id, user, part.kind(), name, part.mimeType(), part.sizeBytes(), part.objectKey(),
                part.sha256(), part.durationMs(), folder, user);
        return item(user, id);
    }

    String lockFolder(long user, String target) {
        String folder = library.resolveFolderForWrite(library.authorizeScope(user, "personal", null), target);
        if (folder != null && jdbc.queryForList("""
                SELECT id FROM asset_folder WHERE scope = 'personal' AND owner_user_id = :user AND id = :folder
                FOR SHARE
                """, Map.of("user", user, "folder", folder), String.class).isEmpty()) {
            throw be(404, "文件夹不存在", "FOLDER_NOT_FOUND");
        }
        return folder;
    }

    // 来源已按 ID 加锁。复制文件属性与不可变对象引用，个人读取不依赖任何来源记录。
    private String copy(long user, String folder, String name, String source) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, origin, media_type, display_name, mime_type,
                    size_bytes, object_key, thumbnail_key, preview_key, sha256, width, height, duration_ms,
                    sample_rate_hz, original_file_name, generation_metadata, folder_id, curated, status, created_by)
                SELECT :id, 'personal', :user, CASE WHEN origin='composed' THEN 'composed' ELSE 'copied' END,
                    media_type, :name, mime_type, size_bytes, object_key,
                    thumbnail_key, preview_key, sha256, width, height, duration_ms, sample_rate_hz, original_file_name,
                    CASE WHEN origin='generated' THEN generation_metadata
                         WHEN origin='composed' THEN jsonb_build_object('fps',generation_metadata->'fps',
                             'format',generation_metadata->'format','exportedAt',generation_metadata->'exportedAt') END,
                    :folder, false, 'ready', :user
                FROM asset_item WHERE id = :source
                """, new MapSqlParameterSource("id", id).addValue("user", user).addValue("name", name)
                        .addValue("folder", folder).addValue("source", source));
        return id;
    }
}
