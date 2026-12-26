package com.toonflow.server.service.composition;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.toonflow.server.common.BusinessException;
import com.toonflow.server.service.asset.AssetDtos.AssetView;
import com.toonflow.server.service.asset.AssetLibraryService;
import com.toonflow.server.service.asset.AssistantAssetSearch;
import com.toonflow.server.service.asset.AssetRepository;
import com.toonflow.server.service.asset.AssetRepository.AssetRow;
import com.toonflow.server.service.composition.CompositionCanvas.Snapshot;
import com.toonflow.server.service.composition.CompositionCanvas.Source;
import com.toonflow.server.service.composition.CompositionMediaTools.CommandOutcome;
import com.toonflow.server.service.composition.CompositionMediaTools.MediaInfo;
import com.toonflow.server.service.composition.CompositionModels.Audio;
import com.toonflow.server.service.composition.CompositionModels.CanvasVersion;
import com.toonflow.server.service.composition.CompositionModels.Clip;
import com.toonflow.server.service.composition.CompositionModels.InputView;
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
import com.toonflow.server.service.workspacefile.WorkspaceFileService;
import com.toonflow.server.storage.ObjectStorage;
import com.toonflow.server.storage.StorageObjectKeys;
import com.toonflow.server.storage.StorageExceptions.StorageObjectNotFoundException;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
 * 取消、失败清理与启动恢复。成片与项目文件同事务登记，共用不可变对象。
 *
 * <p>核心约束：</p>
 * <ul>
 *   <li>输入授权在提交时逐项校验并快照 object_key；其他项目素材、私有他人素材、非成员一律拒绝，不可见返回 404。</li>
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
    private static final long DURATION_TOLERANCE_MS = 250L;

    private final CompositionProperties properties;
    private final CompositionRepository repository;
    private final CompositionMediaTools mediaTools;
    private final FfmpegExecuteService ffmpegExecuteService;
    private final AssetLibraryService assetLibraryService;
    private final AssetRepository assetRepository;
    private final ProjectAccessService projectAccessService;
    private final ObjectStorage storage;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final CompositionInputGuard inputGuard;
    private final AssistantAssetSearch search;
    private final WorkspaceFileService files;
    private final CompositionCanvas canvas;
    private final ExecutorService executor;
    private final Map<String, ActiveJob> activeJobs = new ConcurrentHashMap<>();

    public CompositionService(CompositionProperties properties, CompositionRepository repository,
            CompositionMediaTools mediaTools, FfmpegExecuteService ffmpegExecuteService,
            AssetLibraryService assetLibraryService, AssetRepository assetRepository,
            ProjectAccessService projectAccessService, ObjectStorage storage, ObjectMapper objectMapper,
            PlatformTransactionManager transactionManager, CompositionInputGuard inputGuard, AssistantAssetSearch search,
            WorkspaceFileService files, CompositionCanvas canvas) {
        this.canvas = canvas;
        this.files = files;
        this.search = search;
        this.properties = properties;
        this.repository = repository;
        this.mediaTools = mediaTools;
        this.ffmpegExecuteService = ffmpegExecuteService;
        this.assetLibraryService = assetLibraryService;
        this.assetRepository = assetRepository;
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
        return submit(userId, body, headerKey, null, null);
    }

    public JobView submitForAssistant(AssistantAssetSearch.Task task, JsonNode body, String key,
            Function<List<String>, CanvasVersion> prepare) {
        return submit(task.user(), body, key, task, prepare);
    }

    private JobView submit(long userId, JsonNode body, String headerKey, AssistantAssetSearch.Task task,
            Function<List<String>, CanvasVersion> prepare) {
        CompositionRequestParser.Parsed parsed = CompositionRequestParser.parse(body, headerKey, properties.limits(),
                objectMapper);
        authorizeProject(parsed.projectId(), userId);
        Set<String> shared = new HashSet<>();
        Set<String> nodes = new HashSet<>();
        for (Clip clip : parsed.spec().clips()) {
            if (clip.assetId() == null) nodes.add(clip.sourceNodeId());
            else shared.add(clip.assetId());
        }
        for (Audio track : parsed.spec().audio()) {
            if (track.assetId() == null) nodes.add(track.sourceNodeId());
            else shared.add(track.assetId());
        }
        if (task != null) {
            if (!Objects.equals(task.project(), parsed.projectId())) {
                throw new BusinessException(403, "只能在当前项目中合成", Map.of("code", "CROSS_PROJECT_INPUT"));
            }
            if (!shared.isEmpty()) search.requireCompositionInputs(task, shared);
            if (!nodes.isEmpty()) search.requireCanvas(task);
        } else if (!nodes.isEmpty()) {
            throw CompositionRequestParser.bad("请从当前画布对话选择节点", "CANVAS_REQUIRED");
        }
        CanvasVersion version = nodes.isEmpty() ? null : prepare.apply(List.copyOf(nodes));
        String hash = version == null ? parsed.requestHash() : CompositionRequestParser.sha256Hex(
                (parsed.requestHash() + "/" + version.id()).getBytes(StandardCharsets.UTF_8));
        JobRow existing = repository.findJobByUserAndKey(userId, parsed.idempotencyKey());
        if (existing != null) {
            return replay(existing, parsed.projectId(), hash, userId);
        }
        Snapshot snapshot = version == null ? null : canvas.read(task, version);
        List<PreparedInput> prepared = prepareInputs(userId, parsed, snapshot);
        String jobId = UUID.randomUUID().toString();
        OffsetDateTime now = now();
        String requestJson = writeJson(parsed.spec().withCanvas(version));
        JobRow newJob = new JobRow(jobId, parsed.projectId(), userId, parsed.idempotencyKey(), hash,
                "queued", null, null, null, requestJson, null, now, null, null, now);
        Boolean inserted = transactionTemplate.execute(status -> {
            // 幂等并发：已有同键作业时不重复校验/写入，由外层按既有请求体重放。
            if (repository.findJobByUserAndKey(userId, parsed.idempotencyKey()) != null) {
                return false;
            }
            if (!repository.lockMember(parsed.projectId(), userId)) {
                throw new BusinessException(403, "项目权限已失效", Map.of("code", "FORBIDDEN_ROLE"));
            }
            // 共享一致边界：对输入素材行加 FOR SHARE 锁并重读校验，与删除确认/副本更新的 FOR UPDATE 互斥。
            if (snapshot != null) {
                canvas.lock(snapshot);
                search.requireCanvas(task);
            }
            // 素材库将输入 UUID 规范化后才读取，按实际行 ID 上锁。
            assetRepository.lockAssetsForShare(prepared.stream().filter(input -> !input.fromCanvas())
                    .map(input -> input.asset().id()).toList());
            if (task != null && !shared.isEmpty()) search.requireCompositionInputs(task, shared);
            List<InputRow> inputRows = new ArrayList<>();
            for (PreparedInput input : prepared) {
                var asset = input.asset();
                var current = input.fromCanvas() ? canvas.resolve(snapshot, input.sourceNodeId(), input.role(), true)
                        : sharedSource(assetRepository.findAsset(asset.id()), parsed.projectId(), input.role());
                if (!current.equals(asset)) {
                    throw new BusinessException(409, "合成输入素材已更新，请重新提交", Map.of(
                            "code", "INPUT_VERSION_CONFLICT", "assetId", current.id()));
                }
                inputRows.add(new InputRow(jobId, input.role(), input.position(), asset.id(), "project",
                        null, parsed.projectId(), asset.origin(), asset.version(), asset.objectKey(),
                        input.startMs(), input.durationMs(), input.volume(), input.sourceNodeId(),
                        input.fromCanvas() ? version.id() : input.sourceCanvasId(), now));
            }
            int rows = repository.insertJob(newJob);
            if (rows == 0) {
                return false;
            }
            repository.insertInputs(inputRows);
            return true;
        });
        if (!Boolean.TRUE.equals(inserted)) {
            JobRow concurrent = repository.findJobByUserAndKey(userId, parsed.idempotencyKey());
            if (concurrent != null) {
                return replay(concurrent, parsed.projectId(), hash, userId);
            }
            throw new BusinessException(409, "幂等键已被占用，请更换 idempotencyKey 后重试",
                    Map.of("code", "IDEMPOTENCY_CONFLICT"));
        }
        try {
            executor.submit(() -> execute(jobId));
        } catch (RejectedExecutionException exception) {
            int failed = markFailedAndRelease(jobId, "INTERNAL_ERROR", "合成服务暂不可用，请稍后重试");
            if (failed > 0) {
                inputGuard.cleanupEligibleObjects();
            }
        }
        JobRow current = repository.findJobById(jobId);
        return buildView(current == null ? newJob : current, userId, false);
    }

    /** 读取作业：仅项目成员可见；不可见/非成员统一 403，防跨作用域读取。 */
    public JobView getJob(long viewerUserId, String rawJobId) {
        JobRow job = requireJob(rawJobId);
        authorizeProject(job.projectId(), viewerUserId);
        return buildView(job, viewerUserId, false);
    }

    /** 取消作业（幂等）：queued/running → cancelled，立即销毁运行中的 FFmpeg 进程并清理临时与暂存对象。 */
    public JobView cancel(long viewerUserId, String rawJobId) {
        JobRow job = requireJob(rawJobId);
        authorizeProject(job.projectId(), viewerUserId);
        if ("queued".equals(job.status()) || "running".equals(job.status())) {
            int updated = markCancelledAndRelease(job.id());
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
        return buildView(latest == null ? job : latest, viewerUserId, false);
    }

    /** 启动恢复：上次进程退出时遗留的 queued/running 作业标记为 failed(INTERRUPTED)，并清理其临时目录与 staging 对象。 */
    public void recoverOnStartup() {
        List<JobRow> stale = repository.findJobsByStatuses(List.of("queued", "running"));
        boolean released = false;
        for (JobRow job : stale) {
            try {
                int updated = markFailedAndRelease(job.id(), "INTERRUPTED", "服务重启导致合成作业中断，请重新提交");
                if (updated > 0) {
                    cleanupAttempt(job.id());
                    released = true;
                }
            } catch (RuntimeException exception) {
                log.warn("composition recovery failed for job {}: {}", job.id(), exception.getClass().getSimpleName());
            }
        }
        if (released) {
            inputGuard.cleanupEligibleObjects();
        }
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

    // ------------------------------------------------------------------ 提交阶段

    private JobView replay(JobRow existing, long project, String requestHash, long userId) {
        if (existing.projectId() != project) {
            throw new BusinessException(409, "请更换幂等键", Map.of("code", "IDEMPOTENCY_CONFLICT"));
        }
        if (!existing.requestHash().equals(requestHash)) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("code", "IDEMPOTENCY_CONFLICT");
            details.put("jobId", existing.id());
            if (existing.outputAssetId() != null) {
                details.put("outputAssetId", existing.outputAssetId());
            }
            throw new BusinessException(409, "幂等键已被不同的合成请求使用", details);
        }
        return buildView(existing, userId, true);
    }

    private void authorizeProject(long projectId, long userId) {
        try {
            projectAccessService.access(projectId, userId);
        } catch (IOException exception) {
            throw new BusinessException(500, "项目权限校验失败", Map.of("code", "PROJECT_ACCESS_FAILED"));
        }
    }

    private List<PreparedInput> prepareInputs(long userId, CompositionRequestParser.Parsed parsed, Snapshot snapshot) {
        Spec spec = parsed.spec();
        Path probeDir = properties.workDirPath().resolve("probe-" + UUID.randomUUID());
        List<PreparedInput> prepared = new ArrayList<>();
        Map<String, MediaInfo> probeCache = new HashMap<>();
        try {
            Files.createDirectories(probeDir);
            for (int i = 0; i < spec.clips().size(); i++) {
                Clip clip = spec.clips().get(i);
                prepared.add(prepareOne(snapshot, userId, parsed.projectId(), "video", i, clip.assetId(), clip.startMs(),
                        clip.durationMs(), null, clip.sourceNodeId(), clip.sourceCanvasId(), probeDir, probeCache));
            }
            for (int j = 0; j < spec.audio().size(); j++) {
                Audio audio = spec.audio().get(j);
                prepared.add(prepareOne(snapshot, userId, parsed.projectId(), "audio", j, audio.assetId(), audio.startMs(),
                        audio.durationMs(), audio.volume(), audio.sourceNodeId(), audio.sourceCanvasId(), probeDir,
                        probeCache));
            }
        } catch (IOException exception) {
            throw new BusinessException(500, "无法准备合成输入", Map.of("code", "INTERNAL_ERROR"));
        } finally {
            deleteTree(probeDir);
        }
        return prepared;
    }

    private Source sharedSource(AssetRow asset, long projectId, String role) {
        if (asset == null || !"ready".equals(asset.status()) || asset.deletedAt() != null) {
            throw new BusinessException(404, "素材不存在", Map.of("code", "ASSET_NOT_FOUND"));
        }
        if (!"project".equals(asset.scope()) || asset.privateUpload()) {
            throw new BusinessException(409, "请先确认分享并放入当前画布", Map.of("code", "SHARE_CONFIRMATION_REQUIRED"));
        }
        if (!Objects.equals(projectId, asset.projectId())) {
            throw new BusinessException(403, "不能引用其他项目的素材", Map.of("code", "CROSS_PROJECT_INPUT"));
        }
        if (!role.equals(asset.mediaType())) {
            throw new BusinessException(400, "素材类型与合成用途不符", Map.of("code", "INVALID_INPUT_MEDIA_TYPE"));
        }
        return Source.shared(asset);
    }

    private PreparedInput prepareOne(Snapshot snapshot, long userId, long projectId, String role, int position,
            String assetId, long startMs, Long durationMs, Double volume, String sourceNodeId, String sourceCanvasId,
            Path probeDir, Map<String, MediaInfo> probeCache) {
        var asset = assetId == null ? canvas.resolve(snapshot, sourceNodeId, role, false)
                : sharedSource(assetLibraryService.requireReadableAsset(userId, assetId), projectId, role);
        MediaInfo probe;
        if (probeCache.containsKey(asset.id())) {
            probe = probeCache.get(asset.id());
        } else {
            probe = probeAtSubmit(asset, probeDir, probeCache.size());
            probeCache.put(asset.id(), probe);
        }
        if (probe != null) {
            if ("video".equals(role) && !probe.hasVideo()) {
                throw new BusinessException(400, "所选素材不是有效的视频", Map.of("code", "INVALID_INPUT_MEDIA_TYPE"));
            }
            if ("audio".equals(role) && !probe.hasAudio()) {
                throw new BusinessException(400, "所选素材不是有效的音频", Map.of("code", "INVALID_INPUT_MEDIA_TYPE"));
            }
        }
        Long sourceDuration = probe != null && probe.durationMs() != null && probe.durationMs() > 0 ? probe.durationMs()
                : asset.durationMs();
        long effectiveStart = startMs;
        Long effectiveDuration = durationMs;
        if (sourceDuration != null && sourceDuration > 0) {
            if (effectiveStart >= sourceDuration) {
                throw new BusinessException(400, "起始时间超出素材时长", Map.of("code", "INVALID_TIME_RANGE"));
            }
            if (effectiveDuration != null && effectiveStart + effectiveDuration > sourceDuration + DURATION_TOLERANCE_MS) {
                throw new BusinessException(400, "裁剪范围超出素材时长", Map.of("code", "INVALID_TIME_RANGE"));
            }
            if (effectiveDuration == null) {
                effectiveDuration = sourceDuration - effectiveStart;
            }
        }
        return new PreparedInput(role, position, asset, assetId == null, effectiveStart, effectiveDuration, volume, sourceNodeId,
                sourceCanvasId);
    }

    private MediaInfo probeAtSubmit(Source asset, Path probeDir, int index) {
        Path file = probeDir.resolve("source_" + index + extensionFor(asset.mimeType()));
        try {
            try (InputStream in = storage.open(asset.objectKey())) {
                Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
            }
            FfmpegToolLocator.Tools tools = ffmpegExecuteService.requireTools();
            return mediaTools.probe(tools.ffprobe(), file, Math.min(properties.getTimeoutMs(), 15_000L));
        } catch (IOException | RuntimeException exception) {
            // 探测不可用时放行提交，由后台作业给出失败结果（损坏/不可读素材不会登记成片）。
            return null;
        }
    }

    // ------------------------------------------------------------------ 执行阶段

    private void execute(String jobId) {
        ActiveJob active = new ActiveJob();
        activeJobs.put(jobId, active);
        Path workDir = properties.workDirPath().resolve(jobId);
        List<String> writtenKeys = new ArrayList<>();
        try {
            if (repository.markRunning(jobId, now()) == 0) {
                return;
            }
            JobRow job = repository.findJobById(jobId);
            if (job == null) {
                return;
            }
            Spec spec = readSpec(job.requestJson());
            List<InputRow> inputs = repository.findInputs(jobId);
            List<InputRow> clips = inputs.stream().filter(row -> "video".equals(row.role())).toList();
            List<InputRow> audioRows = inputs.stream().filter(row -> "audio".equals(row.role())).toList();
            if (clips.isEmpty()) {
                throw new CompositionFailure("INVALID_MEDIA", "缺少可用的视频片段");
            }
            FfmpegToolLocator.Tools tools;
            try {
                tools = ffmpegExecuteService.requireTools();
            } catch (BusinessException unavailable) {
                throw new CompositionFailure("FFMPEG_REQUIRED", "FFmpeg 不可用，请联系管理员配置合成环境");
            }
            Files.createDirectories(workDir);

            // 1) 从私有对象存储拉取已快照的输入到本次作业临时目录。
            Map<String, Path> downloaded = new HashMap<>();
            for (InputRow row : clips) {
                materialize(row, workDir, "in_video_" + row.position(), downloaded);
            }
            for (InputRow row : audioRows) {
                materialize(row, workDir, "in_audio_" + row.position(), downloaded);
            }
            if (cancelledOrNotRunning(jobId, active)) {
                return;
            }

            // 2) 探测源时长/尺寸/流。
            Map<String, MediaInfo> probed = new HashMap<>();
            long probeTimeout = Math.min(properties.getTimeoutMs(), 20_000L);
            for (InputRow row : clips) {
                MediaInfo info = mediaTools.probe(tools.ffprobe(), downloaded.get(row.assetId()), probeTimeout);
                if (info == null || !info.hasVideo()) {
                    throw new CompositionFailure("INVALID_MEDIA", "视频片段无法被解析为有效的媒体文件");
                }
                probed.put(row.assetId(), info);
            }
            for (InputRow row : audioRows) {
                MediaInfo info = mediaTools.probe(tools.ffprobe(), downloaded.get(row.assetId()), probeTimeout);
                if (info == null || !info.hasAudio()) {
                    throw new CompositionFailure("INVALID_MEDIA", "音频素材无法被解析为有效的媒体文件");
                }
                probed.put(row.assetId(), info);
            }
            if (cancelledOrNotRunning(jobId, active)) {
                return;
            }

            // 3) 归一化时间线参数。
            List<VideoSegment> videoSegments = new ArrayList<>();
            long timelineMs = 0L;
            Integer firstWidth = null;
            Integer firstHeight = null;
            for (InputRow row : clips) {
                MediaInfo info = probed.get(row.assetId());
                long sourceMs = info.durationMs() != null && info.durationMs() > 0 ? info.durationMs() : 0L;
                if (sourceMs <= 0) {
                    throw new CompositionFailure("INVALID_MEDIA", "视频片段缺少有效时长");
                }
                long startMs = Math.min(row.startMs(), Math.max(0L, sourceMs - 1));
                long remaining = Math.max(1L, sourceMs - startMs);
                long wanted = row.durationMs() != null ? row.durationMs() : remaining;
                long durationMs = Math.min(wanted, remaining);
                if (videoSegments.isEmpty()) {
                    firstWidth = info.width();
                    firstHeight = info.height();
                }
                videoSegments.add(new VideoSegment(downloaded.get(row.assetId()), startMs, durationMs, info.hasAudio()));
                timelineMs += durationMs;
            }
            if (timelineMs <= 0) {
                throw new CompositionFailure("INVALID_MEDIA", "时间线时长无效");
            }
            long totalMs = spec.durationMs() != null ? Math.min(spec.durationMs(), timelineMs) : timelineMs;
            if (totalMs <= 0) {
                throw new CompositionFailure("INVALID_MEDIA", "成片时长无效");
            }
            Output output = spec.output();
            String format = "webm".equals(output.format()) ? "webm" : "mp4";
            int outWidth = output.width() != null ? output.width() : evenOrFallback(firstWidth, 1280);
            int outHeight = output.height() != null ? output.height() : evenOrFallback(firstHeight, 720);
            int fps = output.fps();
            List<AudioSegment> audioSegments = new ArrayList<>();
            for (InputRow row : audioRows) {
                MediaInfo info = probed.get(row.assetId());
                long sourceMs = info.durationMs() != null && info.durationMs() > 0 ? info.durationMs() : totalMs;
                long startMs = Math.min(row.startMs(), Math.max(0L, sourceMs - 1));
                long remaining = Math.max(1L, sourceMs - startMs);
                long wanted = row.durationMs() != null ? row.durationMs() : remaining;
                long durationMs = Math.min(wanted, remaining);
                double volume = row.volume() == null ? 1.0 : row.volume();
                audioSegments.add(new AudioSegment(downloaded.get(row.assetId()), startMs, durationMs, volume));
            }
            boolean hasAudio = !audioSegments.isEmpty() || videoSegments.stream().anyMatch(VideoSegment::hasAudio);

            // 4) FFmpeg 编码到临时目录。
            Path outputFile = workDir.resolve("out." + format);
            List<String> ffmpegArgs = buildFfmpegArgs(videoSegments, audioSegments, outWidth, outHeight, fps, format,
                    totalMs, output, hasAudio, !spec.audio().isEmpty() && spec.audio().getFirst().assetId() == null, outputFile);
            CommandOutcome encode = mediaTools.run(tools.ffmpeg(), ffmpegArgs, workDir, properties.getTimeoutMs(),
                    active::attach);
            if (active.isAborted()) {
                return;
            }
            if (encode.timedOut()) {
                throw new CompositionFailure("TIMEOUT", "合成超时，请缩短时间线或降低输出分辨率");
            }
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
            MediaInfo outputProbe = mediaTools.probe(tools.ffprobe(), outputFile, probeTimeout);
            if (outputProbe == null || !outputProbe.hasVideo()) {
                throw new CompositionFailure("FFMPEG_FAILED", "成片校验失败");
            }
            int actualWidth = outputProbe.width() != null ? outputProbe.width() : outWidth;
            int actualHeight = outputProbe.height() != null ? outputProbe.height() : outHeight;
            long actualDurationMs = outputProbe.durationMs() != null && outputProbe.durationMs() > 0
                    ? outputProbe.durationMs() : totalMs;
            String mimeType = "webm".equals(format) ? "video/webm" : "video/mp4";
            long sizeBytes = Files.size(outputFile);
            String sha256 = sha256File(outputFile);

            String assetId = UUID.randomUUID().toString();
            UUID assetUuid = UUID.fromString(assetId);
            String originalKey = StorageObjectKeys.original("project", null, job.projectId(), assetUuid, 1L);
            String thumbnailKey = StorageObjectKeys.thumbnail("project", null, job.projectId(), assetUuid, 1L);
            String previewKey = StorageObjectKeys.preview("project", null, job.projectId(), assetUuid, 1L);
            if (cancelledOrNotRunning(jobId, active)) {
                return;
            }
            try (InputStream in = Files.newInputStream(outputFile)) {
                storage.put(originalKey, in, sizeBytes, mimeType);
            }
            writtenKeys.add(originalKey);
            storage.putBytes(thumbnailKey, Files.readAllBytes(thumbnailFile), "image/jpeg");
            writtenKeys.add(thumbnailKey);
            storage.putBytes(previewKey, Files.readAllBytes(previewFile), "image/jpeg");
            writtenKeys.add(previewKey);

            // 7) 成功：作业终态切换与成片素材登记在同一事务内完成；被取消/中断则不登记并清理已写对象。
            String displayName = CompositionRequestParser.displayName(spec, assetId.substring(0, 8), format);
            List<Map<String, Object>> inputTrace = new ArrayList<>();
            for (InputRow row : inputs) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("role", row.role());
                item.put("position", row.position());
                item.put("assetId", row.assetId());
                item.put("scope", row.scope());
                item.put("origin", row.origin());
                item.put("assetVersion", row.assetVersion());
                item.put("startMs", row.startMs());
                if (row.durationMs() != null) {
                    item.put("durationMs", row.durationMs());
                }
                if (row.volume() != null) {
                    item.put("volume", row.volume());
                }
                if (row.sourceNodeId() != null) {
                    item.put("sourceNodeId", row.sourceNodeId());
                }
                if (row.sourceCanvasId() != null) {
                    item.put("sourceCanvasId", row.sourceCanvasId());
                }
                inputTrace.add(item);
            }
            Map<String, Object> metadata = new LinkedHashMap<>();
            metadata.put("source", "composition");
            metadata.put("jobId", jobId);
            metadata.put("format", format);
            metadata.put("width", actualWidth);
            metadata.put("height", actualHeight);
            metadata.put("fps", fps);
            metadata.put("durationMs", actualDurationMs);
            metadata.put("inputs", inputTrace);
            String metadataJson = writeJson(metadata);

            Result result = new Result(assetId, format, actualWidth, actualHeight, fps, actualDurationMs, sizeBytes,
                    sha256, true, true);
            String fileId = UUID.randomUUID().toString();
            ObjectNode resultWithFile = objectMapper.valueToTree(result);
            resultWithFile.putObject("delivery")
                    .put("type", "file").put("projectId", job.projectId()).put("path", displayName)
                    .put("fileId", fileId).put("revision", "1").put("mimeType", mimeType);
            String resultJson = writeJson(resultWithFile);
            OffsetDateTime now = now();
            ComposedAssetRow assetRow = new ComposedAssetRow(assetId, "project", null, job.projectId(), "composed",
                    "video", displayName, mimeType, sizeBytes, originalKey, thumbnailKey, previewKey, sha256,
                    actualWidth, actualHeight, actualDurationMs, null, "[]", false, "ready", 1L, job.createdBy(),
                    now, now, jobId, metadataJson, 0);
            Boolean committed = transactionTemplate.execute(status -> {
                if (!repository.lockMember(job.projectId(), job.createdBy())) {
                    throw new CompositionFailure("FORBIDDEN_ROLE", "已失去项目权限，未写入成片");
                }
                int updated = repository.markSucceeded(jobId, assetId, resultJson, now);
                if (updated == 0) {
                    return false;
                }
                repository.releaseInputs(jobId, now);
                try {
                    files.publishComposition(assetRow, fileId);
                    if (repository.insertComposedAsset(assetRow) != 1) {
                        throw new CompositionFailure("EEXIST", "同名成片已存在，请更换成片名称后重新合成");
                    }
                } catch (BusinessException failure) {
                    if (failure.getStatus() == 409) {
                        throw new CompositionFailure("EEXIST", "同名文件已存在，请更换成片名称后重新合成");
                    }
                    throw new CompositionFailure("WRITE_FAILED", "成片写入失败，请检查文件名与项目权限");
                }
                return true;
            });
            if (Boolean.TRUE.equals(committed)) {
                writtenKeys.clear();
                // 终态释放后清理活跃期间被延迟的旧版本对象；清理失败保留登记，不影响成功结果。
                inputGuard.cleanupEligibleObjects();
            } else {
                cleanupFinalObjects(writtenKeys);
                writtenKeys.clear();
            }
        } catch (CompositionFailure failure) {
            cleanupFinalObjects(writtenKeys);
            writtenKeys.clear();
            if (!active.isAborted()) {
                int failed = markFailedAndRelease(jobId, failure.code(), failure.getMessage());
                if (failed > 0) {
                    inputGuard.cleanupEligibleObjects();
                }
            }
        } catch (Exception exception) {
            log.warn("composition job {} failed unexpectedly: {}", jobId, exception.getClass().getSimpleName());
            cleanupFinalObjects(writtenKeys);
            writtenKeys.clear();
            if (!active.isAborted()) {
                int failed = markFailedAndRelease(jobId, "INTERNAL_ERROR", "合成过程发生内部错误，请稍后重试");
                if (failed > 0) {
                    inputGuard.cleanupEligibleObjects();
                }
            }
        } finally {
            deleteTree(workDir);
            deleteStaging(jobId);
            activeJobs.remove(jobId, active);
            active.markDone();
        }
    }

    /** 终态切换与输入快照引用释放在同一事务内完成，避免出现“已终态仍占用”或“已释放仍活跃”的中间态。 */
    private int markCancelledAndRelease(String jobId) {
        OffsetDateTime now = now();
        Integer updated = transactionTemplate.execute(status -> {
            int rows = repository.markCancelled(jobId, now);
            if (rows > 0) {
                repository.releaseInputs(jobId, now);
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
        if (downloaded.containsKey(row.assetId())) {
            return;
        }
        // 输入格式由 FFmpeg 按内容探测，扩展名仅用于临时文件命名，不信任原始 MIME。
        Path target = workDir.resolve(baseName + ("video".equals(row.role()) ? ".mp4" : ".wav"));
        try (InputStream in = storage.open(row.objectKey())) {
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        } catch (StorageObjectNotFoundException missing) {
            throw new CompositionFailure("INPUT_MISSING", "合成源文件缺失，请检查后重试");
        }
        downloaded.put(row.assetId(), target);
    }

    private void runPoster(Path ffmpeg, Path source, Path target, int width, Path workDir, ActiveJob active) {
        List<String> args = List.of("-y", "-nostdin", "-hide_banner", "-loglevel", "error", "-i", source.toString(),
                "-frames:v", "1", "-vf", "scale=" + width + ":-2", "-q:v", "3", "-update", "1", target.toString());
        CommandOutcome outcome = mediaTools.run(ffmpeg, args, workDir, Math.min(properties.getTimeoutMs(), 30_000L),
                active::attach);
        if (active.isAborted()) {
            throw new CompositionFailure("CANCELLED", "作业已取消");
        }
        if (outcome.timedOut() || outcome.exitCode() != 0 || !Files.isRegularFile(target)) {
            throw new CompositionFailure("INTERNAL_ERROR", "成片缩略图/预览生成失败");
        }
    }

    private List<String> buildFfmpegArgs(List<VideoSegment> videos, List<AudioSegment> audios, int width, int height,
            int fps, String format, long totalMs, Output output, boolean hasAudio, boolean sequentialAudio, Path outputFile) {
        List<String> args = new ArrayList<>();
        args.addAll(List.of("-y", "-nostdin", "-hide_banner", "-loglevel", "error"));
        for (VideoSegment segment : videos) {
            args.addAll(List.of("-protocol_whitelist", "file", "-format_whitelist", CompositionMediaTools.FORMATS,
                    "-ss", seconds(segment.startMs()), "-t", seconds(segment.durationMs() + 60L), "-i",
                    segment.file().toString()));
        }
        for (AudioSegment segment : audios) {
            args.addAll(List.of("-protocol_whitelist", "file", "-format_whitelist", CompositionMediaTools.FORMATS,
                    "-ss", seconds(segment.startMs()), "-t", seconds(segment.durationMs() + 60L), "-i",
                    segment.file().toString()));
        }
        List<String> chains = new ArrayList<>();
        List<String> videoLabels = new ArrayList<>();
        for (int i = 0; i < videos.size(); i++) {
            VideoSegment segment = videos.get(i);
            chains.add("[" + i + ":v:0]trim=duration=" + seconds(segment.durationMs())
                    + ",setpts=PTS-STARTPTS"
                    + ",scale=" + width + ":" + height + ":force_original_aspect_ratio=decrease:force_divisible_by=2"
                    + ",pad=" + width + ":" + height + ":(ow-iw)/2:(oh-ih)/2"
                    + ",setsar=1,fps=" + fps + ",format=yuv420p[v" + i + "]");
            videoLabels.add("[v" + i + "]");
        }
        String audioMapLabel;
        String totalSeconds = seconds(totalMs);
        if (!audios.isEmpty()) {
            int base = videos.size();
            List<String> audioLabels = new ArrayList<>();
            for (int j = 0; j < audios.size(); j++) {
                AudioSegment segment = audios.get(j);
                chains.add("[" + (base + j) + ":a:0]atrim=duration=" + seconds(segment.durationMs())
                        + ",asetpts=PTS-STARTPTS,aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo"
                        + ",volume=" + String.format(Locale.ROOT, "%.4f", segment.volume()) + "[a" + j + "]");
                audioLabels.add("[a" + j + "]");
            }
            String mix = String.join("", audioLabels);
            if (audioLabels.size() > 1) {
                mix += sequentialAudio ? "concat=n=" + audioLabels.size() + ":v=0:a=1,"
                        : "amix=inputs=" + audioLabels.size() + ":duration=longest:normalize=0,";
            }
            chains.add(mix + "apad=whole_dur=" + totalSeconds + ",atrim=duration=" + totalSeconds + "[aout]");
            chains.add(String.join("", videoLabels) + "concat=n=" + videos.size() + ":v=1:a=0[vcat]");
            audioMapLabel = "[aout]";
        } else if (hasAudio) {
            for (int i = 0; i < videos.size(); i++) {
                VideoSegment segment = videos.get(i);
                if (segment.hasAudio()) {
                    chains.add("[" + i + ":a:0]atrim=duration=" + seconds(segment.durationMs())
                            + ",asetpts=PTS-STARTPTS,aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo"
                            + ",apad=whole_dur=" + seconds(segment.durationMs()) + ",atrim=duration="
                            + seconds(segment.durationMs()) + "[a" + i + "]");
                } else {
                    chains.add("anullsrc=channel_layout=stereo:sample_rate=48000,atrim=duration="
                            + seconds(segment.durationMs())
                            + ",asetpts=PTS-STARTPTS,aformat=sample_fmts=fltp:sample_rates=48000:channel_layouts=stereo[a"
                            + i + "]");
                }
            }
            StringBuilder concat = new StringBuilder();
            for (int i = 0; i < videos.size(); i++) {
                concat.append("[v").append(i).append("][a").append(i).append("]");
            }
            concat.append("concat=n=").append(videos.size()).append(":v=1:a=1[vcat][acat]");
            chains.add(concat.toString());
            audioMapLabel = "[acat]";
        } else {
            chains.add(String.join("", videoLabels) + "concat=n=" + videos.size() + ":v=1:a=0[vcat]");
            audioMapLabel = null;
        }
        args.add("-filter_complex");
        args.add(String.join(";", chains));
        args.add("-map");
        args.add("[vcat]");
        if (audioMapLabel != null) {
            args.add("-map");
            args.add(audioMapLabel);
        }
        args.addAll(List.of("-t", totalSeconds));
        int videoBitrate = output.videoBitrateKbps() != null ? output.videoBitrateKbps()
                : ("webm".equals(format) ? 1200 : 2500);
        int audioBitrate = output.audioBitrateKbps() != null ? output.audioBitrateKbps() : 128;
        if ("webm".equals(format)) {
            args.addAll(List.of("-c:v", "libvpx", "-b:v", videoBitrate + "k", "-deadline", "realtime", "-cpu-used", "8",
                    "-auto-alt-ref", "0", "-pix_fmt", "yuv420p"));
            if (audioMapLabel != null) {
                args.addAll(List.of("-c:a", "libvorbis", "-b:a", audioBitrate + "k", "-ar", "48000", "-ac", "2"));
            }
        } else {
            args.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-b:v",
                    videoBitrate + "k", "-movflags", "+faststart"));
            if (audioMapLabel != null) {
                args.addAll(List.of("-c:a", "aac", "-b:a", audioBitrate + "k", "-ar", "48000", "-ac", "2"));
            }
        }
        args.add(outputFile.toString());
        return args;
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

    private JobView buildView(JobRow job, long viewerUserId, boolean replayed) {
        Spec spec = null;
        if (job.requestJson() != null) {
            try {
                spec = objectMapper.readValue(job.requestJson(), Spec.class);
            } catch (JsonProcessingException ignored) {
                spec = null;
            }
        }
        List<InputView> inputs = repository.findInputs(job.id()).stream()
                .map(row -> new InputView(row.position(), row.role(), row.assetId(), row.scope(), row.ownerUserId(),
                        row.projectId(), row.origin(), row.assetVersion(), row.startMs(), row.durationMs(),
                        row.volume(), row.sourceNodeId(), row.sourceCanvasId()))
                .toList();
        JsonNode resultNode = null;
        if (job.resultJson() != null) {
            try {
                resultNode = objectMapper.readTree(job.resultJson());
            } catch (JsonProcessingException ignored) {
                resultNode = null;
            }
        }
        AssetView outputAsset = null;
        if (job.outputAssetId() != null) {
            try {
                outputAsset = assetLibraryService.getAsset(viewerUserId, job.outputAssetId());
            } catch (BusinessException exception) {
                outputAsset = null;
            }
        }
        return new JobView(job.id(), job.projectId(), job.createdBy(), job.status(), job.errorCode(),
                job.errorMessage(), job.idempotencyKey(), job.requestHash(), spec, inputs, job.outputAssetId(),
                resultNode, outputAsset, text(job.createdAt()), text(job.startedAt()), text(job.finishedAt()),
                replayed);
    }

    private Spec readSpec(String json) {
        try {
            return objectMapper.readValue(json, Spec.class);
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

    private void cleanupFinalObjects(List<String> keys) {
        for (String key : keys) {
            try {
                storage.delete(key);
            } catch (RuntimeException exception) {
                log.warn("composition object cleanup failed: {}", exception.getClass().getSimpleName());
            }
        }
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

    private static int evenOrFallback(Integer value, int fallback) {
        if (value == null || value < 16) {
            return fallback;
        }
        int even = value - (value % 2);
        if (even < 16) {
            return fallback;
        }
        return Math.min(even, 4096);
    }

    private static String extensionFor(String mimeType) {
        String mime = mimeType == null ? "" : mimeType.toLowerCase(Locale.ROOT);
        return switch (mime) {
            case "video/mp4" -> ".mp4";
            case "video/webm" -> ".webm";
            case "video/quicktime" -> ".mov";
            case "video/x-matroska" -> ".mkv";
            case "audio/wav", "audio/x-wav", "audio/wave" -> ".wav";
            case "audio/mpeg" -> ".mp3";
            case "audio/mp4", "audio/x-m4a", "audio/m4a" -> ".m4a";
            case "audio/ogg" -> ".ogg";
            case "audio/webm" -> ".webm";
            default -> ".bin";
        };
    }

    private static String seconds(long ms) {
        return String.format(Locale.ROOT, "%.3f", Math.max(0L, ms) / 1000.0);
    }

    private static String text(OffsetDateTime value) {
        return value == null ? null : value.toString();
    }

    private static OffsetDateTime now() {
        return OffsetDateTime.now();
    }

    // ------------------------------------------------------------------ 内部类型

    private record PreparedInput(String role, int position, Source asset, boolean fromCanvas, long startMs,
            Long durationMs, Double volume, String sourceNodeId, String sourceCanvasId) {
    }

    private record VideoSegment(Path file, long startMs, long durationMs, boolean hasAudio) {
    }

    private record AudioSegment(Path file, long startMs, long durationMs, double volume) {
    }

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

    private static final class ActiveJob {
        private final CountDownLatch done = new CountDownLatch(1);
        private volatile Process process;
        private volatile boolean aborted;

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
