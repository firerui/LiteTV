package com.cabletv.player.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicReference;

/**
 * End to end through real sockets: client → bridge → fake SOCKS5 / HTTP proxy → origin.
 *
 * <p>The origin is addressed as {@code origin.invalid}, a name that cannot resolve anywhere. A
 * request that arrives means the device never tried to resolve it: the proxy did (here, by
 * mapping it to loopback), which is the whole promise of {@code socks5h}.
 */
public class LocalProxyBridgeTest {

    private static final String ORIGIN_NAME = "origin.invalid";

    private final List<Closeable> mCleanup = new ArrayList<>();
    private final AtomicReference<ProxyConfig> mUpstream = new AtomicReference<>();
    private LocalProxyBridge mBridge;
    private int mBridgePort;
    private int mOriginPort;
    private int mEchoPort;

    @Before
    public void setUp() throws Exception {
        mOriginPort = startServer(this::serveOrigin);
        mEchoPort = startServer(this::serveEcho);
        mBridge = new LocalProxyBridge(mUpstream::get);
        mBridgePort = mBridge.start();
    }

    @After
    public void tearDown() throws Exception {
        mBridge.stop();
        for (Closeable closeable : mCleanup) {
            closeable.close();
        }
    }

    // ------------------------------------------------------------------------------------------

    @Test
    public void socks5h_plainHttp_hostNameIsResolvedByTheProxy() throws Exception {
        FakeSocks socks = new FakeSocks(null, null);
        mUpstream.set(ProxyConfig.parse("socks5h://127.0.0.1:" + socks.port));

        assertEquals("hello /live/1.m3u8?x=1", get("http://" + ORIGIN_NAME + ":" + mOriginPort
                + "/live/1.m3u8?x=1"));
        assertEquals(0x03, socks.lastAddressType);
        assertEquals(ORIGIN_NAME, socks.lastHost);
    }

    @Test
    public void socks5h_connectTunnel_carriesBytesBothWays() throws Exception {
        FakeSocks socks = new FakeSocks("alice", "p@ss");
        mUpstream.set(ProxyConfig.parse("socks5h://alice:p%40ss@127.0.0.1:" + socks.port));

        assertEquals("ping", tunnelRoundTrip(ORIGIN_NAME + ":" + mEchoPort, "ping"));
        assertEquals(ORIGIN_NAME, socks.lastHost);
    }

    @Test
    public void socks5h_wrongPassword_isA502() throws Exception {
        FakeSocks socks = new FakeSocks("alice", "right");
        mUpstream.set(ProxyConfig.parse("socks5h://alice:wrong@127.0.0.1:" + socks.port));

        HttpURLConnection connection = open("http://" + ORIGIN_NAME + ":" + mOriginPort + "/");
        assertEquals(502, connection.getResponseCode());
    }

    @Test
    public void socks5_resolvesLocally_andSendsAnAddress() throws Exception {
        FakeSocks socks = new FakeSocks(null, null);
        mUpstream.set(ProxyConfig.parse("socks5://127.0.0.1:" + socks.port));

        assertEquals("hello /", get("http://localhost:" + mOriginPort + "/"));
        assertEquals(0x01, socks.lastAddressType);
        assertEquals("127.0.0.1", socks.lastHost);
    }

    @Test
    public void http_plainRequest_isForwardedWithTheUpstreamCredentials() throws Exception {
        FakeHttpProxy proxy = new FakeHttpProxy("bob", "pw");
        mUpstream.set(ProxyConfig.parse("http://bob:pw@127.0.0.1:" + proxy.port));

        assertEquals("hello /epg.xml", get("http://" + ORIGIN_NAME + ":" + mOriginPort + "/epg.xml"));
        assertEquals("GET http://" + ORIGIN_NAME + ":" + mOriginPort + "/epg.xml HTTP/1.1",
                proxy.lastRequestLine);
    }

    @Test
    public void http_connectTunnel_works_andMissingCredentialsAreReported() throws Exception {
        FakeHttpProxy proxy = new FakeHttpProxy("bob", "pw");
        mUpstream.set(ProxyConfig.parse("http://bob:pw@127.0.0.1:" + proxy.port));
        assertEquals("pong", tunnelRoundTrip(ORIGIN_NAME + ":" + mEchoPort, "pong"));
        assertEquals("CONNECT " + ORIGIN_NAME + ":" + mEchoPort + " HTTP/1.1", proxy.lastRequestLine);

        try (Socket socket = new Socket()) {
            mUpstream.set(ProxyConfig.parse("http://127.0.0.1:" + proxy.port));
            UpstreamConnector.openTunnel(mUpstream.get(), ORIGIN_NAME, mEchoPort, 5000);
            throw new AssertionError("tunnel opened without credentials");
        } catch (UpstreamConnector.ProxyAuthException expected) {
            assertTrue(expected.getMessage().contains("407"));
        }
    }

    @Test
    public void noUpstream_meansDirect() throws Exception {
        mUpstream.set(null);
        assertEquals("hello /direct", get("http://127.0.0.1:" + mOriginPort + "/direct"));
    }

    @Test
    public void selector_routesHttpThroughTheBridge_andKeepsTheRestDirect() throws Exception {
        final ProxyConfig upstream = ProxyConfig.parse("socks5h://127.0.0.1:1080");
        final AtomicReference<AppProxySelector.State> state = new AtomicReference<>(
                new AppProxySelector.State(upstream, new ProxyBypass(true,
                        ProxyBypass.parseList("*.direct.example"))));
        ProxySelector system = new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                return Collections.singletonList(new Proxy(Proxy.Type.HTTP,
                        InetSocketAddress.createUnresolved("system-proxy", 3128)));
            }

            @Override
            public void connectFailed(URI uri, java.net.SocketAddress sa, IOException ioe) {
            }
        };
        AppProxySelector selector = new AppProxySelector(system, state::get, mBridge);

        Proxy proxied = selector.select(new URI("https://iptv.example.com/live.m3u")).get(0);
        assertEquals(Proxy.Type.HTTP, proxied.type());
        InetSocketAddress address = (InetSocketAddress) proxied.address();
        assertEquals(mBridgePort, address.getPort());
        assertTrue(address.getAddress().isLoopbackAddress());

        assertEquals(Proxy.NO_PROXY, selector.select(new URI("http://192.168.1.2:5140/rtp/x")).get(0));
        assertEquals(Proxy.NO_PROXY, selector.select(new URI("http://a.direct.example/")).get(0));
        assertEquals(Proxy.NO_PROXY, selector.select(new URI("socket://example.com:80")).get(0));

        state.set(new AppProxySelector.State(null, null));
        assertEquals("system-proxy",
                ((InetSocketAddress) selector.select(new URI("https://example.com/")).get(0)
                        .address()).getHostString());
    }

    // ------------------------------------------------------------------------------------------

    private HttpURLConnection open(String url) throws IOException {
        Proxy bridge = new Proxy(Proxy.Type.HTTP, new InetSocketAddress("127.0.0.1", mBridgePort));
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection(bridge);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        return connection;
    }

    private String get(String url) throws IOException {
        HttpURLConnection connection = open(url);
        try {
            assertEquals(200, connection.getResponseCode());
            return new String(readAll(connection.getInputStream()), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    /** What an HTTPS client does: CONNECT, wait for 200, then talk through the tunnel. */
    private String tunnelRoundTrip(String authority, String message) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", mBridgePort)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("CONNECT " + authority + " HTTP/1.1\r\nHost: " + authority + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            String head = UpstreamConnector.readHead(socket.getInputStream());
            assertTrue(head, head.startsWith("HTTP/1.1 200"));
            out.write((message + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            StringBuilder line = new StringBuilder();
            int b;
            while ((b = socket.getInputStream().read()) != -1 && b != '\n') {
                line.append((char) b);
            }
            return line.toString();
        }
    }

    // ------------------------------------------------------------------------------------------
    // Fakes
    // ------------------------------------------------------------------------------------------

    interface Handler {
        void handle(Socket socket) throws IOException;
    }

    private int startServer(final Handler handler) throws IOException {
        final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        mCleanup.add(server);
        Thread thread = new Thread(() -> {
            while (!server.isClosed()) {
                try {
                    final Socket socket = server.accept();
                    Thread worker = new Thread(() -> {
                        try {
                            handler.handle(socket);
                        } catch (IOException ignored) {
                            // test fake: the client went away
                        } finally {
                            try {
                                socket.close();
                            } catch (IOException ignored) {
                            }
                        }
                    });
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException e) {
                    return;
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return server.getLocalPort();
    }

    private void serveOrigin(Socket socket) throws IOException {
        String head = UpstreamConnector.readHead(socket.getInputStream());
        String path = UpstreamConnector.firstLine(head).split(" ")[1];
        byte[] body = ("hello " + path).getBytes(StandardCharsets.UTF_8);
        OutputStream out = socket.getOutputStream();
        out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private void serveEcho(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            out.write(b);
            if (b == '\n') {
                out.flush();
            }
        }
    }

    /** Where a fake proxy sends a request for {@code host}: the test origin name is loopback. */
    private static String realHost(String host) {
        return ORIGIN_NAME.equals(host) ? "127.0.0.1" : host;
    }

    private static void pipe(Socket a, Socket b) {
        Thread thread = new Thread(() -> {
            try {
                copy(b.getInputStream(), a.getOutputStream());
            } catch (IOException ignored) {
            } finally {
                closeBoth(a, b);
            }
        });
        thread.setDaemon(true);
        thread.start();
        try {
            copy(a.getInputStream(), b.getOutputStream());
        } catch (IOException ignored) {
        } finally {
            closeBoth(a, b);
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            out.flush();
        }
    }

    private static void closeBoth(Socket a, Socket b) {
        try {
            a.close();
        } catch (IOException ignored) {
        }
        try {
            b.close();
        } catch (IOException ignored) {
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        return out.toByteArray();
    }

    /** A minimal SOCKS5 server: CONNECT only, optional RFC 1929 credentials. */
    private final class FakeSocks {
        final int port;
        volatile int lastAddressType;
        volatile String lastHost;
        private final String mUser;
        private final String mPassword;

        FakeSocks(String user, String password) throws IOException {
            mUser = user;
            mPassword = password;
            port = startServer(this::serve);
        }

        private void serve(Socket client) throws IOException {
            DataInputStream in = new DataInputStream(client.getInputStream());
            OutputStream out = client.getOutputStream();
            in.readUnsignedByte(); // version
            int methods = in.readUnsignedByte();
            byte[] offered = new byte[methods];
            in.readFully(offered);
            if (mUser != null) {
                out.write(new byte[]{5, 2});
                in.readUnsignedByte();
                byte[] user = new byte[in.readUnsignedByte()];
                in.readFully(user);
                byte[] pass = new byte[in.readUnsignedByte()];
                in.readFully(pass);
                boolean ok = mUser.equals(new String(user, StandardCharsets.UTF_8))
                        && mPassword.equals(new String(pass, StandardCharsets.UTF_8));
                out.write(new byte[]{1, (byte) (ok ? 0 : 1)});
                if (!ok) {
                    return;
                }
            } else {
                out.write(new byte[]{5, 0});
            }
            in.readUnsignedByte();
            in.readUnsignedByte(); // CONNECT
            in.readUnsignedByte();
            int atyp = in.readUnsignedByte();
            String host;
            if (atyp == 3) {
                byte[] name = new byte[in.readUnsignedByte()];
                in.readFully(name);
                host = new String(name, StandardCharsets.ISO_8859_1);
            } else {
                byte[] address = new byte[atyp == 1 ? 4 : 16];
                in.readFully(address);
                host = InetAddress.getByAddress(address).getHostAddress();
            }
            int port = in.readUnsignedShort();
            lastAddressType = atyp;
            lastHost = host;
            Socket target;
            try {
                target = new Socket(Proxy.NO_PROXY);
                target.connect(new InetSocketAddress(realHost(host), port), 5000);
            } catch (IOException e) {
                out.write(new byte[]{5, 4, 0, 1, 0, 0, 0, 0, 0, 0});
                return;
            }
            out.write(new byte[]{5, 0, 0, 1, 127, 0, 0, 1, 0, 0});
            out.flush();
            pipe(client, target);
        }
    }

    /** A minimal HTTP proxy: CONNECT and absolute-form requests, optional Basic auth. */
    private final class FakeHttpProxy {
        final int port;
        volatile String lastRequestLine;
        private final String mExpectedAuthorization;

        FakeHttpProxy(String user, String password) throws IOException {
            mExpectedAuthorization = "Basic " + java.util.Base64.getEncoder().encodeToString(
                    (user + ":" + password).getBytes(StandardCharsets.UTF_8));
            port = startServer(this::serve);
        }

        private void serve(Socket client) throws IOException {
            String head = UpstreamConnector.readHead(client.getInputStream());
            String requestLine = UpstreamConnector.firstLine(head);
            lastRequestLine = requestLine;
            OutputStream out = client.getOutputStream();
            if (!head.contains("Proxy-Authorization: " + mExpectedAuthorization + "\r\n")) {
                out.write("HTTP/1.1 407 Proxy Authentication Required\r\nContent-Length: 0\r\n\r\n"
                        .getBytes(StandardCharsets.ISO_8859_1));
                return;
            }
            String[] parts = requestLine.split(" ");
            if ("CONNECT".equals(parts[0])) {
                LocalProxyBridge.HostPort target = LocalProxyBridge.HostPort.parseAuthority(parts[1], 443);
                Socket upstream = new Socket(Proxy.NO_PROXY);
                upstream.connect(new InetSocketAddress(realHost(target.host), target.port), 5000);
                out.write("HTTP/1.1 200 OK\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                out.flush();
                pipe(client, upstream);
                return;
            }
            LocalProxyBridge.AbsoluteUrl url = LocalProxyBridge.AbsoluteUrl.parse(parts[1]);
            assertNotNull(url);
            Socket upstream = new Socket(Proxy.NO_PROXY);
            upstream.connect(new InetSocketAddress(realHost(url.destination.host),
                    url.destination.port), 5000);
            String forwarded = LocalProxyBridge.rewriteHead(head,
                    parts[0] + " " + url.pathAndQuery + " " + parts[2], null);
            assertTrue(!forwarded.toLowerCase(Locale.US).contains("proxy-authorization"));
            upstream.getOutputStream().write(forwarded.getBytes(StandardCharsets.ISO_8859_1));
            pipe(client, upstream);
        }
    }
}
