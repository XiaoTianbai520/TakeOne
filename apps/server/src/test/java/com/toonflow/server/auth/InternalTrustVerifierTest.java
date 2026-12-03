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
}