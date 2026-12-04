package com.cabletv.player.net;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Which destinations skip the proxy.
 *
 * <p>Decided from the host <em>as written in the URL</em>, never from a DNS answer: resolving a
 * name just to decide whether to send it to a {@code socks5h} proxy would leak exactly the lookup
 * the user asked us not to make.
 *
 * <p>Loopback always goes direct (it is this device). With {@code bypassLan} on, private
 * addresses and LAN-only names go direct as well: an IPTV setup very often has a multicast-to-HTTP
 * bridge (udpxy, rtp2httpd) or a playlist server on the home network, which a remote proxy cannot
 * reach. The user list adds exact hosts, {@code *.suffix} / {@code .suffix} domains and IPv4 CIDR
 * ranges.
 */
public final class ProxyBypass {

    private final boolean mBypassLan;
    private final List<String> mPatterns;

    public ProxyBypass(boolean bypassLan, List<String> patterns) {
        mBypassLan = bypassLan;
        mPatterns = patterns == null ? Collections.<String>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(patterns));
    }

    /** Splits the user's list: commas, semicolons, "|" and whitespace all separate entries. */
    public static List<String> parseList(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        for (String part : text.split("[,;|\\s]+")) {
            String entry = part.trim().toLowerCase(Locale.US);
            if (!entry.isEmpty() && !out.contains(entry)) {
                out.add(entry);
            }
        }
        return out;
    }

    public boolean shouldBypass(String rawHost) {
        if (rawHost == null || rawHost.isEmpty()) {
            return true;
        }
        String host = rawHost.toLowerCase(Locale.US);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }
        if (isLoopback(host)) {
            return true;
        }
        if (mBypassLan && isLan(host)) {
            return true;
        }
        for (String pattern : mPatterns) {
            if (matches(pattern, host)) {
                return true;
            }
        }
        return false;
    }

    static boolean isLoopback(String host) {
        if ("localhost".equals(host) || host.endsWith(".localhost")) {
            return true;
        }
        if (ProxyConfig.isIpv4Literal(host)) {
            return host.startsWith("127.") || "0.0.0.0".equals(host);
        }
        return "::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host);
    }

    static boolean isLan(String host) {
        if (ProxyConfig.isIpv4Literal(host)) {
            long ip = ipv4ToLong(host);
            return inRange(ip, "10.0.0.0", 8)
                    || inRange(ip, "172.16.0.0", 12)
                    || inRange(ip, "192.168.0.0", 16)
                    || inRange(ip, "169.254.0.0", 16);
        }
        if (ProxyConfig.isIpv6Literal(host)) {
            // fc00::/7 (unique local) and fe80::/10 (link local).
            return host.startsWith("fc") || host.startsWith("fd")
                    || host.startsWith("fe8") || host.startsWith("fe9")
                    || host.startsWith("fea") || host.startsWith("feb");
        }
        // Names that only mean something on the local network.
        return host.indexOf('.') < 0
                || host.endsWith(".local") || host.endsWith(".lan")
                || host.endsWith(".home") || host.endsWith(".home.arpa")
                || host.endsWith(".internal");
    }

    static boolean matches(String pattern, String host) {
        if (pattern.equals("*")) {
            return true;
        }
        int slash = pattern.indexOf('/');
        if (slash > 0) {
            String base = pattern.substring(0, slash);
            if (!ProxyConfig.isIpv4Literal(base) || !ProxyConfig.isIpv4Literal(host)) {
                return false;
            }
            int bits;
            try {
                bits = Integer.parseInt(pattern.substring(slash + 1));
            } catch (NumberFormatException e) {
                return false;
            }
            return bits >= 0 && bits <= 32 && inRange(ipv4ToLong(host), base, bits);
        }
        String suffix = null;
        if (pattern.startsWith("*.")) {
            suffix = pattern.substring(1);
        } else if (pattern.startsWith(".")) {
            suffix = pattern;
        }
        if (suffix != null) {
            return host.endsWith(suffix) || host.equals(suffix.substring(1));
        }
        return pattern.equals(host);
    }

    private static boolean inRange(long ip, String base, int bits) {
        long mask = bits == 0 ? 0 : (0xffffffffL << (32 - bits)) & 0xffffffffL;
        return (ip & mask) == (ipv4ToLong(base) & mask);
    }

    private static long ipv4ToLong(String ip) {
        String[] parts = ip.split("\\.");
        long value = 0;
        for (String part : parts) {
            value = (value << 8) | Integer.parseInt(part);
        }
        return value;
    }
}
