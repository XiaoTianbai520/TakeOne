package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.entity.AgentMessage;
import com.toonflow.server.common.BusinessException;
import java.io.IOException;
import java.util.List;

/** 确认来自用户消息请求。工具、历史指令和普通问答都不能创建授权。 */
public record StoryboardReview(String fileId, String revision, JsonNode shots) {
    public static StoryboardReview confirm(JsonNode canvas, List<AgentMessage> history, ObjectMapper mapper) {
        if (canvas == null || !canvas.has("confirmedStoryboard")) return null;
        var input = canvas.get("confirmedStoryboard");
        var shots = input.path("shots");
        if (input.size() != 2 || !input.path("id").isTextual() || !valid(shots)) {
            throw new BusinessException(400, "请核对分镜描述和时长", null);
        }
        for (var message : history.reversed()) {
            if (!"assistant".equals(message.getRole()) || message.getParts() == null) continue;
            for (var part : message.getParts()) {
                var tool = part.path("tool");
                if (!"draftStoryboard".equals(tool.path("name").asText())
                        || !"success".equals(tool.path("status").asText())) continue;
                try {
                    var draft = mapper.readTree(tool.path("result").asText());
                    if (draft != null && draft.path("id").equals(input.get("id"))
                            && draft.path("path").equals(canvas.path("id"))
                            && draft.path("shots").size() == shots.size()) {
                        return new StoryboardReview(draft.path("fileId").asText(), draft.path("revision").asText(), shots);
                    }
                } catch (IOException ignored) {
                    // 工具错误文本不能作为可确认清单。
                }
            }
        }
        throw new BusinessException(409, "请在原对话与原画布确认分镜", null);
    }

    static boolean valid(JsonNode shots) {
        if (!shots.isArray() || shots.isEmpty() || shots.size() > 64) return false;
        for (var shot : shots) {
            var text = shot.path("description").textValue();
            var seconds = shot.path("duration");
            if (shot.size() != 2 || text == null || text.isBlank() || text.length() > 2000
                    || !seconds.isIntegralNumber() || !seconds.canConvertToInt()
                    || seconds.asInt() < 1 || seconds.asInt() > 600) return false;
        }
        return true;
    }
}
