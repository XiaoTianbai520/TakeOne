package com.toonflow.server.media.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.toonflow.server.common.BusinessException;
import com.toonflow.server.media.service.MediaNetworkGuard.NormalizedEndpoint;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MediaNetworkGuardTest {

    private static MediaNetworkGuard guardWithDns(Map<String, List<InetAddress>> dnsMap, boolean allowPrivateNetwork) {
        return new MediaNetworkGuard(allowPrivateNetwork, host -> {
            List<InetAddress> addresses = dnsMap.get(host.toLowerCase());
            if (addresses == null) {
                throw new UnknownHostException("Unresolvable host in test: " + host);
            }
            return addresses.toArray(InetAddress[]::new);
        });
    }

    private static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Test
    void normalizesEndpointAndBuildsStableServiceKeyAcrossLocalhostAliases() {
        MediaNetworkGuard guard = guardWithDns(Map.of(), false);

        NormalizedEndpoint fromLocalhost = guard.normalizeComfyUiEndpoint("HTTP://LOCALHOST:8188/");
        NormalizedEndpoint fromIpv4 = guard.normalizeComfyUiEndpoint("http://127.0.0.1:8188///");
        NormalizedEndpoint fromIpv6 = guard.normalizeComfyUiEndpoint("http://[::1]:8188");
        NormalizedEndpoint publicDefaultPort = guard.normalizeComfyUiEndpoint("https://GPU.Example.COM:443/");

        assertThat(fromLocalhost.endpointUrl()).isEqualTo("http://localhost:8188");
        assertThat(fromLocalhost.endpointOrigin()).isEqualTo("http://localhost:8188");
        assertThat(fromIpv4.endpointUrl()).isEqualTo("http://127.0.0.1:8188");
        assertThat(fromIpv4.endpointOrigin()).isEqualTo("http://127.0.0.1:8188");
        assertThat(fromIpv6.endpointUrl()).isEqualTo("http://[::1]:8188");

        // 同机不同回环写法映射到同一稳定物理队列身份
        assertThat(fromLocalhost.serviceKey())
                .isEqualTo(fromIpv4.serviceKey())
                .isEqualTo(fromIpv6.serviceKey())
                .isEqualTo("comfyui:http://127.0.0.1:8188");

        assertThat(publicDefaultPort.endpointUrl()).isEqualTo("https://gpu.example.com");
        assertThat(publicDefaultPort.endpointOrigin()).isEqualTo("https://gpu.example.com:443");
        assertThat(publicDefaultPort.serviceKey()).isEqualTo("comfyui:https://gpu.example.com:443");
    }

    @Test
    void rejectsInvalidSchemesUserinfoAndQueryInComfyUiEndpoint() {
        MediaNetworkGuard guard = guardWithDns(Map.of(), false);

        assertThatThrownBy(() -> guard.normalizeComfyUiEndpoint("file:///etc/passwd"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus()).isEqualTo(400);

        assertThatThrownBy(() -> guard.normalizeComfyUiEndpoint("http://user:pass@127.0.0.1:8188"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus()).isEqualTo(400);

        assertThatThrownBy(() -> guard.normalizeComfyUiEndpoint("http://127.0.0.1:8188?token=abc"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus()).isEqualTo(400);
    }

    @Test
    void genericHttpValidationBlocksPrivateMetadataAndLoopbackAddresses() {
        MediaNetworkGuard guard = guardWithDns(Map.of(
                "api.public.example", List.of(ip("93.184.216.34")),
                "rebind.attacker.example", List.of(ip("192.168.1.25")),
                "127.0.0.1", List.of(ip("127.0.0.1")),
                "169.254.169.254", List.of(ip("169.254.169.254")),
                "10.0.0.8", List.of(ip("10.0.0.8")),
                "fc00::1", List.of(ip("fc00::1"))
        ), false);

        // 公网地址放行
        guard.validateGenericHttpUrl("https://api.public.example/v1/images", true);

        for (String blocked : List.of(
                "http://localhost:8188/prompt",
                "http://127.0.0.1:8188/prompt",
                "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.8:8188/prompt",
                "http://[fc00::1]:8188/prompt",
                "https://rebind.attacker.example/v1")) {
            assertThatThrownBy(() -> guard.validateGenericHttpUrl(blocked, true))
                    .as("Generic HTTP must block %s", blocked)
                    .isInstanceOf(BusinessException.class)
                    .extracting(ex -> ((BusinessException) ex).getStatus()).isEqualTo(403);
        }
    }

    @Test
    void comfyUiValidationAllowsExactAuthorizedIntranetEndpointAndRejectsOthers() {
        MediaNetworkGuard guard = guardWithDns(Map.of(
                "127.0.0.1", List.of(ip("127.0.0.1")),
                "192.168.1.50", List.of(ip("192.168.1.50")),
                "169.254.169.254", List.of(ip("169.254.169.254")),
                "gpu.public.example", List.of(ip("93.184.216.34")),
                "sneaky.public.example", List.of(ip("192.168.1.50"))
        ), false);

        Set<String> authorized = Set.of("http://127.0.0.1:8188", "http://192.168.1.50:8188");

        // 精确授权地址与公网地址均允许
        NormalizedEndpoint localOk = guard.validateComfyUiTarget("http://127.0.0.1:8188", authorized, true);
        assertThat(localOk.serviceKey()).isEqualTo("comfyui:http://127.0.0.1:8188");

        NormalizedEndpoint lanOk = guard.validateComfyUiTarget("http://192.168.1.50:8188/", authorized, true);
        assertThat(lanOk.endpointOrigin()).isEqualTo("http://192.168.1.50:8188");

        NormalizedEndpoint publicOk = guard.validateComfyUiTarget("https://gpu.public.example", authorized, true);
        assertThat(publicOk.endpointOrigin()).isEqualTo("https://gpu.public.example:443");

        // 端口不同、协议不同、未授权内网、DNS 解析到内网、云元数据均拒绝
        for (String blocked : List.of(
                "http://127.0.0.1:8189",
                "https://127.0.0.1:8188",
                "http://192.168.1.51:8188",
                "http://sneaky.public.example:8188",
                "http://169.254.169.254:80")) {
            assertThatThrownBy(() -> guard.validateComfyUiTarget(blocked, authorized, true))
                    .as("ComfyUI must block unauthorized target %s", blocked)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> {
                        BusinessException be = (BusinessException) ex;
                        assertThat(be.getStatus()).isEqualTo(403);
                        assertThat(be.getData()).isEqualTo(Map.of("code", "ENDPOINT_NOT_AUTHORIZED"));
                    });
        }
    }

    @Test
    void rejectsCloudMetadataEvenIfAddedToAuthorizedEndpointSet() {
        MediaNetworkGuard guard = guardWithDns(Map.of(
                "169.254.169.254", List.of(ip("169.254.169.254"))
        ), false);

        assertThatThrownBy(() -> guard.validateAuthorizableIntranetEndpoint("http://169.254.169.254:80"))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus()).isEqualTo(400);

        assertThatThrownBy(() -> guard.validateComfyUiTarget(
                "http://169.254.169.254:80", Set.of("http://169.254.169.254:80"), true))
                .isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getStatus()).isEqualTo(403);
    }
}
