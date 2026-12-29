package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasSubjects;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import java.io.IOException;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PersonalSubjectService {
    public record Replace(UUID id, long version, boolean confirm) implements AssetDtos.StrictAssetRequest {}
    public record Save(long projectId, String path, long expectedUserId, String expectedFileId, String expectedRevision, String nodeId,
            String name, String folderId, Replace replace) implements AssetDtos.StrictAssetRequest {}
    public record SaveReference(GenerationReferences.Selection reference, String name, String folderId, Replace replace)
            implements AssetDtos.StrictAssetRequest {}
    public record Move(String folderId, String name, long expectedVersion) implements AssetDtos.StrictAssetRequest {}
    public record Item(UUID id, long version, String name, String category, String description,
            String folderId, String folderName, String savedAt, List<String> parts) {}
    public record Page(List<Item> items, long total) {}

    private static final String FROM = """
            FROM personal_subject s LEFT JOIN asset_folder f ON f.id=s.folder_id AND f.owner_user_id=s.owner_user_id
            WHERE s.owner_user_id=:user
            """;
    private static final String SELECT = """
            SELECT s.*, f.name AS folder_name,
              (SELECT string_agg(kind, ',' ORDER BY ordinal) FROM personal_subject_part WHERE subject_id=s.id) AS parts
            """ + FROM;
    private static final RowMapper<Item> ITEM = (rs, i) -> new Item(rs.getObject("id", UUID.class),
            rs.getLong("version"), rs.getString("name"), rs.getString("category"), rs.getString("description"),
            rs.getString("folder_id"), rs.getString("folder_name"),
            AssetLibraryCodec.iso(rs.getObject("saved_at", OffsetDateTime.class)),
            Arrays.asList(rs.getString("parts").split(",")));

    private final NamedParameterJdbcTemplate named;
    private final JdbcTemplate jdbc;
    private final PersonalMediaService personal;
    private final AssetLibraryService library;
    private final AssetRepository assets;
    private final CanvasMedia media;
    private final WorkspaceFileService files;
    private final ObjectMapper mapper;
    private final ObjectStorage storage;
    private final GenerationReferences references;

    public PersonalSubjectService(NamedParameterJdbcTemplate named, PersonalMediaService personal,
            AssetLibraryService library, AssetRepository assets, CanvasMedia media, WorkspaceFileService files,
            ObjectMapper mapper, ObjectStorage storage, GenerationReferences references) {
        this.references = references;
        this.named = named;
        this.jdbc = named.getJdbcTemplate();
        this.personal = personal;
        this.library = library;
        this.assets = assets;
        this.media = media;
        this.files = files;
        this.mapper = mapper;
        this.storage = storage;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(long user, String folderId, String category, int page, int size, String q) {
        if (page < 0 || size < 1 || size > 100) throw invalid();
        String filter = "";
        var params = new MapSqlParameterSource("user", user);
        if (category != null) {
            if (!CanvasSubjects.CATEGORIES.contains(category)) throw invalid();
            filter += " AND s.category=:category";
            params.addValue("category", category);
        }
        if (folderId != null && !"all".equals(folderId)) {
            var folder = library.resolveFolderForWrite(library.authorizeScope(user, "personal", null), folderId);
            filter += folder == null ? " AND s.folder_id IS NULL" : " AND s.folder_id=:folder";
            params.addValue("folder", folder);
        }
        filter += AssetLibraryCodec.filterName(params, "s.name", q);
        long total = named.queryForObject("SELECT count(*) " + FROM + filter, params, Long.class);
        var items = named.query(SELECT + filter + " ORDER BY s.saved_at DESC,s.id DESC LIMIT :size OFFSET :offset",
                params.addValue("size", size).addValue("offset", (long) page * size), ITEM);
        return new Page(items, total);
    }

    public Item detail(long user, UUID id) {
        return named.query(SELECT + " AND s.id=:id", Map.of("user", user, "id", id), ITEM)
                .stream().findFirst().orElseThrow(PersonalSubjectService::missing);
    }

    private static String name(String raw) {
        if (raw == null || raw.length() > 256) throw invalid();
        String name = raw.replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 20
                || name.codePoints().anyMatch(Character::isISOControl)) throw invalid();
        return name;
    }

    @Transactional
    public Item move(long user, UUID id, Move move) {
        String name = name(move.name());
        String folder = personal.lockFolder(user, move.folderId());
        lockName(user, name);
        if (detail(user, id).version() != move.expectedVersion()) throw changed();
        if (jdbc.update("""
                UPDATE personal_subject SET name=?,folder_id=?,version=version+1
                WHERE id=? AND owner_user_id=? AND version=?
                AND NOT EXISTS (SELECT 1 FROM personal_subject WHERE owner_user_id=? AND name=? AND id<>?)
                """, name, folder, id, user, move.expectedVersion(), user, name, id) != 1) {
            throw be(409, "名称已存在或主体已更新，请重新选择", "SUBJECT_CONFLICT");
        }
        return detail(user, id);
    }

    /** 仅接收位置与版本，以锁定画布中的完整定义和实际持有为准。 */
    @Transactional(rollbackFor = Exception.class)
    public Item save(long user, Save body) throws IOException {
        String name = name(body.name());
        if (body.projectId() < 1 || body.nodeId() == null || body.nodeId().isBlank()
                || body.expectedRevision() == null || body.path() == null) throw invalid();
        var file = files.stat(body.projectId(), body.path(), user);
        if (body.expectedUserId() != user) throw new BusinessException(409, "登录账号已变更，请重新打开画布", null);
        if (!"canvas".equals(file.kind()) || !file.id().equals(body.expectedFileId()) || (!body.expectedRevision().equals(file.revision())
                && !body.expectedRevision().equals(file.sha256()))) throw changed();
        if (jdbc.queryForList("""
                SELECT user_id FROM workspace_project_member WHERE project_id=? AND user_id=? FOR SHARE
                """, Long.class, body.projectId(), user).isEmpty()) throw missing();
        media.lockFile(file.id(), body.projectId(), file.path(), Long.valueOf(file.revision()));
        JsonNode subject = null;
        try (var input = files.open(body.projectId(), file.path(), user).stream()) {
            for (var node : mapper.readTree(input).path("nodes")) {
                if ("subjectNode".equals(node.path("type").textValue()) && body.nodeId().equals(node.path("id").textValue())) {
                    if (subject != null) throw invalid();
                    subject = node.at("/data/subject");
                    CanvasSubjects.validateDetails(node.at("/data/label").textValue(), subject);
                }
            }
        }
        if (subject == null || CanvasSubjects.references(subject).isEmpty()) throw invalid();
        String folder = personal.lockFolder(user, body.folderId());
        UUID id = reserve(user, folder, name, subject.path("category").textValue(),
                subject.path("description").textValue(), body.replace());
        int index = 0;
        for (var ref : CanvasSubjects.references(subject)) {
            String url = ref.item().at("/file/url").asText("");
            if (!url.startsWith(CanvasMedia.PREFIX)) throw invalid();
            String mime = ref.item().at("/file/mimeType").asText("");
            if (!mime.startsWith(ref.kind() + "/")) throw invalid();
            var rows = jdbc.query("""
                    INSERT INTO personal_subject_part(subject_id,ordinal,kind,object_key,mime_type,size_bytes,sha256,duration_ms)
                    SELECT ?,?,?,object_key,mime_type,size_bytes,sha256,duration_ms FROM canvas_media
                    WHERE file_id=? AND media_id=? AND mime_type=? AND undo_until IS NULL FOR SHARE
                    RETURNING object_key, size_bytes, duration_ms
                    """, (rs, i) -> {
                CanvasSubjects.validateDuration(ref.kind(), rs.getObject(3, Long.class));
                requireAvailable(rs.getString(1), rs.getLong(2));
                return rs.getLong(2);
            }, id, index++, ref.kind(), file.id(), url.substring(CanvasMedia.PREFIX.length()), mime);
            if (rows.size() != 1) throw changed();
        }
        return detail(user, id);
    }

    private void requireAvailable(String key, long size) {
        try {
            if (storage.head(key).size() == size) return;
        } catch (RuntimeException unavailable) {
            throw library.storageFailure(unavailable);
        }
        throw changed();
    }

    private void lockName(long user, String name) {
        assets.lockAssetName("personal-subject|" + user + "|" + name);
    }

    @Transactional
    public Item saveReference(long user, SaveReference body) {
        var ref = references.select(user, body.reference(), true);
        if (ref.category() == null) throw invalid();
        String folder = personal.lockFolder(user, body.folderId());
        UUID id = reserve(user, folder, name(body.name()), ref.category(), ref.description(), body.replace());
        int index = 0;
        for (var part : ref.parts()) {
            if (part.keyframe()) continue;
            CanvasSubjects.validateDuration(part.kind(), part.durationMs());
            jdbc.update("""
                    INSERT INTO personal_subject_part(subject_id,ordinal,kind,object_key,mime_type,size_bytes,sha256,duration_ms)
                    VALUES (?,?,?,?,?,?,?,?)
                    """, id, index++, part.kind(), part.objectKey(), part.mimeType(), part.sizeBytes(),
                    part.sha256(), part.durationMs());
        }
        if (index == 0) throw invalid();
        return detail(user, id);
    }

    private UUID reserve(long user, String folder, String name, String category, String description, Replace replace) {
        lockName(user, name);
        if (replace == null) {
            UUID id = UUID.randomUUID();
            if (jdbc.update("""
                    INSERT INTO personal_subject(id,owner_user_id,folder_id,name,category,description)
                    VALUES (?,?,?,?,?,?) ON CONFLICT (owner_user_id,name) DO NOTHING
                    """, id, user, folder, name, category, description) == 1) return id;
            var same = named.query(SELECT + " AND s.name=:name", Map.of("user", user, "name", name), ITEM);
            if (same.isEmpty()) throw changed();
            throw new BusinessException(409, "已有同名主体，请改名另存或确认替换",
                    Map.of("code", "SUBJECT_EXISTS", "item", same.getFirst()));
        }
        if (!replace.confirm() || replace.id() == null || replace.version() <= 0) throw invalid();
        if (jdbc.update("""
                UPDATE personal_subject SET category=?,description=?,folder_id=?,version=version+1,saved_at=now()
                WHERE id=? AND owner_user_id=? AND name=? AND version=?
                """, category, description, folder, replace.id(), user, name, replace.version()) != 1) throw changed();
        jdbc.update("DELETE FROM personal_subject_part WHERE subject_id=?", replace.id());
        return replace.id();
    }

    Item forPlacement(long user, CanvasPlacementService.SavedSubject source, boolean lock) {
        if (source.id() == null || source.version() < 1) throw invalid();
        if (lock && jdbc.queryForList("""
                SELECT id FROM personal_subject WHERE id=? AND owner_user_id=? FOR SHARE
                """, UUID.class, source.id(), user).isEmpty()) throw missing();
        var item = detail(user, source.id());
        if (item.version() != source.version()) throw changed();
        return item;
    }

    /** 仅由已经确认的放入事务调用。锁定原件后再为每份组成分配独立的画布媒体 ID。 */
    void importInto(long user, CanvasPlacementService.SavedSubject source, String fileId, ObjectNode document,
            ObjectNode target) {
        Item item = forPlacement(user, source, true);
        String name = CanvasMedia.subjectName(document, target.get("id").textValue(), item.name());
        var data = target.putObject("data").put("label", name);
        var subject = data.putObject("subject").put("category", item.category()).put("description", item.description());
        var images = subject.putArray("images");
        jdbc.query("""
                SELECT * FROM personal_subject_part WHERE subject_id=? ORDER BY ordinal FOR SHARE
                """, rs -> {
            String kind = rs.getString("kind");
            String key = rs.getString("object_key");
            String mime = rs.getString("mime_type");
            long size = rs.getLong("size_bytes");
            requireAvailable(key, size);
            String url = media.holdSubjectPart(fileId, key, mime, size, rs.getString("sha256"),
                    rs.getObject("duration_ms", Long.class));
            var ref = switch (kind) {
                case "image" -> images.addObject();
                case "audio" -> subject.putObject("voice");
                case "video" -> subject.putObject("video");
                default -> throw invalid();
            };
            ref.putObject("file").put("url", url).put("mimeType", mime);
        }, item.id());
        CanvasSubjects.validateDetails(name, subject);
        if (CanvasSubjects.references(subject).isEmpty()) throw invalid();
    }

    public record Preview(String mimeType, long size, InputStream stream, long start, long length) {
        static Preview open(ObjectStorage storage, String key, long size, String mime, String header) {
            long start = 0, length = size;
            if (header != null) {
                try {
                    var ranges = org.springframework.http.HttpRange.parseRanges(header);
                    if (ranges.size() != 1) throw new IllegalArgumentException();
                    var range = ranges.getFirst();
                    start = range.getRangeStart(size);
                    length = range.getRangeEnd(size) - start + 1;
                    if (start < 0 || length <= 0) throw new IllegalArgumentException();
                } catch (IllegalArgumentException invalid) {
                    return new Preview(mime, size, null, 0, 0);
                }
            }
            return new Preview(mime, size, header == null ? storage.open(key) : storage.openRange(key, start, length),
                    start, length);
        }
    }

    public Preview preview(long user, UUID id, int index, long version, String header) {
        return jdbc.query("""
                SELECT p.* FROM personal_subject_part p JOIN personal_subject s ON s.id=p.subject_id
                WHERE s.owner_user_id=? AND s.id=? AND s.version=? AND p.ordinal=?
                """, (rs, i) -> {
            long size = rs.getLong("size_bytes");
            String mime = rs.getString("mime_type");
            String key = rs.getString("object_key");
            try {
                return Preview.open(storage, key, size, mime, header);
            } catch (RuntimeException e) {
                throw library.storageFailure(e);
            }
        }, user, id, version, index).stream().findFirst().orElseThrow(PersonalSubjectService::missing);
    }

    private static BusinessException invalid() {
        return be(400, "请核对主体名称、类型、参考和版本", "INVALID_SUBJECT");
    }

    private static BusinessException changed() {
        return be(409, "画布或主体已变更，请重新选择", "SUBJECT_CONFLICT");
    }

    private static BusinessException missing() {
        return be(404, "个人主体不存在", "SUBJECT_NOT_FOUND");
    }
}
