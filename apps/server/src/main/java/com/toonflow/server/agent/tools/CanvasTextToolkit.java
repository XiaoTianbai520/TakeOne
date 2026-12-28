package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.workspacefile.CanvasTextService;
import com.toonflow.server.service.workspacefile.TextSource;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 本轮只允许写回用户指定或助手已实际读取的版本和区间。 */
public final class CanvasTextToolkit {
    private final AgentToolContext context;
    private final CanvasTextService texts;
    private final ObjectMapper mapper;
    private final Set<TextSource.Node> authorized = ConcurrentHashMap.newKeySet();
    private final Runnable checkCanvas;

    public CanvasTextToolkit(AgentToolContext context, CanvasTextService texts, ObjectMapper mapper,
                             List<TextSource.Node> selected, Runnable checkCanvas) {
        this.context = context;
        this.texts = texts;
        this.mapper = mapper;
        this.authorized.addAll(selected);
        this.checkCanvas = checkCanvas;
    }

    @Tool(name = "readCanvasText", description = "按画布身份读取文本节点，start 与 end 按 UTF-16 左闭右开。改稿要保留返回的整个 source。", readOnly = true)
    public String read(
            @ToolParam(name = "path", description = "当前画布路径") String path,
            @ToolParam(name = "canvasFileId", description = "当前画布文件 ID") String canvasFileId,
            @ToolParam(name = "nodeId", description = "当前画布的文本节点 ID") String nodeId,
            @ToolParam(name = "start", description = "选段开始", required = false) Integer start,
            @ToolParam(name = "end", description = "选段结束", required = false) Integer end) throws IOException {
        context.policy().requireActive();
        if (context.projectId() == null) throw TextSource.invalid();
        var range = start == null && end == null ? null : new TextSource.Range(start, end);
        var canvas = new TextSource.Canvas(context.projectId(), path, canvasFileId, null);
        TextSource.Node source;
        if (checkCanvas == null) {
            // 用户主动提交的有限选段不能通过再次读文件扩展范围。
            source = authorized.stream().filter(node -> node.canvas().fileId().equals(canvasFileId)
                    && node.canvas().path().equals(path) && node.nodeId().equals(nodeId)
                    && Objects.equals(node.range(), range)).findFirst().orElseThrow(TextSource::invalid);
        } else {
            if (!path.equals(context.initialCanvasId())) throw TextSource.invalid();
            checkCanvas.run();
            source = new TextSource.Node(canvas, nodeId, null, null, range);
        }
        var result = texts.read(source, context.userId());
        context.policy().requireActive();
        authorized.add((TextSource.Node) result.source());
        return mapper.writeValueAsString(result);
    }

    @Tool(name = "writeCanvasText", description = "仅在用户要求修改时，将 text 写回 source 的精确版本。带 range 时只替换选段，禁止扩展范围。")
    public String write(
            @ToolParam(name = "source", description = "原样提交读取返回的完整 source 对象") Map<String, Object> source,
            @ToolParam(name = "text", description = "替换内容") String text) throws IOException {
        context.policy().requireActive();
        if (!(mapper.convertValue(source, TextSource.class) instanceof TextSource.Node node)
                || context.readOnly() || context.projectId() == null || context.projectId() != node.canvas().projectId()
                || !authorized.contains(node)) {
            throw new BusinessException(403, "请先读取要修改的正文，保留原版本与范围", null);
        }
        if (checkCanvas != null) checkCanvas.run();
        var updated = texts.save(new TextSource.Save(node.canvas(), node.nodeId(), node.fileId(), node.revision(),
                node.range(), text), context.userId(), context.policy()::requireActive);
        return mapper.writeValueAsString(Map.of("delivery", updated));
    }
}
