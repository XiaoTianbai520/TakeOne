package com.toonflow.server.agent.tools;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ConversationPolicyTest {
    @Test
    void aTurnCannotIssueANewCardAfterThePlanHasBeenPresented() {
        var policy = new ConversationPolicy();
        policy.proposePlan();
        assertThatThrownBy(policy::proposePlan).hasMessageContaining("追加任务");
        assertThatThrownBy(policy::requireExecution).hasMessageContaining("追加任务");
        new ConversationPolicy().proposePlan();
    }

    @Test
    void parallelAssistantsCannotRequestMoreThanOneConfirmation() {
        var policy = new ConversationPolicy();
        var issued = java.util.stream.IntStream.range(0, 12).parallel().filter(index -> {
            try {
                policy.proposePlan();
                return true;
            } catch (IllegalStateException alreadyProposed) {
                return false;
            }
        }).count();
        org.assertj.core.api.Assertions.assertThat(issued).isEqualTo(1);
    }

    @Test
    void onlyArrangingAndStoppingBothBlockThePlan() {
        var cancelled = new CompletableFuture<Void>();
        var arrange = ConversationPolicy.forMessage("arrange", "生成图片", cancelled, () -> {});
        assertThatThrownBy(arrange::proposePlan).isInstanceOf(IllegalStateException.class);
        var normal = ConversationPolicy.forMessage("execute", "生成图片", cancelled, () -> {});
        cancelled.complete(null);
        assertThatThrownBy(normal::proposePlan).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void exportWaitsForConfirmationButDoesNotRequireVideoGeneration() {
        for (var instruction : List.of("只导出当前剪辑器的成片", "请将时间轴导出为 MP4", "先别拼接视频", "如何拼接视频", "等我确认后再导出成片到画布", "先等我同意，然后再导出视频", "如果我批准，再导出成片")) {
            var policy = ConversationPolicy.forMessage("execute", instruction,
                    new CompletableFuture<>(), () -> {});
            assertThatThrownBy(policy::requireExport).as(instruction).isInstanceOf(IllegalStateException.class);
        }
        var exportOnly = ConversationPolicy.forMessage("execute",
                "不要生成视频，直接导出成片到画布", new CompletableFuture<>(), () -> {});
        exportOnly.requireExport();
        assertThatThrownBy(exportOnly::proposePlan).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void unrelatedExportsAndEnglishQuestionsAreNotInstructions() {
        for (String instruction : List.of("重试导出图片", "重试导出音频", "重试导出字幕文件", "Can you export the video",
                "Tell me when to export the cut", "Write the phrase 'export video'", "重试导出 Markdown")) {
            var policy = ConversationPolicy.forMessage("execute", instruction,
                    new CompletableFuture<>(), () -> {});
            assertThatThrownBy(policy::requireExport).as(instruction).isInstanceOf(IllegalStateException.class);
        }
    }
}
