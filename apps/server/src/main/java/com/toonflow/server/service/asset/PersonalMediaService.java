package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.databind.ObjectMapper;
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
            Integer height, Long durationMs, Integer sampleRateHz, boolean hasThumbnail) {}
    public record Page(List<Item> items, long total, int page, int size) {}
    public record Source(String id, long version, String name) implements AssetDtos.StrictAssetRequest {}
    public record Save(String folderId, String idempotencyKey, List<Source> sources) implements AssetDtos.StrictAssetRequest {}

    private static final String FIELDS = """
            SELECT a.id, a.version, a.display_name, a.folder_id, f.name, a.created_at, a.original_file_name,
                a.media_type, a.mime_type, a.size_bytes, a.width, a.height, a.duration_ms, a.sample_rate_hz,
                a.thumbnail_key IS NOT NULL AS thumbnail
            """;
    private static final String PERSONAL = """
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
            rs.getBoolean("thumbnail"));

    private final NamedParameterJdbcTemplate jdbc;
    private final AssetLibraryService library;
    private final AssetRepository assets;
    private final UploadHistoryService uploads;
    private final ObjectMapper mapper;
    private final TransactionTemplate transactions;

    public PersonalMediaService(NamedParameterJdbcTemplate jdbc, AssetLibraryService library, AssetRepository assets,
            UploadHistoryService uploads, ObjectMapper mapper, PlatformTransactionManager manager) {
        this.transactions = new TransactionTemplate(manager);
        this.jdbc = jdbc;
        this.library = library;
        this.assets = assets;
        this.uploads = uploads;
        this.mapper = mapper;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long user, String folderId, String type, int page, int size) {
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
        Long total = jdbc.queryForObject("SELECT count(*) " + where, params, Long.class);
        params.addValue("size", size).addValue("offset", (long) page * size);
        List<Item> items = jdbc.query(FIELDS + where + " ORDER BY a.created_at DESC, a.id DESC LIMIT :size OFFSET :offset",
                params, ITEM);
        return new Page(items, total == null ? 0 : total, page, size);
    }

    public Item detail(long user, String id) {
        var results = jdbc.query(FIELDS + PERSONAL + " AND a.id = :id", Map.of("user", user, "id", id), ITEM);
        if (results.isEmpty()) throw be(404, "个人素材不存在", "ASSET_NOT_FOUND");
        return results.getFirst();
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
        for (String id : versions.keySet()) {
            var upload = uploads.detail(user, id);
            var row = library.loadReadyAsset(upload.id());
            if (row.version() != versions.get(id)) {
                throw be(409, "上传记录已变更，请重新选择", "SOURCE_VERSION_CONFLICT");
            }
            library.verifySourceObjects(row);
        }

        return transactions.execute(status -> {
            assets.lockAssetName("personal-save|" + user + "|" + key);
            var concurrent = replay(user, params);
            if (!concurrent.isEmpty()) return concurrent;
            var locked = uploads.lockUploads(user, List.copyOf(versions.keySet()));
            if (locked.size() != versions.size()) throw be(404, "上传记录不存在", "ASSET_NOT_FOUND");
            for (var upload : locked) {
                if (upload.version() != versions.get(upload.id())) {
                    throw be(409, "上传记录已变更，请重新选择", "SOURCE_VERSION_CONFLICT");
                }
            }
            return persist(user, request, params, names);
        });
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
        return Arrays.stream(prior.getFirst().split(",")).map(id -> detail(user, id)).toList();
    }

    private List<Item> persist(long user, Save request, MapSqlParameterSource params, TreeSet<String> names) {
        String folder = lockFolder(user, request.folderId());
        var access = library.authorizeScope(user, "personal", null);
        names.forEach(name -> library.lockAssetName(access, folder, name));
        List<String> ids = new ArrayList<>();
        for (var source : request.sources()) {
            var name = AssetMediaTypes.normalizeFileName(source.name());
            library.assertNoAssetNameConflict(access, folder, name, null, OffsetDateTime.now());
            ids.add(copyUpload(user, folder, name, source.id()));
        }
        jdbc.update("""
                INSERT INTO personal_save_operation (user_id, operation_key, request_body, saved_ids)
                VALUES (:user, :key, :body, :ids)
                """, params.addValue("ids", String.join(",", ids)));
        return ids.stream().map(id -> detail(user, id)).toList();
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
    private String copyUpload(long user, String folder, String name, String source) {
        String id = UUID.randomUUID().toString();
        jdbc.update("""
                INSERT INTO asset_item (id, scope, owner_user_id, origin, media_type, display_name, mime_type,
                    size_bytes, object_key, thumbnail_key, preview_key, sha256, width, height, duration_ms,
                    sample_rate_hz, original_file_name, folder_id, curated, status, created_by)
                SELECT :id, 'personal', :user, 'copied', media_type, :name, mime_type, size_bytes, object_key,
                    thumbnail_key, preview_key, sha256, width, height, duration_ms, sample_rate_hz, original_file_name,
                    :folder, false, 'ready', :user FROM asset_item WHERE id = :source
                """, new MapSqlParameterSource("id", id).addValue("user", user).addValue("name", name)
                        .addValue("folder", folder).addValue("source", source));
        return id;
    }
}
