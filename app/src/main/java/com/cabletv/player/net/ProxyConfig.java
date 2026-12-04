package com.cabletv.player.net;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.util.Locale;

/**
 * An upstream proxy, parsed from the URL form the user types:
 * {@code scheme://[user[:password]@]host[:port]}.
 *
 * <p>Three schemes are understood, with curl's meanings:
 * <ul>
 *     <li>{@code socks5h} – SOCKS5, and the <em>proxy</em> resolves host names. Nothing about the
 *     destination is looked up on the device, which is the point of the "h": no DNS leak, and no
 *     poisoned local resolver in the way.</li>
 *     <li>{@code socks5} – SOCKS5, the device resolves the name and hands the proxy an address.</li>
 *     <li>{@code http} – an HTTP proxy. HTTPS goes through {@code CONNECT}, plain HTTP is sent in
 *     absolute form; either way the proxy resolves the name.</li>
 * </ul>
 *
 * <p>User name and password may be percent-encoded ({@code %40} for "@", {@code %3A} for ":"),
 * which is the only way to put those characters into a URL. Pure Java on purpose: it is used by
 * the settings screen, the web server and the bridge, and tested on the plain JVM.
 */
public final class ProxyConfig {

    public enum Type {
        HTTP("http", 8080),
        SOCKS5("socks5", 1080),
        SOCKS5H("socks5h", 1080);

        public final String scheme;
        public final int defaultPort;

        Type(String scheme, int defaultPort) {
            this.scheme = scheme;
            this.defaultPort = defaultPort;
        }

        static Type ofScheme(String scheme) {
            for (Type type : values()) {
                if (type.scheme.equals(scheme)) {
                    return type;
                }
            }
            return null;
        }
    }

    /** Why a proxy URL was refused; the UI maps each to a message of its own. */
    public enum Error {
        MISSING_SCHEME,
        UNSUPPORTED_SCHEME,
        BAD_HOST,
        BAD_PORT,
        BAD_FORMAT
    }

    public static final class ParseException extends Exception {
        public final Error error;

        ParseException(Error error, String message) {
            super(message);
            this.error = error;
        }
    }

    /** What the password is replaced with when a URL is shown back (web page, settings screen). */
    public static final String PASSWORD_MASK = "******";

    private static final Charset UTF_8 = Charset.forName("UTF-8");

    public final Type type;
    public final String host;
    public final int port;
    /** Empty when the proxy takes no credentials. */
    public final String username;
    public final String password;

    public ProxyConfig(Type type, String host, int port, String username, String password) {
        this.type = type;
        this.host = host;
        this.port = port;
        this.username = username == null ? "" : username;
        this.password = password == null ? "" : password;
    }

    public boolean hasCredentials() {
        return !username.isEmpty();
    }

    /** Whether host names are resolved by the proxy rather than by the device. */
    public boolean resolvesRemotely() {
        return type != Type.SOCKS5;
    }

    /**
     * Parses a proxy URL. Returns null for an empty value, which means "no proxy".
     */
    public static ProxyConfig parse(String value) throws ParseException {
        if (value == null) {
            return null;
        }
        String text = value.trim();
        if (text.isEmpty()) {
            return null;
        }
        int schemeEnd = text.indexOf("://");
        if (schemeEnd <= 0) {
            throw new ParseException(Error.MISSING_SCHEME,
                    "a proxy URL starts with socks5h://, socks5:// or http://");
        }
        String scheme = text.substring(0, schemeEnd).toLowerCase(Locale.US);
        Type type = Type.ofScheme(scheme);
        if (type == null) {
            throw new ParseException(Error.UNSUPPORTED_SCHEME,
                    "unsupported proxy scheme: " + scheme);
        }
        String rest = text.substring(schemeEnd + 3);
        // A single trailing slash is what most people paste; anything beyond it is not a proxy.
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        if (rest.indexOf('/') >= 0 || rest.indexOf('?') >= 0 || rest.indexOf('#') >= 0) {
            throw new ParseException(Error.BAD_FORMAT, "a proxy URL has no path");
        }

        String username = "";
        String password = "";
        int at = rest.lastIndexOf('@');
        if (at >= 0) {
            String userInfo = rest.substring(0, at);
            rest = rest.substring(at + 1);
            int colon = userInfo.indexOf(':');
            String rawUser = colon >= 0 ? userInfo.substring(0, colon) : userInfo;
            String rawPassword = colon >= 0 ? userInfo.substring(colon + 1) : "";
            username = percentDecode(rawUser);
            password = percentDecode(rawPassword);
            if (username.isEmpty() && !password.isEmpty()) {
                throw new ParseException(Error.BAD_FORMAT, "a password needs a user name");
            }
            if (username.length() > 255 || password.length() > 255) {
                // SOCKS5 carries each in one length byte (RFC 1929).
                throw new ParseException(Error.BAD_FORMAT, "user name or password is too long");
            }
        }

        String host;
        String portText = null;
        if (rest.startsWith("[")) {
            int close = rest.indexOf(']');
            if (close < 0) {
                throw new ParseException(Error.BAD_HOST, "unterminated IPv6 address");
            }
            host = rest.substring(1, close);
            String after = rest.substring(close + 1);
            if (!after.isEmpty()) {
                if (!after.startsWith(":")) {
                    throw new ParseException(Error.BAD_FORMAT, "unexpected text after the host");
                }
                portText = after.substring(1);
            }
            if (!isIpv6Literal(host)) {
                throw new ParseException(Error.BAD_HOST, "not an IPv6 address: " + host);
            }
        } else {
            int colon = rest.lastIndexOf(':');
            if (colon >= 0) {
                host = rest.substring(0, colon);
                portText = rest.substring(colon + 1);
            } else {
                host = rest;
            }
            if (!isValidHostName(host)) {
                throw new ParseException(Error.BAD_HOST, "invalid proxy host: " + host);
            }
        }

        int port = type.defaultPort;
        if (portText != null) {
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException e) {
                throw new ParseException(Error.BAD_PORT, "invalid proxy port: " + portText);
            }
            if (port < 1 || port > 65535) {
                throw new ParseException(Error.BAD_PORT, "proxy port out of range: " + port);
            }
        }
        return new ProxyConfig(type, host.toLowerCase(Locale.US), port, username, password);
    }

    /** Parses, or returns null for anything that does not parse. For stored values only. */
    public static ProxyConfig parseQuietly(String value) {
        try {
            return parse(value);
        } catch (ParseException e) {
            return null;
        }
    }

    /**
     * The value to store when the user submits {@code submitted}, given what is stored now.
     *
     * <p>Screens only ever show the password masked, so a URL coming back with the mask in place
     * means "keep the password I have" – as long as it is still the same proxy and user; a mask
     * sent for a different proxy would otherwise hand the old password to a new server.
     */
    public static String resolveSubmitted(String submitted, String stored) throws ParseException {
        ProxyConfig config = parse(submitted);
        if (config == null) {
            return "";
        }
        if (PASSWORD_MASK.equals(config.password)) {
            ProxyConfig previous = parseQuietly(stored);
            if (previous != null && previous.type == config.type
                    && previous.host.equals(config.host) && previous.port == config.port
                    && previous.username.equals(config.username)) {
                config = previous;
            } else {
                throw new ParseException(Error.BAD_FORMAT,
                        "re-enter the password: the proxy or user name changed");
            }
        }
        return config.toUrl(false);
    }

    /** The URL form; {@code maskPassword} replaces the password for display. */
    public String toUrl(boolean maskPassword) {
        StringBuilder out = new StringBuilder(type.scheme).append("://");
        if (hasCredentials()) {
            out.append(percentEncode(username));
            if (!password.isEmpty()) {
                out.append(':').append(maskPassword ? PASSWORD_MASK : percentEncode(password));
            }
            out.append('@');
        }
        out.append(hostForUrl(host)).append(':').append(port);
        return out.toString();
    }

    /** host:port for display and logs; never carries credentials. */
    public String endpoint() {
        return hostForUrl(host) + ":" + port;
    }

    @Override
    public String toString() {
        return toUrl(true);
    }

    static String hostForUrl(String host) {
        return host.indexOf(':') >= 0 ? "[" + host + "]" : host;
    }

    static boolean isValidHostName(String host) {
        if (host == null || host.isEmpty() || host.length() > 253) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return !host.startsWith(".") && !host.startsWith("-");
    }

    /** A literal IPv4 address in dotted-quad form; checked without any lookup. */
    public static boolean isIpv4Literal(String host) {
        if (host == null) {
            return false;
        }
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                if (part.charAt(i) < '0' || part.charAt(i) > '9') {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    /** A literal IPv6 address (no brackets); checked without any lookup. */
    public static boolean isIpv6Literal(String host) {
        if (host == null || host.indexOf(':') < 0) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                    || c == ':' || c == '.' || c == '%';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    static String percentDecode(String value) throws ParseException {
        if (value.indexOf('%') < 0) {
            return value;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= value.length()) {
                    throw new ParseException(Error.BAD_FORMAT, "broken %-escape in credentials");
                }
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) {
                    throw new ParseException(Error.BAD_FORMAT, "broken %-escape in credentials");
                }
                out.write((hi << 4) | lo);
                i += 2;
            } else {
                byte[] bytes = String.valueOf(c).getBytes(UTF_8);
                out.write(bytes, 0, bytes.length);
            }
        }
        return new String(out.toByteArray(), UTF_8);
    }

    static String percentEncode(String value) {
        StringBuilder out = new StringBuilder();
        for (byte b : value.getBytes(UTF_8)) {
            int c = b & 0xff;
            boolean plain = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~';
            if (plain) {
                out.append((char) c);
            } else {
                out.append('%').append(Character.toUpperCase(Character.forDigit(c >> 4, 16)))
                        .append(Character.toUpperCase(Character.forDigit(c & 0xf, 16)));
            }
        }
        return out.toString();
    }
}
