package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.toonflow.server.service.asset.CanvasPlacementService.Source;
import com.toonflow.server.service.settings.AssetSearchScope;
import com.toonflow.server.service.settings.AssetSearchScope.Range;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public record CanvasPlacementToolkit(AgentToolContext context, WorkspaceFileService files, AssistantAssetSearch search,
                                     CanvasPlacementService placements, ObjectMapper mapper) {
    @Tool(name = "placeCanvasMedia", description = """
            放入发送时的当前画布，不生成。用户指明库中媒体和画布时不传参数，服务端从原话核对来源、名称及目标。
            助手自行选材时传 searchLibraryAssets 返回的 assetId 和 version，由用户确认分享。仅查询时禁止调用。
            """)
    public Map<String, Object> place(
            @ToolParam(name = "assetId", description = "助手建议的库中媒体 ID", required = false) String assetId,
            @ToolParam(name = "version", description = "建议素材的版本", required = false) Long version) throws IOException {
        if (context.readOnly() || context.initialCanvasId() == null) throw new IllegalStateException("请打开可写画布");
        var policy = context.policy();
        policy.requireActive();
        var intent = policy.placement();
        var command = intent.resolve(context.initialCanvasId());
        var sources = resolve(command, assetId, version);
        var file = CanvasSnapshot.read(context, files, search, mapper, List.of());
        String target = null;
        if (command != null && command.target() != null) {
            for (var node : mapper.readTree(file.text()).path("nodes")) {
                if (command.target().equals(node.at("/data/label").asText())) {
                    if (target != null) throw new IllegalStateException("请明确目标节点");
                    target = node.path("id").asText();
                }
            }
            if (target == null) throw new IllegalStateException("目标节点已变化，请重新选择");
        }
        policy.checkConnection();
        var request = new CanvasPlacementService.Request(context.projectId(), context.initialCanvasId(), false,
                file.fileId(), file.revision(), UUID.randomUUID().toString(), sources, target, null);
        var plan = placements.prepare(context.userId(), request);
        if (command == null && !approve(plan)) return Map.of("ok", false, "cancelled", true);
        policy.checkConnection();
        search.requireCanvas(context.searchTask());
        if (!sources.equals(resolve(command, assetId, version))) throw new IllegalStateException("素材已变化，请重新选择");
        if (command != null) intent.claim();
        var result = placements.commit(context.userId(),
                new CanvasPlacementService.Confirmation(UUID.fromString(plan.token()), true));
        var revision = context.canvasSession().call("canvasCommitted",
                Map.of("expected", file.revision(), "committed", result.revision()));
        if (!result.revision().equals(revision)) throw new IllegalStateException("画布已保存，请核对最新版本");
        return Map.of("ok", true, "nodeIds", result.nodeIds(), "revision", revision);
    }

    private List<Source> resolve(PlacementIntent.Command command, String id, Long version) {
        if (command == null) {
            if (id == null || id.isBlank() || version == null || version < 1) {
                throw new IllegalArgumentException("请指明素材和目标画布，或提交候选让本人确认");
            }
            search.requireItem(context.searchTask(), id);
            return List.of(new Source(id, version));
        }
        var sources = new ArrayList<Source>();
        for (String name : command.names()) sources.add(named(command, name));
        if ((id != null || version != null) && (sources.size() != 1 || !sources.getFirst().id().equals(id)
                || !Long.valueOf(sources.getFirst().version()).equals(version))) {
            throw new IllegalArgumentException("候选与本人指定的媒体不符");
        }
        return List.copyOf(sources);
    }

    private Source named(PlacementIntent.Command command, String name) {
        // 本人点名来源只允许本次按原名核对，不能把这个许可传给普通搜索或其他工具。
        var task = context.searchTask();
        var scopes = command.scope() == null ? List.of("saved", "uploads", "history") : List.of(command.scope());
        Source found = null;
        for (String scope : scopes) {
            var grant = new AssetSearchScope(false, scope.equals("history") ? Range.ALL : Range.ASK,
                    scope.equals("uploads") ? Range.ALL : Range.ASK, scope.equals("saved"));
            var exact = new AssistantAssetSearch.Task(task.user(), task.project(), task.path(), task.fileId(),
                    command.scope() == null ? task.grant() : task.grant().extend(grant));
            var matches = search.named(exact, scope, name, command.type());
            for (var match : matches) {
                if (found != null) throw new IllegalStateException("存在同名素材，请本人明确选择后再放入");
                found = new Source(match.assetId(), match.version());
            }
        }
        if (found == null) throw new IllegalStateException("未找到唯一可用的指定素材，请核对来源和名称");
        return found;
    }

    private boolean approve(CanvasPlacementService.Plan plan) {
        if (context.questionSession() == null) throw new IllegalStateException("需本人确认分享");
        var question = new QuestionRequest("确认分享媒体到画布",
                "将「" + String.join("、", plan.names()) + "」的独立副本放入「" + plan.projectName()
                        + " / " + plan.path() + "」。项目全体成员可见，当前成员为" + String.join("、", plan.members())
                        + "。原件保持不变。", List.of("确认分享并添加", "取消"), null);
        var answer = context.questionSession().ask(context.activeToolCallIdSupplier().get(), question);
        return answer != null && !Boolean.TRUE.equals(answer.skipped()) && "确认分享并添加".equals(answer.answer());
    }
}
