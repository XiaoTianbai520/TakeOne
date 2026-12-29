package com.toonflow.server.browser;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BrowserProcessTest {
    @Test
    void forwardsBeforeExitAndKeepsPrivateOutputOutOfSharedLogs(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("playwright.log");
        Path local = dir.resolve("local.log");
        var console = new ByteArrayOutputStream();
        int exit = BrowserProcess.run(child(log), local, log, new PrintStream(console), Duration.ofSeconds(10));
        assertEquals(7, exit);
        assertEquals("[e2e] 第一个用例" + System.lineSeparator(), Files.readString(log));
        assertEquals(Files.readString(log), console.toString());
        assertTrue(Files.readString(local).contains("PRIVATE"));
    }

    @Test
    void deadlineStopsRunnerAndRetainsProgress(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("playwright.log");
        Path pid = dir.resolve("pid");
        assertThrows(TimeoutException.class, () -> BrowserProcess.run(child(pid), dir.resolve("local.log"), log,
                System.out, Duration.ofSeconds(2)));
        assertFalse(ProcessHandle.of(Long.parseLong(Files.readString(pid))).map(ProcessHandle::isAlive).orElse(false));
        assertTrue(Files.readString(log).contains("第一个用例"));
    }

    private ProcessBuilder child(Path path) throws Exception {
        // 仅传入测试类目录，避免在 Windows 复制整个 Surefire 类路径超出命令行长度。
        Path classes = Path.of(Probe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(),
                "-cp", classes.toString(), Probe.class.getName(), path.toString());
    }

    public static class Probe {
        public static void main(String[] args) throws Exception {
            System.err.println("[e2e] PRIVATE");
            System.out.write((System.getenv("E2E_REPORT_PREFIX") + "第一个用例\n").getBytes(StandardCharsets.UTF_8));
            System.out.flush();
            Path path = Path.of(args[0]);
            if (path.getFileName().toString().equals("pid")) {
                Files.writeString(path, Long.toString(ProcessHandle.current().pid()));
                Thread.sleep(30000);
            }
            // 先观察到落盘日志才允许退出，防止退回到进程结束后一次性输出。
            while (!Files.exists(path) || !Files.readString(path).contains("第一个用例")) Thread.sleep(20);
            System.exit(7);
        }
    }
}
