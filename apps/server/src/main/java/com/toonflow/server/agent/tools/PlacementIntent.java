package com.toonflow.server.agent.tools;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** 只识别本轮创作者原话中的完整放入指令。多个工具调用共用一次授权。 */
final class PlacementIntent {
    private static final Pattern COMMAND = Pattern.compile(
            "^(?:请)?(?:帮我)?(?:把|将)?\\s*(我保存的|我上传的|生成历史(?:中|里)?的?)?\\s*"
            + "([^，,。！？!?；;\\r\\n]{1,500}?)\\s*(?:放入|放到|放进|添加到|加入|加到|插入)\\s*"
            + "(当前画布|这张画布|画布「[^」]+」)(?:的?「([^」]+)」节点)?[。！!]?$");
    private static final Pattern BLOCKED = Pattern.compile("不要|禁止|暂不|先别|不许|别把|仅查|只查|只搜|只找|不放|不加|假如|如果");
    private static final Pattern LOOKUP = Pattern.compile("查找|搜索|找一下|看看|列出");
    private final String instruction;
    private final AtomicBoolean used = new AtomicBoolean();

    PlacementIntent(String instruction) {
        this.instruction = instruction.strip();
    }

    record Command(String scope, List<String> names, String target, String type) {}

    Command resolve(String path) {
        if (BLOCKED.matcher(instruction).find()) throw new IllegalStateException("本轮未授权放入媒体");
        var matcher = COMMAND.matcher(instruction);
        if (!matcher.matches()) {
            if (LOOKUP.matcher(instruction).find() && !instruction.contains("画布")) {
                throw new IllegalStateException("仅查找素材，不放入画布");
            }
            return null;
        }
        String destination = matcher.group(3);
        if (destination.startsWith("画布「") && !destination.equals("画布「" + path.replaceFirst("\\.json$", "") + "」")) {
            throw new IllegalStateException("请先打开指定画布");
        }
        String scope = switch (matcher.group(1)) {
            case "我保存的" -> "saved";
            case "我上传的" -> "uploads";
            case null -> null;
            default -> "history";
        };
        String input = matcher.group(2).strip();
        String type = input.endsWith("这张图片") ? "image" : input.endsWith("这段视频") ? "video"
                : input.endsWith("这段音频") ? "audio" : null;
        if (type != null) input = input.substring(0, input.length() - 4);
        if (input.matches(".*(?:挑选|合适的|随便|任选|一张|一段|选个|帮我选|挑张).*")) return null;
        var names = Arrays.stream(input.split("、", -1)).map(String::strip)
                .map(name -> name.replaceFirst("^「([^」]+)」$", "$1")).toList();
        if (names.size() > 100 || names.stream().anyMatch(String::isBlank)) throw new IllegalArgumentException("请指明所选媒体");
        return new Command(scope, names, matcher.group(4), type);
    }

    void claim() {
        if (!used.compareAndSet(false, true)) throw new IllegalStateException("这次放入指令已处理，请核对画布");
    }
}
