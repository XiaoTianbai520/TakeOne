package com.toonflow.server.agent.tools;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** 主助手和所有委派共享当前主对话的选择。工具参数不能指定或覆盖授权。 */
public final class ConversationPolicy {
    private final Supplier<String> mode;
    private final boolean arrangeOnly;
    private final boolean exportRequested;
    private final boolean generationRequested;
    private final CompletableFuture<Void> stopped;
    private final Runnable probe;
    private final Set<DeclinedShot> declined = ConcurrentHashMap.newKeySet();
    private record DeclinedShot(String mediaType, String prompt) {}
    private static final Pattern PLAN_ONLY = Pattern.compile(
            "(?:只|仅)(?:做|需|要|进行)?(?:编排|排版|改|调整|修改|编辑|写)|"
                    + "(?:暂不|不要|禁止|先不|别|不)(?:再|自动|继续|重新)?(?:生成|出图|生图|绘制|重试|试|配音)|"
                    + "(?i:arrange only|(?:do not|don't|never) (?:generate|draw|render|retry))");
    // 对话、设置和节点名中的「生成」不是派发指令。意图不明确时由用户重新下达生成指令。
    private static final Pattern QUESTION = Pattern.compile(
            "如何|为何|怎么|为什么|是否|讲解|解释|能否|在哪|原因|[？?]|(?i:how to|explain|why)");
    private static final Pattern RETRY = Pattern.compile(
            "再(?:试|跑|来)(?:一次|一遍|一镜)(?:[吧啦！!。 ]*)$|(?i:\\btry again[.! ]*$)");
    private static final Pattern GENERATION = Pattern.compile(
            "生成(?!的|了|过|失败|记录|节点|设置|历史|模型|参数|结果|次数|提示词|按钮|工具)|生图|出图|绘制|画一|画出|重试|重新跑|"
                    + "(?:制作|做|创建)(?:一[段张个幅])?(?:视频|图片|音频|配音)|(?:为|请|给).{0,16}配音|"
                    + "(?i:\\b(?:generate|draw|render|retry)\\b)");

    public ConversationPolicy(Supplier<String> mode) {
        this(mode, false, false, false, new CompletableFuture<>(), () -> {});
    }

    private ConversationPolicy(Supplier<String> mode, boolean arrangeOnly, boolean exportRequested, boolean generationRequested,
            CompletableFuture<Void> stopped, Runnable probe) {
        this.mode = mode;
        this.arrangeOnly = arrangeOnly;
        this.exportRequested = exportRequested;
        this.generationRequested = generationRequested;
        this.stopped = stopped;
        this.probe = probe;
    }

    public static ConversationPolicy forMessage(Supplier<String> mode, String operation, String instruction,
            CompletableFuture<Void> stopped, Runnable probe) {
        return forMessage(mode, operation, instruction, stopped, probe, false);
    }

    public static ConversationPolicy forMessage(Supplier<String> mode, String operation, String instruction,
            CompletableFuture<Void> stopped, Runnable probe, boolean previousGeneration) {
        // 只检查用户原始指令，不把附件、技能、委派参数或工具返回值当作授权。
        String text = instruction == null ? "" : instruction;
        return new ConversationPolicy(mode, "arrange".equals(operation) || PLAN_ONLY.matcher(text).find(),
                ExportIntent.requested(text), !QUESTION.matcher(text).find() && (GENERATION.matcher(text).find()
                        || previousGeneration && RETRY.matcher(text).find()), stopped, probe);
    }

    void decline(String mediaType, String prompt) {
        declined.add(new DeclinedShot(mediaType, prompt.strip()));
    }

    void requireNotDeclined(String mediaType, String prompt) {
        if (declined.contains(new DeclinedShot(mediaType, prompt.strip()))) {
            throw new IllegalStateException("本轮已拒绝该镜头，请等待创作者的新指令");
        }
    }

    void checkConnection() {
        requireActive();
        probe.run();
        requireActive();
    }

    void onStop(Runnable action) {
        stopped.thenRun(action);
    }

    public void requireActive() {
        if (stopped.isDone() || Thread.currentThread().isInterrupted()) {
            throw new IllegalStateException("本轮对话已停止");
        }
    }

    public void requireExecution() {
        requireActive();
        if (arrangeOnly) throw new IllegalStateException("本轮只编排，保存草稿后停止，不得生成或导出");
    }

    void requireExport() {
        requireExecution();
        if (!exportRequested) throw new IllegalStateException("请创作者明确要求导出成片");
        checkConnection();
    }

    public boolean autonomous() {
        return "autonomous".equals(mode.get());
    }

    public boolean autonomousGeneration() {
        requireExecution();
        if (!autonomous()) return false;
        if (!generationRequested) throw new IllegalStateException("本轮没有明确的生成指令，请先询问创作者");
        return true;
    }

    public String instructions() {
        return (arrangeOnly ? "本轮只编排，保存草稿后停止，不调用媒体生成、重试或导出。" : "只按当前用户指令执行。")
                + "生成由工具按当前审批模式处理，普通提问不能批准生成。拒绝、取消、跳过后保留草稿，不重试被拒绝的操作。"
                + "只有本人可以确认永久删除和分享私人内容。禁止更改权限、密钥、模型供应商配置。\n";
    }
}
