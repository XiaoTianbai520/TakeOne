package com.toonflow.server.service.asset;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * #36 人工决定台账写入器：供既有手动入口（关联/解除关联/改名/标签修改）调用，
 * 让自动整理重跑能够识别并尊重人工决定。任何失败只记录告警，不影响原手动操作。
 */
@Component
public class CurationDecisionRecorder {
    private static final Logger log = LoggerFactory.getLogger(CurationDecisionRecorder.class);
    private final CurationRepository repo;

    public CurationDecisionRecorder(CurationRepository repo) {
        this.repo = repo;
    }

    public void manualLink(long actorUserId, String assetId, String profileId) {
        try {
            CurationRepository.AssetSpace space = repo.findAssetSpace(assetId);
            if (space == null) {
                return;
            }
            OffsetDateTime now = now();
            repo.insertDecision(UUID.randomUUID().toString(), assetId, space.scope(), space.ownerUserId(),
                    space.projectId(), "linked", profileId, null, actorUserId, null, now);
            repo.resolvePendingLinkSuggestion(assetId, profileId, "confirmed", actorUserId, now);
        } catch (RuntimeException e) {
            log.warn("记录人工关联决定失败（不影响关联本身）: assetId={}, profileId={}", assetId, profileId);
        }
    }

    public void manualUnlink(long actorUserId, String assetId, String profileId) {
        try {
            CurationRepository.AssetSpace space = repo.findAssetSpace(assetId);
            if (space == null) {
                return;
            }
            OffsetDateTime now = now();
            repo.insertDecision(UUID.randomUUID().toString(), assetId, space.scope(), space.ownerUserId(),
                    space.projectId(), "unlinked", profileId, null, actorUserId, null, now);
            repo.resolvePendingLinkSuggestion(assetId, profileId, "dismissed", actorUserId, now);
            repo.dismissAutoRuleLinkSuggestion(assetId, profileId, actorUserId, now);
        } catch (RuntimeException e) {
            log.warn("记录人工解除关联决定失败（不影响解除本身）: assetId={}, profileId={}", assetId, profileId);
        }
    }

    public void manualEdit(long actorUserId, String assetId) {
        try {
            CurationRepository.AssetSpace space = repo.findAssetSpace(assetId);
            if (space == null) {
                return;
            }
            OffsetDateTime now = now();
            repo.insertDecision(UUID.randomUUID().toString(), assetId, space.scope(), space.ownerUserId(),
                    space.projectId(), "manual_edit", null, null, actorUserId, null, now);
            repo.supersedePendingRuleSuggestions(assetId, now);
        } catch (RuntimeException e) {
            log.warn("记录人工修改决定失败（不影响修改本身）: assetId={}", assetId);
        }
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now(java.time.ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }
}
