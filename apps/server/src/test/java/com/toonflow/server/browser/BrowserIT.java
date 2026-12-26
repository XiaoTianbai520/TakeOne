package com.toonflow.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.toonflow.server.service.ffmpeg.FfmpegCatalog;
import com.toonflow.server.service.ffmpeg.FfmpegToolLocator;
import com.toonflow.server.support.AbstractServerIntegrationTest;
import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 仅由 test:e2e 显式执行，复用集成测试的远程临时 Schema 和文件隔离。 */
class BrowserIT extends AbstractServerIntegrationTest {
    private final Path root = Path.of("../..").toAbsolutePath().normalize();
    /** 先占一个空闲端口，确保 RustFS 桶 CORS 能精确放行真实浏览器来源而不是通配。 */
    private static final int BROWSER_PORT = freePort();

    @Override
    protected Path staticDirectory() {
        return root.resolve(Boolean.getBoolean("e2e.react") ? "build/react" : "build/web");
    }

    @Override
    protected List<String> additionalServerArguments() {
        // 浏览器夹具会登记仅含占位公网 URL 的供应商，不发起外网请求；测试服务监听随机本机端口，
        // 关闭通用声明式供应商的 DNS 依赖校验，避免测试结果随运行环境的解析/代理状态波动。
        return List.of("--toonflow.media.allow-private-network=true",
                "--toonflow.storage.cors-origins=http://127.0.0.1:" + BROWSER_PORT + ",http://localhost:" + BROWSER_PORT);
    }

    @Override
    protected int serverPort() {
        return BROWSER_PORT;
    }

    @Override
    protected List<String> browserOrigins() {
        return List.of("http://127.0.0.1:" + BROWSER_PORT, "http://localhost:" + BROWSER_PORT);
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        } catch (IOException exception) {
            throw new IllegalStateException("无法分配浏览器测试端口", exception);
        }
    }

    @Test
    void runBrowserTests(@TempDir Path tempDirectory) throws Exception {
        assertTrue(Files.isRegularFile(staticDirectory().resolve("index.html")), "请先构建待测入口 " + staticDirectory());
        // 与合成集成测试相同，在本次隔离的 data-dir 模拟 Windows 下载版安装态。
        if (Boolean.getBoolean("e2e.react") && FfmpegCatalog.isWindows()) {
            var tools = bean(FfmpegToolLocator.class).ready("system");
            if (tools != null) {
                var install = Files.createDirectories(bean(FfmpegCatalog.class).installDirectory());
                for (var tool : List.of(tools.ffmpeg(), tools.ffprobe())) {
                    Files.copy(tool, install.resolve(tool.getFileName()), java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        }
        ProcessBuilder runner = new ProcessBuilder("node", "node_modules/@playwright/test/cli.js",
                "test", "--config=tests/e2e/playwright.config.ts");
        String grep = System.getProperty("e2e.grep", "");
        if (!grep.isBlank()) {
            runner.command().add("--grep");
            runner.command().add(grep);
        }
        runner.directory(root.toFile()).redirectErrorStream(true);
        var env = runner.environment();
        env.keySet().removeIf(key -> key.startsWith("TOONFLOW_"));
        env.put("E2E_REACT", Boolean.toString(Boolean.getBoolean("e2e.react")));
        env.put("E2E_PORT", Integer.toString(port));
        env.put("TEMP", tempDirectory.toString());
        env.put("TMP", tempDirectory.toString());
        env.put("TMPDIR", tempDirectory.toString());
        Path log = tempDirectory.resolve("playwright.log");
        Process process = runner.redirectOutput(log.toFile()).start();
        try {
            // React 约 120 条串行用例。Playwright 仍单独限制每条用例和每个操作。
            int minutes = Boolean.getBoolean("e2e.react") ? 20 : 5;
            boolean finished = process.waitFor(minutes, TimeUnit.MINUTES);
            String report = Files.readString(log);
            System.out.println(report);
            assertTrue(finished, "Playwright 总执行时间超过 " + minutes + " 分钟");
            assertEquals(0, process.exitValue(), "Playwright 测试失败，详见上方报告");
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor();
            }
        }
    }
}
