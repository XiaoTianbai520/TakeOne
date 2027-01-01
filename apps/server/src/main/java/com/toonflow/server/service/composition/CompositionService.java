package com.toonflow.server.service.composition;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssetMediaProbe;
import com.toonflow.server.service.composition.CompositionMediaTools.CommandOutcome;
import com.toonflow.server.service.composition.CompositionMediaTools.MediaInfo;
import com.toonflow.server.service.composition.CompositionModels.CanvasVersion;
import com.toonflow.server.service.composition.CompositionModels.JobView;
import com.toonflow.server.service.composition.CompositionModels.Output;
import com.toonflow.server.service.composition.CompositionModels.Result;
import com.toonflow.server.service.composition.CompositionModels.Spec;
import com.toonflow.server.service.composition.CompositionRepository.ComposedAssetRow;
import com.toonflow.server.service.composition.CompositionRepository.InputRow;
import com.toonflow.server.service.composition.CompositionRepository.JobRow;
import com.toonflow.server.service.ffmpeg.FfmpegExecuteService;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.service.workspace.ProjectAccessService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageExceptions.StorageObjectNotFoundException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #38 成片合成与回放：异步合成作业的提交（权限 + 幂等）、执行（FFmpeg 临时目录 → 私有对象存储）、
 * 取消、失败清理与启动恢复。成片与画布视频节点同事务登记，共用不可变对象。
 *
 * <p>核心约束：</p>
 * <ul>
 *   <li>先验证项目成员，再逐项核对当前画布结果，作业只持有已授权的对象快照。</li>
 *   <li>FFmpeg 只在临时工作目录内读写；成片、缩略图、预览全部写入私有对象存储，失败/取消/回滚删除已写对象。</li>
 *   <li>作业终态与成片素材登记在同一数据库事务中条件切换（status='running'），不会覆盖既有成果。</li>
 * </ul>
 */
@Service
public class CompositionService {
    private static final Logger log = LoggerFactory.getLogger(CompositionService.class);

    private static final String STAGING_ROOT = "compositions/attempts/";
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private final CompositionProperties properties;
    private final CompositionRepository repository;
    private final CompositionMediaTools mediaTools;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final AssetMediaProbe probe;
    private final AssetLibraryService assetLibraryService;
    private final ProjectAccessService projectAccessService;
    private final ObjectStorage storage;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final CompositionInputGuard inputGuard;
    private final CompositionCanvas canvas;
    private final ExecutorService executor;
    private final Map<String, ActiveJob> activeJobs = new ConcurrentHashMap<>();

    public CompositionService(CompositionProperties properties, CompositionRepository repository,
            CompositionMediaTools mediaTools, FfmpegExecuteService ffmpegExecuteService,
            AssetLibraryService assetLibraryService,
            ProjectAccessService projectAccessService, ObjectStorage storage, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager, CompositionInputGuard inputGuard,
            CompositionCanvas canvas, AssetMediaProbe probe) {
        this.probe = probe;
        this.canvas = canvas;
        this.properties = properties;
        this.repository = repository;
        this.mediaTools = mediaTools;
        this.ffmpegExecuteService = ffmpegExecuteService;
        this.assetLibraryService = assetLibraryService;
        this.projectAccessService = projectAccessService;
        this.storage = storage;
        this.objectMapper = objectMapper;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.inputGuard = inputGuard;
        AtomicInteger counter = new AtomicInteger();
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "composition-worker-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        };
        this.executor = Executors.newFixedThreadPool(Math.max(1, properties.getMaxConcurrent()), factory);
    }

    // ------------------------------------------------------------------ 公共入口

    /** 提交合成（用户 REST 与助手工具共用）：同一用户 + 幂等键 + 同一请求体返回既有作业，不重复生成。 */
    public JobView submit(long userId, JsonNode body, String headerKey) {
        return submit(userId, body, headerKey, null, null, null);
    }

    public record AssistantCanvas(long user, long project, String path) {}

    public JobView submitForAssistant(AssistantCanvas task, JsonNode body, String key,
            Function<List<String>, CanvasVersion> prepare, Runnable requireExport) {
        return submit(task.user(), body, key, task, prepare, requireExport);
    }

    private JobView submit(long userId, JsonNode body, String headerKey, AssistantCanvas task,
            Function<List<String>, CanvasVersion> prepare, Runnable requireExport) {
        var parsed = CompositionRequestParser.parse(body, headerKey, properties, objectMapper);
        var target = parsed.spec().target();
        long project = target.projectId();
        authorizeProject(project, userId);
        CanvasVersion prepared;
        if (task != null) {
            if (project != task.project() || !target.canvasPath().equals(task.path())) {
                throw new BusinessException(403, "只能在当前画布中合成", Map.of("code", "CROSS_PROJECT_INPUT"));
            }
            // 命中原请求时不再等待浏览器或要求原画布版本仍是最新。等待期间不持有成员和幂等锁。
            var replay = transactionTemplate.execute(status -> lockAndFindRequest(userId, parsed, task, requireExport));
            if (replay != null) return buildView(replay, userId, true, task);
            prepared = prepare.apply(parsed.spec().clips().stream().map(CompositionModels.Clip::nodeId).toList());
        } else prepared = null;
        // 画幅由原始媒体的显示矩阵决定。预检期间释放事务锁，入队时重验授权、原键和全部结果版本。
        if ("first".equals(parsed.spec().aspectRatio())) {
            var first = transactionTemplate.execute(status -> {
                if (lockAndFindRequest(userId, parsed, task, requireExport) != null) return null;
                return canvas.lockAndRead(userId, parsed.spec()).getFirst();
            });
            if (first != null) {
                var info = probe.inspect("video", () -> storage.open(first.objectKey()));
                if (info == null) throw CompositionRequestParser.bad("无法读取首段画面，请检查源视频", "INVALID_MEDIA");
                if (info.output("first", properties.getMaxFirstLongEdge()) == null) {
                    throw CompositionRequestParser.bad("首段推算的成片长边超过 " + properties.getMaxFirstLongEdge()
                            + " 像素，请选择固定画幅", "INVALID_ASPECT_RATIO");
                }
            }
        }
        String jobId = UUID.randomUUID().toString();
        JobRow job = transactionTemplate.execute(status -> {
            var existing = lockAndFindRequest(userId, parsed, task, requireExport);
            if (existing != null) return existing;
            if (task != null && (prepared == null || !target.canvasFileId().equals(prepared.id())
                    || !target.canvasRevision().equals(prepared.revision()))) {
                throw new BusinessException(409, "画布已变更，请重新读取画布", Map.of("code", "FILE_VERSION_CONFLICT"));
            }
            var snapshot = canvas.lockAndRead(userId, parsed.spec());
            if (task != null) requireExport.run();
            var now = now();
            var created = new JobRow(jobId, project, userId, parsed.key(), parsed.hash(), "queued", null, null,
                    null, writeJson(new Snapshot(parsed.spec(), task != null)), null, now, null, null, now);
            if (repository.insertJob(created) != 1) {
                throw new BusinessException(409, "请检查导出请求", Map.of("code", "IDEMPOTENCY_CONFLICT"));
            }
            var rows = new ArrayList<InputRow>();
            long offset = 0;
            for (int i = 0; i < snapshot.size(); i++) {
                var source = snapshot.get(i);
                var clip = parsed.spec().clips().get(i);
                var history = repository.lockHistory(target.canvasFileId(), source.resultId(), project);
                rows.add(new InputRow(jobId, "video", i, history == null ? source.resultId() : history.id(),
                        "project", null, project, history == null ? "canvas" : history.origin(),
                        source.version(), source.objectKey(), offset, clip.durationMs(), null, clip.nodeId(),
                        target.canvasFileId(), now));
                offset += clip.durationMs();
            }
            repository.insertInputs(rows);
            return created;
        });
        if (!job.id().equals(jobId)) return buildView(job, userId, true, task);
        try {
            executor.submit(() -> execute(jobId));
        } catch (RejectedExecutionException exception) {
            int failed = markFailedAndRelease(jobId, "INTERNAL_ERROR", "合成服务暂不可用，请稍后重试");
            if (failed > 0) {
                inputGuard.cleanupEligibleObjects();
            }
        }
        return buildView(job, userId, false, task);
    }

    private JobRow lockAndFindRequest(long user, CompositionRequestParser.Parsed parsed,
                                      AssistantCanvas task, Runnable requireExport) {
        long project = parsed.spec().target().projectId();
        projectAccessService.authorizeCanvas(project, user);
        if (!repository.lockProject(project)) {
            throw new BusinessException(403, "无项目访问权限", Map.of("code", "ACCESS_DENIED"));
        }
        projectAccessService.lockMembership(project, user);
        repository.lockRequest(user, parsed.key());
        if (task != null) requireExport.run();
        var existing = repository.findJobByUserAndKey(user, parsed.key());
        if (existing == null) return null;
        if (existing.projectId() == project && existing.requestHash().equals(parsed.hash())) return existing;
        throw new BusinessException(409, "原键已用于不同请求，请核对后使用新键", Map.of("code", "IDEMPOTENCY_CONFLICT"));
    }

    /** 读取作业：仅项目成员可见；不可见/非成员统一 403，防跨作用域读取。 */
    public JobView getJob(long viewerUserId, String rawJobId) {
        JobRow job = requireJob(rawJobId);
        authorizeProject(job.projectId(), viewerUserId);
        return buildView(job, viewerUserId, false, null);
    }

    public JobView getForAssistant(AssistantCanvas task, String id) {
        var job = requireJob(id);
        authorizeProject(job.projectId(), task.user());
        return buildView(job, task.user(), false, task);
    }

    private void requireCurrentCanvas(JobRow job, AssistantCanvas task) {
        var target = readSpec(job.requestJson()).spec().target();
        if (job.projectId() != task.project() || !target.canvasPath().equals(task.path())
                || !canvas.matchesCurrentFile(task.user(), target)) {
            throw new BusinessException(404, "合成作业不存在", Map.of("code", "JOB_NOT_FOUND"));
        }
    }

    public JobView cancelForAssistant(AssistantCanvas task, String id) {
        var job = requireJob(id);
        authorizeProject(job.projectId(), task.user());
        requireCurrentCanvas(job, task);
        return cancelJob(job, task.user(), task);
    }

    /** 取消作业（幂等）：queued/running → cancelled，立即销毁运行中的 FFmpeg 进程并清理临时与暂存对象。 */
    public JobView cancel(long viewerUserId, String rawJobId) {
        JobRow job = requireJob(rawJobId);
        authorizeProject(job.projectId(), viewerUserId);
        return cancelJob(job, viewerUserId, null);
    }

    private JobView cancelJob(JobRow job, long viewerUserId, AssistantCanvas task) {
        if ("queued".equals(job.status()) || "running".equals(job.status())) {
            int updated = markCancelledAndRelease(job, viewerUserId);
            if (updated > 0) {
                ActiveJob active = activeJobs.get(job.id());
                if (active != null) {
                    active.abort();
                    active.await(8_000L);
                }
                cleanupAttempt(job.id());
                inputGuard.cleanupEligibleObjects();
            }
        }
        JobRow latest = repository.findJobById(job.id());
        return buildView(latest == null ? job : latest, viewerUserId, false, task);
    }

    /** 启动恢复：上次进程退出时遗留的 queued/running 作业标记为 failed(INTERRUPTED)，并清理其临时目录与 staging 对象。 */
    public void recoverOnStartup() {
        List<JobRow> stale = repository.findJobsByStatuses(List.of("queued", "running"));
        for (JobRow job : stale) {
            try {
                int updated = markFailedAndRelease(job.id(), "INTERRUPTED", "服务重启导致合成作业中断，请重新提交");
                if (updated > 0) {
                    cleanupAttempt(job.id());
                }
            } catch (RuntimeException exception) {
                log.warn("composition recovery failed for job {}: {}", job.id(), exception.getClass().getSimpleName());
            }
        }
        cleanupOutputs(null);
    }

    @PreDestroy
    public void shutdown() {
        for (ActiveJob active : activeJobs.values()) {
            try {
                active.abort();
            } catch (RuntimeException ignored) {
                // 关闭阶段尽力而为，遗留状态由下次启动恢复处理
            }
        }
        executor.shutdownNow();
    }

    private void authorizeProject(long projectId, long userId) {
        projectAccessService.authorizeCanvas(projectId, userId);
    }

    // ------------------------------------------------------------------ 执行阶段

    private void execute(String jobId) {
        ActiveJob active = new ActiveJob(properties.getTimeoutMs());
        activeJobs.put(jobId, active);
        Path workDir = properties.workDirPath().resolve(jobId);
        try {
            if (repository.markRunning(jobId, now()) == 0) {
                return;
            }
            JobRow job = repository.findJobById(jobId);
            if (job == null) {
                return;
            }
            var snapshot = readSpec(job.requestJson());
            Spec spec = snapshot.spec();
            List<InputRow> inputs = repository.findInputs(jobId);
            if (spec.clips().size() < 2 || inputs.size() != spec.clips().size()) {
                throw new CompositionFailure("INVALID_MEDIA", "缺少已提交的片段");
            }
            FfmpegToolLocator.Tools tools;
            try {
                tools = ffmpegExecuteService.requireTools();
            } catch (BusinessException unavailable) {
                throw new CompositionFailure("FFMPEG_REQUIRED", "FFmpeg 不可用，请联系管理员配置合成环境");
            }
            Files.createDirectories(workDir);

            // 每个不可变对象只下载和探测一次，同源片段按提交区间各自裁剪。
            Map<String, Path> downloaded = new HashMap<>();
            Map<String, MediaInfo> probed = new HashMap<>();
            for (InputRow row : inputs) {
                if (cancelledOrNotRunning(jobId, active)) return;
                String key = row.objectKey();
                materialize(row, workDir, "in_" + row.role() + "_" + row.position(), downloaded);
                var info = probed.computeIfAbsent(key,
                        ignored -> mediaTools.probe(tools.ffprobe(), downloaded.get(key), active.remaining(20_000L), active::attach));
                if (info == null || !info.hasVideo() || info.durationMs() == null) {
                    throw new CompositionFailure("INVALID_MEDIA", "无法解码片段，请更换源视频");
                }
                if (spec.clips().get(row.position()).endMs() > info.playableDurationMs()) {
                    throw new CompositionFailure("INVALID_TRIM", "裁剪范围超出画面时长");
                }
            }
            Output output = probed.get(inputs.getFirst().objectKey()).output(spec.aspectRatio(), properties.getMaxFirstLongEdge());
            if (output == null) throw new CompositionFailure("INVALID_MEDIA", "首段画幅超出编码范围，请指定固定画幅");
            String format = output.format();
            int fps = output.fps();
            long totalMs = spec.durationMs();
            Path outputFile = workDir.resolve("out.mp4");
            var ffmpegArgs = new CompositionEncoding(spec, output).command(inputs, downloaded, probed, outputFile);
            CommandOutcome encode = mediaTools.run(tools.ffmpeg(), ffmpegArgs, workDir, active.remaining(Long.MAX_VALUE),
                    active::attach);
            if (active.isAborted()) {
                return;
            }
            if (encode.timedOut()) throw timeout();
            if (encode.exitCode() != 0 || !Files.isRegularFile(outputFile) || Files.size(outputFile) <= 0) {
                if (encode.outputTail().contains("Permission denied")) {
                    throw new CompositionFailure("FFMPEG_UNAVAILABLE", "FFmpeg 无法访问合成文件，请联系管理员检查环境权限");
                }
                throw new CompositionFailure("FFMPEG_FAILED", "FFmpeg 未能生成有效成片");
            }
            if (cancelledOrNotRunning(jobId, active)) {
                return;
            }

            // 5) 缩略图与预览图。
            Path thumbnailFile = workDir.resolve("thumbnail.jpg");
            runPoster(tools.ffmpeg(), outputFile, thumbnailFile, 320, workDir, active);
            Path previewFile = workDir.resolve("preview.jpg");
            runPoster(tools.ffmpeg(), outputFile, previewFile, 640, workDir, active);
            if (cancelledOrNotRunning(jobId, active)) {
                return;
            }

            // 6) 校验成片并写入私有对象存储。
            MediaInfo outputProbe = mediaTools.probe(tools.ffprobe(), outputFile, active.remaining(20_000L), active::attach);
            if (outputProbe == null || !outputProbe.matches(output, totalMs, spec.keepOriginalAudio())) {
                throw new CompositionFailure("FFMPEG_FAILED", "成片校验失败");
            }
            int actualWidth = outputProbe.width();
            int actualHeight = outputProbe.height();
            long actualDurationMs = outputProbe.durationMs();
            String mimeType = "video/mp4";
            long sizeBytes = Files.size(outputFile);
            String sha256 = sha256File(outputFile);

            String assetId = UUID.randomUUID().toString();
            UUID assetUuid = UUID.fromString(assetId);
            String originalKey = StorageObjectKeys.original("project", null, job.projectId(), assetUuid, 1L);
            String thumbnailKey = StorageObjectKeys.thumbnail("project", null, job.projectId(), assetUuid, 1L);
            String previewKey = StorageObjectKeys.preview("project", null, job.projectId(), assetUuid, 1L);
            if (active.isAborted() || !repository.reserveOutputs(jobId, assetId, originalKey, thumbnailKey, previewKey)) {
                return;
            }
            try (InputStream in = Files.newInputStream(outputFile)) {
                storage.put(originalKey, in, sizeBytes, mimeType);
            }
            storage.putBytes(thumbnailKey, Files.readAllBytes(thumbnailFile), "image/jpeg");
            storage.putBytes(previewKey, Files.readAllBytes(previewFile), "image/jpeg");

            // 7) 成功：作业终态切换与成片素材登记在同一事务内完成；被取消/中断则不登记并清理已写对象。
            String displayName = "拼接视频";
            String videoId = UUID.randomUUID().toString();
            OffsetDateTime now = now();
            var metadata = objectMapper.createObjectNode().put("taskSource", snapshot.assistant() ? "agent" : "web")
                    .put("format", format).put("fps", fps).put("exportedAt", text(now))
                    .put("canvasFileId", spec.target().canvasFileId())
                    .put("exportedNodeId", videoId).put("jobId", jobId);
            var result = new Result(assetId, videoId, format, actualWidth, actualHeight, fps, actualDurationMs);
            ObjectNode delivery = objectMapper.valueToTree(result);
            ComposedAssetRow assetRow = new ComposedAssetRow(assetId, "project", null, job.projectId(), "composed",
                    "video", displayName, mimeType, sizeBytes, originalKey, thumbnailKey, previewKey, sha256,
                    actualWidth, actualHeight, actualDurationMs, null, "[]", false, "ready", 1L, job.createdBy(),
                    now, now, jobId, writeJson(metadata), 0);
            transactionTemplate.executeWithoutResult(status -> {
                if (!repository.lockProject(job.projectId())) {
                    throw new CompositionFailure("FORBIDDEN_ROLE", "项目已不存在，未写入成片");
                }
                try {
                    projectAccessService.authorizeCanvas(job.projectId(), job.createdBy());
                    projectAccessService.lockMembership(job.projectId(), job.createdBy());
                } catch (BusinessException denied) {
                    throw new CompositionFailure("FORBIDDEN_ROLE", "已失去项目权限，未写入成片");
                }
                if (!repository.lockRunning(jobId)) return;
                active.remaining(Long.MAX_VALUE);
                if (repository.insertComposedAsset(assetRow) != 1) {
                    throw new CompositionFailure("WRITE_FAILED", "无法登记成片");
                }
                try {
                    canvas.publish(spec, assetRow, delivery);
                } catch (IOException | BusinessException failure) {
                    throw new CompositionFailure("WRITE_FAILED", "成片交付失败，请检查原画布与项目权限");
                }
                if (repository.markSucceeded(jobId, assetId, writeJson(delivery), now) != 1) {
                    throw new CompositionFailure("WRITE_FAILED", "无法登记成片");
                }
                repository.releaseInputs(jobId, now);
                repository.publishOutputs(jobId);
            });
        } catch (CompositionMediaTools.ProbeTimeout failure) {
            if (!active.isAborted()) markFailedAndRelease(jobId, "TIMEOUT", "检测视频超时，请检查视频后重试");
        } catch (CompositionFailure failure) {
            if (!active.isAborted()) markFailedAndRelease(jobId, failure.code(), failure.getMessage());
        } catch (Exception exception) {
            log.warn("composition job {} failed unexpectedly: {}", jobId, exception.getClass().getSimpleName());
            if (!active.isAborted()) markFailedAndRelease(jobId, "INTERNAL_ERROR", "合成过程发生内部错误，请稍后重试");
        } finally {
            cleanupOutputs(jobId);
            deleteTree(workDir);
            deleteStaging(jobId);
            activeJobs.remove(jobId, active);
            active.markDone();
        }
    }

    /** 终态切换与输入快照引用释放在同一事务内完成，避免出现“已终态仍占用”或“已释放仍活跃”的中间态。 */
    private int markCancelledAndRelease(JobRow job, long user) {
        OffsetDateTime now = now();
        Integer updated = transactionTemplate.execute(status -> {
            projectAccessService.lockMembership(job.projectId(), user);
            int rows = repository.markCancelled(job.id(), now);
            if (rows > 0) {
                repository.releaseInputs(job.id(), now);
            }
            return rows;
        });
        return updated == null ? 0 : updated;
    }

    private int markFailedAndRelease(String jobId, String errorCode, String errorMessage) {
        OffsetDateTime now = now();
        Integer updated = transactionTemplate.execute(status -> {
            int rows = repository.markFailed(jobId, errorCode, errorMessage, now);
            if (rows > 0) {
                repository.releaseInputs(jobId, now);
            }
            return rows;
        });
        return updated == null ? 0 : updated;
    }

    private boolean cancelledOrNotRunning(String jobId, ActiveJob active) {
        if (active.isAborted()) {
            return true;
        }
        JobRow row = repository.findJobById(jobId);
        return row == null || !"running".equals(row.status());
    }

    private void materialize(InputRow row, Path workDir, String baseName, Map<String, Path> downloaded)
            throws IOException {
        if (downloaded.containsKey(row.objectKey())) {
            return;
        }
        // 输入格式由 FFmpeg 按内容探测，扩展名仅用于临时文件命名，不信任原始 MIME。
        Path target = workDir.resolve(baseName + ("video".equals(row.role()) ? ".mp4" : ".wav"));
        try (InputStream in = storage.open(row.objectKey())) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (StorageObjectNotFoundException missing) {
            throw new CompositionFailure("INPUT_MISSING", "合成源文件缺失，请检查后重试");
        }
        downloaded.put(row.objectKey(), target);
    }

    private void runPoster(Path ffmpeg, Path source, Path target, int width, Path workDir, ActiveJob active) {
        List<String> args = List.of("-y", "-nostdin", "-hide_banner", "-loglevel", "error", "-i", source.toString(),
                "-frames:v", "1", "-vf", "scale=" + width + ":-2", "-q:v", "3", "-update", "1", target.toString());
        CommandOutcome outcome = mediaTools.run(ffmpeg, args, workDir, active.remaining(30_000L),
                active::attach);
        if (active.isAborted()) {
            throw new CompositionFailure("CANCELLED", "作业已取消");
        }
        if (outcome.timedOut()) throw timeout();
        if (outcome.exitCode() != 0 || !Files.isRegularFile(target)) {
            throw new CompositionFailure("INTERNAL_ERROR", "成片缩略图/预览生成失败");
        }
    }

    // ------------------------------------------------------------------ 视图与工具函数

    private JobRow requireJob(String rawJobId) {
        String id = rawJobId == null ? "" : rawJobId.trim();
        JobRow job = UUID_PATTERN.matcher(id).matches() ? repository.findJobById(id) : null;
        if (job == null) {
            throw new BusinessException(404, "合成作业不存在", Map.of("code", "JOB_NOT_FOUND"));
        }
        return job;
    }

    private JobView buildView(JobRow job, long viewerUserId, boolean replayed, AssistantCanvas task) {
        if (task != null) requireCurrentCanvas(job, task);
        JsonNode resultNode = null;
        if (job.resultJson() != null) {
            try {
                resultNode = objectMapper.readTree(job.resultJson());
            } catch (JsonProcessingException ignored) {
                resultNode = null;
            }
        }
        AssetView outputAsset = null;
        if (task == null && job.outputAssetId() != null) {
            try {
                outputAsset = assetLibraryService.getAsset(viewerUserId, job.outputAssetId());
            } catch (BusinessException exception) {
                outputAsset = null;
            }
        }
        return new JobView(job.id(), job.projectId(), job.createdBy(), job.status(), job.errorCode(),
                job.errorMessage(), viewerUserId == job.createdBy() ? job.idempotencyKey() : null, job.outputAssetId(),
                resultNode, outputAsset, text(job.createdAt()), text(job.startedAt()), text(job.finishedAt()),
                replayed);
    }

    private record Snapshot(Spec spec, boolean assistant) {}

    private Snapshot readSpec(String json) {
        try {
            return objectMapper.readValue(json, Snapshot.class);
        } catch (JsonProcessingException exception) {
            throw new CompositionFailure("INVALID_REQUEST", "合成请求数据不可解析");
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("JSON 序列化失败");
        }
    }

    private void cleanupOutputs(String jobId) {
        try {
            repository.releaseUnpublishedOutputs(jobId);
        } catch (RuntimeException exception) {
            log.warn("composition output release failed: {}", exception.getClass().getSimpleName());
        }
        inputGuard.cleanupEligibleObjects();
    }

    private void cleanupAttempt(String jobId) {
        deleteTree(properties.workDirPath().resolve(jobId));
        deleteStaging(jobId);
    }

    private void deleteStaging(String jobId) {
        try {
            storage.deletePrefix(STAGING_ROOT + jobId + "/");
        } catch (RuntimeException exception) {
            log.warn("composition staging cleanup failed for job {}: {}", jobId, exception.getClass().getSimpleName());
        }
    }

    private static void deleteTree(Path path) {
        if (path == null || !Files.exists(path)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(path)) {
            for (Path item : walk.sorted(Comparator.reverseOrder()).toList()) {
                try {
                    Files.deleteIfExists(item);
                } catch (IOException ignored) {
                    // 尽力清理，遗留目录由下次启动恢复处理
                }
            }
        } catch (IOException ignored) {
            // 尽力清理
        }
    }

    private static String sha256File(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 不可用");
        }
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[65_536];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static String text(OffsetDateTime value) {
        return value == null ? null : value.toString();
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now();
    }

    // ------------------------------------------------------------------ 内部类型

    private static final class CompositionFailure extends RuntimeException {
        private final String code;

        CompositionFailure(String code, String message) {
            super(message);
            this.code = code;
        }

        String code() {
            return code;
        }
    }

    private static CompositionFailure timeout() {
        return new CompositionFailure("TIMEOUT", "拼接超时，请缩短片段后重试");
    }

    private static final class ActiveJob {
        private final long started = System.nanoTime();
        private final long timeoutMs;
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile Process process;
        private volatile boolean aborted;

        ActiveJob(long timeoutMs) {
            this.timeoutMs = timeoutMs;
        }

        long remaining(long limit) {
            long remaining = timeoutMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            if (remaining <= 0) throw timeout();
            return Math.min(limit, remaining);
        }

        void attach(Process started) {
            this.process = started;
            if (aborted) {
                CompositionMediaTools.destroy(started);
            }
        }

        void abort() {
            aborted = true;
            Process current = process;
            if (current != null) {
                CompositionMediaTools.destroy(current);
            }
        }

        boolean isAborted() {
            return aborted;
        }

        void await(long timeoutMs) {
            try {
                done.await(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        }

        void markDone() {
            done.countDown();
        }
    }
}
