package com.toonflow.server.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ConversationPolicyTest {
    @Test
    void theScriptIsContextAndTheRequestedMediaAreTheTargets() {
        var all = automatic("按夏日剧本生成夏禾的图片和音色，并生成挥手视频");
        all.requireGeneration("audio", "");
        all.requireGeneration("image", "");
        all.requireGeneration("video", "");
        var video = automatic("按夏日剧本创建夏禾主体并生成挥手视频");
        video.requireGeneration("video", "");
        assertThatThrownBy(() -> video.requireGeneration("image", "")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> video.requireGeneration("audio", "")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void eachRequestedMediaTypeRetainsItsOwnShotNumbers() {
        var policy = automatic("请生成第一镜的图片，并生成第十二镜的视频");
        policy.requireGeneration("image", "01");
        policy.requireGeneration("video", "12");
        assertThatThrownBy(() -> policy.requireGeneration("image", "12")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> policy.requireGeneration("video", "01")).isInstanceOf(IllegalStateException.class);
    }

    private ConversationPolicy automatic(String instruction) {
        var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute",
                instruction, new CompletableFuture<>(), () -> {});
        assertThat(policy.autonomousGeneration()).isTrue();
        return policy;
    }
}
