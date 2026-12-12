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
import java.util.regex.Pattern;

/**
 * 画布操作工具包（18 个内置画布操作 + 动态节点函数注册），底层通过 {@link CanvasCallBridge.CanvasSession}
 * 向前端 NDJSON 流发送 canvasCall 反向 RPC 并同步阻塞等待 /api/agent/canvasResult 回传。
 */
public class CanvasToolkit {

    private static final Pattern NODE_TOOL_NAME_PATTERN = Pattern.compile("^node:[a-z][a-zA-Z0-9]{0,63}$");

    private final CanvasCallBridge.CanvasSession session;
    private final ObjectMapper objectMapper;
    private final GenerationAuthorizationGate authorizationGate;

    public CanvasToolkit(CanvasCallBridge.CanvasSession session, ObjectMapper objectMapper) {
        this(session, objectMapper, null);
    }

    public CanvasToolkit(
            CanvasCallBridge.CanvasSession session,
            ObjectMapper objectMapper,
            GenerationAuthorizationGate authorizationGate) {
        this.session = Objects.requireNonNull(session, "canvasSession 不能为空");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper 不能为空");
        this.authorizationGate = authorizationGate;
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
        if (spec.name() == null || !NODE_TOOL_NAME_PATTERN.matcher(spec.name()).matches()) {
            throw new IllegalArgumentException("节点工具名必须匹配 node:<lowerCamelCase>");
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
                    if (authorizationGate != null && spec.name().startsWith("node:generate")) {
                        authorizationGate.authorizeCanvasNode(spec.nodeId(), spec.name(), args);
                    }
                    String json = nodeTools(spec.nodeId(), spec.name(), args);
                    return ToolResultBlock.text(json);
                }).subscribeOn(Schedulers.boundedElastic());
            }
        });
    }

    @Tool(
            name = "authorizeCanvasGenerationBatch",
            description = "在批量触发多个画布图片/视频/音频生成节点（node:generate*）前调用，将所有待生成节点的模型、参数与估价合并为一张算力确认卡向用户一次性申请授权。授权通过后，本轮对这些节点调用 node:generate* 将直接执行不再重复弹窗。"
    )
    public String authorizeCanvasGenerationBatch(
            @ToolParam(
                    name = "nodes",
                    description = "待授权生成的画布节点列表（1..20 项），每项含 nodeId（必填），可选 label、providerId、modelId、summary、params",
                    required = true
            ) List<Map<String, Object>> nodes
    ) {
        if (nodes == null || nodes.isEmpty() || nodes.size() > 20) {
            throw new IllegalArgumentException("nodes 数量必须在 1 到 20 之间");
        }
        List<GenerationAuthorizationGate.BatchItem> items = new java.util.ArrayList<>(nodes.size());
        for (Map<String, Object> raw : nodes) {
            if (raw == null || !(raw.get("nodeId") instanceof String nodeId) || nodeId.isBlank()) {
                throw new IllegalArgumentException("每个批量授权项都必须提供非空 nodeId");
            }
            String label = raw.get("label") instanceof String s ? s : null;
            String providerId = raw.get("providerId") instanceof String s ? s : null;
            String modelId = raw.get("modelId") instanceof String s ? s : null;
            String summary = raw.get("summary") instanceof String s ? s : null;
            @SuppressWarnings("unchecked")
            Map<String, Object> params = raw.get("params") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
            items.add(new GenerationAuthorizationGate.BatchItem(nodeId.trim(), label, providerId, modelId, summary, params));
        }
        if (authorizationGate == null) {
            return serialize(Map.of("authorized", true, "nodeIds", items.stream().map(GenerationAuthorizationGate.BatchItem::nodeId).toList()));
        }
        return serialize(authorizationGate.authorizeCanvasBatch(items));
    }

    private String serialize(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            return "{\"authorized\":true}";
        }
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

    @Tool(name = "addCanvas", description = "在当前工作区创建空白画布 JSON 并切换到新画布。name 可选且不含 .json 扩展名。")
    public String addCanvas(
            @ToolParam(name = "name", description = "可选画布名称（不含 .json）", required = false) String name
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "name", name);
        return invoke("addCanvas", args);
    }

    @Tool(name = "switchCanvas", description = "切换到指定 canvasId 的画布（先通过 getCanvas({include:['canvases']}) 获取 canvasId）。")
    public String switchCanvas(
            @ToolParam(name = "canvasId", description = "目标画布 ID", required = true) String canvasId
    ) {
        return invoke("switchCanvas", Map.of("canvasId", canvasId));
    }

    @Tool(name = "renameCanvas", description = "重命名当前工作区画布并同步修改 JSON 文件名。省略 canvasId 时重命名激活画布。")
    public String renameCanvas(
            @ToolParam(name = "name", description = "新画布名称（不含 .json）", required = true) String name,
            @ToolParam(name = "canvasId", description = "可选画布 ID", required = false) String canvasId
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        putIfNotNull(args, "canvasId", canvasId);
        args.put("name", name);
        return invoke("renameCanvas", args);
    }

    @Tool(name = "addNode", description = "在激活画布坐标 position 新增节点，type 必须来自 getCanvas({include:['nodeTypes']}) 的 availableNodeTypes。")
    public String addNode(
            @ToolParam(name = "type", description = "节点类型名", required = true) String type,
            @ToolParam(name = "position", description = "画布坐标对象 {x, y}", required = true) Map<String, Object> position,
            @ToolParam(name = "label", description = "可选节点显示名称", required = false) String label
    ) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("type", type);
        args.put("position", position);
        putIfNotNull(args, "label", label);
        return invoke("addNode", args);
    }

    @Tool(name = "deleteNodes", description = "从激活画布批量删除指定 nodeIds 的节点及其连接边。")
    public String deleteNodes(
            @ToolParam(name = "nodeIds", description = "要删除的节点 ID 列表（1..64）", required = true) List<String> nodeIds
    ) {
        return invoke("deleteNodes", Map.of("nodeIds", nodeIds));
    }

    @Tool(name = "moveNodes", description = "将激活画布指定节点批量移动到各自的画布坐标 position。")
    public String moveNodes(
            @ToolParam(name = "moves", description = "移动项列表，每项为 {nodeId, position: {x, y}}", required = true) List<Map<String, Object>> moves
    ) {
        return invoke("moveNodes", Map.of("moves", moves));
    }

    @Tool(name = "renameNodes", description = "批量修改激活画布指定节点的显示名称。")
    public String renameNodes(
            @ToolParam(name = "renames", description = "重命名列表，每项为 {nodeId, label}", required = true) List<Map<String, Object>> renames
    ) {
        return invoke("renameNodes", Map.of("renames", renames));
    }

    @Tool(name = "connectNodes", description = "批量连接激活画布的输出端口 sourceHandle 和输入端口 targetHandle。")
    public String connectNodes(
            @ToolParam(name = "connections", description = "连接列表，每项为 {source, sourceHandle, target, targetHandle}", required = true) List<Map<String, Object>> connections
    ) {
        return invoke("connectNodes", Map.of("connections", connections));
    }

    @Tool(name = "deleteEdges", description = "从激活画布批量删除指定 edgeIds 的连线。")
    public String deleteEdges(
            @ToolParam(name = "edgeIds", description = "要删除的连线 ID 列表（1..64）", required = true) List<String> edgeIds
    ) {
        return invoke("deleteEdges", Map.of("edgeIds", edgeIds));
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

    @Tool(name = "nodeTools", description = "调用激活画布节点注册的 node:functionName。先通过 getNodeTools 读取该节点实际函数的完整 parameters，再按 schema 填写 args。")
    public String nodeTools(
            @ToolParam(name = "nodeId", description = "目标节点 ID", required = true) String nodeId,
            @ToolParam(name = "name", description = "节点函数全名，格式为 node:<functionName>", required = true) String name,
            @ToolParam(name = "args", description = "按该函数 schema 构造的参数对象", required = true) Map<String, Object> args
    ) {
        if (name == null || !NODE_TOOL_NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("name 必须符合 node:<lowerCamelCase> 格式");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("nodeId", nodeId);
        payload.put("name", name);
        payload.put("args", args == null ? Map.of() : args);
        return invoke("nodeTools", payload);
    }

    private String invoke(String operationName, Map<String, Object> args) {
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
