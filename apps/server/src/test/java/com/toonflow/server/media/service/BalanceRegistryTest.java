package com.toonflow.server.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.toonflow.server.common.BusinessException;
import java.util.Map;
import org.junit.jupiter.api.Test;

class BalanceRegistryTest {
    private final BalanceRegistry registry = new BalanceRegistry();
    private final String account = "a".repeat(64);

    @Test
    void rejectsMixedUserSubscriptionsWithoutRegisteringAnyAccount() {
        String other = "b".repeat(64);
        registry.publish(1, account, Map.of("amount", 10));
        registry.publish(2, other, Map.of("amount", 20));

        BusinessException error = assertThrows(BusinessException.class,
                () -> registry.subscribe(1, account + "," + other));

        assertThat(error.getStatus()).isEqualTo(404);
        assertThat(registry.subscribed(account)).isFalse();
        assertThat(registry.subscribed(other)).isFalse();
    }

    @Test
    void slowSubscriberReceivesLatestBalanceOnlyAndCanDisconnect() throws InterruptedException {
        var initial = registry.publish(1, account, Map.of("amount", 10));
        try (var stream = registry.subscribe(1, account + "," + account)) {
            assertThat(registry.subscribed(account)).isTrue();
            assertThat(stream.next()).containsExactly(initial);
            registry.publish(1, account, Map.of("amount", 9));
            var latest = registry.publish(1, account, Map.of("amount", 8));
            assertThat(stream.next()).containsExactly(latest);
        }
        assertThat(registry.subscribed(account)).isFalse();
    }
}
