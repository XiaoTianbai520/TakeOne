package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.CanvasCallBridge;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 画布操作工具包（绑定本轮编辑器，节点函数限剧本写入），底层通过 {@link CanvasCallBridge.CanvasSession}
 * 向前端 NDJSON 流发送 canvasCall 反向 RPC 并同步阻塞等待 /api/agent/canvasResult 回传。
 */
public class CanvasToolkit {

    private final CanvasCallBridge.CanvasSession session;
    private final ObjectMapper objectMapper;
    private final Runnable checkAccess;

    public CanvasToolkit(CanvasCallBridge.CanvasSession session, ObjectMapper objectMapper, Runnable checkAccess) {
        this.checkAccess = checkAccess;
        this.session = Objects.requireNonNull(session, "canvasSession 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
    }

    /**
     * 动态节点工具描述（可选：当运行时需要将前端上报的特定 node:* 工具直接暴露为独立 AgentTool 时使用）。
     */
    public record DynamicNodeToolSpec(
            String nodeId,
            String name,
            String description,
            Map<String, Object> parametersSchema
    ) {
    }

    /**
     * 向 AgentScope Toolkit 注册单个动态节点工具，底层统一路由到 canvasCall("nodeTools", ...)。
     */
    public void registerDynamicNodeTool(Toolkit toolkit, DynamicNodeToolSpec spec) {
        Objects.requireNonNull(toolkit, "toolkit 不能为空");
        Objects.requireNonNull(spec, "spec 不能为空");
        if (spec.nodeId() == null || spec.nodeId().isBlank()) {
            throw new IllegalArgumentException("nodeId 不能为空");
        }
        if (!"node:setText".equals(spec.name())) {
            throw new IllegalArgumentException("仅支持文本节点的 node:setText");
        }
        String toolName = spec.name() + "__" + spec.nodeId();
        Map<String, Object> schema = spec.parametersSchema() == null
                ? Map.of("type", "object", "properties", Map.of())
                : spec.parametersSchema();
        toolkit.registerAgentTool(new AgentTool() {
            @Override
            public String getName() {
                return toolName;
            }

            @Override
            public String getDescription() {
                return spec.description() == null ? "调用画布节点函数 " + spec.name() : spec.description();
            }

            @Override
            public Map<String, Object> getParameters() {
                return schema;
            }

            @Override
            public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
                return Mono.fromCallable(() -> {
                    Map<String, Object> args = param != null && param.getInput() != null
                            ? param.getInput()
                            : Map.of();
                    String json = nodeTools(spec.nodeId(), spec.name(), args);
                    return ToolResultBlock.text(json);
                }).subscribeOn(Schedulers.boundedElastic());
            }
        });
    }

    @Tool(name = "getCanvas", description = "读取激活画布的 ID、节点数、连线数、选中数量和视口，不返回全部节点或连线。include 按需选择 canvases 或 nodeTypes，二者共用 cursor/limit 分页。不要直接修改画布 JSON。", readOnly = true)
    public String getCanvas(
            @ToolParam(name = "canvasId", description = "可选，用于校验目标仍是当前激活画布", required = false) String canvasId,
            @ToolParam(name = "include", description = "可选，取值 canvases 或 nodeTypes", required = false) List<String> include,
            @ToolParam(name = "cursor", description = "可选分页游标", required = false) String cursor,
            @ToolParam(name = "limit", description = "可选分页大小（1..100，默认 30）", required = false) Integer limit
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "canvasId", canvasId);
        putIfNotNull(args, "include", include);
        putIfNotNull(args, "cursor", cursor);
        args.put("limit", limit == null ? 30 : limit);
        return invoke("getCanvas", args);
    }

    @Tool(name = "findCanvasNodes", description = "按 query（节点 ID 或名称）、types 和 selectedOnly 筛选画布节点，省略筛选时分页列举。limit 默认 30、最多 100。", readOnly = true)
    public String findCanvasNodes(
            @ToolParam(name = "canvasId", description = "可选画布 ID", required = false) String canvasId,
            @ToolParam(name = "query", description = "可选搜索关键词", required = false) String query,
            @ToolParam(name = "types", description = "可选节点类型过滤列表", required = false) List<String> types,
            @ToolParam(name = "selectedOnly", description = "可选，仅返回当前选中节点", required = false) Boolean selectedOnly,
            @ToolParam(name = "cursor", description = "可选分页游标", required = false) String cursor,
            @ToolParam(name = "limit", description = "可选分页大小（1..100，默认 30）", required = false) Integer limit
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "canvasId", canvasId);
        putIfNotNull(args, "query", query);
        putIfNotNull(args, "types", types);
        putIfNotNull(args, "selectedOnly", selectedOnly);
        putIfNotNull(args, "cursor", cursor);
        args.put("limit", limit == null ? 30 : limit);
        return invoke("findCanvasNodes", args);
    }

    @Tool(name = "getCanvasNodes", description = "按已知且不重复的 nodeIds 读取最多 20 个节点详情，fields 默认 label/type/position，按需指定 ports、data、outputs。", readOnly = true)
    public String getCanvasNodes(
            @ToolParam(name = "nodeIds", description = "节点 ID 列表（1..20 个且不重复）", required = true) List<String> nodeIds,
            @ToolParam(name = "canvasId", description = "可选画布 ID", required = false) String canvasId,
            @ToolParam(name = "fields", description = "可选投影字段：label/type/position/ports/data/outputs", required = false) List<String> fields,
            @ToolParam(name = "dataKeys", description = "可选，仅选择 data 的指定键", required = false) List<String> dataKeys,
            @ToolParam(name = "path", description = "可选，读取投影字段下的嵌套路径", required = false) List<String> path,
            @ToolParam(name = "valueOffset", description = "可选数组/对象分页偏移", required = false) Integer valueOffset,
            @ToolParam(name = "valueLimit", description = "可选数组/对象分页数量", required = false) Integer valueLimit,
            @ToolParam(name = "textOffset", description = "可选字符串分段偏移", required = false) Integer textOffset,
            @ToolParam(name = "textLimit", description = "可选字符串分段长度", required = false) Integer textLimit,
            @ToolParam(name = "cursor", description = "可选分页游标", required = false) String cursor
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "canvasId", canvasId);
        args.put("nodeIds", nodeIds);
        args.put("fields", (fields == null || fields.isEmpty()) ? List.of("label", "type", "position") : fields);
        putIfNotNull(args, "dataKeys", dataKeys);
        putIfNotNull(args, "path", path);
        args.put("valueOffset", valueOffset == null ? 0 : valueOffset);
        args.put("valueLimit", valueLimit == null ? 30 : valueLimit);
        args.put("textOffset", textOffset == null ? 0 : textOffset);
        args.put("textLimit", textLimit == null ? 1000 : textLimit);
        putIfNotNull(args, "cursor", cursor);
        return invoke("getCanvasNodes", args);
    }

    @Tool(name = "getCanvasEdges", description = "分页读取 nodeIds 相关的局部连线；direction 为 incoming/outgoing/both，默认 both。省略 nodeIds 时分页遍历全图连线。", readOnly = true)
    public String getCanvasEdges(
            @ToolParam(name = "canvasId", description = "可选画布 ID", required = false) String canvasId,
            @ToolParam(name = "nodeIds", description = "可选节点 ID 列表", required = false) List<String> nodeIds,
            @ToolParam(name = "direction", description = "连线方向：incoming/outgoing/both", required = false) String direction,
            @ToolParam(name = "cursor", description = "可选分页游标", required = false) String cursor,
            @ToolParam(name = "limit", description = "可选分页大小（1..200，默认 100）", required = false) Integer limit
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "canvasId", canvasId);
        putIfNotNull(args, "nodeIds", nodeIds);
        args.put("direction", (direction == null || direction.isBlank()) ? "both" : direction);
        putIfNotNull(args, "cursor", cursor);
        args.put("limit", limit == null ? 100 : limit);
        return invoke("getCanvasEdges", args);
    }

    @Tool(name = "getNodeTools", description = "按最多 20 个不重复的 nodeIds 查询节点实际注册的 node:函数名 及其 parameters schema。", readOnly = true)
    public String getNodeTools(
            @ToolParam(name = "nodeIds", description = "节点 ID 列表（1..20 个）", required = true) List<String> nodeIds,
            @ToolParam(name = "canvasId", description = "可选画布 ID", required = false) String canvasId,
            @ToolParam(name = "names", description = "可选筛选完整 node:函数名", required = false) List<String> names,
            @ToolParam(name = "cursor", description = "可选分页游标", required = false) String cursor,
            @ToolParam(name = "limit", description = "可选分页大小（1..50，默认 20）", required = false) Integer limit
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "canvasId", canvasId);
        args.put("nodeIds", nodeIds);
        putIfNotNull(args, "names", names);
        putIfNotNull(args, "cursor", cursor);
        args.put("limit", limit == null ? 20 : limit);
        return invoke("getNodeTools", args);
    }

    @Tool(name = "addNode", description = "在激活画布坐标 position 新增节点，只支持 textNode 文本节点。媒体节点须先确认分镜。")
    public String addNode(
            @ToolParam(name = "type", description = "节点类型名", required = true) String type,
            @ToolParam(name = "position", description = "画布坐标对象 {x, y}", required = true) Map<String, Object> position,
            @ToolParam(name = "label", description = "可选节点显示名称", required = false) String label
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        if (!"textNode".equals(type)) throw new IllegalArgumentException("媒体节点须先确认分镜");
        args.put("type", type);
        args.put("position", position);
        putIfNotNull(args, "label", label);
        return invoke("addNode", args);
    }

    @Tool(name = "moveNodes", description = "移动最多 64 个节点。组内节点按相对父组的坐标移动。")
    public String moveNodes(
            @ToolParam(name = "moves", description = "移动项列表，每项为 {nodeId, position: {x, y}}", required = true) List<Map<String, Object>> moves
    ) {
        return invoke("moveNodes", Map.of("moves", moves));
    }

    @Tool(name = "renameNodes", description = "批量修改最多 64 个资产节点的显示名称，同步更新已绑定提及。")
    public String renameNodes(
            @ToolParam(name = "renames", description = "重命名列表，每项为 {nodeId, label}", required = true) List<Map<String, Object>> renames
    ) {
        return invoke("renameNodes", Map.of("renames", renames));
    }

    @Tool(name = "selectNodes", description = "选择激活画布中指定 nodeIds 的节点；传空数组取消节点选择。")
    public String selectNodes(
            @ToolParam(name = "nodeIds", description = "要选中的节点 ID 列表（空数组表示取消选择）", required = true) List<String> nodeIds
    ) {
        return invoke("selectNodes", Map.of("nodeIds", nodeIds == null ? List.of() : nodeIds));
    }

    @Tool(name = "arrangeCanvas", description = "根据节点实际尺寸和连线，将激活画布的全部顶层节点从左到右自动排列并适应视图。")
    public String arrangeCanvas() {
        return invoke("arrangeCanvas", Map.of());
    }

    @Tool(name = "fitCanvas", description = "调整激活画布视口以展示 nodeIds 指定的节点；省略 nodeIds 则展示全部节点。")
    public String fitCanvas(
            @ToolParam(name = "nodeIds", description = "可选目标节点 ID 列表", required = false) List<String> nodeIds
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "nodeIds", nodeIds);
        return invoke("fitCanvas", args);
    }

    @Tool(name = "nodeTools", description = "新文本节点首次写入用 node:setText，先查 getNodeTools 的参数。修改已有正文请用 readCanvasText 和 writeCanvasText。")
    public String nodeTools(
            @ToolParam(name = "nodeId", description = "目标节点 ID", required = true) String nodeId,
            @ToolParam(name = "name", description = "节点函数全名 node:setText", required = true) String name,
            @ToolParam(name = "args", description = "按该函数 schema 构造的参数对象", required = true) Map<String, Object> args
    ) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeId", nodeId);
        if (!"node:setText".equals(name)) throw new IllegalArgumentException("仅支持文本节点的 node:setText，生成请用专门工具");
        payload.put("name", name);
        payload.put("args", args == null ? Map.of() : args);
        return invoke("nodeTools", payload);
    }

    private String invoke(String operationName, Map<String, Object> args) {
        checkAccess.run();
        Object result = session.call(operationName, args);
        try {
            return objectMapper.writeValueAsString(result);
        } catch (JsonProcessingException ex) {
            return String.valueOf(result);
        }
    }

    private static void putIfNotNull(Map<String, Object> target, String key, Object value) {
        if (value != null) {
            target.put(key, value);
        }
    }
}
