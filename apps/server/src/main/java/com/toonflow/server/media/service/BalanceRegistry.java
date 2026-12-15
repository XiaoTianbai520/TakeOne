package com.toonflow.server.media.service;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.entity.AiMediaProvider;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** 只缓存余额快照和账户摘要，进程重启后由客户端重新查询。 */
public final class BalanceRegistry {
    private static final int MAX_ACCOUNTS = 4096;
    private final SecretKeySpec secret;
    private final LinkedHashMap<String, Account> accounts = new LinkedHashMap<>(16, 0.75f, true);
    private long revision;

    public record Snapshot(String accountId, Map<String, Object> balance, long revision) {}

    private record Account(long userId, Snapshot snapshot, Set<Subscription> subscribers) {}

    BalanceRegistry() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        secret = new SecretKeySpec(key, "HmacSHA256");
    }

    String accountId(AiMediaProvider provider) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(secret);
            String context = provider.getUserId() + ":" + provider.getProviderId() + ":"
                    + provider.getRevision() + ":" + provider.getConfig();
            return HexFormat.of().formatHex(mac.doFinal(context.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法初始化余额账户摘要", ex);
        }
    }

    synchronized boolean subscribed(String id) {
        Account account = accounts.get(id);
        return account != null && !account.subscribers().isEmpty();
    }

    synchronized Snapshot publish(long userId, String id, Map<String, Object> balance) {
        Account previous = accounts.get(id);
        if (previous == null && accounts.size() >= MAX_ACCOUNTS) {
            // 只淘汰未订阅的旧快照，活跃连接持有的快照在关闭后再释放。
            var iterator = accounts.values().iterator();
            while (iterator.hasNext()) {
                if (iterator.next().subscribers().isEmpty()) {
                    iterator.remove();
                    break;
                }
            }
        }
        Snapshot snapshot = new Snapshot(id, balance, ++revision);
        Set<Subscription> subscribers = previous == null ? new LinkedHashSet<>() : previous.subscribers();
        accounts.put(id, new Account(userId, snapshot, subscribers));
        subscribers.forEach(subscription -> subscription.changed.offer(true));
        return snapshot;
    }

    public synchronized Subscription subscribe(long userId, String ids) {
        if (ids == null || ids.length() > 6499 || !ids.matches("[a-f0-9]{64}(,[a-f0-9]{64}){0,99}")) {
            throw new BusinessException(400, "余额账户参数错误", null);
        }
        List<String> keys = Arrays.stream(ids.split(",")).distinct().toList();
        for (String id : keys) {
            Account account = accounts.get(id);
            if (account == null || account.userId() != userId) {
                throw new BusinessException(404, "余额账户已失效，请刷新余额", null);
            }
        }
        Subscription subscription = new Subscription(keys);
        keys.forEach(id -> accounts.get(id).subscribers().add(subscription));
        return subscription;
    }

    public final class Subscription implements AutoCloseable {
        private final List<String> ids;
        // 慢连接只需通知一次，唤醒后按版本取最新快照，不在注册表锁内写网络。
        private final ArrayBlockingQueue<Boolean> changed = new ArrayBlockingQueue<>(1);
        private long lastRevision;

        private Subscription(List<String> ids) {
            this.ids = ids;
        }

        public List<Snapshot> next() throws InterruptedException {
            if (lastRevision != 0) {
                changed.poll(20, TimeUnit.SECONDS);
            }
            synchronized (BalanceRegistry.this) {
                changed.clear();
                List<Snapshot> updates = ids.stream().map(id -> accounts.get(id).snapshot())
                        .filter(value -> value.revision() > lastRevision).toList();
                lastRevision = revision;
                return updates;
            }
        }

        @Override
        public void close() {
            synchronized (BalanceRegistry.this) {
                for (String id : ids) {
                    Account account = accounts.get(id);
                    if (account != null && account.subscribers().remove(this)
                            && account.subscribers().isEmpty() && accounts.size() > MAX_ACCOUNTS) {
                        accounts.remove(id);
                    }
                }
            }
        }
    }
}
