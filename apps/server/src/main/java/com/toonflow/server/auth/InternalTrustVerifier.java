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
 */
@Component
public class InternalTrustVerifier {
    private static final Logger LOG = LoggerFactory.getLogger(InternalTrustVerifier.class);
    public static final String TOKEN_HEADER = "X-Toonflow-Internal-Token";

    private final byte[] internalToken;
    /** 启动时解析一次的受信内部主机地址；解析失败只告警并按不受信处理，不放宽边界。 */
    private final List<InetAddress> trustedHostAddresses;

    public InternalTrustVerifier(@Value("${TOONFLOW_INTERNAL_TOKEN:}") String internalToken,
            @Value("${toonflow.trusted-internal-hosts:}") String trustedInternalHosts) {
        this.internalToken = (internalToken == null ? "" : internalToken.trim())
                .getBytes(StandardCharsets.UTF_8);
        List<InetAddress> resolved = new ArrayList<>();
        for (String host : (trustedInternalHosts == null ? "" : trustedInternalHosts).split(",")) {
            String name = host.trim();
            if (name.isEmpty()) {
                continue;
            }
            try {
                // getAllByName 覆盖服务名背后的全部 A/AAAA 记录（如 Compose 重启后更换的容器 IP）。
                resolved.addAll(List.of(InetAddress.getAllByName(name)));
            } catch (UnknownHostException exception) {
                LOG.warn("event=trusted_internal_host_unresolved host={}", name);
            }
        }
        this.trustedHostAddresses = List.copyOf(resolved);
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
        try {
            // getByName 对字面量 IP 不做 DNS 查询；remoteAddr 恒为对端真实地址。
            InetAddress address = InetAddress.getByName(remoteAddr);
            if (address.isLoopbackAddress()) {
                return true;
            }
            for (InetAddress trusted : trustedHostAddresses) {
                if (trusted.equals(address)) {
                    return true;
                }
            }
            return false;
        } catch (UnknownHostException exception) {
            return false;
        }
    }
}