package com.toonflow.server.proxy;

import java.io.InputStream;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** 按用户登记活跃流，供管理操作关闭上游输入流或中断当前订阅。 */
@Component
public class UserStreamRegistry {
    private static final Logger LOG = LoggerFactory.getLogger(UserStreamRegistry.class);

    private final ConcurrentHashMap<Long, Set<Registration>> byUser = new ConcurrentHashMap<>();

    /** 登记用户的一条上游流；返回句柄用于在流结束时注销。 */
    public Registration register(long userId, InputStream upstream, Runnable abort) {
        Registration registration = new Registration(userId, upstream, abort);
        byUser.compute(userId, (key, existing) -> {
            Set<Registration> active = existing == null ? ConcurrentHashMap.newKeySet() : existing;
            active.add(registration);
            return active;
        });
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
        public synchronized boolean abort() {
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

        public synchronized void release() {
            closed = true;
            byUser.computeIfPresent(userId, (key, active) -> {
                active.remove(this);
                return active.isEmpty() ? null : active;
            });
        }
    }
}