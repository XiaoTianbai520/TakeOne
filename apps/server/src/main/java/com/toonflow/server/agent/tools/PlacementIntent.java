package com.toonflow.server.agent.tools;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** 只接受本轮本人原话。多个工具调用共用一次放入授权。 */
final class PlacementIntent {
    private static final Pattern COMMAND = Pattern.compile(
            "^(?:请)?(?:帮我)?(?:把|将|用)?\\s*(我保存的|我上传的|生成历史(?:中|里)?的?)?\\s*"
            + "([^，,。！？!?；;\\r\\n]{1,500}?)\\s*(放入|放到|放进|添加到|加入|加到|插入|替换)\\s*"
            + "(当前画布|这张画布|画布「[^」]+」|画布|去)(?:的?「([^」]+)」节点)?[。！!]?$");
    private static final Pattern BLOCKED = Pattern.compile(
            "不要|禁止|暂不|先别|不许|别把|仅查|只查|只搜|只找|不放|不加|假如|如果|等我|确认后|同意后|如何|怎么|查找|搜索|找一下|看看|列出");
    private static final Pattern PROPOSAL = Pattern.compile("挑|合适的|随便|任选|一张|一段|选个|帮我选");
    private static final Pattern QUOTED = Pattern.compile("「([^「」]+)」");
    private final String instruction;
    private final AtomicBoolean used = new AtomicBoolean();

    PlacementIntent(String instruction) {
        this.instruction = instruction.strip();
    }

    record Command(String scope, List<String> names, String target, String type) {
        boolean proposal() { return names.isEmpty(); }
    }

    Command resolve(String path) {
        if (used.get()) throw new IllegalStateException("本轮放入已处理");
        var matcher = COMMAND.matcher(instruction);
        if (BLOCKED.matcher(instruction).find() || !matcher.matches()) {
            throw new IllegalStateException("请明确要放入的媒体和目标画布");
        }
        String destination = matcher.group(4);
        String target = matcher.group(5);
        if (destination.startsWith("画布「") && !destination.equals("画布「" + path.replaceFirst("\\.json$", "") + "」")) {
            throw new IllegalStateException("请先打开指定画布");
        }
        if ("替换".equals(matcher.group(3)) && target == null) throw new IllegalStateException("请明确要替换的节点");
        String scope = switch (matcher.group(1)) {
            case "我保存的" -> "saved";
            case "我上传的" -> "uploads";
            case null -> null;
            default -> "history";
        };
        String input = matcher.group(2).strip();
        String type = input.endsWith("这张图片") ? "image" : input.endsWith("这段视频") ? "video"
                : input.endsWith("这段音频") ? "audio" : null;
        if (type != null) input = input.substring(0, input.length() - 4).strip();
        if (!input.startsWith("「") && PROPOSAL.matcher(input).find()) return new Command(scope, List.of(), target, type);
        if ("画布".equals(destination) || "去".equals(destination)) throw new IllegalStateException("请明确目标画布");
        return new Command(scope, names(input), target, type);
    }

    private static List<String> names(String input) {
        // 顿号也是合法文件名字符。仅在两份各自加引号的名称之间才是分隔符。
        if (input.matches("[^「」、]+") && !input.isBlank()) return List.of(input);
        if (input.matches("「[^「」]+」(?:\\s*、\\s*「[^「」]+」)*")) {
            var names = QUOTED.matcher(input).results().map(match -> match.group(1)).toList();
            if (names.size() <= 100 && names.stream().noneMatch(String::isBlank)) return names;
        }
        throw new IllegalArgumentException("请用「」标明每份素材的完整名称，如「春、夏.png」或「春」、「夏」");
    }

    void claim() {
        if (!used.compareAndSet(false, true)) throw new IllegalStateException("这次放入指令已处理，请核对画布");
    }
}
