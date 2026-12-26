package com.toonflow.server.service.asset;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetLibraryService.Access;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.asset.CurationDtos.CorrectRequest;
import com.toonflow.server.service.asset.CurationDtos.RunRequest;
import com.toonflow.server.service.asset.CurationDtos.RunResult;
import com.toonflow.server.service.asset.CurationDtos.SuggestionList;
import com.toonflow.server.service.asset.CurationDtos.SuggestionView;
import com.toonflow.server.service.asset.CurationRepository.DecisionRow;
import com.toonflow.server.service.asset.CurationRepository.SpaceProfileRow;
import com.toonflow.server.service.asset.CurationRepository.SuggestionDetailRow;
import com.toonflow.server.service.asset.CurationRepository.SuggestionRow;
import java.text.Normalizer;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * #36 确定性自动整理（纯规则、零模型调用）与待整理建议的人工确认 / 纠正 / 跳过 / 解除关联。
 * 规则只读取素材所属空间内、通过既有鉴权可见的数据；任何人工决定一经记录即不再被自动整理覆盖。
 */
@Service
public class AssetCurationService {
    private static final Logger log = LoggerFactory.getLogger(AssetCurationService.class);
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;
    private static final String CHARACTER_TYPE_KEYS = "character,char,role,actor";
    private static final int RUN_LIMIT = 500;
    private static final String ACTOR_SYSTEM = "0";

    private final AssetLibraryService assetService;
    private final CurationRepository repo;
    private final ObjectMapper json;

    public AssetCurationService(AssetLibraryService assetService, CurationRepository repo, ObjectMapper json) {
        this.assetService = assetService;
        this.repo = repo;
        this.json = json;
    }

    private static BusinessException be(int status, String message, String code) {
        return new BusinessException(status, message, Map.of("code", code));
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    private static String ts(OffsetDateTime value) {
        return value == null ? null : ISO.format(value);
    }

    private static long ownerKey(Long ownerUserId) {
        return ownerUserId == null ? 0L : ownerUserId;
    }

    private static long projectKey(Long projectId) {
        return projectId == null ? 0L : projectId;
    }

    // ------------------------------------------------------------------ trigger

    /** 导入 / 生成收录 / 复制入库完成后触发：只跑本地确定性规则，失败不影响素材可用。 */
    @EventListener
    public void onAssetReady(AssetReadyEvent event) {
        if (event == null || event.assetId() == null) {
            return;
        }
        try {
            AssetRow asset = assetService.loadReadyAsset(event.assetId());
            Set<String> seen = new LinkedHashSet<>();
            seen.add(event.assetId());
            runForAssets(event.userId(), List.of(asset), seen, false);
        } catch (RuntimeException e) {
            log.warn("自动整理规则执行失败（不影响素材可用）: assetId={}", event.assetId());
        }
    }

    @Transactional
    public RunResult run(long userId, RunRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_ARGUMENT");
        }
        Access access = assetService.authorizeScope(userId, request.scope(), request.projectId());
        if (!access.canCurate()) {
            throw be(403, "当前空间仅可查看，不能执行自动整理", "FORBIDDEN");
        }
        List<AssetRow> assets = new ArrayList<>();
        if (request.assetIds() != null && !request.assetIds().isEmpty()) {
            if (request.assetIds().size() > RUN_LIMIT) {
                throw be(400, "单次最多整理 " + RUN_LIMIT + " 个素材", "INVALID_ARGUMENT");
            }
            Set<String> dedupe = new LinkedHashSet<>();
            for (String raw : request.assetIds()) {
                String id = raw == null ? "" : raw.trim();
                if (id.isEmpty() || !dedupe.add(id)) {
                    continue;
                }
                AssetRow asset = assetService.loadReadyAsset(id);
                AssetLibraryService.Access readAccess = assetService.authorizeAssetRead(asset, userId);
                if (asset.privateUpload() || !inAccess(readAccess, asset, access)) {
                    throw be(404, "素材不存在", "ASSET_NOT_FOUND");
                }
                assets.add(asset);
            }
        } else {
            for (String id : repo.listReadyAssetIds(access.scope(), ownerKey(access.ownerUserId()),
                    projectKey(access.projectId()), RUN_LIMIT)) {
                assets.add(assetService.loadReadyAsset(id));
            }
        }
        Set<String> linkedNow = new LinkedHashSet<>();
        Counters counters = runForAssets(userId, assets, linkedNow, true);
        List<SuggestionDetailRow> pending = repo.listPendingDetails(access.scope(), ownerKey(access.ownerUserId()),
                projectKey(access.projectId()), null);
        return new RunResult(access.scope(), "project".equals(access.scope()) ? access.projectId() : null,
                assets.size(), counters.autoLinked, counters.suggestionsCreated, pending.size(), counters.protectedAssets);
    }

    private static boolean inAccess(Access readAccess, AssetRow asset, Access requested) {
        if (!readAccess.scope().equals(requested.scope())) {
            return false;
        }
        if ("personal".equals(requested.scope())) {
            return ownerKey(asset.ownerUserId()) == ownerKey(requested.ownerUserId()) && asset.projectId() == null;
        }
        return projectKey(asset.projectId()) == projectKey(requested.projectId()) && asset.ownerUserId() == null;
    }

    private static final class Counters {
        int autoLinked;
        int suggestionsCreated;
        int protectedAssets;
    }

    private Counters runForAssets(long actorUserId, List<AssetRow> assets, Set<String> autoLinkedAssetIds,
            boolean collectCounters) {
        Counters counters = new Counters();
        for (AssetRow asset : assets) {
            try {
                Outcome outcome = curateAsset(actorUserId, asset);
                counters.autoLinked += outcome.autoLinked;
                counters.suggestionsCreated += outcome.created;
                if (outcome.protectedAsset) {
                    counters.protectedAssets++;
                }
                autoLinkedAssetIds.add(asset.id());
            } catch (RuntimeException e) {
                log.warn("自动整理规则执行失败（不影响素材可用）: assetId={}", asset.id());
            }
        }
        return counters;
    }

    private record Outcome(int autoLinked, int created, boolean protectedAsset) {
    }

    private static final class Profile {
        final SpaceProfileRow row;
        final List<FieldDef> fields = new ArrayList<>();
        final Map<String, String> currentLabel = new LinkedHashMap<>();
        JsonNode values;

        Profile(SpaceProfileRow row) {
            this.row = row;
        }
    }

    private record FieldDef(String key, String label, String type, List<String> options) {
    }

    private record EvidenceItem(String type, String label, String detail) {
    }

    private record Candidate(Profile profile, double confidence, String rule, List<EvidenceItem> evidence,
            boolean conflict, String conflictReason) {
    }

    private record FieldCandidate(Profile profile, String fieldKey, String fieldLabel, String value, double confidence,
            String rule, List<EvidenceItem> evidence) {
    }

    record FieldSpec(String type, List<String> options) {
    }

    /** 供模型建议落库前校验字段是否存在、类型与选项。 */
    FieldSpec fieldSpec(SpaceProfileRow row, String fieldKey) {
        Profile profile = toProfile(row);
        for (FieldDef def : profile.fields) {
            if (def.key().equals(fieldKey)) {
                return new FieldSpec(def.type(), def.options());
            }
        }
        return null;
    }

    /** 字段当前为空才允许模型建议进入待整理；已有值永不被模型或规则覆盖。 */
    boolean isFieldBlank(SpaceProfileRow row, String fieldKey) {
        return currentText(toProfile(row).values, fieldKey).isBlank();
    }

    private Outcome curateAsset(long actorUserId, AssetRow asset) {
        OffsetDateTime now = now();
        if (repo.hasAssetBlockingDecision(asset.id())) {
            repo.supersedePendingRuleSuggestions(asset.id(), now);
            return new Outcome(0, 0, true);
        }
        long oKey = ownerKey(asset.ownerUserId());
        long pKey = projectKey(asset.projectId());
        List<SpaceProfileRow> rows = repo.listSpaceProfiles(asset.id(), asset.scope(), oKey, pKey);
        List<Profile> profiles = new ArrayList<>();
        for (SpaceProfileRow row : rows) {
            profiles.add(toProfile(row));
        }
        List<String> tags = parseTags(asset.tagsJson());
        String title = displayTitle(asset.displayName());
        String titleNorm = normalize(title);
        String displayNorm = normalize(asset.displayName());
        OriginInfo origin = originInfo(asset);

        int created = 0;
        int autoLinked = 0;
        Map<String, Candidate> candidates = new LinkedHashMap<>();

        // 规则 1：生成来源（任务/工作流/供应商任务 ID/提示词）与档案「生成来源标识」一致。
        Profile originProfile = null;
        if (origin.present()) {
            List<Profile> matches = new ArrayList<>();
            for (Profile profile : profiles) {
                if (containsValueNormalized(profile.values, origin.taskId())
                        || containsValueNormalized(profile.values, origin.workflowId())
                        || containsValueNormalized(profile.values, origin.providerTaskId())) {
                    matches.add(profile);
                } else if (!origin.prompt().isBlank() && origin.prompt().length() <= 4000
                        && !profile.row.name().isBlank() && normalize(profile.row.name()).length() >= 2
                        && normalize(origin.prompt()).contains(normalize(profile.row.name()))) {
                    matches.add(profile);
                }
            }
            for (Profile profile : matches) {
                if (originProfile == null && isCharacter(profile)) {
                    originProfile = profile;
                }
                if (repo.hasPairDecision(asset.id(), profile.row.id())) {
                    continue;
                }
                List<EvidenceItem> evidence = new ArrayList<>();
                evidence.add(new EvidenceItem("generation_source", "生成任务 " + origin.taskId(),
                        "生成来源标识与档案「" + profile.row.name() + "」的字段值一致"));
                if (!origin.prompt().isBlank() && normalize(origin.prompt()).contains(normalize(profile.row.name()))) {
                    evidence.add(new EvidenceItem("generation_prompt", "生成提示词", "提示词包含档案名称「"
                            + profile.row.name() + "」"));
                }
                candidates.put(profile.row.id(), new Candidate(profile, 0.95, "origin_source", evidence, false, null));
            }
        }

        // 规则 2 / 3：文件名与标签中的确定名称命中。
        Set<String> tokens = new LinkedHashSet<>();
        if (titleNorm.length() >= 2) {
            tokens.add(titleNorm);
        }
        for (String tag : tags) {
            String n = normalize(tag);
            if (n.length() >= 2) {
                tokens.add(n);
            }
        }
        for (Profile profile : profiles) {
            if (repo.hasPairDecision(asset.id(), profile.row.id())) {
                continue;
            }
            String nameNorm = normalize(profile.row.name());
            if (nameNorm.length() < 2) {
                continue;
            }
            boolean exactToken = tokens.contains(nameNorm);
            boolean contained = !exactToken && (
                    (titleNorm.length() >= 2 && titleNorm.contains(nameNorm))
                            || (displayNorm.length() >= 2 && displayNorm.contains(nameNorm))
                            || tags.stream().anyMatch(t -> normalize(t).contains(nameNorm)));
            if (!exactToken && !contained) {
                continue;
            }
            List<EvidenceItem> evidence = new ArrayList<>();
            if (exactToken) {
                boolean fromTitle = titleNorm.equals(nameNorm);
                boolean fromTag = tags.stream().anyMatch(t -> normalize(t).equals(nameNorm));
                evidence.add(new EvidenceItem("name_match", fromTitle && fromTag ? "文件名与标签" : fromTitle ? "文件名" : "标签",
                        "与档案名称「" + profile.row.name() + "」完全一致"));
            } else {
                evidence.add(new EvidenceItem("name_match", "文件名", "文件名包含档案名称「" + profile.row.name() + "」"));
            }
            boolean conflictsWithOrigin = originProfile != null && !originProfile.row.id().equals(profile.row.id())
                    && exactToken && (titleNorm.equals(nameNorm) || tags.stream().anyMatch(t -> normalize(t).equals(nameNorm)))
                    && isCharacter(profile);
            if (conflictsWithOrigin) {
                List<EvidenceItem> conflictEvidence = new ArrayList<>(evidence);
                conflictEvidence.add(new EvidenceItem("conflict", "生成来源", "生成来源指向档案「"
                        + originProfile.row.name() + "」，与文件名/标签命中的「" + profile.row.name() + "」不一致"));
                candidates.putIfAbsent(profile.row.id(), new Candidate(profile, 0.5, "conflict", conflictEvidence, true,
                        "生成来源与文件名/标签指向不同档案，请人工确认"));
                continue;
            }
            double confidence = exactToken ? 0.85 : 0.62;
            String rule = exactToken ? "name_exact" : "name_contains";
            Candidate existing = candidates.get(profile.row.id());
            if (existing == null || existing.confidence < confidence) {
                candidates.put(profile.row.id(), new Candidate(profile, confidence, rule, evidence, false, null));
            }
        }

        for (Candidate candidate : candidates.values()) {
            Profile profile = candidate.profile;
            boolean exists = candidate.confidence >= 0.8 && !candidate.conflict;
            String dedupeKey = "link:" + profile.row.id();
            SuggestionRow previous = repo.findSuggestionByDedupe(asset.id(), dedupeKey);
            String evidenceJson = evidenceJson(candidate.evidence);
            String proposedJson = TextNode.valueOf(profile.row.name()).toString();
            if (exists) {
                if (previous != null && !"pending".equals(previous.status())) {
                    // 已有人工决定 / 已自动关联：不再重复写入或重新关联。
                    continue;
                }
                int linked = repo.linkProfileAsset(profile.row.id(), asset.id(), actorUserId, now);
                if (linked > 0) {
                    autoLinked++;
                }
                if (previous != null) {
                    repo.promotePendingRuleLink(previous.id(), candidate.confidence, candidate.rule,
                            evidenceJson, now);
                } else {
                    repo.insertSuggestion(new SuggestionRow(UUID.randomUUID().toString(), asset.id(), asset.scope(),
                            asset.ownerUserId(), asset.projectId(), "link", "rule", "confirmed", profile.row.id(), null,
                            proposedJson, candidate.confidence, candidate.rule, evidenceJson, false, null, dedupeKey,
                            null, null, null, now, now, 0L, now));
                }
            } else {
                if (previous != null) {
                    if ("pending".equals(previous.status())) {
                        repo.refreshPendingSuggestion(previous.id(), candidate.confidence, candidate.rule,
                                evidenceJson, candidate.conflict, now);
                    }
                    continue; // 非 pending 的人工决定 / 已确认记录一律保留
                }
                repo.insertSuggestion(new SuggestionRow(UUID.randomUUID().toString(), asset.id(), asset.scope(),
                        asset.ownerUserId(), asset.projectId(), "link", "rule", "pending", profile.row.id(), null,
                        proposedJson, candidate.confidence, candidate.rule, evidenceJson, candidate.conflict, null,
                        dedupeKey, null, null, null, now, now, null, null));
                created++;
            }
        }

        // 规则 4：对已关联档案的空缺 select 字段，从文件名/标签与选项的确定匹配给出候选。
        Set<String> haystack = new LinkedHashSet<>();
        if (!titleNorm.isEmpty()) {
            haystack.add(titleNorm);
        }
        haystack.add(displayNorm);
        for (String tag : tags) {
            String n = normalize(tag);
            if (!n.isEmpty()) {
                haystack.add(n);
            }
        }
        for (Profile profile : profiles) {
            if (!profile.row.linked()) {
                continue;
            }
            for (FieldDef def : profile.fields) {
                if (!"select".equals(def.type()) || def.options().isEmpty()) {
                    continue;
                }
                String current = currentText(profile.values, def.key());
                if (!current.isBlank()) {
                    continue;
                }
                if (repo.hasPairDecisionWithActions(asset.id(), profile.row.id(), List.of("unlinked", "link_declined"))
                        || repo.hasFieldDecision(asset.id(), profile.row.id(), def.key())) {
                    continue;
                }
                String matched = null;
                int matchCount = 0;
                for (String option : def.options()) {
                    String n = normalize(option);
                    if (n.length() < 1) {
                        continue;
                    }
                    boolean hit = haystack.stream().anyMatch(h -> h.equals(n) || h.contains(n));
                    if (hit) {
                        matchCount++;
                        matched = option;
                    }
                }
                if (matchCount != 1 || matched == null) {
                    continue;
                }
                String dedupeKey = "field:" + profile.row.id() + ":" + def.key();
                SuggestionRow previous = repo.findSuggestionByDedupe(asset.id(), dedupeKey);
                String evidenceJson = evidenceJson(List.of(new EvidenceItem("field_option_match", "文件名/标签",
                        "命中档案「" + profile.row.name() + "」字段「" + def.label() + "」的选项「" + matched + "」")));
                String proposedJson = TextNode.valueOf(matched).toString();
                if (previous != null) {
                    if ("pending".equals(previous.status())) {
                        repo.refreshPendingSuggestion(previous.id(), 0.7, "field_option", evidenceJson, false, now);
                    }
                    continue;
                }
                repo.insertSuggestion(new SuggestionRow(UUID.randomUUID().toString(), asset.id(), asset.scope(),
                        asset.ownerUserId(), asset.projectId(), "field", "rule", "pending", profile.row.id(),
                        def.key(), proposedJson, 0.7, "field_option", evidenceJson, false, null, dedupeKey, null, null,
                        null, now, now, null, null));
                created++;
            }
        }
        return new Outcome(autoLinked, created, false);
    }

    private Profile toProfile(SpaceProfileRow row) {
        Profile profile = new Profile(row);
        JsonNode values = readJson(row.valuesJson());
        profile.values = values != null && values.isObject() ? values : json.createObjectNode();
        JsonNode fields = readJson(row.fieldsJson());
        if (fields != null && fields.isArray()) {
            for (JsonNode def : fields) {
                if (!def.isObject()) {
                    continue;
                }
                String key = def.path("key").asText("");
                String label = def.path("label").asText(key);
                String type = def.path("type").asText("text");
                List<String> options = new ArrayList<>();
                JsonNode opts = def.path("options");
                if (opts.isArray()) {
                    for (JsonNode opt : opts) {
                        if (opt.isTextual()) {
                            options.add(opt.asText());
                        }
                    }
                }
                if (!key.isEmpty()) {
                    profile.fields.add(new FieldDef(key, label, type, options));
                }
            }
        }
        return profile;
    }

    private static boolean isCharacter(Profile profile) {
        String key = profile.row.typeKey() == null ? "" : profile.row.typeKey().trim().toLowerCase(Locale.ROOT);
        if (CHARACTER_TYPE_KEYS.contains(key)) {
            return true;
        }
        String name = profile.row.typeName() == null ? "" : profile.row.typeName();
        return name.contains("角色") || name.toLowerCase(Locale.ROOT).contains("character");
    }

    private record OriginInfo(boolean present, String taskId, String workflowId, String providerTaskId,
            String prompt) {
    }

    private OriginInfo originInfo(AssetRow asset) {
        String taskId = asset.generationTaskId() == null ? "" : asset.generationTaskId().trim();
        JsonNode meta = readJson(asset.generationMetadataJson());
        String workflowId = "";
        String providerTaskId = "";
        String prompt = "";
        if (meta != null && meta.isObject()) {
            taskId = firstNonBlank(taskId, meta.path("taskId").asText(""), meta.path("generationTaskId").asText(""));
            workflowId = firstNonBlank(meta.path("workflowId").asText(""), meta.path("workflow").asText(""));
            providerTaskId = firstNonBlank(meta.path("providerTaskId").asText(""),
                    meta.path("provider_task_id").asText(""), meta.path("externalTaskId").asText(""));
            prompt = firstNonBlank(meta.path("prompt").asText(""), meta.path("positivePrompt").asText(""),
                    meta.path("displayName").asText(""));
        }
        boolean present = !taskId.isEmpty() || !workflowId.isEmpty() || !providerTaskId.isEmpty();
        return new OriginInfo(present, taskId, workflowId, providerTaskId, prompt == null ? "" : prompt);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return "";
    }

    private boolean containsValueNormalized(JsonNode values, String needle) {
        if (values == null || !values.isObject() || needle == null || needle.isBlank()) {
            return false;
        }
        String normalizedNeedle = normalize(needle);
        var it = values.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> entry = it.next();
            JsonNode value = entry.getValue();
            if (value == null || value.isNull()) {
                continue;
            }
            if (value.isValueNode() && normalize(value.asText()).equals(normalizedNeedle)) {
                return true;
            }
            if (value.isArray()) {
                for (JsonNode item : value) {
                    if (item.isValueNode() && normalize(item.asText()).equals(normalizedNeedle)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String currentText(JsonNode values, String fieldKey) {
        if (values == null || !values.isObject()) {
            return "";
        }
        JsonNode node = values.get(fieldKey);
        if (node == null || node.isNull()) {
            return "";
        }
        return node.isValueNode() ? node.asText("").trim() : node.toString().trim();
    }

    private List<String> parseTags(String tagsJson) {
        JsonNode node = readJson(tagsJson);
        List<String> tags = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                if (item.isTextual() && !item.asText().isBlank()) {
                    tags.add(item.asText().trim());
                }
            }
        }
        return tags;
    }

    private JsonNode readJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return json.readTree(raw);
        } catch (Exception e) {
            return null;
        }
    }

    private static String displayTitle(String displayName) {
        String name = displayName == null ? "" : displayName.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name;
    }

    static String normalize(String raw) {
        if (raw == null) {
            return "";
        }
        String value = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        return value.replaceAll("[\\s\\p{Zs}_\\-·•.]+", "");
    }

    private String evidenceJson(List<EvidenceItem> items) {
        ArrayNode arr = json.createArrayNode();
        for (EvidenceItem item : items) {
            ObjectNode obj = arr.addObject();
            obj.put("type", item.type());
            obj.put("label", item.label());
            obj.put("detail", item.detail());
        }
        return arr.toString();
    }

    // ------------------------------------------------------------------ queries

    public SuggestionList listPending(long userId, String rawScope, Long projectId, String assetId) {
        Access access = assetService.authorizeScope(userId, rawScope, projectId);
        String normalizedAssetId = assetId == null || assetId.isBlank() ? null : assetId.trim();
        if (normalizedAssetId != null) {
            AssetRow asset = assetService.loadReadyAsset(normalizedAssetId);
            assetService.authorizeAssetRead(asset, userId);
        }
        List<SuggestionDetailRow> rows = repo.listPendingDetails(access.scope(), ownerKey(access.ownerUserId()),
                projectKey(access.projectId()), normalizedAssetId);
        List<SuggestionView> items = new ArrayList<>();
        long conflicts = 0;
        for (SuggestionDetailRow row : rows) {
            if (row.suggestion().conflict()) {
                conflicts++;
            }
            items.add(toView(row));
        }
        return new SuggestionList(items, items.size(), conflicts);
    }

    public SuggestionView toView(SuggestionDetailRow d) {
        SuggestionRow s = d.suggestion();
        JsonNode fieldsDef = readJson(d.profileFieldsJson());
        String fieldLabel = null;
        if (s.fieldKey() != null && fieldsDef != null && fieldsDef.isArray()) {
            for (JsonNode def : fieldsDef) {
                if (s.fieldKey().equals(def.path("key").asText(""))) {
                    fieldLabel = def.path("label").asText(s.fieldKey());
                }
            }
        }
        if (fieldLabel == null) {
            fieldLabel = s.fieldKey();
        }
        boolean pending = "pending".equals(s.status());
        return new SuggestionView(s.id(), s.assetId(), d.assetName(), d.assetMediaType(), d.assetMimeType(),
                d.assetOrigin(), d.assetVersion(), s.kind(), s.source(), s.status(), s.profileId(), d.profileName(),
                d.profileTypeKey(), d.profileTypeName(), s.fieldKey(), fieldLabel, readJsonOrNull(s.proposedValueJson()),
                s.confidence(), s.reason(), readJsonOrNull(s.evidenceJson()), s.conflict(), s.analysisRequestId(),
                s.resolvedProfileId(), s.resolvedFieldKey(), readJsonOrNull(s.resolvedValueJson()),
                pending && isConfirmable(s), pending, pending, pending, ts(s.createdAt()), ts(s.updatedAt()));
    }

    /** 确认时目标仍可写才允许确认：素材 / 档案为同空间且未删除，字段为空，或链接候选的档案仍存在。 */
    private boolean isConfirmable(SuggestionRow s) {
        try {
            AssetRow asset = assetService.loadReadyAsset(s.assetId());
            if ("link".equals(s.kind())) {
                for (SpaceProfileRow row : repo.listSpaceProfiles(asset.id(), asset.scope(),
                        ownerKey(asset.ownerUserId()), projectKey(asset.projectId()))) {
                    if (row.id().equals(s.profileId())) {
                        return true;
                    }
                }
                return false;
            }
            for (SpaceProfileRow row : repo.listSpaceProfiles(asset.id(), asset.scope(),
                    ownerKey(asset.ownerUserId()), projectKey(asset.projectId()))) {
                if (!row.id().equals(s.profileId())) {
                    continue;
                }
                Profile profile = toProfile(row);
                for (FieldDef def : profile.fields) {
                    if (def.key().equals(s.fieldKey())) {
                        if (!"select".equals(def.type()) && !"text".equals(def.type())
                                && !"textarea".equals(def.type())) {
                            return false;
                        }
                        if ("select".equals(def.type()) && !def.options().isEmpty()) {
                            JsonNode proposed = readJson(s.proposedValueJson());
                            return proposed != null && proposed.isTextual()
                                    && def.options().contains(proposed.asText());
                        }
                        return true;
                    }
                }
                return false;
            }
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private JsonNode readJsonOrNull(String raw) {
        JsonNode node = readJson(raw);
        return node == null ? com.fasterxml.jackson.databind.node.NullNode.getInstance() : node;
    }

    private record DecisionContext(SuggestionDetailRow detail, AssetRow asset, Access access) {
    }

    private DecisionContext authorizeDecision(long userId, String suggestionId) {
        String id = suggestionId == null ? "" : suggestionId.trim();
        SuggestionDetailRow detail = id.isEmpty() ? null : repo.findDetail(id);
        if (detail == null) {
            throw be(404, "整理建议不存在", "SUGGESTION_NOT_FOUND");
        }
        AssetRow asset = assetService.loadReadyAsset(detail.suggestion().assetId());
        Access access = assetService.authorizeAssetRead(asset, userId);
        return new DecisionContext(detail, asset, access);
    }

    private static void requirePending(SuggestionRow s) {
        if (!"pending".equals(s.status())) {
            throw be(409, "该建议已处理，请刷新后重试", "SUGGESTION_ALREADY_DECIDED");
        }
    }

    private SpaceProfileRow findSpaceProfile(AssetRow asset, String profileId) {
        for (SpaceProfileRow row : repo.listSpaceProfiles(asset.id(), asset.scope(), ownerKey(asset.ownerUserId()),
                projectKey(asset.projectId()))) {
            if (row.id().equals(profileId)) {
                return row;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ decisions

    @Transactional
    public SuggestionView confirm(long userId, String suggestionId) {
        DecisionContext ctx = authorizeDecision(userId, suggestionId);
        SuggestionRow s = ctx.detail().suggestion();
        requirePending(s);
        OffsetDateTime now = now();
        SpaceProfileRow target = findSpaceProfile(ctx.asset(), s.profileId());
        if (target == null) {
            throw be(409, "目标档案已不存在或不在当前空间", "TARGET_UNAVAILABLE");
        }
        if ("link".equals(s.kind())) {
            if (isPairBlocked(ctx.asset().id(), s.profileId())) {
                throw be(409, "该素材已人工解除与目标档案的关联，请改用手动关联", "DECISION_CONFLICT");
            }
            repo.linkProfileAsset(s.profileId(), ctx.asset().id(), userId, now);
            repo.updateSuggestionStatus(s.id(), "confirmed", userId, now, s.profileId(), null, null);
            repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                    ctx.asset().ownerUserId(), ctx.asset().projectId(), "link_confirmed", s.profileId(), null, userId,
                    s.id(), now);
            return reloadView(s.id());
        }
        // field
        String fieldKey = s.fieldKey();
        JsonNode proposed = readJson(s.proposedValueJson());
        if (fieldKey == null || proposed == null) {
            throw be(409, "建议缺少字段或候选值", "TARGET_UNAVAILABLE");
        }
        Profile profile = toProfile(target);
        FieldDef def = profile.fields.stream().filter(f -> f.key().equals(fieldKey)).findFirst().orElse(null);
        if (def == null) {
            throw be(409, "目标字段已不存在", "TARGET_UNAVAILABLE");
        }
        if (!proposed.isTextual() && !proposed.isNumber() && !proposed.isBoolean()) {
            throw be(400, "候选值类型不受支持", "INVALID_ARGUMENT");
        }
        String proposedText = proposed.asText();
        if ("select".equals(def.type()) && !def.options().isEmpty() && !def.options().contains(proposedText)) {
            throw be(409, "候选值不在字段选项内，请更正", "VALUE_NOT_ALLOWED");
        }
        String current = currentText(profile.values, fieldKey);
        if (!current.isBlank()) {
            throw be(409, "目标字段已有值，确认不会覆盖现有内容，请使用更正", "FIELD_ALREADY_FILLED");
        }
        int updated = repo.setProfileFieldIfBlank(s.profileId(), fieldKey, proposed.toString(), now);
        if (updated == 0) {
            throw be(409, "目标字段已有值，确认不会覆盖现有内容，请使用更正", "FIELD_ALREADY_FILLED");
        }
        repo.updateSuggestionStatus(s.id(), "confirmed", userId, now, s.profileId(), fieldKey, proposed.toString());
        repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                ctx.asset().ownerUserId(), ctx.asset().projectId(), "field_confirmed", s.profileId(), fieldKey, userId,
                s.id(), now);
        return reloadView(s.id());
    }

    private boolean isPairBlocked(String assetId, String profileId) {
        return repo.hasPairDecisionWithActions(assetId, profileId, List.of("unlinked", "link_declined"));
    }

    /** 人工更正：改写目标档案字段（覆盖已有值并记录人工决定）或把链接候选改判到其他同空间档案。 */
    @Transactional
    public SuggestionView correct(long userId, String suggestionId, CorrectRequest request) {
        if (request == null) {
            throw be(400, "请求体不能为空", "INVALID_ARGUMENT");
        }
        DecisionContext ctx = authorizeDecision(userId, suggestionId);
        SuggestionRow s = ctx.detail().suggestion();
        requirePending(s);
        OffsetDateTime now = now();
        if ("link".equals(s.kind())) {
            String newProfileId = request.profileId() == null ? "" : request.profileId().trim();
            if (newProfileId.isEmpty()) {
                throw be(400, "更正链接候选需要提供 profileId", "INVALID_ARGUMENT");
            }
            if (newProfileId.equals(s.profileId())) {
                return confirm(userId, suggestionId);
            }
            SpaceProfileRow target = findSpaceProfile(ctx.asset(), newProfileId);
            if (target == null) {
                throw be(409, "目标档案不存在或不在当前空间", "TARGET_UNAVAILABLE");
            }
            if (isPairBlocked(ctx.asset().id(), newProfileId)) {
                throw be(409, "该素材已人工解除与目标档案的关联，请改用手动关联", "DECISION_CONFLICT");
            }
            repo.linkProfileAsset(newProfileId, ctx.asset().id(), userId, now);
            ObjectNode resolved = json.createObjectNode();
            resolved.put("profileId", newProfileId);
            resolved.put("profileName", target.name());
            repo.updateSuggestionStatus(s.id(), "corrected", userId, now, newProfileId, null, resolved.toString());
            repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                    ctx.asset().ownerUserId(), ctx.asset().projectId(), "link_corrected", newProfileId, null, userId,
                    s.id(), now);
            return reloadView(s.id());
        }
        String profileId = request.profileId() == null || request.profileId().isBlank() ? s.profileId()
                : request.profileId().trim();
        SpaceProfileRow target = findSpaceProfile(ctx.asset(), profileId);
        if (target == null) {
            throw be(409, "目标档案不存在或不在当前空间", "TARGET_UNAVAILABLE");
        }
        String fieldKey = request.fieldKey() == null || request.fieldKey().isBlank() ? s.fieldKey()
                : request.fieldKey().trim();
        if (fieldKey == null || fieldKey.isBlank() || request.value() == null || request.value().isNull()) {
            throw be(400, "更正字段需要提供 fieldKey 与 value", "INVALID_ARGUMENT");
        }
        Profile profile = toProfile(target);
        FieldDef def = profile.fields.stream().filter(f -> f.key().equals(fieldKey)).findFirst().orElse(null);
        if (def == null) {
            throw be(409, "目标字段已不存在", "TARGET_UNAVAILABLE");
        }
        JsonNode value = request.value();
        if (value.isTextual()) {
            if (value.asText().length() > 2000) {
                throw be(400, "更正的值过长", "INVALID_ARGUMENT");
            }
        } else if (value.isNumber() || value.isBoolean()) {
            // ok
        } else {
            throw be(400, "更正的值只能是文本、数字或布尔值", "INVALID_ARGUMENT");
        }
        String text = value.isTextual() ? value.asText().trim() : value.asText();
        if ("select".equals(def.type()) && !def.options().isEmpty() && !def.options().contains(text)) {
            throw be(409, "更正的值不在字段选项内", "VALUE_NOT_ALLOWED");
        }
        if ("number".equals(def.type()) && !value.isNumber()) {
            throw be(409, "该字段需要数字值", "VALUE_TYPE_MISMATCH");
        }
        OffsetDateTime nowProfile = now;
        repo.setProfileFieldForce(profileId, fieldKey, value.isTextual() ? TextNode.valueOf(text) : value, nowProfile);
        repo.updateSuggestionStatus(s.id(), "corrected", userId, now, profileId, fieldKey,
                (value.isTextual() ? TextNode.valueOf(text) : value).toString());
        repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                ctx.asset().ownerUserId(), ctx.asset().projectId(), "field_corrected", profileId, fieldKey, userId,
                s.id(), now);
        return reloadView(s.id());
    }

    @Transactional
    public SuggestionView skip(long userId, String suggestionId) {
        DecisionContext ctx = authorizeDecision(userId, suggestionId);
        SuggestionRow s = ctx.detail().suggestion();
        requirePending(s);
        OffsetDateTime now = now();
        repo.updateSuggestionStatus(s.id(), "skipped", userId, now, null, null, null);
        repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                ctx.asset().ownerUserId(), ctx.asset().projectId(),
                "field".equals(s.kind()) ? "field_skipped" : "link_declined",
                s.profileId(), "field".equals(s.kind()) ? s.fieldKey() : null, userId, s.id(), now);
        return reloadView(s.id());
    }

    /** 解除关联并记录人工决定：同时关闭针对该档案对的待处理候选，重跑不得再次自动关联。 */
    @Transactional
    public SuggestionView dismiss(long userId, String suggestionId) {
        DecisionContext ctx = authorizeDecision(userId, suggestionId);
        SuggestionRow s = ctx.detail().suggestion();
        requirePending(s);
        OffsetDateTime now = now();
        boolean isLink = "link".equals(s.kind());
        int unlinked = 0;
        if (isLink) {
            unlinked = repo.unlinkProfileAsset(s.profileId(), ctx.asset().id());
        }
        repo.updateSuggestionStatus(s.id(), "dismissed", userId, now, null, null, null);
        if (isLink) {
            repo.resolvePendingLinkSuggestion(ctx.asset().id(), s.profileId(), "dismissed", userId, now);
            repo.dismissAutoRuleLinkSuggestion(ctx.asset().id(), s.profileId(), userId, now);
            repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                    ctx.asset().ownerUserId(), ctx.asset().projectId(), "unlinked", s.profileId(), null, userId, s.id(),
                    now);
        } else {
            repo.insertDecision(UUID.randomUUID().toString(), ctx.asset().id(), ctx.asset().scope(),
                    ctx.asset().ownerUserId(), ctx.asset().projectId(), "field_skipped", s.profileId(), s.fieldKey(),
                    userId, s.id(), now);
        }
        ObjectNode resolved = json.createObjectNode();
        resolved.put("unlinked", isLink && unlinked > 0);
        repo.updateResolvedValue(s.id(), resolved.toString());
        return reloadView(s.id());
    }

    /** 跳过整个素材：取消其全部待处理候选，之后自动整理重跑不再为它生成建议，直到人工手动修改/恢复。 */
    @Transactional
    public Map<String, Object> skipAsset(long userId, String assetId) {
        String id = assetId == null ? "" : assetId.trim();
        AssetRow asset = id.isEmpty() ? null : assetService.loadReadyAsset(id);
        if (asset == null) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        Access access = assetService.authorizeAssetRead(asset, userId);
        if (!access.canCurate()) {
            throw be(403, "当前空间仅可查看，不能整理素材", "FORBIDDEN");
        }
        OffsetDateTime now = now();
        int superseded = repo.supersedePendingForAsset(asset.id(), now);
        repo.insertDecision(UUID.randomUUID().toString(), asset.id(), asset.scope(), asset.ownerUserId(),
                asset.projectId(), "asset_skipped", null, null, userId, null, now);
        return Map.of("assetId", asset.id(), "skipped", true, "supersededSuggestions", superseded);
    }

    /** 针对单个候选的更正记录不覆盖历史；用于测试与审计追踪。 */
    public List<Map<String, Object>> decisionsForAsset(long userId, String assetId) {
        String id = assetId == null ? "" : assetId.trim();
        AssetRow asset = id.isEmpty() ? null : assetService.loadReadyAsset(id);
        if (asset == null) {
            throw be(404, "素材不存在", "ASSET_NOT_FOUND");
        }
        assetService.authorizeAssetRead(asset, userId);
        List<Map<String, Object>> out = new ArrayList<>();
        for (DecisionRow row : repo.listDecisionsForAsset(asset.id())) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.id());
            item.put("assetId", row.assetId());
            item.put("action", row.action());
            item.put("profileId", row.profileId());
            item.put("fieldKey", row.fieldKey());
            item.put("actorUserId", String.valueOf(row.actorUserId()));
            item.put("suggestionId", row.suggestionId());
            item.put("createdAt", ts(row.createdAt()));
            out.add(item);
        }
        return out;
    }

    private SuggestionView reloadView(String suggestionId) {
        SuggestionDetailRow row = repo.findDetail(suggestionId);
        if (row == null) {
            throw be(404, "整理建议不存在", "SUGGESTION_NOT_FOUND");
        }
        return toView(row);
    }

    static Comparator<SuggestionRow> newestFirst() {
        return Comparator.comparing(SuggestionRow::createdAt).reversed();
    }

    static Set<String> emptySet() {
        return new HashSet<>();
    }
}
