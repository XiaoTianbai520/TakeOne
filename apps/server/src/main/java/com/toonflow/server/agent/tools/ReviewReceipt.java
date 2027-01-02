package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.entity.AgentMessage;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import com.toonflow.server.service.workspacefile.TextSource;
import java.io.IOException;
import java.util.List;

/** 只接受本人项目内原会话中服务端产生的成功回执。工具参数和消息正文不构成回执。 */
public final class ReviewReceipt {
    private ReviewReceipt() {}

    public static JsonNode require(List<AgentMessage> history, ObjectMapper mapper, String name, String id) {
        if (id == null || id.isBlank()) throw TextSource.invalid();
        for (var message : history.reversed()) {
            if (!"assistant".equals(message.getRole()) || message.getParts() == null) continue;
            for (var part : message.getParts()) {
                var tool = part.path("tool");
                if (!"tool".equals(part.path("type").asText()) || !name.equals(tool.path("name").asText())
                        || !"success".equals(tool.path("status").asText())) continue;
                try {
                    var result = mapper.readTree(tool.path("result").asText());
                    if (result != null && id.equals(result.path("id").textValue())) return result;
                } catch (IOException ignored) {
                    // 失败信息或不完整记录不能授权下一步。
                }
            }
        }
        throw new BusinessException(409, "请在原对话与原画布核对后确认", null);
    }

    public static String script(JsonNode canvas, List<AgentMessage> history, ObjectMapper mapper,
                                CanvasTextService texts, long user, long project) throws IOException {
        var approval = canvas.path("confirmedScript");
        if (approval.size() != 2 || !approval.path("revision").isTextual()) throw TextSource.invalid();
        var receipt = require(history, mapper, "draftScript", approval.path("id").textValue());
        var ref = receipt.path("delivery");
        if (!ref.path("canvasPath").equals(canvas.path("id")) || project != ref.path("projectId").asLong()) {
            throw new BusinessException(409, "请返回原画布确认剧本", null);
        }
        var target = new TextSource.Canvas(project, canvas.path("id").textValue(), ref.path("canvasFileId").textValue(), null);
        var source = new TextSource.Node(target, ref.path("nodeId").textValue(), ref.path("fileId").textValue(),
                approval.get("revision").textValue(), null);
        var snapshot = texts.read(source, user);
        if (snapshot.text().isBlank()) throw new BusinessException(400, "请先填写剧本", null);
        return snapshot.text();
    }
}
