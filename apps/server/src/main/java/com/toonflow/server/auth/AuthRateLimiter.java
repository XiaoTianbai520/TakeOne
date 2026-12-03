package com.toonflow.server.auth;

import com.toonflow.server.common.BusinessException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 登录 / 注册防爆破限流（TBD-IMP-04）：按「客户端 IP」与「目标用户名」双维度滑动窗口。
 * 参数经 application.yml 可配置；触发后返回 429 与 retryAfterSeconds。
 */
@Component
public class AuthRateLimiter {
    private final int maxFailures;
    private final Duration window;
    private final Duration cooldown;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public AuthRateLimiter(
            @Value("${toonflow.auth.rate-limit.max-failures:10}") int maxFailures,
            @Value("${toonflow.auth.rate-limit.window-seconds:300}") long windowSeconds,
            @Value("${toonflow.auth.rate-limit.cooldown-seconds:300}") long cooldownSeconds) {
        if (maxFailures < 1 || windowSeconds < 1 || cooldownSeconds < 1) {
            throw new IllegalArgumentException("限流参数必须为正整数");
        }
        this.maxFailures = maxFailures;
        this.window = Duration.ofSeconds(windowSeconds);
        this.cooldown = Duration.ofSeconds(cooldownSeconds);
    }

    /** 在尝试验证密码前调用：已处于冷却期直接 429。 */
    public void check(String ip, String username) {
        long now = System.currentTimeMillis();
        long wait = Math.max(remaining("ip:" + ip, now), remaining("user:" + normalize(username), now));
        if (wait > 0) {
            throw new BusinessException(429, "请求过于频繁，请稍后重试",
                    Map.of("retryAfterSeconds", (int) Math.ceil(wait / 1000.0)));
        }
    }

    public void recordFailure(String ip, String username) {
        long now = System.currentTimeMillis();
        bump("ip:" + ip, now);
        bump("user:" + normalize(username), now);
    }

    public void recordSuccess(String username) {
        windows.remove("user:" + normalize(username));
        // 成功登录不清 IP 计数，防止同一 IP 轮换用户名绕过窗口。
    }

    private long remaining(String key, long now) {
        Window window = windows.get(key);
        if (window == null) {
            return 0;
        }
        synchronized (window) {
            prune(window, now);
            if (window.failures.size() < maxFailures) {
                return 0;
            }
            long unlockAt = window.failures.getLast() + cooldown.toMillis();
            long left = unlockAt - now;
            if (left <= 0) {
                window.failures.clear();
                windows.remove(key, window);
                return 0;
            }
            return left;
        }
    }

    private void bump(String key, long now) {
        Window window = windows.computeIfAbsent(key, ignored -> new Window());
        synchronized (window) {
            prune(window, now);
            window.failures.addLast(now);
        }
        // ACT: 只清理被访问到的键；条目规模与攻击 IP 数同阶，超出后由 prune 自然淘汰。
        if (windows.size() > 10_000) {
            windows.entrySet().removeIf(entry -> {
                synchronized (entry.getValue()) {
                    prune(entry.getValue(), now);
                    return entry.getValue().failures.isEmpty();
                }
            });
        }
    }

    private void prune(Window entry, long now) {
        long floor = now - window.toMillis();
        while (!entry.failures.isEmpty() && entry.failures.getFirst() < floor) {
            entry.failures.removeFirst();
        }
    }

    private String normalize(String username) {
        return username == null ? "" : username.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static final class Window {
        private final Deque<Long> failures = new ArrayDeque<>();
    }
}
