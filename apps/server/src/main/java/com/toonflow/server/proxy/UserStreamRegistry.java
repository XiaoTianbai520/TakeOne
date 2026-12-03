package com.toonflow.server.proxy;

import java.io.InputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 按用户登记仍在进行的长连接上游流（Agent NDJSON、SSE、Chunked JSON 代理），
 * 供账号封禁 / 强制删号时立即关闭上游连接。关闭响应体即触发 java.net.http 取消底层交换，
 * Bun 侧据此进入既有的断连取消（AbortController），无需新增任何对外接口。
 *
 * <p>ACT: 登记仅覆盖「经 Java 代理且仍在读流」的请求；进程内且不经过 HTTP 的任务（如由
 * agentRuntime 内部排程、客户端已断连后仍在收尾的逻辑）不在此表内，由 Runtime 自身按用户清理。</p>
 */
@Component
public class UserStreamRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(UserStreamRegistry.class);

    private final ConcurrentHashMap<Long, Set<Registration>> byUser = new ConcurrentHashMap<>();

    /** 登记用户的一条上游流；返回句柄用于在流结束时注销。 */
    public Registration register(long userId, InputStream upstream, Runnable abort) {
        Registration registration = new Registration(userId, upstream, abort);
        byUser.computeIfAbsent(userId, key -> ConcurrentHashMap.newKeySet()).add(registration);
        return registration;
    }

    /** 立即关闭该用户全部进行中的上游流；返回被中止的数量。 */
    public int abortAll(long userId) {
        Set<Registration> registrations = byUser.get(userId);
        if (registrations == null) {
            return 0;
        }
        int count = 0;
        for (Registration registration : registrations) {
            if (registration.abort()) {
                count++;
            }
        }
        LOG.info("event=user_streams_aborted userId={} count={}", userId, count);
        return count;
    }

    public int activeCount(long userId) {
        Set<Registration> registrations = byUser.get(userId);
        return registrations == null ? 0 : registrations.size();
    }

    public final class Registration {
        private final long userId;
        private final InputStream upstream;
        private final Runnable abort;
        private volatile boolean closed;

        private Registration(long userId, InputStream upstream, Runnable abort) {
            this.userId = userId;
            this.upstream = upstream;
            this.abort = abort;
        }

        /** 中止本轮上游（幂等）；Java 流通过关闭响应体取消底层交换。 */
        public boolean abort() {
            if (closed) {
                return false;
            }
            closed = true;
            try {
                if (upstream != null) {
                    upstream.close();
                }
            } catch (java.io.IOException exception) {
                LOG.debug("event=user_stream_close_failed userId={} errorType={}", userId,
                        exception.getClass().getSimpleName());
            }
            if (abort != null) {
                abort.run();
            }
            return true;
        }

        public void release() {
            closed = true;
            Set<Registration> registrations = byUser.get(userId);
            if (registrations != null) {
                registrations.remove(this);
                if (registrations.isEmpty()) {
                    byUser.remove(userId, registrations);
                }
            }
        }
    }
}