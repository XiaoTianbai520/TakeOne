package com.toonflow.server.service.asset;

import static com.toonflow.server.service.asset.AssetLibraryService.be;

import com.fasterxml.jackson.databind.JsonNode;
import com.toonflow.server.common.BusinessException;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 个人库按所选版本整体移动，媒体与主体共享一次事务。 */
@Service
public class PersonalLibraryMoves {
    public record Selection(String kind, String id, JsonNode expectedVersion) implements AssetDtos.StrictAssetRequest {}
    public record Move(String folderId, List<Selection> items) implements AssetDtos.StrictAssetRequest {}
    private record Media(String id, String name, String folder, long version) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final PersonalMediaService personal;
    private final AssetLibraryService library;

    public PersonalLibraryMoves(NamedParameterJdbcTemplate jdbc, PersonalMediaService personal, AssetLibraryService library) {
        this.jdbc = jdbc;
        this.personal = personal;
        this.library = library;
    }

    @Transactional
    public void move(long user, Move body) {
        if (body == null || (!"root".equals(body.folderId()) && !validId(body.folderId()))
                || body.items() == null || body.items().isEmpty() || body.items().size() > 100) throw invalid();
        var media = new HashMap<String, Long>();
        var subjects = new HashMap<UUID, Long>();
        for (Selection item : body.items()) {
            if (item == null || !validId(item.id()) || item.expectedVersion() == null
                    || !item.expectedVersion().isIntegralNumber() || !item.expectedVersion().canConvertToLong()
                    || item.expectedVersion().longValue() < 1) throw invalid();
            long version = item.expectedVersion().longValue();
            if ("subject".equals(item.kind())) {
                if (subjects.put(UUID.fromString(item.id()), version) != null) throw invalid();
            } else if ("media".equals(item.kind())) {
                if (media.put(item.id(), version) != null) throw invalid();
            } else throw invalid();
        }
        String folder = personal.lockFolder(user, body.folderId());
        if (!media.isEmpty()) moveMedia(user, folder, media);
        if (!subjects.isEmpty()) moveSubjects(user, folder, subjects);
    }

    private void moveMedia(long user, String folder, Map<String, Long> versions) {
        var params = new MapSqlParameterSource("user", user).addValue("ids", versions.keySet()).addValue("folder", folder);
        var access = library.authorizeScope(user, "personal", null);
        // 与个人保存保持相同的目标名加锁顺序，再按 ID 锁定所有行，包括已在目标文件夹的记录。
        var names = new TreeSet<String>();
        for (var item : mediaRows(params, versions, false)) {
            if (!Objects.equals(folder, item.folder()) && !names.add(item.name().toLowerCase(Locale.ROOT))) {
                throw be(409, "所选素材重名，请分别改名", "ASSET_NAME_EXISTS");
            }
        }
        names.forEach(name -> library.lockAssetName(access, folder, name));
        var now = OffsetDateTime.now();
        for (var item : mediaRows(params, versions, true)) {
            if (!Objects.equals(folder, item.folder())) {
                library.assertNoAssetNameConflict(access, folder, item.name(), item.id(), now);
            }
        }
        jdbc.update("""
                UPDATE asset_item SET folder_id=:folder, version=version+1, updated_at=:now
                WHERE scope='personal' AND owner_user_id=:user AND id IN (:ids)
                  AND folder_id IS DISTINCT FROM CAST(:folder AS varchar)
                """, params.addValue("now", now));
    }

    private List<Media> mediaRows(MapSqlParameterSource params, Map<String, Long> versions, boolean lock) {
        var items = jdbc.query("SELECT a.id, a.display_name, a.folder_id, a.version " + PersonalMediaService.PERSONAL
                + " AND a.id IN (:ids) ORDER BY a.id" + (lock ? " FOR UPDATE OF a" : ""), params,
                (rs, i) -> new Media(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)));
        if (items.size() != versions.size()) throw be(404, "个人素材不存在", "ASSET_NOT_FOUND");
        for (var item : items) if (item.version() != versions.get(item.id())) throw changed();
        return items;
    }

    private void moveSubjects(long user, String folder, Map<UUID, Long> versions) {
        var params = new MapSqlParameterSource("user", user).addValue("ids", versions.keySet()).addValue("folder", folder);
        var rows = jdbc.query("""
                SELECT id, version FROM personal_subject WHERE owner_user_id=:user AND id IN (:ids)
                ORDER BY id FOR UPDATE
                """, params, (rs, i) -> Map.entry(rs.getObject(1, UUID.class), rs.getLong(2)));
        if (rows.size() != versions.size()) throw be(404, "个人主体不存在", "SUBJECT_NOT_FOUND");
        for (var item : rows) if (!item.getValue().equals(versions.get(item.getKey()))) throw changed();
        // 主体名称在本人所有目录内唯一，移动不改变其名称及组成。
        jdbc.update("""
                UPDATE personal_subject SET folder_id=:folder, version=version+1
                WHERE owner_user_id=:user AND id IN (:ids) AND folder_id IS DISTINCT FROM CAST(:folder AS varchar)
                """, params);
    }

    private static boolean validId(String id) {
        return id != null && id.equals(AssetLibraryCodec.normalizeUuidOrNull(id));
    }

    private static BusinessException invalid() {
        return be(400, "请选择有效文件夹和 1 至 100 个不同的个人素材或主体", "INVALID_MOVE");
    }

    private static BusinessException changed() {
        return be(409, "所选内容已变更，请刷新后重新选择", "SOURCE_VERSION_CONFLICT");
    }
}
