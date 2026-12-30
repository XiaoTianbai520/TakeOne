package com.toonflow.server.agent.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.toonflow.server.agent.bridge.BridgeModels.QuestionRequest;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.asset.CanvasPlacementService;
import com.toonflow.server.service.asset.AssistantAssetSearch.Candidate;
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
        var file = CanvasSnapshot.read(context, files, search, mapper, List.of());
        String target = null;
        if (command.target() != null) {
            for (var node : mapper.readTree(file.text()).path("nodes")) {
                if (command.target().equals(node.at("/data/label").asText())) {
                    if (target != null) throw new IllegalStateException("请明确目标节点");
                    target = node.path("id").asText();
                }
            }
            if (target == null) throw new IllegalStateException("目标节点已变化，请重新选择");
        }
        var selected = resolve(command, assetId, version);
        if (selected.isEmpty()) return Map.of("ok", false, "cancelled", true);
        var sources = selected.stream().map(Candidate::source).toList();
        policy.checkConnection();
        var request = new CanvasPlacementService.Request(context.projectId(), context.initialCanvasId(), false,
                file.fileId(), file.revision(), UUID.randomUUID().toString(), sources, target, null);
        var plan = placements.prepare(context.userId(), request);
        if (command.proposal()) {
            intent.claim();
            if (!approve(plan, selected.getFirst(), command.target())) return Map.of("ok", false, "cancelled", true);
        }
        policy.checkConnection();
        search.requireCanvas(context.searchTask());
        for (int i = 0; i < selected.size(); i++) {
            String name = command.proposal() ? null : command.names().get(i);
            var current = search.candidates(context.searchTask(), command.scope(), name, command.type(), assetId);
            if (!current.contains(selected.get(i))) throw new IllegalStateException("素材已变化，请重新选择");
        }
        if (!command.proposal()) intent.claim();
        var result = placements.commit(context.userId(),
                new CanvasPlacementService.Confirmation(UUID.fromString(plan.token()), true));
        var revision = context.canvasSession().call("canvasCommitted",
                Map.of("expected", file.revision(), "committed", result.revision()));
        if (!result.revision().equals(revision)) throw new IllegalStateException("画布已保存，请核对最新版本");
        return Map.of("ok", true, "nodeIds", result.nodeIds(), "revision", revision);
    }

    private List<Candidate> resolve(PlacementIntent.Command command, String id, Long version) {
        var task = context.searchTask();
        if (command.proposal()) {
            if (id == null || id.isBlank() || version == null || version < 1) {
                throw new IllegalArgumentException("请提交候选让本人确认");
            }
            var items = search.candidates(task, command.scope(), null, command.type(), id);
            if (items.size() != 1 || items.getFirst().source().version() != version) {
                throw new IllegalStateException("候选已变化或不在本次选材范围内");
            }
            return items;
        }
        var selected = new ArrayList<Candidate>();
        for (String name : command.names()) {
            var matches = search.candidates(task, command.scope(), name, command.type(), null);
            if (matches.isEmpty()) throw new IllegalStateException("未找到指定素材，请核对来源和名称");
            var item = matches.size() == 1 ? matches.getFirst() : clarify(matches, command.target());
            if (item == null) return List.of();
            selected.add(item);
        }
        var first = selected.getFirst().source();
        if ((id != null || version != null) && (selected.size() != 1 || !first.id().equals(id)
                || !Long.valueOf(first.version()).equals(version))) {
            throw new IllegalArgumentException("候选与本人指定的媒体不符");
        }
        return selected;
    }

    private Candidate clarify(List<Candidate> matches, String target) {
        var options = matches.stream().map(Candidate::description).toList();
        if (options.size() > 10 || options.stream().distinct().count() != options.size()) {
            throw new IllegalStateException("同名素材无法区分，请在素材库中选择");
        }
        var choices = new ArrayList<>(options);
        choices.add("取消");
        String answer = ask(new QuestionRequest("选择同名素材",
                "请选择要放入「" + context.initialCanvasId() + "」" + destination(target) + "的素材，选定后项目成员可见。",
                choices, null));
        int index = options.indexOf(answer);
        return index < 0 ? null : matches.get(index);
    }

    private String destination(String target) {
        return target == null ? "" : "的「" + target + "」节点（替换当前结果）";
    }

    private boolean approve(CanvasPlacementService.Plan plan, Candidate item, String target) {
        var question = new QuestionRequest("确认分享媒体到画布",
                "将「" + item.description() + "」的独立副本放入「" + plan.projectName() + " / " + plan.path()
                        + "」" + destination(target) + "。项目全体成员可见，当前成员为" + String.join("、", plan.members())
                        + "。原件保持不变。", List.of("确认分享并添加", "取消"), null);
        return "确认分享并添加".equals(ask(question));
    }

    private String ask(QuestionRequest question) {
        if (context.questionSession() == null) throw new IllegalStateException("需本人明确选择后再分享");
        var answer = context.questionSession().ask(context.activeToolCallIdSupplier().get(), question);
        return answer == null || Boolean.TRUE.equals(answer.skipped()) ? "" : answer.answer();
    }
}
