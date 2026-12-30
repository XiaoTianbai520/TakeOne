package com.toonflow.server.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ConversationPolicyTest {
    @Test
    void placementRequiresAnActionAndAUniqueDestination() {
        for (String text : List.of("看看当前画布", "找一下我保存的夏禾", "如何把夏禾放到当前画布？",
                "等我同意后再把夏禾放入当前画布", "把夏禾放到画布「其他」", "把夏禾放到两张画布中任选一张")) {
            assertThatThrownBy(() -> new PlacementIntent(text).resolve("book.json"))
                    .as(text).isInstanceOf(IllegalStateException.class);
        }
        assertThatThrownBy(() -> new PlacementIntent("把我上传的春、夏.png放到当前画布").resolve("book.json"))
                .hasMessageContaining("名称");
        assertThat(new PlacementIntent("把我上传的「春、夏.png」放到当前画布").resolve("book.json").names())
                .containsExactly("春、夏.png");
        assertThat(new PlacementIntent("帮我挑张合适的女主图放进去").resolve("book.json").names()).isEmpty();
        var chosen = new PlacementIntent("把我保存的「夏禾」、「林川」放入画布「book」").resolve("book.json");
        assertThat(chosen.names()).containsExactly("夏禾", "林川");
        assertThat(chosen.scope()).isEqualTo("saved");
        var replace = new PlacementIntent("用我保存的夏禾替换当前画布的「女主」节点").resolve("book.json");
        assertThat(replace.target()).isEqualTo("女主");
        assertThat(replace.names()).containsExactly("夏禾");
    }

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
    void pendingConsentCannotAuthorizeGenerationOrRetry() {
        for (var instruction : List.of("等我确认后，再生成第一镜的图片", "先等我确认，再生成图片", "等我同意后再重试",
                "我批准以后再生成视频", "如果我确认，再生成图片", "Please wait for my approval before generating images")) {
            var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                    new CompletableFuture<>(), () -> {}, Set.of("image"));
            assertThatThrownBy(policy::autonomousGeneration).as(instruction).isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void eachRequestedMediaTypeRetainsItsOwnShotNumbers() {
        for (String instruction : List.of("请生成第一镜的图片，并生成第十二镜的视频", "请生成第一镜的图片并生成第十二镜的视频",
                "请生成第一镜的图片然后制作第十二镜的视频", "请生成第一镜的图片和第十二镜的视频")) {
            var policy = automatic(instruction);
            policy.requireGeneration("image", "01");
            policy.requireGeneration("video", "12");
            assertThatThrownBy(() -> policy.requireGeneration("image", "12")).as(instruction).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> policy.requireGeneration("video", "01")).as(instruction).isInstanceOf(IllegalStateException.class);
        }
        var both = automatic("生成第一镜和第十二镜的图片和视频");
        both.requireGeneration("image", "01");
        both.requireGeneration("video", "12");
        both.requireGeneration("image", "12");
        both.requireGeneration("video", "01");
    }

    @Test
    void canvasShotLabelsLimitApprovalToThatShotAndMediaType() {
        var policy = automatic("生成镜头 01 的图片");
        policy.requireGeneration("image", "01");
        policy.requireGeneration("image", "1");
        assertThatThrownBy(() -> policy.requireGeneration("image", "02")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> policy.requireGeneration("video", "01")).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> policy.requireGeneration("image", "")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void exportAndExportRetryCannotAuthorizePaidGeneration() {
        for (String instruction : List.of("重试导出视频", "重试视频导出", "请把当前剪辑导出", "合成视频",
                "网络恢复后请重试导出成片", "请把当前剪辑导出成片", "请拼接视频", "请把这三段视频拼接成片", "重试拼接视频",
                "Please export the video", "Retry export video")) {
            var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                    new CompletableFuture<>(), () -> {}, Set.of("video"));
            assertThatThrownBy(policy::autonomousGeneration).as(instruction).isInstanceOf(IllegalStateException.class);
            policy.requireExport();
        }
        var combined = automatic("生成第三镜的图片并导出视频");
        combined.requireGeneration("image", "3");
        combined.requireExport();
        assertThatThrownBy(() -> combined.requireGeneration("video", "3")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void retryingACompositionNeverGrantsThePreviousPaidCategory() {
        for (var instruction : List.of("请重试视频合成", "视频导出失败，再试一次", "导出成片，再试一次")) {
            var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                    new CompletableFuture<>(), () -> {}, Set.of("video"));
            assertThatThrownBy(() -> policy.requireGeneration("video", "")).as(instruction)
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void exportWaitsForConfirmationButDoesNotRequireVideoGeneration() {
        for (var instruction : List.of("只导出当前剪辑器的成片", "请将时间轴导出为 MP4", "先别拼接视频", "如何拼接视频", "等我确认后再导出成片到画布", "先等我同意，然后再导出视频", "如果我批准，再导出成片")) {
            var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                    new CompletableFuture<>(), () -> {});
            assertThatThrownBy(policy::requireExport).as(instruction).isInstanceOf(IllegalStateException.class);
        }
        var exportOnly = ConversationPolicy.forMessage(() -> "autonomous", "execute",
                "不要生成视频，直接导出成片到画布", new CompletableFuture<>(), () -> {});
        exportOnly.requireExport();
        assertThatThrownBy(exportOnly::autonomousGeneration).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void unrelatedExportsAndEnglishQuestionsAreNotInstructions() {
        for (String instruction : List.of("重试导出图片", "重试导出音频", "重试导出字幕文件", "Can you export the video",
                "Tell me when to export the cut", "Write the phrase 'export video'", "重试导出 Markdown")) {
            var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute", instruction,
                    new CompletableFuture<>(), () -> {}, Set.of("video"));
            assertThatThrownBy(policy::requireExport).as(instruction).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(policy::autonomousGeneration).as(instruction).isInstanceOf(IllegalStateException.class);
        }
    }

    private ConversationPolicy automatic(String instruction) {
        var policy = ConversationPolicy.forMessage(() -> "autonomous", "execute",
                instruction, new CompletableFuture<>(), () -> {});
        assertThat(policy.autonomousGeneration()).isTrue();
        return policy;
    }
}
