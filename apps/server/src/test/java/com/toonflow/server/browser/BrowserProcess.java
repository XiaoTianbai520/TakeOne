package com.toonflow.server.browser;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class BrowserProcess {
    private BrowserProcess() {}

    static int run(ProcessBuilder runner, Path local, Path log, PrintStream console, Duration timeout)
            throws Exception {
        Files.createDirectories(local.getParent());
        Files.createDirectories(log.getParent());
        // 只向 Surefire 和共享归档转发本次 reporter 标记的行。Node 警告等原始输出留在本机。
        String prefix = "e2e-" + UUID.randomUUID() + " ";
        runner.environment().put("E2E_REPORT_PREFIX", prefix);
        Process process = runner.redirectErrorStream(true).start();
        var pump = new FutureTask<Void>(() -> {
            try (var input = process.inputReader(StandardCharsets.UTF_8);
                    var raw = Files.newBufferedWriter(local);
                    var shared = Files.newBufferedWriter(log)) {
                String line;
                while ((line = input.readLine()) != null) {
                    boolean report = line.startsWith(prefix);
                    if (report) line = "[e2e] " + line.substring(prefix.length());
                    raw.write(line);
                    raw.newLine();
                    raw.flush();
                    if (report) {
                        shared.write(line);
                        shared.newLine();
                        shared.flush();
                        console.println(line);
                        console.flush();
                    }
                }
            } catch (IOException error) {
                stop(process);
                throw error;
            }
            return null;
        });
        try {
            Thread.startVirtualThread(pump);
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new TimeoutException("Playwright 总执行时间超过 " + timeout);
            }
            pump.get(5, TimeUnit.SECONDS);
            return process.exitValue();
        } finally {
            if (process.isAlive()) {
                stop(process);
                process.waitFor(5, TimeUnit.SECONDS);
            }
            if (!pump.isDone()) pump.cancel(true);
        }
    }

    private static void stop(Process process) {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }
}
