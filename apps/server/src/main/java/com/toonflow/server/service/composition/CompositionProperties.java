package com.toonflow.server.service.composition;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * #38 成片合成运行参数：临时工作目录、并发槽位、单作业超时与请求上限。
 * 生产默认临时目录落在系统临时区；成片、缩略图与预览始终写入私有对象存储，本地目录仅作 FFmpeg 过渡。
 */
@Component
@ConfigurationProperties(prefix = "toonflow.composition")
public class CompositionProperties {
    private String workDir;
    private int maxConcurrent = 2;
    private long timeoutMs = 300_000L;
    // first 纠正旋转与非方形像素后，控制超长输出的编码内存。固定画幅不受此值影响。
    private int maxFirstLongEdge = 8192;
    private int maxClips = 32;
    private long maxDurationMs = 600_000L;

    public String getWorkDir() {
        return workDir;
    }

    public void setWorkDir(String workDir) {
        this.workDir = workDir;
    }

    public int getMaxConcurrent() {
        return maxConcurrent;
    }

    public void setMaxConcurrent(int maxConcurrent) {
        this.maxConcurrent = maxConcurrent;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public int getMaxFirstLongEdge() {
        return maxFirstLongEdge;
    }

    public void setMaxFirstLongEdge(int pixels) {
        if (pixels < 1080) throw new IllegalArgumentException("首段画幅长边上限不能小于 1080");
        maxFirstLongEdge = pixels;
    }

    public int getMaxClips() {
        return maxClips;
    }

    public void setMaxClips(int maxClips) {
        this.maxClips = maxClips;
    }

    public long getMaxDurationMs() {
        return maxDurationMs;
    }

    public void setMaxDurationMs(long maxDurationMs) {
        this.maxDurationMs = maxDurationMs;
    }

    /** 规范化后的临时工作根目录（仅用于 FFmpeg 过渡文件，可随时清空）。 */
    public Path workDirPath() {
        String value = workDir;
        if (value == null || value.isBlank()) {
            value = Path.of(System.getProperty("java.io.tmpdir"), "toonflow-composition").toString();
        }
        return Path.of(value).toAbsolutePath().normalize();
    }
}
