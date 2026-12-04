package com.cabletv.player.net;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.Locale;

/**
 * Opens connections through the upstream proxy, speaking SOCKS5 (RFC 1928, with RFC 1929
 * user/password authentication) and HTTP {@code CONNECT} itself.
 *
 * <p>Implemented here rather than with {@code new Socket(java.net.Proxy)} on purpose: before
 * Android 7 the platform's SOCKS support is the Harmony one, which speaks SOCKS4 only, cannot send
 * a host name and so cannot do {@code socks5h} at all; and its authentication goes through the
 * process-wide {@link java.net.Authenticator}. Doing it by hand behaves the same on every release
 * the app supports (API 21+).
 */
public final class UpstreamConnector {

    private static final Charset ISO_8859_1 = Charset.forName("ISO-8859-1");
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    /** A proxy's reply head is a few hundred bytes; anything this large is not one. */
    private static final int MAX_HEAD_BYTES = 16 * 1024;

    /** A proxy that answered, but refused or could not complete the request. */
    public static class ProxyRefusedException extends IOException {
        public ProxyRefusedException(String message) {
            super(message);
        }
    }

    /** The proxy wants credentials, or rejected the ones it was given. */
    public static class ProxyAuthException extends ProxyRefusedException {
        public ProxyAuthException(String message) {
            super(message);
        }
    }

    private UpstreamConnector() {
    }

    /**
     * A socket connected to the proxy itself, and nothing more. The proxy's own host name has to
     * be resolved on the device (there is nobody else to ask); that is the one lookup any proxy
     * setup makes.
     */
    public static Socket connectToProxy(ProxyConfig proxy, int connectTimeoutMs) throws IOException {
        // NO_PROXY, so the process-wide selector (which may point at our own bridge) is never
        // consulted for the hop to the proxy.
        Socket socket = new Socket(Proxy.NO_PROXY);
        try {
            socket.setTcpNoDelay(true);
            socket.setKeepAlive(true);
            socket.connect(new InetSocketAddress(proxy.host, proxy.port), connectTimeoutMs);
            return socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    /**
     * A socket whose stream reaches {@code host:port} through the proxy. The caller owns it.
     * The handshake runs with {@code timeoutMs} as read timeout; the socket comes back with no
     * read timeout, since a live stream may legitimately stay quiet for a while.
     */
    public static Socket openTunnel(ProxyConfig proxy, String host, int port, int timeoutMs)
            throws IOException {
        Socket socket = connectToProxy(proxy, timeoutMs);
        try {
            socket.setSoTimeout(timeoutMs);
            if (proxy.type == ProxyConfig.Type.HTTP) {
                httpConnect(socket, proxy, host, port);
            } else {
                socks5Connect(socket, proxy, host, port);
            }
            socket.setSoTimeout(0);
            return socket;
        } catch (IOException | RuntimeException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    // ---------------------------------------------------------------------------------------
    // SOCKS5
    // ---------------------------------------------------------------------------------------

    static void socks5Connect(Socket socket, ProxyConfig proxy, String host, int port)
            throws IOException {
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();

        // Greeting: offer "no authentication" and, when we have credentials, user/password.
        if (proxy.hasCredentials()) {
            out.write(new byte[]{0x05, 0x02, 0x00, 0x02});
        } else {
            out.write(new byte[]{0x05, 0x01, 0x00});
        }
        out.flush();
        byte[] choice = readFully(in, 2);
        if (choice[0] != 0x05) {
            throw new ProxyRefusedException("not a SOCKS5 proxy (version " + (choice[0] & 0xff) + ")");
        }
        int method = choice[1] & 0xff;
        if (method == 0x02) {
            if (!proxy.hasCredentials()) {
                throw new ProxyAuthException("SOCKS5 proxy asked for credentials we do not have");
            }
            byte[] user = proxy.username.getBytes(UTF_8);
            byte[] pass = proxy.password.getBytes(UTF_8);
            ByteArrayOutputStream auth = new ByteArrayOutputStream();
            auth.write(0x01);
            auth.write(user.length);
            auth.write(user, 0, user.length);
            auth.write(pass.length);
            auth.write(pass, 0, pass.length);
            out.write(auth.toByteArray());
            out.flush();
            byte[] status = readFully(in, 2);
            if (status[1] != 0x00) {
                throw new ProxyAuthException("SOCKS5 proxy rejected the user name or password");
            }
        } else if (method == 0xff) {
            throw new ProxyAuthException(proxy.hasCredentials()
                    ? "SOCKS5 proxy accepted none of our authentication methods"
                    : "SOCKS5 proxy requires a user name and password");
        } else if (method != 0x00) {
            throw new ProxyRefusedException("SOCKS5 proxy chose unsupported method " + method);
        }

        // CONNECT request.
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        request.write(0x05);
        request.write(0x01); // CONNECT
        request.write(0x00);
        writeSocksAddress(request, proxy, host);
        request.write((port >> 8) & 0xff);
        request.write(port & 0xff);
        out.write(request.toByteArray());
        out.flush();

        byte[] reply = readFully(in, 4);
        if (reply[0] != 0x05) {
            throw new ProxyRefusedException("malformed SOCKS5 reply");
        }
        int rep = reply[1] & 0xff;
        // Skip the bound address whatever the outcome, so an error is reported cleanly.
        int atyp = reply[3] & 0xff;
        int addressLength;
        if (atyp == 0x01) {
            addressLength = 4;
        } else if (atyp == 0x04) {
            addressLength = 16;
        } else if (atyp == 0x03) {
            addressLength = readFully(in, 1)[0] & 0xff;
        } else {
            throw new ProxyRefusedException("malformed SOCKS5 reply address type " + atyp);
        }
        readFully(in, addressLength + 2);
        if (rep != 0x00) {
            throw new ProxyRefusedException("SOCKS5 proxy could not reach " + host + ":" + port
                    + " (" + socksReplyText(rep) + ")");
        }
    }

    private static void writeSocksAddress(ByteArrayOutputStream out, ProxyConfig proxy, String host)
            throws IOException {
        if (ProxyConfig.isIpv4Literal(host) || ProxyConfig.isIpv6Literal(host)) {
            // A literal never needs a lookup; getByName only parses it.
            writeAddressBytes(out, InetAddress.getByName(host).getAddress());
            return;
        }
        if (proxy.resolvesRemotely()) {
            // socks5h: the name goes to the proxy as is (ATYP 3). Nothing is resolved here.
            byte[] name = host.getBytes(ISO_8859_1);
            if (name.length > 255) {
                throw new IOException("host name too long for SOCKS5: " + host);
            }
            out.write(0x03);
            out.write(name.length);
            out.write(name, 0, name.length);
            return;
        }
        // socks5: the device resolves, the proxy gets an address.
        writeAddressBytes(out, InetAddress.getByName(host).getAddress());
    }

    private static void writeAddressBytes(ByteArrayOutputStream out, byte[] address) {
        out.write(address.length == 4 ? 0x01 : 0x04);
        out.write(address, 0, address.length);
    }

    static String socksReplyText(int rep) {
        switch (rep) {
            case 0x01: return "general failure";
            case 0x02: return "not allowed by ruleset";
            case 0x03: return "network unreachable";
            case 0x04: return "host unreachable";
            case 0x05: return "connection refused";
            case 0x06: return "TTL expired";
            case 0x07: return "command not supported";
            case 0x08: return "address type not supported";
            default: return "error " + rep;
        }
    }

    // ---------------------------------------------------------------------------------------
    // HTTP CONNECT
    // ---------------------------------------------------------------------------------------

    static void httpConnect(Socket socket, ProxyConfig proxy, String host, int port)
            throws IOException {
        String authority = ProxyConfig.hostForUrl(host) + ":" + port;
        StringBuilder request = new StringBuilder()
                .append("CONNECT ").append(authority).append(" HTTP/1.1\r\n")
                .append("Host: ").append(authority).append("\r\n");
        String authorization = basicAuthorization(proxy);
        if (authorization != null) {
            request.append("Proxy-Authorization: ").append(authorization).append("\r\n");
        }
        request.append("\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(request.toString().getBytes(ISO_8859_1));
        out.flush();

        // Read the head byte by byte: whatever follows it already belongs to the tunnel.
        String head = readHead(socket.getInputStream());
        int status = statusCode(head);
        if (status == 200) {
            return;
        }
        if (status == 407) {
            throw new ProxyAuthException(proxy.hasCredentials()
                    ? "HTTP proxy rejected the user name or password (407)"
                    : "HTTP proxy requires a user name and password (407)");
        }
        throw new ProxyRefusedException("HTTP proxy answered CONNECT with "
                + firstLine(head));
    }

    /** {@code Basic ...} for the proxy's credentials, or null when there are none. */
    public static String basicAuthorization(ProxyConfig proxy) {
        if (!proxy.hasCredentials()) {
            return null;
        }
        byte[] raw = (proxy.username + ":" + proxy.password).getBytes(UTF_8);
        return "Basic " + Base64Compat.encode(raw);
    }

    /** Reads up to and including the blank line that ends an HTTP head. */
    static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int matched = 0;
        while (true) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("connection closed before the end of the HTTP head");
            }
            head.write(b);
            if (head.size() > MAX_HEAD_BYTES) {
                throw new IOException("HTTP head too large");
            }
            // Accept both CRLFCRLF and bare LFLF.
            if (b == '\n') {
                matched++;
                if (matched == 2) {
                    break;
                }
            } else if (b != '\r') {
                matched = 0;
            }
        }
        return new String(head.toByteArray(), ISO_8859_1);
    }

    static int statusCode(String head) throws IOException {
        String line = firstLine(head);
        String[] parts = line.split(" ", 3);
        if (parts.length < 2 || !parts[0].toUpperCase(Locale.US).startsWith("HTTP/")) {
            throw new ProxyRefusedException("malformed proxy response: " + line);
        }
        try {
            return Integer.parseInt(parts[1].trim());
        } catch (NumberFormatException e) {
            throw new ProxyRefusedException("malformed proxy response: " + line);
        }
    }

    static String firstLine(String head) {
        int end = head.indexOf('\n');
        String line = end >= 0 ? head.substring(0, end) : head;
        return line.trim();
    }

    // ---------------------------------------------------------------------------------------

    static byte[] readFully(InputStream in, int length) throws IOException {
        byte[] buffer = new byte[length];
        int offset = 0;
        while (offset < length) {
            int read = in.read(buffer, offset, length - offset);
            if (read < 0) {
                throw new EOFException("proxy closed the connection during the handshake");
            }
            offset += read;
        }
        return buffer;
    }

    static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException ignored) {
            // Already gone.
        }
    }

    /**
     * Base64 without android.util.Base64 (absent on the plain JVM used by unit tests) and without
     * java.util.Base64 (API 26+; the app supports API 21).
     */
    static final class Base64Compat {
        private static final char[] ALPHABET =
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

        private Base64Compat() {
        }

        static String encode(byte[] data) {
            StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
            for (int i = 0; i < data.length; i += 3) {
                int b0 = data[i] & 0xff;
                int b1 = i + 1 < data.length ? data[i + 1] & 0xff : 0;
                int b2 = i + 2 < data.length ? data[i + 2] & 0xff : 0;
                out.append(ALPHABET[b0 >> 2]);
                out.append(ALPHABET[((b0 & 0x03) << 4) | (b1 >> 4)]);
                out.append(i + 1 < data.length ? ALPHABET[((b1 & 0x0f) << 2) | (b2 >> 6)] : '=');
                out.append(i + 2 < data.length ? ALPHABET[b2 & 0x3f] : '=');
            }
            return out.toString();
        }
    }
}
