package com.toonflow.server.auth;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 内部受信调用统一判定器（DEC-11）：SessionCookieInterceptor 与 UserIdentity 共用同一套边界。
 * 必须同时满足「来源地址受信」与「携带正确 TOONFLOW_INTERNAL_TOKEN（常量时间比较）」：
 * <ul>
 *   <li>来源默认仅信任回环地址（127.0.0.1 / ::1），兼容本机裸跑；</li>
 *   <li>双容器部署经 toonflow.trusted-internal-hosts / TOONFLOW_TRUSTED_INTERNAL_HOSTS
 *       显式登记内部服务主机名，按解析出的 InetAddress 精确比对远端地址；</li>
 *   <li>绝不读取 X-Forwarded-For 等转发头，也不放行任意网段。</li>
 * </ul>
 *
 * <p>受信主机按需实时解析而非启动时一次性快照：Compose 中 server 先于 agentRuntime 启动，
 * 且 agentRuntime 重启可能更换容器 IP。isTrusted 先以常量时间令牌比较短路拦截外部请求，
 * 只有持合法令牌的对端才会触发主机解析，因此按需 DNS 查询不会被外部流量放大。</p>
 */
@Component
public class InternalTrustVerifier {
    private static final Logger LOG = LoggerFactory.getLogger(InternalTrustVerifier.class);
    public static final String TOKEN_HEADER = "X-Toonflow-Internal-Token";

    /** 可注入的主机解析器，便于测试模拟「启动时未就绪、后续上线 / 换 IP」。 */
    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final byte[] internalToken;
    private final List<String> trustedHostNames;
    private final HostResolver resolver;

    @org.springframework.beans.factory.annotation.Autowired
    public InternalTrustVerifier(@Value("${TOONFLOW_INTERNAL_TOKEN:}") String internalToken,
            @Value("${toonflow.trusted-internal-hosts:}") String trustedInternalHosts) {
        this(internalToken, trustedInternalHosts, InetAddress::getAllByName);
    }

    public InternalTrustVerifier(String internalToken, String trustedInternalHosts, HostResolver resolver) {
        this.internalToken = (internalToken == null ? "" : internalToken.trim())
                .getBytes(StandardCharsets.UTF_8);
        List<String> names = new ArrayList<>();
        for (String host : (trustedInternalHosts == null ? "" : trustedInternalHosts).split(",")) {
            String name = host.trim();
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        this.trustedHostNames = List.copyOf(names);
        this.resolver = resolver;
        // JVM 默认对失败解析永久负缓存（networkaddress.cache.negative.ttl），会把「启动时容器尚未就绪」
        // 固化成永久不可解析。这里确保负缓存不永久生效；正向缓存沿用 JVM 默认短 TTL。
        ensureNegativeCacheNotPermanent();
    }

    /** 请求是否来自持有内部令牌的可信对端；两个条件缺一不可。 */
    public boolean isTrusted(HttpServletRequest request) {
        return tokenMatches(request.getHeader(TOKEN_HEADER)) && sourceTrusted(request.getRemoteAddr());
    }

    private boolean tokenMatches(String header) {
        if (internalToken.length == 0 || header == null) {
            return false;
        }
        return MessageDigest.isEqual(internalToken, header.getBytes(StandardCharsets.UTF_8));
    }

    private boolean sourceTrusted(String remoteAddr) {
        if (remoteAddr == null || remoteAddr.isBlank()) {
            return false;
        }
        final InetAddress address;
        try {
            // getByName 对字面量 IP 不做 DNS 查询；remoteAddr 恒为对端真实地址。
            address = InetAddress.getByName(remoteAddr);
        } catch (UnknownHostException exception) {
            return false;
        }
        if (address.isLoopbackAddress()) {
            return true;
        }
        // 非回环来源：按需实时解析受信主机名，覆盖容器启动顺序与重启换 IP。
        for (String host : trustedHostNames) {
            try {
                for (InetAddress trusted : resolver.resolve(host)) {
                    if (trusted.equals(address)) {
                        return true;
                    }
                }
            } catch (UnknownHostException exception) {
                // 主机暂未就绪：本次按不受信处理，下次请求重新解析，不永久放弃。
                LOG.debug("event=trusted_internal_host_unresolved host={}", host);
            }
        }
        return false;
    }

    private static void ensureNegativeCacheNotPermanent() {
        try {
            String ttl = java.security.Security.getProperty("networkaddress.cache.negative.ttl");
            // 默认值 "10" 或正数均可；"-1" 表示永久负缓存，需要改为有限值。
            if (ttl == null || Integer.parseInt(ttl.trim()) < 0) {
                java.security.Security.setProperty("networkaddress.cache.negative.ttl", "0");
            }
        } catch (NumberFormatException exception) {
            java.security.Security.setProperty("networkaddress.cache.negative.ttl", "0");
        }
    }
}