package com.toonflow.server.auth;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * 内部受信判定器单元测试：常量时间令牌比较、回环默认信任、配置受信主机精确比对、
 * 拒绝转发头与任意网段。不依赖数据库。
 */
class InternalTrustVerifierTest {
    private static final String TOKEN = "unit-test-token-abcdef";

    private static HttpServletRequest request(String remoteAddr, String token) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr(remoteAddr);
        if (token != null) {
            request.addHeader("X-Toonflow-Internal-Token", token);
        }
        return request;
    }

    @Test
    void loopbackWithCorrectTokenIsTrusted() {
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "");
        assertThat(verifier.isTrusted(request("127.0.0.1", TOKEN))).isTrue();
        assertThat(verifier.isTrusted(request("::1", TOKEN))).isTrue();
        assertThat(verifier.isTrusted(request("0:0:0:0:0:0:0:1", TOKEN))).isTrue();
    }

    @Test
    void wrongOrMissingTokenIsRejectedEvenFromLoopback() {
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "");
        assertThat(verifier.isTrusted(request("127.0.0.1", "wrong"))).isFalse();
        assertThat(verifier.isTrusted(request("127.0.0.1", null))).isFalse();
        assertThat(verifier.isTrusted(request("127.0.0.1", TOKEN + "x"))).isFalse();
    }

    @Test
    void emptyConfiguredTokenDisablesInternalTrust() {
        InternalTrustVerifier verifier = new InternalTrustVerifier("", "");
        assertThat(verifier.isTrusted(request("127.0.0.1", ""))).isFalse();
        assertThat(verifier.isTrusted(request("127.0.0.1", null))).isFalse();
    }

    @Test
    void nonLoopbackWithoutConfiguredHostIsRejected() {
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "");
        assertThat(verifier.isTrusted(request("8.8.8.8", TOKEN))).isFalse();
        assertThat(verifier.isTrusted(request("172.18.0.3", TOKEN))).isFalse();
        assertThat(verifier.isTrusted(request("192.168.1.50", TOKEN))).isFalse();
    }

    @Test
    void configuredTrustedHostMatchesResolvedAddressExactly() throws Exception {
        // 用本机主机名作为受信主机：解析出的地址与 remoteAddr 精确一致才放行。
        String localHost = InetAddress.getLocalHost().getHostName();
        InetAddress resolved = InetAddress.getByName(localHost);
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, localHost);
        assertThat(verifier.isTrusted(request(resolved.getHostAddress(), TOKEN))).isTrue();
        // 其他地址即使同网段也不放行。
        assertThat(verifier.isTrusted(request("203.0.113.9", TOKEN))).isFalse();
    }

    @Test
    void forwardedHeadersAreNeverConsulted() {
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "");
        MockHttpServletRequest spoofed = new MockHttpServletRequest();
        spoofed.setRemoteAddr("8.8.8.8");
        spoofed.addHeader("X-Toonflow-Internal-Token", TOKEN);
        spoofed.addHeader("X-Forwarded-For", "127.0.0.1");
        spoofed.addHeader("X-Real-IP", "127.0.0.1");
        assertThat(verifier.isTrusted(spoofed)).isFalse();
    }

    @Test
    void unresolvableTrustedHostFailsClosed() {
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "no-such-host.invalid");
        assertThat(verifier.isTrusted(request("127.0.0.1", TOKEN))).isTrue();
        assertThat(verifier.isTrusted(request("8.8.8.8", TOKEN))).isFalse();
    }

    @Test
    void hostBecomesResolvableAfterStartup() throws Exception {
        // 模拟 Compose 启动顺序：server 先启动时 agentRuntime 尚未就绪（解析失败），
        // 容器随后上线，后续请求必须能正常通过校验，而不是被启动时的空快照永久拒绝。
        InetAddress runtimeAddress = InetAddress.getByName("172.18.0.5");
        java.util.concurrent.atomic.AtomicReference<InetAddress[]> current =
                new java.util.concurrent.atomic.AtomicReference<>(null);
        InternalTrustVerifier.HostResolver resolver = host -> {
            InetAddress[] addresses = current.get();
            if (addresses == null) {
                throw new java.net.UnknownHostException(host);
            }
            return addresses;
        };
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "agentRuntime", resolver);
        // 启动时主机未就绪：非回环来源被拒绝。
        assertThat(verifier.isTrusted(request("172.18.0.5", TOKEN))).isFalse();
        // 容器上线后按需解析放行。
        current.set(new InetAddress[] {runtimeAddress});
        assertThat(verifier.isTrusted(request("172.18.0.5", TOKEN))).isTrue();
    }

    @Test
    void containerIpChangeIsPickedUpOnLaterRequests() throws Exception {
        // 模拟 agentRuntime 重启更换容器 IP：旧 IP 不再受信，新 IP 按需解析后受信。
        java.util.concurrent.atomic.AtomicReference<InetAddress[]> current =
                new java.util.concurrent.atomic.AtomicReference<>(new InetAddress[] {InetAddress.getByName("172.18.0.5")});
        InternalTrustVerifier.HostResolver resolver = host -> current.get();
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "agentRuntime", resolver);
        assertThat(verifier.isTrusted(request("172.18.0.5", TOKEN))).isTrue();
        // 重启后换 IP。
        current.set(new InetAddress[] {InetAddress.getByName("172.18.0.9")});
        assertThat(verifier.isTrusted(request("172.18.0.5", TOKEN))).isFalse();
        assertThat(verifier.isTrusted(request("172.18.0.9", TOKEN))).isTrue();
    }

    @Test
    void externalRequestWithWrongTokenNeverTriggersHostResolution() {
        // 常量时间令牌比较短路：未持合法令牌的外部请求不会触发 DNS 解析（防放大）。
        java.util.concurrent.atomic.AtomicInteger resolutions = new java.util.concurrent.atomic.AtomicInteger();
        InternalTrustVerifier.HostResolver resolver = host -> {
            resolutions.incrementAndGet();
            return new InetAddress[] {InetAddress.getByName("172.18.0.5")};
        };
        InternalTrustVerifier verifier = new InternalTrustVerifier(TOKEN, "agentRuntime", resolver);
        assertThat(verifier.isTrusted(request("172.18.0.5", "wrong-token"))).isFalse();
        assertThat(verifier.isTrusted(request("172.18.0.5", null))).isFalse();
        assertThat(resolutions.get()).isZero();
        // 合法令牌才触发解析。
        assertThat(verifier.isTrusted(request("172.18.0.5", TOKEN))).isTrue();
        assertThat(resolutions.get()).isPositive();
    }
}