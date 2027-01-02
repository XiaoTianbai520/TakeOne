package com.toonflow.server.media.service;

import static com.toonflow.server.media.service.GenerationRequestStore.conflict;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.entity.MediaGenerationTask;
import com.toonflow.server.media.service.GenerationRequestStore.Row;
import com.toonflow.server.media.service.MediaTaskService.AgentRequest;
import com.toonflow.server.media.service.MediaTaskService.CanvasTarget;
import com.toonflow.server.service.workspace.ProjectAccess;
import com.toonflow.server.service.workspacefile.CanvasInput;
import com.toonflow.server.service.workspacefile.CanvasMedia;
import com.toonflow.server.service.workspacefile.CanvasMentions;
import com.toonflow.server.service.workspacefile.TextSource.Canvas;
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.service.workspacefile.WorkspaceFileService.LockedCanvas;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** 画布请求先持久登记，再在独立事务中受理。轮询和超时核对绝不提交任务。 */
@Service
public class GenerationRequests {
    public record View(String requestId, long projectId, String fileId, String nodeId, String canvasRevision,
                       int attempt, String state, @com.fasterxml.jackson.annotation.JsonInclude(
                       com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String taskId) {}
    private record Work(Row row, ObjectNode payload) {}
    private final GenerationRequestStore store;
    private final WorkspaceFileService files;
    private final CanvasMedia media;
    private final MediaTaskService tasks;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final java.util.concurrent.ScheduledExecutorService heartbeat =
            Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().factory());

    GenerationRequests(GenerationRequestStore store, WorkspaceFileService files, CanvasMedia media,
                       MediaTaskService tasks, ObjectMapper json, org.springframework.transaction.PlatformTransactionManager manager) {
        this.store = store;
        this.files = files;
        this.media = media;
        this.tasks = tasks;
        this.json = json;
        this.tx = new TransactionTemplate(manager);
    }

    @PreDestroy
    void close() { heartbeat.shutdownNow(); }

    private static String key(String key) {
        if (key == null || !key.matches("[A-Za-z0-9_.:-]{1,128}")) throw CanvasInput.invalid();
        return key;
    }

    private static String version(JsonNode ref) {
        String value = ref.path("revision").textValue();
        if (value == null || !value.matches("[1-9][0-9]{0,17}")) throw CanvasInput.invalid();
        return value;
    }

    private Row owned(ProjectAccess access, String id) {
        Row row = store.find(access.userId(),key(id),false);
        if (row == null || row.project() != access.projectId())
            throw new BusinessException(404,"未找到生成请求",Map.of("code","NOT_FOUND"));
        return row;
    }

    public View status(ProjectAccess access, String id) {
        Row r = owned(access,id);
        var state = (r.state().equals("submitting") && !r.active() || r.state().equals("retryable") && r.expired())
                ? "checking" : r.state();
        return new View(r.key(),r.project(),r.file(),r.node(),r.revision(),r.attempt(),state,r.task());
    }

    public View submit(ProjectAccess access, JsonNode body) {
        String id = key(body.path("idempotencyKey").textValue());
        String type = body.path("mediaType").asText();
        MediaTaskService.validateTypeAndModel(type,body);
        String initial = GenerationContent.digest(body);
        var ref = body.path("canvasInput");
        String node = ref.path("nodeId").textValue();
        if (node == null || node.isBlank()) throw CanvasInput.invalid();
        var target = new Canvas(access.projectId(),ref.path("path").textValue(),ref.path("fileId").textValue(),version(ref));
        long owner = access.userId();
        var previous = store.find(owner,id,false);
        if (previous != null) return replay(access,id,initial,previous);
        List<Work> work;
        try {
            work = register(owner,target,List.of(new AgentRequest(type,body,id,
                    new CanvasTarget(target.path(),target.fileId(),Long.parseLong(target.revision()),node))),null);
        } catch (BusinessException failure) {
            var concurrent = store.find(owner,id,false);
            if (concurrent != null) return replay(access,id,initial,concurrent);
            throw failure;
        }
        execute(work,false,() -> {},revisionId -> {});
        return status(access,id);
    }

    private View replay(ProjectAccess access,String id,String digest,Row row) {
        if (row.project()!=access.projectId() || !digest.equals(row.initial()))
            throw GenerationRequestStore.keyConflict();
        return status(access,id);
    }

    UUID agent(long user,long project,List<AgentRequest> batch,Runnable verify,java.util.function.Consumer<String> registered) {
        verify.run();
        var ref = batch.getFirst().target();
        var target = new Canvas(project,ref.path(),ref.fileId(),Long.toString(ref.revision()));
        var work = register(user,target,batch,UUID.randomUUID());
        execute(work,true,verify,registered);
        return work.getFirst().row().batch();
    }

    void requireActive(long owner) {
        if (!store.active(owner)) throw new BusinessException(403, "账号已停用", null);
    }

    boolean confirmed(MediaGenerationTask task) {
        return store.confirmed(task.getUserId(), task.getId());
    }

    public List<GenerationPlan.Item> plans(ProjectAccess access, String fileId) {
        return store.plans(access.userId(), access.projectId(), fileId);
    }

    public List<GenerationPlan.Item> fixedStatus(ProjectAccess access, String file, UUID id) {
        return store.plans(access.userId(), access.projectId(), file, id);
    }

    /** 节点集合只来自原编排回执。服务端从同一份已保存的画布重新构建输入。 */
    public List<GenerationPlan.Item> startFixed(ProjectAccess access, Canvas canvas, UUID id, List<String> ids)
            throws IOException {
        long owner = access.userId();
        long project = access.projectId();
        if (canvas.projectId() != project || ids.isEmpty() || ids.size() > 192) throw CanvasInput.invalid();
        var accepted = fixedStatus(access, canvas.fileId(), id);
        if (!accepted.isEmpty()) return accepted;
        var snapshot = files.readSnapshot(project, canvas.path(), null, owner, canvas.fileId(), canvas.revision());
        var nodes = CanvasMentions.validate(CanvasMedia.requireDocument(json.readTree(snapshot.text())));
        var requests = new ArrayList<AgentRequest>();
        try {
            var links = GenerationPlan.dependencies(nodes, ids);
            for (var node : ids) {
                var target = nodes.get(node);
                var data = target.path("data");
                String type = CanvasMentions.outputOf(target);
                if (data.has("generation")) throw new BusinessException(409,
                        "「" + CanvasMedia.label(target) + "」已有任务，请先核对进度", null);
                String key = "board." + id + "." + requests.size();
                var body = payload(canvas, node, type, key, data);
                if (body == null) throw new BusinessException(400,
                        "请检查「" + CanvasMedia.label(target) + "」的模型与提示词", null);
                MediaTaskService.validateTypeAndModel(type, body);
                if (links.get(node).isEmpty()) {
                    var preview = tasks.preview(owner, project, type, body);
                    preview.requireReady();
                    body.setAll(preview.fields());
                } else {
                    String version = tasks.modelRevision(owner, type, body);
                    body.put("revision", version);
                    body.put("planDigest", GenerationPlan.deferredDigest(files, owner, project, nodes,
                            node, links.get(node), version));
                }
                requests.add(new AgentRequest(type, body, key, new CanvasTarget(canvas.path(), canvas.fileId(),
                        Long.parseLong(canvas.revision()), node)));
            }
            var work = register(owner, canvas, requests, id);
            execute(work, true, () -> requireActive(owner), revision -> {});
        } catch (IllegalArgumentException invalid) {
            throw new BusinessException(400, invalid.getMessage(), null);
        } catch (BusinessException conflict) {
            var concurrent = fixedStatus(access, canvas.fileId(), id);
            if (!concurrent.isEmpty()) return concurrent;
            throw conflict;
        }
        return fixedStatus(access, canvas.fileId(), id);
    }

    public void cancelRemaining(ProjectAccess access, String fileId, UUID planId) {
        tx.executeWithoutResult(status -> {
            var plan = store.plan(access.userId(),access.projectId(),fileId,planId);
            if (plan.isEmpty()) throw new BusinessException(404,"未找到生成计划",null);
            var locked = files.lockGeneration(plan.getFirst().canvas(null),access.userId());
            boolean changed = false;
            for (var seen : plan) {
                var row = store.find(access.userId(),seen.key(),true);
                if ("waiting".equals(row.state())) {
                    changed |= finishWithoutTask(locked,row,"cancelled");
                } else if (row.task()!=null) {
                    tasks.cancelPendingPlanItem(access.userId(),row.task());
                }
            }
            if (changed) files.saveGeneration(locked,access.userId());
        });
    }

    boolean finishWithoutTask(LockedCanvas canvas, Row row, String reason) {
        boolean attached = bound(canvas,row);
        if (attached) {
            var data = (ObjectNode) CanvasMentions.validate(canvas.document()).get(row.node()).get("data");
            data.remove("generation");
        }
        store.finishWaiting(row,null,reason);
        return attached;
    }

    private List<Work> register(long owner,Canvas target,List<AgentRequest> batch,UUID group) {
        boolean agent = group != null;
        return tx.execute(ignored -> {
            var locked = files.lockGeneration(target,owner);
            var nodes = CanvasMentions.validate(locked.document());
            var links = GenerationPlan.dependencies(nodes,batch.stream().map(r -> r.target().nodeId()).toList());
            var inputs = new ArrayList<String>();
            for (String id : batch.stream().map(AgentRequest::key).sorted().toList()) {
                store.reserve(owner,key(id));
                if (store.hasTask(owner,id)) throw GenerationRequestStore.keyConflict();
            }
            for (var request : batch) {
                var ref = request.target();
                if (!target.fileId().equals(ref.fileId()) || !target.path().equals(ref.path())
                        || ref.revision()!=Long.parseLong(target.revision())) throw conflict();
                var node = nodes.get(ref.nodeId());
                if (node == null) throw conflict();
                if (agent && !links.get(ref.nodeId()).isEmpty()) {
                    if (!request.payload().path("planDigest").isTextual()) throw conflict();
                    inputs.add(request.payload().get("planDigest").textValue());
                } else {
                    var input = CanvasInput.resolve(files,json,owner,target.projectId(),request.type(),request.payload());
                    var preview = tasks.preview(owner,target.projectId(),request.type(),request.payload(),input);
                    preview.verify(request.payload());
                    inputs.add(GenerationContent.fingerprint(input,preview));
                }
                var data = (ObjectNode)node.get("data");
                if (data.has("generation")) {
                    try {
                        if (!tasks.canRetry(owner,target.projectId(),target.path(),target.fileId(),ref.nodeId())) throw conflict();
                    } catch (IOException e) { throw conflict(); }
                }
                data.putObject("generation").put("owner",owner).put("key",key(request.key()));
            }
            var revision = files.saveGeneration(locked,owner);
            var work = new ArrayList<Work>();
            for (var request : batch) {
                var node = request.target().nodeId();
                var row = store.insert(owner,request.key(),target,node,request.type(),media.markerId(target.fileId(),node),
                        group,GenerationContent.digest(request.payload()),inputs.get(work.size()),
                        GenerationContent.settings(nodes.get(node)),links.get(node));
                ObjectNode payload = request.payload().deepCopy();
                payload.withObjectProperty("canvasInput").put("revision",revision);
                work.add(new Work(row,payload));
            }
            return work;
        });
    }

    private void execute(List<Work> work,boolean agent,Runnable verify,java.util.function.Consumer<String> registered) {
        var first = work.getFirst().row();
        var heartbeatTask = heartbeat.scheduleAtFixedRate(() -> {
            try { store.renew(first); }
            catch (RuntimeException failure) {
                LoggerFactory.getLogger(getClass()).warn("生成请求暂时无法续期，将重新核对有效期");
            }
        },20,20,TimeUnit.SECONDS);
        try {
            registered.accept(first.revision());
            tx.executeWithoutResult(ignored -> {
                verify.run();
                if (agent) requireActive(first.owner());
                var locked = files.lockGeneration(first.canvas(first.revision()),first.owner());
                var requests = new ArrayList<AgentRequest>();
                var nodes = CanvasMentions.validate(locked.document());
                var ready = new ArrayList<Row>();
                for (var item : work) {
                    var r = item.row();
                    if (!bound(locked,r) || !settingsMatch(locked,r)) throw conflict();
                    if (agent && !r.dependencies().isEmpty()) {
                        String revision = tasks.modelRevision(r.owner(),r.type(),item.payload());
                        if (!r.input().equals(GenerationPlan.deferredDigest(files,r.owner(),r.project(),
                                nodes,r.node(),r.dependencies(),revision))) throw conflict();
                        store.waitFor(r);
                        continue;
                    }
                    ready.add(r);
                    var input = CanvasInput.resolve(files,json,r.owner(),r.project(),r.type(),item.payload());
                    var preview = tasks.preview(r.owner(),r.project(),r.type(),item.payload(),input);
                    if (!r.input().equals(GenerationContent.fingerprint(input,preview))) throw conflict();
                    requests.add(new AgentRequest(r.type(),item.payload(),r.key(),
                            new CanvasTarget(r.path(),r.file(),Long.parseLong(r.revision()),r.node())));
                }
                var result = tasks.submitRegistered(first.owner(),first.project(),requests,agent,verify);
                for (int i=0;i<ready.size();i++) store.accept(ready.get(i),result.get(i).getId());
                if (agent) store.confirm(first);
            });
        } catch (RuntimeException failure) {
            boolean interrupted = Thread.interrupted();
            boolean stopped = agent && interrupted;
            if (agent && !stopped) {
                try { verify.run(); }
                catch (RuntimeException cancelled) { stopped = true; }
            }
            for (var item : work) {
                try { inspect(item.row(),true,stopped); }
                catch (RuntimeException error) {
                    failure.addSuppressed(error);
                    try { store.postponeStopped(item.row(),stopped); }
                    catch (RuntimeException unavailable) { failure.addSuppressed(unavailable); }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            throw failure;
        } finally { heartbeatTask.cancel(false); }
    }

    boolean bound(LockedCanvas locked, Row row) {
        var node = CanvasMentions.validate(locked.document()).get(row.node());
        return node != null && row.type().equals(CanvasMentions.outputOf(node))
                && row.owner()==node.at("/data/generation/owner").asLong()
                && row.key().equals(node.at("/data/generation/key").textValue())
                && row.marker().equals(media.markerId(row.file(),row.node()));
    }

    boolean settingsMatch(LockedCanvas locked, Row row) {
        var node = CanvasMentions.validate(locked.document()).get(row.node());
        return row.settings().equals(GenerationContent.settings(node));
    }

    private ObjectNode rebuild(Row row, LockedCanvas locked) {
        if (!settingsMatch(locked,row)) return null;
        var body = draft(row,locked);
        if (body == null) return null;
        var target = locked.identity();
        var input = CanvasInput.expand(files,row.owner(),row.project(),row.file(),target.revision(),
                locked.document(),row.node(),row.type());
        var preview = tasks.preview(row.owner(),row.project(),row.type(),body,input);
        if (!row.input().equals(GenerationContent.fingerprint(input,preview))) return null;
        media.verifySources(row.file(),input.sources());
        for (var group : List.of(preview.images(),preview.videos(),preview.audios())) {
            for (var ref : group) {
                var file = ref.file();
                media.resolve(row.project(),row.file(),ref.sourceId(),file.resultId(),file.version());
            }
        }
        return body.setAll(preview.fields());
    }

    ObjectNode draft(Row row, LockedCanvas locked) {
        var target = locked.identity();
        var node = CanvasMentions.validate(locked.document()).get(row.node());
        return payload(target, row.node(), row.type(), row.key(), node.get("data"));
    }

    private ObjectNode payload(Canvas target, String node, String type, String key, JsonNode data) {
        ObjectNode body = json.createObjectNode().put("projectId", target.projectId()).put("mediaType", type)
                .put("idempotencyKey", key);
        body.set("providerId",data.path("providerId"));
        body.set("modelId",data.path("modelId"));
        if (data.path("parameters").isObject()) body.setAll((ObjectNode)data.get("parameters"));
        body.putObject("canvasInput").put("path",target.path()).put("fileId",target.fileId())
                .put("revision",target.revision()).put("nodeId",node);
        if (!data.has("providerId") || data.path("prompt").asText().isBlank()) return null;
        return body;
    }

    public View retry(ProjectAccess access,String id,JsonNode body) {
        if (!Set.of("projectId","path","fileId","revision","nodeId","attempt").equals(
                body.properties().stream().map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()))
                || !body.path("attempt").isIntegralNumber() || !body.get("attempt").canConvertToInt()
                || body.get("attempt").intValue()<1) throw CanvasInput.invalid();
        Row seen = owned(access,id);
        if (!seen.node().equals(body.path("nodeId").textValue()) || !seen.path().equals(body.path("path").textValue())
                || !seen.file().equals(body.path("fileId").textValue())) throw conflict();
        var revision = version(body);
        if (seen.finished()) return status(access,id);
        Work work;
        try {
            work = tx.execute(ignored -> prepareRetry(seen,revision,body.get("attempt").intValue()));
        } catch (CannotCheck unavailable) {
            store.postpone(seen);
            return status(access,id);
        }
        if (work!=null) execute(List.of(work),false,() -> {},revisionId -> {});
        return status(access,id);
    }

    private static final class CannotCheck extends RuntimeException {
        CannotCheck(RuntimeException cause) { super(cause); }
    }

    private Work prepareRetry(Row seen, String revision, int expectedAttempt) {
        String id = seen.key();
        var locked = files.lockGeneration(seen.canvas(null),seen.owner());
        var row = store.find(seen.owner(),id,true);
        if (!"retryable".equals(row.state()) || row.attempt()!=expectedAttempt) return null;
        if (!revision.equals(locked.identity().revision()) || store.hasTask(seen.owner(),id)) throw conflict();
        if (!bound(locked,row) || row.expired()) {
            clear(locked,row,row.owner());
            return null;
        }
        ObjectNode payload;
        try { payload = rebuild(row,locked); }
        catch (BusinessException unavailable) { throw new CannotCheck(unavailable); }
        if (payload == null) {
            clear(locked,row,row.owner());
            return null;
        }
        return new Work(store.rotate(row),payload);
    }

    private void clear(LockedCanvas locked,Row row,long writer) {
        if (bound(locked,row)) {
            var node = CanvasMentions.validate(locked.document()).get(row.node());
            ((ObjectNode) node.get("data")).remove("generation");
            files.saveGeneration(locked,writer);
        }
        store.finishInspection(row,row.expired() ? "expired" : "invalidated");
    }

    private void inspect(Row seen,boolean stopped,boolean discard) {
        tx.executeWithoutResult(ignored -> {
            long writer = store.inspectionWriter(seen);
            var locked = files.lockGeneration(seen.canvas(null),writer);
            var row = store.find(seen.owner(),seen.key(),true);
            if (row.finished() || "waiting".equals(row.state()) || row.attempt()!=seen.attempt() || !row.marker().equals(seen.marker())
                    || row.active() && !stopped) return;
            // 已受理关联和任务原子提交。出现孤立任务时停止清理，避免重复派发。
            if (store.hasTask(row.owner(),row.key())) throw conflict();
            // 下游缺少本批作品，受理失败后不能降级成允许单独重试的普通请求。
            if (discard || !row.dependencies().isEmpty() || row.discarded() || writer!=row.owner() || row.expired() || !bound(locked,row) || rebuild(row,locked)==null) {
                clear(locked,row,writer);
            } else store.finishInspection(row,"retryable");
        });
    }

    @Scheduled(fixedDelay=5000,initialDelay=5000)
    public void reconcile() {
        for (var row : store.due()) {
            try { inspect(row,false,false); }
            catch (RuntimeException unavailable) {
                store.postpone(row);
                LoggerFactory.getLogger(getClass()).debug("生成请求暂时无法核对，稍后重查");
            }
        }
    }
}
