package com.toonflow.server.media.service;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.GenerationRequestStore.Dependency;
import com.toonflow.server.media.service.GenerationRequestStore.Row;
import com.toonflow.server.media.service.MediaTaskService.AgentRequest;
import com.toonflow.server.media.service.MediaTaskService.CanvasTarget;
import com.toonflow.server.service.workspacefile.CanvasConnections;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import java.util.List;
import java.util.Set;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 仅推进已经确认、尚未创建媒体任务的节点。无浏览器或助手回调。 */
@Service
class PlanRunner {
    private static final Set<String> ENDED = Set.of("completed", "failed", "skipped", "cancelled");
    private final GenerationRequestStore store;
    private final WorkspaceFileService files;
    private final GenerationRequests requests;
    private final MediaTaskService tasks;
    private final TransactionTemplate tx;

    PlanRunner(GenerationRequestStore store, WorkspaceFileService files, GenerationRequests requests,
               MediaTaskService tasks, PlatformTransactionManager manager) {
        this.store = store;
        this.files = files;
        this.requests = requests;
        this.tasks = tasks;
        tx = new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelay=1000,initialDelay=1000)
    public void advance() {
        store.closeRemovedCanvases();
        for (var row : store.waiting()) {
            try {
                var sources = store.dependencies(row);
                if (sources.stream().anyMatch(d -> ENDED.contains(d.state()) && !"completed".equals(d.state()))) {
                    skip(row, "上游任务未成功");
                    continue;
                }
                if (sources.stream().anyMatch(d -> !ENDED.contains(d.state()))) {
                    store.delay(row);
                    continue;
                }
                try {
                    tx.executeWithoutResult(status -> submit(row));
                } catch (BusinessException | IllegalArgumentException changed) {
                    // 暂时读不到存储时仅重查，不能把已确认的输入当成已失效。
                    if (changed instanceof BusinessException ex && ex.getStatus() >= 500) throw ex;
                    // 提交事务已整体回滚，不能在一个标记为回滚的事务中清理。
                    skip(row, "输入、权限或模型已变化，请核对后重新生成");
                }
            } catch (RuntimeException unavailable) {
                store.delay(row);
                LoggerFactory.getLogger(getClass()).warn("生成计划暂时无法核对，将稍后检查");
            }
        }
    }

    private void submit(Row seen) {
        requests.requireActive(seen.owner());
        var canvas = files.lockGeneration(seen.canvas(null),seen.owner());
        var row = store.find(seen.owner(),seen.key(),true);
        if (!"waiting".equals(row.state())) return;
        if (!requests.bound(canvas,row) || !requests.settingsMatch(canvas,row)) throw GenerationRequestStore.conflict();
        var nodes = CanvasMentions.validate(canvas.document());
        var sources = store.dependencies(row);
        if (sources.isEmpty()) throw GenerationRequestStore.conflict();
        for (var source : sources) {
            var upstream = nodes.get(source.node());
            if (!"completed".equals(source.state()) || upstream == null) throw GenerationRequestStore.conflict();
            // 不允许用旧作品、人工替换的结果或同名重建节点代替本批上游。
            var value = CanvasConnections.selected(upstream, CanvasMentions.outputOf(upstream));
            if (source.resultId()==null || !source.resultId().equals(value.path("resultId").asText())
                    || !value.path("version").asText().equals(source.version())) throw GenerationRequestStore.conflict();
        }
        var body = requests.draft(row,canvas);
        if (body == null) throw GenerationRequestStore.conflict();
        String version = tasks.modelRevision(row.owner(),row.type(),body);
        var dependencies = sources.stream().map(Dependency::node).toList();
        if (!row.input().equals(GenerationPlan.deferredDigest(files,row.owner(),row.project(),
                nodes,row.node(),dependencies,version))) throw GenerationRequestStore.conflict();
        var revision = canvas.identity().revision();
        var input = CanvasInput.expand(files,row.owner(),row.project(),row.file(),revision,canvas.document(),
                row.node(),row.type());
        var preview = tasks.preview(row.owner(),row.project(),row.type(),body,input);
        preview.requireReady();
        if (!version.equals(preview.fields().path("revision").textValue())) throw GenerationRequestStore.conflict();
        var request = new AgentRequest(row.type(),body.setAll(preview.fields()),row.key(),
                new CanvasTarget(row.path(),row.file(),Long.parseLong(revision),row.node()));
        var created = tasks.submitRegistered(row.owner(),row.project(),List.of(request),true,
                () -> requests.requireActive(row.owner()));
        store.finishWaiting(row,created.getFirst().getId(),null);
    }

    private void skip(Row seen,String reason) {
        tx.executeWithoutResult(status -> {
            long writer = store.inspectionWriter(seen);
            var canvas = files.lockGeneration(seen.canvas(null),writer);
            var row = store.find(seen.owner(),seen.key(),true);
            if (!"waiting".equals(row.state())) return;
            if (requests.finishWithoutTask(canvas,row,reason)) files.saveGeneration(canvas,writer);
        });
    }
}
