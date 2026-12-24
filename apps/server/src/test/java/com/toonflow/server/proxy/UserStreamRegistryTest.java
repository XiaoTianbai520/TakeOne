package com.toonflow.server.proxy;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class UserStreamRegistryTest {
    @Test
    void cancelsOnlyTargetUsersLiveStreamsAndReleasesEachHandleOnce() {
        UserStreamRegistry registry = new UserStreamRegistry();
        AtomicInteger cancelled = new AtomicInteger();
        AtomicInteger other = new AtomicInteger();
        var active = registry.register(1L, cancelled::incrementAndGet);
        var completed = registry.register(1L, cancelled::incrementAndGet);
        var peer = registry.register(2L, other::incrementAndGet);
        completed.release();

        assertThat(registry.abortAll(1L)).isEqualTo(1);
        assertThat(registry.abortAll(1L)).isZero();
        assertThat(cancelled.get()).isEqualTo(1);
        assertThat(other.get()).isZero();
        assertThat(registry.activeCount(1L)).isEqualTo(1);
        active.release();
        active.release();
        assertThat(registry.activeCount(1L)).isZero();
        assertThat(registry.activeCount(2L)).isEqualTo(1);
        peer.release();
    }
}
