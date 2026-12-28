package com.toonflow.server.agent.tools;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** 只解析本轮创作者下达的生成指令。无法区分说明文字和实际请求时，要求本人重新指明。 */
record GenerationIntent(List<Request> requests) {
    private record Request(Set<String> types, Set<String> shotNumbers) {}
    static final GenerationIntent NONE = new GenerationIntent(List.of());
    private static final Pattern SOURCE = Pattern.compile(
            "^(?:请)?(?:按|根据|参考|基于)[^，。！？；：\\n]{0,60}?(?:剧本|分镜脚本|小说|大纲)(?=生成|制作|创建|并|，|\\s)");
    private static final Pattern CONDITIONAL = Pattern.compile(
            "如果|假如|等我|等到|等待|(?:先|等|待)[^，。！？；\\n]{0,12}(?:确认|同意|批准|允许|审核|审批|通知)|"
                    + "(?:确认|同意|批准|允许|审核|审批|通知)(?:以|之)?后|"
                    + "(?i:\\b(?:if|until|unless|wait|approval|permission)\\b)");
    private static final Pattern DISCUSSION = Pattern.compile(
            "如何|为何|怎么|为什么|是否|讲解|解释|能否|在哪|原因|[？?]|取消|撤销|停止|暂停|不需|不用|不想|无需|"
                    + "修改|调整|编辑|改写|改成|提示词|文案|正文|脚本|剧本|小说|大纲|计划|说明|分析|历史|记录|"
                    + "示例|举例|引用|[「『“‘\u0060\"]|(?i:\\b(?:how|explain|why|cancel|stop|edit|prompt|script|text|without|no|not)\\b)");
    private static final Pattern RETRY = Pattern.compile(
            "再(?:试|跑|来)(?:一次|一遍|一镜)(?:[吧啦！!。 ]*)$|(?i:\\btry again[.! ]*$)");
    private static final Pattern ACTION = Pattern.compile(
            "(?:^|[，,。！!\\s]|并|然后)(?:请|帮我|麻烦|给我|帮忙|现在|直接|只|仅|委派|重新|继续|再|先|自动|自主|立即)*+"
                    + "(生成(?!的|了|过|失败|节点|设置|模型|参数|结果|次数|按钮|工具)|生图|出图|绘制|画一|画出|重试|重新跑|制作|做|创建|配音)"
                    + "|(?i:\\b(generate|draw|render|retry)\\b)");
    private static final Pattern IMAGE = Pattern.compile("图片|图像|插图|画面|张图|幅图|出图|生图|绘制|画一|画出|(?i:\\b(?:images?|draw|pictures?)\\b)");
    private static final Pattern VIDEO = Pattern.compile("视频|动画|(?i:\\bvideos?\\b)");
    private static final Pattern AUDIO = Pattern.compile("音频|音色|配音|语音|音效|音乐|(?i:\\b(?:audio|voice|music)\\b)");
    private static final Pattern NUMBER = Pattern.compile(
            "(?:第\\s*([0-9零〇一二两三四五六七八九十百千]+)\\s*镜|镜[号头]\\s*([0-9零〇一二两三四五六七八九十百千]+))");

    static GenerationIntent parse(String text, Set<String> previousTypes) {
        text = SOURCE.matcher(text.strip()).replaceFirst("");
        if (CONDITIONAL.matcher(text).find() || DISCUSSION.matcher(text).find()) return NONE;
        var requests = new ArrayList<Request>();
        var numbers = shotNumbers(text);
        for (var clause : text.split("[，,。；;！!\\n]")) {
            clause = ExportIntent.generationClause(clause);
            var action = ACTION.matcher(clause);
            if (!action.find()) continue;
            int start = action.start();
            var scope = shotNumbers(clause.substring(0, start));
            while (action.find()) {
                addTargets(requests, clause.substring(start, action.start()), scope, numbers.isEmpty());
                start = action.start();
            }
            addTargets(requests, clause.substring(start), scope, numbers.isEmpty());
        }
        if (requests.isEmpty() && !previousTypes.isEmpty() && !ExportIntent.mentionsExport(text)
                && (RETRY.matcher(text).find()
                || text.matches("(?:请|继续|重新|再)*(?:委派生成|重试)[吧！!。 ]*"))) {
            requests.add(new Request(Set.copyOf(previousTypes), numbers));
        }
        return new GenerationIntent(List.copyOf(requests));
    }

    // 同一动作可共用镜号或类别，但“第一镜的图片和第二镜的视频”是两个目标。
    private static void addTargets(List<Request> requests, String action, Set<String> scope, boolean unrestricted) {
        var target = action.split("参考|使用|采用|(?i:\\b(?:using|with|from)\\b)", 2)[0];
        var marker = NUMBER.matcher(target);
        int start = 0;
        boolean grouped = false;
        var shots = new HashSet<String>();
        while (marker.find()) {
            if (!shots.isEmpty()) {
                var types = mediaTypes(target.substring(start, marker.start()));
                if (!types.isEmpty()) {
                    requests.add(new Request(types, Set.copyOf(shots)));
                    shots.clear();
                    grouped = true;
                }
                start = marker.start();
            }
            shots.add(normalize(marker.group(1) == null ? marker.group(2) : marker.group(1)));
        }
        var types = mediaTypes(target.substring(start));
        if (types.isEmpty() && !grouped && (target.contains("镜头") || !shots.isEmpty())) types = Set.of("image", "video");
        var selected = shots.isEmpty() ? scope : Set.copyOf(shots);
        if (!types.isEmpty() && (unrestricted || !selected.isEmpty())) requests.add(new Request(types, selected));
    }

    private static Set<String> mediaTypes(String request) {
        var types = new HashSet<String>();
        if (IMAGE.matcher(request).find()) types.add("image");
        if (VIDEO.matcher(request).find()) types.add("video");
        if (AUDIO.matcher(request).find()) types.add("audio");
        return Set.copyOf(types);
    }

    private static Set<String> shotNumbers(String text) {
        var numbers = new HashSet<String>();
        var number = NUMBER.matcher(text);
        while (number.find()) numbers.add(normalize(number.group(1) == null ? number.group(2) : number.group(1)));
        return Set.copyOf(numbers);
    }

    private static String normalize(String number) {
        String digits = "零一二三四五六七八九";
        if (number.matches("[零〇一二两三四五六七八九十百千]+")) {
            int sum = 0, part = 0;
            for (char c : number.replace('两', '二').replace('〇', '零').toCharArray()) {
                int unit = switch (c) { case '十' -> 10; case '百' -> 100; case '千' -> 1000; default -> 0; };
                if (unit == 0) part = 10 * part + digits.indexOf(c);
                else {
                    sum += Math.max(1, part) * unit;
                    part = 0;
                }
            }
            return Integer.toString(sum + part);
        }
        return number.replaceFirst("^0+(?=\\d)", "");
    }

    void require(String type, String shotNumber) {
        for (var request : requests) {
            if (request.types().contains(type) && (request.shotNumbers().isEmpty()
                    || request.shotNumbers().contains(normalize(shotNumber)))) return;
        }
        throw new IllegalStateException("本轮未明确要求生成该类媒体或镜头，请先询问创作者");
    }
}
