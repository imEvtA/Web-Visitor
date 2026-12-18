package io.webvisitor.fetcher.http.adapter;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Strict SSRF validator with pluggable DNS resolver, rejecting {@code userinfo}, non-canonical numeric IPs
 * (octal/hex/int), non-http/https schemes, and the full IANA IPv4/IPv6 private/reserved blocklist (incl. {@code ff00::/8}).
 */
public class SafeAddressValidator {

    private static final Pattern CANONICAL_IPV4 = Pattern.compile(
            "^(?:0|[1-9]\\d{0,2})(?:\\.(?:0|[1-9]\\d{0,2})){3}$"
    );
    private static final Pattern ALL_NUMERIC_OR_HEX_HOST = Pattern.compile(
            "^(?:0x[0-9a-f]+|[0-9]+)(?:\\.(?:0x[0-9a-f]+|[0-9]+)){0,3}$",
            Pattern.CASE_INSENSITIVE
    );

    @FunctionalInterface
    public interface DnsResolver {
        InetAddress[] resolveAll(String host) throws UnknownHostException;
    }

    private final DnsResolver resolver;

    public SafeAddressValidator() {
        this(InetAddress::getAllByName);
    }

    public SafeAddressValidator(DnsResolver resolver) {
        this.resolver = resolver != null ? resolver : InetAddress::getAllByName;
    }

    public void validateUriSyntax(URI uri, boolean rejectUserInfo, boolean rejectNonCanonicalIp) {
        if (uri == null) {
            throw new IllegalArgumentException("URI must not be null");
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Unsupported URI scheme: " + scheme);
        }
        if (rejectUserInfo && (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty())) {
            throw new IllegalArgumentException("URI userinfo is forbidden: " + uri);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("URI must include a host: " + uri);
        }
        if (rejectNonCanonicalIp && isNonCanonicalIpHost(host)) {
            throw new IllegalArgumentException("Non-canonical numeric IP literal is forbidden: " + host);
        }
    }

    public InetAddress resolveAndPinSafeAddress(URI uri) throws UnknownHostException {
        validateUriSyntax(uri, true, true);
        String host = uri.getHost();
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        InetAddress[] addresses = resolver.resolveAll(host);
        if (addresses == null || addresses.length == 0) {
            throw new UnknownHostException("No DNS records for host: " + host);
        }
        for (InetAddress address : addresses) {
            if (isBlockedAddress(address)) {
                throw new SecurityException("Blocked private/reserved IP " + address.getHostAddress() + " for host " + host);
            }
        }
        return addresses[0];
    }

    public static boolean isNonCanonicalIpHost(String host) {
        if (host == null || host.isEmpty()) {
            return false;
        }
        if (host.startsWith("[") && host.endsWith("]")) {
            return false;
        }
        if (!ALL_NUMERIC_OR_HEX_HOST.matcher(host).matches()) {
            return false;
        }
        if (!CANONICAL_IPV4.matcher(host).matches()) {
            return true;
        }
        for (String octet : host.split("\\.")) {
            int val = Integer.parseInt(octet);
            if (val < 0 || val > 255) {
                return true;
            }
        }
        return false;
    }

    public static boolean isBlockedAddress(InetAddress address) {
        if (address == null) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            return isBlockedIpv4(bytes);
        }
        if (bytes.length == 16) {
            return isBlockedIpv6(bytes);
        }
        return true;
    }

    private static boolean isBlockedIpv4(byte[] b) {
        int a = b[0] & 0xFF;
        int c = b[1] & 0xFF;
        int d = b[2] & 0xFF;
        if (a == 0) return true;                          // 0.0.0.0/8
        if (a == 10) return true;                         // 10.0.0.0/8
        if (a == 100 && c >= 64 && c <= 127) return true; // 100.64.0.0/10 (CGNAT)
        if (a == 127) return true;                        // 127.0.0.0/8
        if (a == 169 && c == 254) return true;            // 169.254.0.0/16
        if (a == 172 && c >= 16 && c <= 31) return true;  // 172.16.0.0/12
        if (a == 192 && c == 168) return true;            // 192.168.0.0/16
        if (a == 198 && (c == 18 || c == 19)) return true;// 198.18.0.0/15
        if (a == 192 && c == 0 && d == 2) return true;    // TEST-NET-1
        if (a == 198 && c == 51 && d == 100) return true; // TEST-NET-2
        if (a == 203 && c == 0 && d == 113) return true;  // TEST-NET-3
        if (a >= 224) return true;                        // 224.0.0.0/4 multicast + 240.0.0.0/4 reserved
        return false;
    }

    private static boolean isBlockedIpv6(byte[] b) {
        // :: (unspecified) and ::1 (loopback)
        boolean allZeroPrefix = true;
        for (int i = 0; i < 15; i++) {
            if (b[i] != 0) {
                allZeroPrefix = false;
                break;
            }
        }
        if (allZeroPrefix && (b[15] == 0 || b[15] == 1)) {
            return true;
        }
        int b0 = b[0] & 0xFF;
        int b1 = b[1] & 0xFF;
        if ((b0 & 0xFE) == 0xFC) return true;             // fc00::/7 (ULA)
        if (b0 == 0xFE && (b1 & 0xC0) == 0x80) return true; // fe80::/10 (link-local)
        if (b0 == 0xFF) return true;                      // ff00::/8 (multicast)
        // ::ffff:0:0/96 (IPv4-mapped IPv6)
        boolean mappedPrefix = true;
        for (int i = 0; i < 10; i++) {
            if (b[i] != 0) {
                mappedPrefix = false;
                break;
            }
        }
        if (mappedPrefix && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
            return isBlockedIpv4(new byte[]{b[12], b[13], b[14], b[15]});
        }
        // 64:ff9b::/96 (NAT64 well-known prefix)
        if (b0 == 0x00 && b1 == 0x64 && (b[2] & 0xFF) == 0xFF && (b[3] & 0xFF) == 0x9B) {
            boolean zeroMid = true;
            for (int i = 4; i < 12; i++) {
                if (b[i] != 0) {
                    zeroMid = false;
                    break;
                }
            }
            if (zeroMid) {
                return true;
            }
        }
        return false;
    }
}
