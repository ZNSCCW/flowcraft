package com.flowcraft.engine.executor;

import com.flowcraft.common.BusinessException;
import com.flowcraft.common.ErrorCode;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * Guards outbound HTTP requests against SSRF by validating URL scheme, host,
 * and every resolved IPv4/IPv6 address (including loopback, private RFC1918,
 * link-local/cloud metadata, CGNAT 100.64.0.0/10, multicast, ULA, and IPv4-mapped IPv6).
 */
public class UrlSecurityGuard {

    private final boolean allowPrivateNetwork;

    public UrlSecurityGuard(boolean allowPrivateNetwork) {
        this.allowPrivateNetwork = allowPrivateNetwork;
    }

    public URI parseAndValidate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "HTTP URL cannot be blank");
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "Malformed HTTP URL: " + ex.getMessage());
        }
        validateUri(uri);
        return uri;
    }

    public void validateUri(URI uri) {
        if (uri == null) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "HTTP URI cannot be null");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "HTTP_REQUEST only allows http/https URLs, got: " + scheme);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH, "HTTP URL must specify a valid host");
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                    "HTTP URL userinfo credentials are not permitted");
        }

        if (allowPrivateNetwork) {
            return;
        }

        InetAddress[] addresses = resolveAllAddresses(host);
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new BusinessException(ErrorCode.WORKFLOW_INVALID_GRAPH,
                        "Blocked outbound request to private/internal address: " + host);
            }
        }
    }

    protected InetAddress[] resolveAllAddresses(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException ex) {
            // DNS failures may be transient; surface as runtime error rather than permanent config error
            throw new IllegalStateException("Failed to resolve host '" + host + "': " + ex.getMessage(), ex);
        }
    }

    public static boolean isBlockedAddress(InetAddress address) {
        if (address == null) {
            return true;
        }
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }

        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address || raw.length == 4) {
            return isBlockedIpv4Bytes(raw, 0);
        }
        if (address instanceof Inet6Address && raw.length == 16) {
            // Unique Local Address (ULA) fc00::/7
            int firstByte = raw[0] & 0xFF;
            if ((firstByte & 0xFE) == 0xFC) {
                return true;
            }
            // IPv4-mapped IPv6 ::ffff:a.b.c.d
            if (isIpv4MappedIpv6(raw)) {
                return isBlockedIpv4Bytes(raw, 12);
            }
            // Discard / documentation / loopback / unspecified edge checks
            boolean allZeroExceptLast = true;
            for (int i = 0; i < 15; i++) {
                if (raw[i] != 0) {
                    allZeroExceptLast = false;
                    break;
                }
            }
            if (allZeroExceptLast && (raw[15] == 0 || raw[15] == 1)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlockedIpv4Bytes(byte[] bytes, int offset) {
        int b0 = bytes[offset] & 0xFF;
        int b1 = bytes[offset + 1] & 0xFF;
        int b2 = bytes[offset + 2] & 0xFF;
        int b3 = bytes[offset + 3] & 0xFF;

        // 0.0.0.0/8 ("This" network)
        if (b0 == 0) return true;
        // 10.0.0.0/8 (RFC1918)
        if (b0 == 10) return true;
        // 100.64.0.0/10 (CGNAT & Alibaba Cloud metadata 100.100.100.200)
        if (b0 == 100 && (b1 & 0xC0) == 64) return true;
        // 127.0.0.0/8 (Loopback)
        if (b0 == 127) return true;
        // 169.254.0.0/16 (Link-local & AWS/GCP/Azure metadata 169.254.169.254)
        if (b0 == 169 && b1 == 254) return true;
        // 172.16.0.0/12 (RFC1918)
        if (b0 == 172 && (b1 & 0xF0) == 16) return true;
        // 192.168.0.0/16 (RFC1918)
        if (b0 == 192 && b1 == 168) return true;
        // 198.18.0.0/15 (Benchmarking)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return true;
        // 224.0.0.0/4 (Multicast) & 240.0.0.0/4 (Reserved / Broadcast 255.255.255.255)
        if (b0 >= 224) return true;
        // Explicit broadcast check
        return b0 == 255 && b1 == 255 && b2 == 255 && b3 == 255;
    }

    private static boolean isIpv4MappedIpv6(byte[] raw) {
        for (int i = 0; i < 10; i++) {
            if (raw[i] != 0) return false;
        }
        return (raw[10] & 0xFF) == 0xFF && (raw[11] & 0xFF) == 0xFF;
    }
}
