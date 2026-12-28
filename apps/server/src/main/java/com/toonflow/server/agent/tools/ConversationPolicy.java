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
    private final Set<String> replacements;
    private final GenerationIntent generation;
    private final CompletableFuture<Void> stopped;
    private final Runnable probe;
    private final Set<DeclinedShot> declined = ConcurrentHashMap.newKeySet();
    private record DeclinedShot(String mediaType, String prompt) {}
    private static final Pattern PLAN_ONLY = Pattern.compile(
            "(?:只|仅)(?:做|需|要|进行)?(?:编排|排版|改|调整|修改|编辑|写)|(?i:arrange only)");
    private static final Pattern NO_GENERATION = Pattern.compile(
            "(?:暂不|不要|禁止|先不|别|不)(?:再|自动|继续|重新)?(?:生成|出图|生图|绘制|重试|试|配音)|"
                    + "(?i:(?:do not|don't|never) (?:generate|draw|render|retry))");
    private static final Pattern REPLACEMENT = Pattern.compile(
            "(?:请|帮我|直接|现在|只)*+(?:(?:替换|采用|换用)\\s*(.+?)(?:的)?(?:新版本|新版|当前候选)?"
                    + "|(?:把|将)\\s*(.+?)\\s*(?:换成|替换为|改用)(?:新版本|新版|当前候选))");

    public ConversationPolicy(Supplier<String> mode) {
        this(mode, false, false, Set.of(), GenerationIntent.NONE, new CompletableFuture<>(), () -> {});
    }

    private ConversationPolicy(Supplier<String> mode, boolean arrangeOnly, boolean exportRequested,
            Set<String> replacements, GenerationIntent generation, CompletableFuture<Void> stopped, Runnable probe) {
        this.mode = mode;
        this.arrangeOnly = arrangeOnly;
        this.exportRequested = exportRequested;
        this.replacements = replacements;
        this.generation = generation;
        this.stopped = stopped;
        this.probe = probe;
    }

    public static ConversationPolicy forMessage(Supplier<String> mode, String operation, String instruction,
            CompletableFuture<Void> stopped, Runnable probe) {
        return forMessage(mode, operation, instruction, stopped, probe, Set.of());
    }

    public static ConversationPolicy forMessage(Supplier<String> mode, String operation, String instruction,
            CompletableFuture<Void> stopped, Runnable probe, Set<String> previousTypes) {
        // 只检查用户原始指令，不把附件、技能、委派参数或工具返回值当作授权。
        String text = instruction == null ? "" : instruction;
        boolean planOnly = "arrange".equals(operation) || PLAN_ONLY.matcher(text).find();
        return new ConversationPolicy(mode, planOnly || NO_GENERATION.matcher(text).find(),
                !planOnly && ExportIntent.requested(text), replacements(text),
                GenerationIntent.parse(text, previousTypes), stopped, probe);
    }

    private static Set<String> replacements(String text) {
        if (text.matches("(?s).*(?:[?？不别「『“‘\u0060\"]|禁止|等我|等待|确认|如果|保留原|仅调整|只调|提示词|示例).*")) {
            return Set.of();
        }
        var targets = new java.util.HashSet<String>();
        for (var clause : text.split("[，,。；;！!\\n]")) {
            var match = REPLACEMENT.matcher(clause.strip());
            if (match.matches()) targets.add((match.group(1) == null ? match.group(2) : match.group(1)).strip());
        }
        return Set.copyOf(targets);
    }

    void requireReplacement(String id, String label) {
        requireActive();
        if (!replacements.contains(id) && !replacements.contains(label)) {
            throw new IllegalStateException("请创作者明确指定要替换的来源节点 ID 或名称");
        }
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

    CompletableFuture<Void> onStop(Runnable action) {
        return stopped.thenRun(action);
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
        if (!exportRequested) throw new IllegalStateException("请创作者明确要求导出成片");
        checkConnection();
    }

    public boolean autonomous() {
        return "autonomous".equals(mode.get());
    }

    public boolean autonomousGeneration() {
        requireExecution();
        if (!autonomous()) return false;
        if (generation.requests().isEmpty()) throw new IllegalStateException("本轮没有明确的生成指令，请先询问创作者");
        return true;
    }

    void requireGeneration(String type, String shotNumber) {
        generation.require(type, shotNumber);
    }

    public String instructions() {
        return (arrangeOnly && exportRequested ? "本轮可以导出成片，不调用媒体生成。" :
                arrangeOnly ? "本轮只编排，保存草稿后停止，不调用媒体生成、重试或导出。" : "只按当前用户指令执行。")
                + "生成由工具按当前审批模式处理，普通提问不能批准生成。拒绝、取消、跳过后保留草稿，不重试被拒绝的操作。"
                + "只有本人可以确认永久删除和分享私人内容。禁止更改权限、密钥、模型供应商配置。\n";
    }
}
