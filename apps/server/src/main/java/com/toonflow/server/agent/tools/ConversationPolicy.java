package com.toonflow.server.agent.tools;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** 主助手和所有委派共用本轮的一次生成确认。工具参数不能指定或覆盖授权。 */
public final class ConversationPolicy {
    private final AtomicBoolean proposed = new AtomicBoolean();
    private final boolean arrangeOnly;
    private final boolean exportRequested;
    private final CompletableFuture<Void> stopped;
    private final Runnable probe;
    private static final Pattern PLAN_ONLY = Pattern.compile(
            "(?:只|仅)(?:做|需|要|进行)?(?:编排|排版|改|调整|修改|编辑|写)|(?i:arrange only)");
    private static final Pattern NO_GENERATION = Pattern.compile(
            "(?:暂不|不要|禁止|先不|别|不)(?:再|自动|继续|重新)?(?:生成|出图|生图|绘制|重试|试|配音)|"
                    + "(?i:(?:do not|don't|never) (?:generate|draw|render|retry))");
    public ConversationPolicy() {
        this(false, false, new CompletableFuture<>(), () -> {});
    }

    private ConversationPolicy(boolean arrangeOnly, boolean exportRequested,
                               CompletableFuture<Void> stopped, Runnable probe) {
        this.arrangeOnly = arrangeOnly;
        this.exportRequested = exportRequested;
        this.stopped = stopped;
        this.probe = probe;
    }

    public static ConversationPolicy forMessage(String operation, String instruction,
            CompletableFuture<Void> stopped, Runnable probe) {
        // 只检查用户原始指令，不把附件、技能、委派参数或工具返回值当作授权。
        String text = instruction == null ? "" : instruction;
        boolean planOnly = "arrange".equals(operation) || PLAN_ONLY.matcher(text).find();
        return new ConversationPolicy(planOnly || NO_GENERATION.matcher(text).find(),
                !planOnly && ExportIntent.requested(text),
                stopped, probe);
    }

    void checkConnection() {
        requireActive();
        probe.run();
        requireActive();
    }

    public void requireActive() {
        if (stopped.isDone() || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("本轮对话已停止");
        }
    }

    public void requireExecution() {
        requireActive();
        if (proposed.get()) throw new IllegalStateException("本轮已提出生成计划，追加任务需创作者重新发出指令并确认");
        if (arrangeOnly) throw new IllegalStateException("本轮只编排，保存草稿后停止，不得生成或导出");
    }

    void requireExport() {
        if (!exportRequested) throw new IllegalStateException("请创作者明确要求拼接视频");
        checkConnection();
    }

    // 一轮只有一份完整计划。并发的子助手不能在确认后追加别的镜头。
    void proposePlan() {
        requireExecution();
        if (!proposed.compareAndSet(false, true)) {
            throw new IllegalStateException("本轮已提出生成计划，追加任务需创作者重新发出指令并确认");
        }
    }

    public String instructions() {
        return (arrangeOnly && exportRequested ? "本轮可以导出成片，不调用媒体生成。" :
                arrangeOnly ? "本轮只编排，保存草稿后停止，不调用媒体生成、重试或导出。" : "只按当前用户指令执行。")
                + "仅在明确要求生成时，先完成全部编排。本轮主助手和子助手共用一次生成确认。"
                + "多个独立新镜头一次调用 generateMediaBatch。图生视频先用 arrangeStoryboard 建立引用，再将所有要执行的图片、视频节点 ID 一次传给 generateStoryboard，包括等上游的节点。"
                + "受理后立即告知后台排队，不能声称已完成、等待、重试或追加调用。拒绝或取消后保留草稿。"
                + "只有本人可以确认永久删除和分享私人内容。禁止更改权限、密钥、模型供应商配置。\n";
    }
}
