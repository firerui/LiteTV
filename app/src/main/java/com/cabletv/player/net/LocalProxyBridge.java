package com.cabletv.player.net;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.Charset;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A small HTTP proxy on 127.0.0.1 that forwards everything to the configured upstream proxy.
 *
 * <p>Why a bridge instead of handing each library a {@link java.net.Proxy}: the app talks HTTP
 * through three stacks – {@code HttpURLConnection} (playlist, EPG, Glide logos), OkHttp 3.12
 * (updater) and Media3's OkHttp data source (the video itself) – and they disagree on everything
 * that matters here. Pre-Android-7 platform SOCKS is SOCKS4 only (no {@code socks5h}), OkHttp
 * needs its own proxy authenticator, {@code HttpURLConnection} wants the global
 * {@link java.net.Authenticator}. All three, on every Android release, agree on one thing: a plain
 * HTTP proxy without authentication. So that is what they are given, and this class does the
 * rest in one place:
 * <ul>
 *     <li>{@code CONNECT host:port} (all HTTPS) – opens a tunnel through the upstream and then
 *     copies bytes. TLS runs end to end between the client and the real server, so certificate
 *     checks, {@code TlsCompat}'s extra roots and hostname verification are untouched.</li>
 *     <li>{@code GET http://host/...} (plain HTTP) – SOCKS upstream: tunnel to the host and send
 *     the request in origin form; HTTP upstream: pass it on in absolute form with the upstream's
 *     credentials. Each such connection carries one request ({@code Connection: close}), because
 *     following keep-alive would mean parsing every response.</li>
 * </ul>
 * Host names reach the bridge unresolved (an HTTP proxy client never looks them up), so with a
 * {@code socks5h} or HTTP upstream nothing about the destination is resolved on the device.
 *
 * <p>The socket listens on loopback only, never on the LAN. Pure Java; the upstream is read from
 * a {@link ConfigSource} for every connection, so a changed setting applies to the next one.
 */
public final class LocalProxyBridge {

    private static final Logger LOG = Logger.getLogger("LocalProxyBridge");
    private static final Charset ISO_8859_1 = Charset.forName("ISO-8859-1");

    /** Time allowed to reach the upstream and complete its handshake. */
    static final int UPSTREAM_TIMEOUT_MS = 15_000;
    /** Time a client gets to send its request head. */
    private static final int CLIENT_HEAD_TIMEOUT_MS = 15_000;
    /** Two threads per connection (one per direction); this bounds a runaway client. */
    private static final int MAX_THREADS = 256;
    private static final int PUMP_BUFFER = 16 * 1024;

    /** Where the bridge gets the upstream from; null means "connect directly". */
    public interface ConfigSource {
        ProxyConfig upstream();
    }

    private final ConfigSource mSource;
    private ServerSocket mServer;
    private ThreadPoolExecutor mWorkers;
    private Thread mAcceptThread;
    private volatile boolean mRunning;

    public LocalProxyBridge(ConfigSource source) {
        mSource = source;
    }

    /** Starts listening on an ephemeral loopback port; returns that port. Idempotent. */
    public synchronized int start() throws IOException {
        if (mRunning) {
            return mServer.getLocalPort();
        }
        InetAddress loopback = InetAddress.getByAddress("localhost", new byte[]{127, 0, 0, 1});
        final ServerSocket server = new ServerSocket(0, 64, loopback);
        mServer = server;
        mWorkers = new ThreadPoolExecutor(0, MAX_THREADS, 30, TimeUnit.SECONDS,
                new SynchronousQueue<Runnable>(), new DaemonThreads("proxy-bridge"));
        mRunning = true;
        mAcceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(server);
            }
        }, "proxy-bridge-accept");
        mAcceptThread.setDaemon(true);
        mAcceptThread.start();
        LOG.info("Proxy bridge listening on 127.0.0.1:" + server.getLocalPort());
        return server.getLocalPort();
    }

    public synchronized boolean isRunning() {
        return mRunning;
    }

    public synchronized int port() {
        return mRunning ? mServer.getLocalPort() : -1;
    }

    public synchronized void stop() {
        mRunning = false;
        if (mServer != null) {
            try {
                mServer.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
        if (mWorkers != null) {
            mWorkers.shutdownNow();
        }
    }

    private void acceptLoop(ServerSocket server) {
        while (mRunning) {
            final Socket client;
            try {
                client = server.accept();
            } catch (IOException e) {
                if (mRunning) {
                    LOG.log(Level.WARNING, "accept failed", e);
                }
                continue;
            }
            try {
                mWorkers.execute(new Runnable() {
                    @Override
                    public void run() {
                        handle(client);
                    }
                });
            } catch (RejectedExecutionException e) {
                UpstreamConnector.closeQuietly(client);
            }
        }
    }

    // ---------------------------------------------------------------------------------------

    private void handle(Socket client) {
        Socket upstream = null;
        try {
            client.setSoTimeout(CLIENT_HEAD_TIMEOUT_MS);
            client.setTcpNoDelay(true);
            BufferedInputStream clientIn = new BufferedInputStream(client.getInputStream(), PUMP_BUFFER);
            OutputStream clientOut = client.getOutputStream();
            String head;
            try {
                head = UpstreamConnector.readHead(clientIn);
            } catch (IOException e) {
                return; // idle keep-alive connection closed, or garbage: nothing to answer
            }
            String[] requestLine = UpstreamConnector.firstLine(head).split(" ");
            if (requestLine.length != 3) {
                respondError(clientOut, 400, "Bad Request", "malformed request line");
                return;
            }
            String method = requestLine[0].toUpperCase(Locale.US);
            String target = requestLine[1];
            String version = requestLine[2];
            ProxyConfig proxy = mSource.upstream();

            if ("CONNECT".equals(method)) {
                HostPort destination = HostPort.parseAuthority(target, 443);
                if (destination == null) {
                    respondError(clientOut, 400, "Bad Request", "bad CONNECT target");
                    return;
                }
                try {
                    upstream = openTunnel(proxy, destination);
                } catch (IOException e) {
                    LOG.warning("CONNECT " + destination + " via " + describe(proxy) + " failed: " + e);
                    respondError(clientOut, 502, "Bad Gateway", e.getMessage());
                    return;
                }
                clientOut.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(ISO_8859_1));
                clientOut.flush();
            } else {
                AbsoluteUrl url = AbsoluteUrl.parse(target);
                if (url == null) {
                    respondError(clientOut, 400, "Bad Request", "only http:// URLs and CONNECT");
                    return;
                }
                String forwardedHead;
                try {
                    if (proxy != null && proxy.type == ProxyConfig.Type.HTTP) {
                        upstream = UpstreamConnector.connectToProxy(proxy, UPSTREAM_TIMEOUT_MS);
                        forwardedHead = rewriteHead(head, method + " " + target + " " + version,
                                UpstreamConnector.basicAuthorization(proxy));
                    } else {
                        upstream = openTunnel(proxy, url.destination);
                        forwardedHead = rewriteHead(head, method + " " + url.pathAndQuery + " " + version,
                                null);
                    }
                } catch (IOException e) {
                    LOG.warning(method + " " + url.destination + " via " + describe(proxy)
                            + " failed: " + e);
                    respondError(clientOut, 502, "Bad Gateway", e.getMessage());
                    return;
                }
                OutputStream upstreamOut = upstream.getOutputStream();
                upstreamOut.write(forwardedHead.getBytes(ISO_8859_1));
                upstreamOut.flush();
            }

            // From here on it is a byte pipe in both directions; neither side has a deadline.
            client.setSoTimeout(0);
            upstream.setSoTimeout(0);
            pump(client, clientIn, upstream);
        } catch (IOException e) {
            LOG.log(Level.FINE, "bridge connection ended", e);
        } finally {
            UpstreamConnector.closeQuietly(upstream);
            UpstreamConnector.closeQuietly(client);
        }
    }

    private static Socket openTunnel(ProxyConfig proxy, HostPort destination) throws IOException {
        if (proxy == null) {
            // The proxy was switched off while a client still held a connection to us.
            Socket direct = new Socket(Proxy.NO_PROXY);
            try {
                direct.connect(new InetSocketAddress(destination.host, destination.port),
                        UPSTREAM_TIMEOUT_MS);
                return direct;
            } catch (IOException e) {
                UpstreamConnector.closeQuietly(direct);
                throw e;
            }
        }
        return UpstreamConnector.openTunnel(proxy, destination.host, destination.port,
                UPSTREAM_TIMEOUT_MS);
    }

    /**
     * Copies client→upstream on this thread and upstream→client on a worker. Whichever direction
     * ends first closes both sockets, which ends the other.
     */
    private void pump(final Socket client, InputStream clientIn, final Socket upstream)
            throws IOException {
        final InputStream upstreamIn = upstream.getInputStream();
        final OutputStream clientOut = client.getOutputStream();
        try {
            mWorkers.execute(new Runnable() {
                @Override
                public void run() {
                    copy(upstreamIn, clientOut, client, upstream);
                }
            });
        } catch (RejectedExecutionException e) {
            UpstreamConnector.closeQuietly(upstream);
            UpstreamConnector.closeQuietly(client);
            return;
        }
        copy(clientIn, upstream.getOutputStream(), client, upstream);
    }

    private static void copy(InputStream in, OutputStream out, Socket a, Socket b) {
        byte[] buffer = new byte[PUMP_BUFFER];
        try {
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
                out.flush();
            }
        } catch (SocketException ignored) {
            // The other direction closed the sockets: the normal way for a pipe to end.
        } catch (IOException e) {
            LOG.log(Level.FINE, "pipe ended", e);
        } finally {
            UpstreamConnector.closeQuietly(a);
            UpstreamConnector.closeQuietly(b);
        }
    }

    /**
     * The client's head with a new request line, hop-by-hop proxy headers removed, the upstream's
     * credentials added when it is an HTTP proxy, and {@code Connection: close} forced.
     */
    static String rewriteHead(String head, String requestLine, String proxyAuthorization) {
        StringBuilder out = new StringBuilder(head.length() + 64);
        out.append(requestLine).append("\r\n");
        String[] lines = head.split("\r?\n");
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int colon = line.indexOf(':');
            String name = colon > 0 ? line.substring(0, colon).trim().toLowerCase(Locale.US) : "";
            if (name.equals("proxy-connection") || name.equals("proxy-authorization")
                    || name.equals("connection") || name.equals("keep-alive")) {
                continue;
            }
            out.append(line).append("\r\n");
        }
        if (proxyAuthorization != null) {
            out.append("Proxy-Authorization: ").append(proxyAuthorization).append("\r\n");
        }
        out.append("Connection: close\r\n\r\n");
        return out.toString();
    }

    private static void respondError(OutputStream out, int code, String reason, String detail) {
        String body = "LiteTV proxy: " + (detail == null ? reason : detail) + "\n";
        byte[] bytes = body.getBytes(Charset.forName("UTF-8"));
        String head = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: text/plain; charset=utf-8\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n";
        try {
            out.write(head.getBytes(ISO_8859_1));
            out.write(bytes);
            out.flush();
        } catch (IOException ignored) {
            // The client is gone; nothing to tell.
        }
    }

    private static String describe(ProxyConfig proxy) {
        return proxy == null ? "direct" : proxy.type.scheme + "://" + proxy.endpoint();
    }

    // ---------------------------------------------------------------------------------------

    static final class HostPort {
        final String host;
        final int port;

        HostPort(String host, int port) {
            this.host = host;
            this.port = port;
        }

        /** {@code host:port}, {@code [v6]:port} or a bare host (then {@code defaultPort}). */
        static HostPort parseAuthority(String authority, int defaultPort) {
            if (authority == null || authority.isEmpty()) {
                return null;
            }
            String host;
            String portText = null;
            if (authority.startsWith("[")) {
                int close = authority.indexOf(']');
                if (close < 0) {
                    return null;
                }
                host = authority.substring(1, close);
                if (authority.length() > close + 1) {
                    if (authority.charAt(close + 1) != ':') {
                        return null;
                    }
                    portText = authority.substring(close + 2);
                }
            } else {
                int colon = authority.lastIndexOf(':');
                if (colon >= 0) {
                    host = authority.substring(0, colon);
                    portText = authority.substring(colon + 1);
                } else {
                    host = authority;
                }
            }
            if (host.isEmpty()) {
                return null;
            }
            int port = defaultPort;
            if (portText != null) {
                try {
                    port = Integer.parseInt(portText);
                } catch (NumberFormatException e) {
                    return null;
                }
                if (port < 1 || port > 65535) {
                    return null;
                }
            }
            return new HostPort(host, port);
        }

        @Override
        public String toString() {
            return ProxyConfig.hostForUrl(host) + ":" + port;
        }
    }

    static final class AbsoluteUrl {
        final HostPort destination;
        final String pathAndQuery;

        AbsoluteUrl(HostPort destination, String pathAndQuery) {
            this.destination = destination;
            this.pathAndQuery = pathAndQuery;
        }

        static AbsoluteUrl parse(String target) {
            if (target == null || !target.regionMatches(true, 0, "http://", 0, 7)) {
                return null;
            }
            String rest = target.substring(7);
            int slash = rest.indexOf('/');
            int query = rest.indexOf('?');
            int end = slash < 0 ? query : (query < 0 ? slash : Math.min(slash, query));
            String authority = end < 0 ? rest : rest.substring(0, end);
            String path = end < 0 ? "/" : rest.substring(end);
            if (path.startsWith("?")) {
                path = "/" + path;
            }
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            HostPort destination = HostPort.parseAuthority(authority, 80);
            return destination == null ? null : new AbsoluteUrl(destination, path);
        }
    }

    private static final class DaemonThreads implements ThreadFactory {
        private final String mPrefix;
        private final AtomicInteger mCount = new AtomicInteger();

        DaemonThreads(String prefix) {
            mPrefix = prefix;
        }

        @Override
        public Thread newThread(Runnable runnable) {
            Thread thread = new Thread(runnable, mPrefix + "-" + mCount.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        }
    }
}
