package com.toonflow.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.toonflow.server.support.AbstractServerIntegrationTest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 仅由 test:e2e 显式执行，复用集成测试的远程临时 Schema 和文件隔离。 */
class BrowserIT extends AbstractServerIntegrationTest {
    private final Path root = Path.of("../..").toAbsolutePath().normalize();

    @Override
    protected Path staticDirectory() {
        return root.resolve("build/web");
    }

    @Test
    void runBrowserTests(@TempDir Path tempDirectory) throws Exception {
        assertTrue(Files.isRegularFile(staticDirectory().resolve("index.html")), "请先运行 bun run build");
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
        env.put("E2E_PORT", Integer.toString(port));
        env.put("TEMP", tempDirectory.toString());
        env.put("TMP", tempDirectory.toString());
        env.put("TMPDIR", tempDirectory.toString());
        Path log = tempDirectory.resolve("playwright.log");
        Process process = runner.redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(5, TimeUnit.MINUTES), "Playwright 执行超时");
            String report = Files.readString(log);
            System.out.println(report);
            assertEquals(0, process.exitValue(), "Playwright 测试失败，详见上方报告");
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor();
            }
        }
    }
}
