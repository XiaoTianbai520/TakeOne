package com.toonflow.server.agent.tools;

import java.util.regex.Pattern;

/** 仅本轮用户的导出动作可以触发合成。对话中的引文、否定、问题或其他操作的重试不授权。 */
final class ExportIntent {
    private static final Pattern NO_GENERATION = Pattern.compile(
            "^\\s*(?:请)?(?:暂不|不要|禁止|先不|别|不|无需)(?:再|自动|继续|重新)?生成(?:视频|图片|音频)\\s*[，,。；;]");
    private static final Pattern DISCUSSION = Pattern.compile(
            "如果|假如|等我|等到|等待|确认|同意|批准|允许|审核|审批|通知|"
                    + "如何|为何|怎么|为什么|是否|解释|讲解|能否|能不能|可以吗|在哪|[？?吗]|否|取消|停止|暂停|暂缓|先别|别|不|禁止|无需|"
                    + "只剪辑|只编排|仅剪辑|仅编排|提示词|引用|示例|举例|说明|教程|文案|脚本|分析|历史|记录|指令|[「『“‘《\u0060\"]|"
                    + "(?i:\\b(?:how|what|why|explain|stop|cancel|never|without|no|not|don't|do not|only edit|example|prompt)\\b)");
    private static final String REQUEST = "(?:请|麻烦|帮我|给我|帮忙|现在|直接|立即|自动|重新|继续|再|重试|执行|仅|只){0,8}+";
    private static final String MOVIE = "(?:当前|这个|这份|这段|本次|该|最终|整部)?(?:剪辑结果|剪辑|视频|成片|影片|短片|片子|(?i:mp4))";
    private static final String END = "(?:到画布|至画布|[的为]?成片|为\\s*(?i:mp4)|到当前画布)?(?:一下|吧)?(?=\\s*(?:$|[，,。；;！!]))";
    private static final Pattern ACTION = Pattern.compile(
            "(?:^|[，,。；;！!]|然后|并|再|后)\\s*" + REQUEST
                    + "(?:拼接(?:这|选中|当前)?(?:[一二两三四五六七八九十0-9]+段)?视频|(?:把|将)(?:这|选中的?|当前的?)?(?:[一二两三四五六七八九十0-9]+段)?视频拼接|导出\\s*" + MOVIE + "|(?:把|将)?" + MOVIE + "导出|合成(?:一[份个段支部])?" + MOVIE + ")" + END
                    + "|^\\s*" + REQUEST + "导出(?:到画布|至画布|到当前画布)?(?:一下|吧)?[。！!\\s]*$"
                    + "|(?i:^\\s*(?:please\\s+)?(?:retry\\s+)?(?:export|compose|splice)\\s+"
                    + "(?:the\\s+|this\\s+|a\\s+)?(?:current\\s+|final\\s+)?"
                    + "(?:movie|videos?|cut|edit)(?: to (?:the )?canvas)?[.!\\s]*$)");

    private static final Pattern EXPORT = Pattern.compile("拼接|导出|合成|(?i:\\b(?:export|compose|splice|composition)\\b)");

    private ExportIntent() {}

    /** “重试导出视频”中的视频不是生成目标。“生成图片并导出视频”仍然只生成图片。 */
    static String generationClause(String clause) {
        var action = ACTION.matcher(clause);
        String before = action.find() ? clause.substring(0, action.start()) : clause;
        return mentionsExport(before) ? "" : before;
    }

    static boolean mentionsExport(String text) {
        return EXPORT.matcher(text).find();
    }

    static boolean requested(String text) {
        text = NO_GENERATION.matcher(text).replaceFirst("");
        return !DISCUSSION.matcher(text).find() && ACTION.matcher(text).find();
    }
}
