package com.toonflow.server.media.service;

import com.toonflow.server.common.BusinessException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 媒体供应商统一网络目标校验器。
 * 区分通用 HTTP 声明式供应商（默认严禁访问本机/内网/保留地址）与 ComfyUI 服务实例
 * （允许公网地址以及经系统管理员精确授权的本机/内网 scheme://host:port 地址），
 * 并提供规范化地址与稳定的物理服务队列标识（serviceKey）。
 */
@Component
public class MediaNetworkGuard {

    public static final String CODE_ENDPOINT_NOT_AUTHORIZED = "ENDPOINT_NOT_AUTHORIZED";

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public record NormalizedEndpoint(
            String endpointUrl,
            String endpointOrigin,
            String serviceKey,
            String scheme,
            String host,
            int port,
            String basePath) {
    }

    private final boolean allowPrivateNetwork;
    private final HostResolver hostResolver;

    @Autowired
    public MediaNetworkGuard(
            @Value("${toonflow.media.allow-private-network:false}") boolean allowPrivateNetwork) {
        this(allowPrivateNetwork, InetAddress::getAllByName);
    }

    public MediaNetworkGuard(boolean allowPrivateNetwork, HostResolver hostResolver) {
        this.allowPrivateNetwork = allowPrivateNetwork;
        this.hostResolver = hostResolver == null ? InetAddress::getAllByName : hostResolver;
    }

    /**
     * 规范化 ComfyUI 服务地址并生成稳定物理服务身份（serviceKey）。
     */
    public NormalizedEndpoint normalizeComfyUiEndpoint(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessException(400, "ComfyUI 服务地址不能为空", null);
        }
        String trimmed = rawUrl.trim();
        if (trimmed.length() > 1024) {
            throw new BusinessException(400, "ComfyUI 服务地址长度不能超过 1024 个字符", null);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, "ComfyUI 服务地址格式非法", null);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BusinessException(400, "ComfyUI 服务地址仅支持 http 或 https 协议", null);
        }
        if (uri.getRawUserInfo() != null) {
            throw new BusinessException(400, "ComfyUI 服务地址不允许包含内嵌认证信息，请使用独立的认证配置", null);
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new BusinessException(400, "ComfyUI 服务地址不允许包含查询参数或锚点", null);
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new BusinessException(400, "ComfyUI 服务地址缺少主机名", null);
        }
        String bareHost = stripIpv6Brackets(rawHost).toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port == -1) {
            port = "https".equals(scheme) ? 443 : 80;
        } else if (port < 1 || port > 65535) {
            throw new BusinessException(400, "ComfyUI 服务端口范围必须为 1..65535", null);
        }

        String rawPath = uri.getRawPath();
        String basePath = normalizeBasePath(rawPath);
        String formattedHost = formatHostForUrl(bareHost);
        boolean isDefaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);

        String endpointOrigin = scheme + "://" + formattedHost + ":" + port;
        String endpointUrl = scheme + "://" + formattedHost + (isDefaultPort ? "" : ":" + port) + basePath;
        String canonicalHost = isLoopbackAlias(bareHost) ? "127.0.0.1" : formattedHost;
        String serviceKey = "comfyui:" + scheme + "://" + canonicalHost + ":" + port + basePath;
        return new NormalizedEndpoint(endpointUrl, endpointOrigin, serviceKey, scheme, bareHost, port, basePath);
    }

    /**
     * 校验管理员待登记的精确授权内网 ComfyUI 服务地址。
     */
    public NormalizedEndpoint validateAuthorizableIntranetEndpoint(String rawUrl) {
        NormalizedEndpoint normalized = normalizeComfyUiEndpoint(rawUrl);
        if (!normalized.basePath().isEmpty()) {
            throw new BusinessException(400, "授权地址只需填写协议、主机与端口（如 http://127.0.0.1:8188），无需附带子路径", null);
        }
        InetAddress[] resolved = tryResolve(normalized.host());
        if (isForbiddenMetadataTarget(normalized.host(), resolved)) {
            throw new BusinessException(400, "禁止授权云元数据或链路本地地址", null);
        }
        return normalized;
    }

    /**
     * 判断目标地址是否属于本机、局域网或保留地址。
     */
    public boolean isPrivateOrLocalTarget(NormalizedEndpoint endpoint, boolean resolveDns) {
        if (isLocalHostName(endpoint.host())) {
            return true;
        }
        InetAddress[] resolved = resolveDns ? tryResolve(endpoint.host()) : tryParseIpLiteral(endpoint.host());
        if (resolved != null) {
            boolean literal = isIpLiteral(endpoint.host());
            for (InetAddress each : resolved) {
                if (!literal && isTunFakeAddress(each.getAddress())) {
                    continue;
                }
                if (!isPublicAddress(each.getAddress())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * 校验 ComfyUI 目标地址：公网地址允许，本机/内网地址必须精确匹配管理员授权列表（scheme://host:port），
     * 云元数据及链路本地地址始终拒绝。
     */
    public NormalizedEndpoint validateComfyUiTarget(
            String rawUrl,
            Set<String> authorizedOrigins,
            boolean resolveDns) {
        NormalizedEndpoint normalized = normalizeComfyUiEndpoint(rawUrl);
        InetAddress[] resolved = resolveDns ? tryResolve(normalized.host()) : tryParseIpLiteral(normalized.host());
        if (isForbiddenMetadataTarget(normalized.host(), resolved)) {
            throw new BusinessException(403, "禁止访问链路本地或云元数据地址",
                    Map.of("code", CODE_ENDPOINT_NOT_AUTHORIZED));
        }
        boolean isPrivate = isLocalHostName(normalized.host());
        if (!isPrivate && resolved != null) {
            boolean literal = isIpLiteral(normalized.host());
            for (InetAddress each : resolved) {
                if (!literal && isTunFakeAddress(each.getAddress())) {
                    continue;
                }
                if (!isPublicAddress(each.getAddress())) {
                    isPrivate = true;
                    break;
                }
            }
        }
        if (isPrivate) {
            if (authorizedOrigins == null || !authorizedOrigins.contains(normalized.endpointOrigin())) {
                throw new BusinessException(403, "该内网或本机 ComfyUI 地址未获系统管理员授权",
                        Map.of("code", CODE_ENDPOINT_NOT_AUTHORIZED));
            }
        }
        return normalized;
    }

    /**
     * 通用 HTTP 声明式媒体供应商的 SSRF 校验（不受 ComfyUI 内网授权列表影响）。
     */
    public void validateGenericHttpUrl(String rawUrl, boolean resolveDns) {
        URI uri;
        try {
            uri = URI.create(rawUrl == null ? "" : rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(400, "URL 格式非法", null);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BusinessException(400, "仅允许 http/https 协议 URL", null);
        }
        if (uri.getRawUserInfo() != null) {
            throw new BusinessException(400, "URL 不允许包含内嵌认证信息", null);
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            throw new BusinessException(400, "URL 缺少主机名", null);
        }
        if (allowPrivateNetwork) {
            return;
        }
        String bareHost = stripIpv6Brackets(rawHost).toLowerCase(Locale.ROOT);
        if (isLocalHostName(bareHost) || "169.254.169.254".equals(bareHost) || "metadata.google.internal".equals(bareHost)) {
            throw new BusinessException(403, "禁止访问内网或元数据地址", null);
        }
        InetAddress[] resolved = resolveDns ? tryResolve(bareHost) : tryParseIpLiteral(bareHost);
        if (resolved != null) {
            boolean literal = isIpLiteral(bareHost);
            for (InetAddress each : resolved) {
                if (!literal && isTunFakeAddress(each.getAddress())) {
                    continue;
                }
                if (!isPublicAddress(each.getAddress())) {
                    throw new BusinessException(403, "禁止访问内网或保留 IP 地址", null);
                }
            }
        }
    }

    private InetAddress[] tryResolve(String host) {
        if (isIpLiteral(host)) {
            return tryParseIpLiteral(host);
        }
        try {
            return hostResolver.resolve(host);
        } catch (UnknownHostException ignored) {
            return null;
        }
    }

    private static boolean isTunFakeAddress(byte[] rawBytes) {
        byte[] bytes = unwrapIpv4Mapped(rawBytes);
        return bytes.length == 4
                && Byte.toUnsignedInt(bytes[0]) == 198
                && (Byte.toUnsignedInt(bytes[1]) == 18 || Byte.toUnsignedInt(bytes[1]) == 19);
    }

    private InetAddress[] tryParseIpLiteral(String host) {
        if (isIpLiteral(host)) {
            try {
                return new InetAddress[] { InetAddress.getByName(host) };
            } catch (UnknownHostException ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isForbiddenMetadataTarget(String host, InetAddress[] resolved) {
        if ("169.254.169.254".equals(host) || "metadata.google.internal".equals(host)) {
            return true;
        }
        if (resolved != null) {
            for (InetAddress each : resolved) {
                byte[] bytes = unwrapIpv4Mapped(each.getAddress());
                if (bytes.length == 4
                        && Byte.toUnsignedInt(bytes[0]) == 169
                        && Byte.toUnsignedInt(bytes[1]) == 254) {
                    return true;
                }
                if (bytes.length == 16
                        && Byte.toUnsignedInt(bytes[0]) == 0xfe
                        && (Byte.toUnsignedInt(bytes[1]) & 0xc0) == 0x80) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isLocalHostName(String host) {
        return "localhost".equals(host)
                || host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal");
    }

    private static boolean isLoopbackAlias(String host) {
        return "localhost".equals(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "0:0:0:0:0:0:0:1".equals(host);
    }

    private static boolean isIpLiteral(String host) {
        if (host.contains(":")) {
            return true;
        }
        return host.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}");
    }

    private static String stripIpv6Brackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static String formatHostForUrl(String bareHost) {
        return bareHost.contains(":") ? "[" + bareHost + "]" : bareHost;
    }

    private static String normalizeBasePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty() || "/".equals(rawPath)) {
            return "";
        }
        String trimmed = rawPath;
        while (trimmed.endsWith("/") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if ("/".equals(trimmed)) {
            return "";
        }
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }

    /**
     * 与 WorkspaceImageImporter 保持一致的严格公网 IP CIDR 判定。
     */
    public static boolean isPublicAddress(byte[] rawBytes) {
        byte[] bytes = unwrapIpv4Mapped(rawBytes);
        if (bytes.length == 4) {
            long ip = Integer.toUnsignedLong(ByteBuffer.wrap(bytes).getInt());
            for (long[] block : new long[][] {
                    {0x00000000L, 8}, {0x0a000000L, 8}, {0x64400000L, 10},
                    {0x7f000000L, 8}, {0xa9fe0000L, 16}, {0xac100000L, 12},
                    {0xc0000000L, 24}, {0xc0000200L, 24}, {0xc0586300L, 24},
                    {0xc0a80000L, 16}, {0xc6120000L, 15}, {0xc6336400L, 24},
                    {0xcb007100L, 24}, {0xe0000000L, 4}, {0xf0000000L, 4}
            }) {
                long mask = (0xffffffffL << (32 - block[1])) & 0xffffffffL;
                if ((ip & mask) == block[0]) {
                    return false;
                }
            }
            return true;
        }
        if (bytes.length == 16) {
            long prefix = Integer.toUnsignedLong(ByteBuffer.wrap(bytes, 0, 4).getInt());
            return (prefix & 0xe0000000L) == 0x20000000L
                    && (prefix & 0xfffffe00L) != 0x20010000L
                    && prefix != 0x20010db8L
                    && (prefix & 0xffff0000L) != 0x20020000L
                    && (prefix & 0xfffff000L) != 0x3fff0000L;
        }
        return false;
    }

    private static byte[] unwrapIpv4Mapped(byte[] bytes) {
        if (bytes.length == 16) {
            boolean mapped = true;
            for (int index = 0; index < 10; index++) {
                if (bytes[index] != 0) {
                    mapped = false;
                    break;
                }
            }
            if (mapped && bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff) {
                return new byte[] { bytes[12], bytes[13], bytes[14], bytes[15] };
            }
        }
        return bytes;
    }
}
