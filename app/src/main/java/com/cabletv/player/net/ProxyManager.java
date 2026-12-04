package com.cabletv.player.net;

import android.util.Log;

import com.cabletv.player.config.AppConfig;

import java.io.IOException;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.Socket;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLConnection;
import java.util.List;
import java.util.Set;

/**
 * Entry point for proxy support: installs the process-wide selector and keeps its view of the
 * settings current.
 *
 * <p>Everything that speaks HTTP in this process picks the proxy up from
 * {@link ProxySelector#getDefault()} – Media3's OkHttp data source (the streams), Glide (logos),
 * the updater's OkHttp clients. The app's own {@code HttpURLConnection} code (playlist and EPG)
 * goes through {@link #openConnection(URL)}, which passes the chosen proxy explicitly: with an
 * explicit proxy Android's built-in HTTP stack does not fall back to a direct connection when the
 * proxy fails, which it otherwise would.
 */
public final class ProxyManager {

    private static final String TAG = "ProxyManager";

    private static volatile AppProxySelector.State sState;
    private static AppProxySelector sSelector;
    private static final LocalProxyBridge sBridge = new LocalProxyBridge(
            new LocalProxyBridge.ConfigSource() {
                @Override
                public ProxyConfig upstream() {
                    AppProxySelector.State state = sState;
                    return state == null ? null : state.upstream;
                }
            });

    private ProxyManager() {
    }

    /**
     * Called once from {@code Application.onCreate}, after Hawk and before anything opens a
     * connection or builds an HTTP client.
     */
    public static synchronized void install() {
        if (sSelector != null) {
            return;
        }
        reload();
        sSelector = new AppProxySelector(ProxySelector.getDefault(),
                new AppProxySelector.StateSource() {
                    @Override
                    public AppProxySelector.State state() {
                        return sState;
                    }
                }, sBridge);
        ProxySelector.setDefault(sSelector);
        AppConfig.addSettingsListener(new AppConfig.OnSettingsChangedListener() {
            @Override
            public void onSettingsChanged(Set<String> keys) {
                if (AppConfig.affectsProxy(keys)) {
                    reload();
                }
            }
        });
    }

    /** Re-reads the stored settings. Cheap; called whenever a proxy key is written. */
    public static void reload() {
        ProxyConfig upstream = ProxyConfig.parseQuietly(AppConfig.getProxyUrl());
        ProxyBypass bypass = new ProxyBypass(AppConfig.isProxyBypassLan(),
                ProxyBypass.parseList(AppConfig.getProxyBypassList()));
        sState = new AppProxySelector.State(upstream, bypass);
        if (upstream == null) {
            Log.i(TAG, "Proxy off");
        } else {
            Log.i(TAG, "Proxy on: " + upstream.type.scheme + "://" + upstream.endpoint()
                    + (upstream.resolvesRemotely() ? " (remote DNS)" : " (local DNS)"));
        }
    }

    /** The proxy in use, or null when connections go direct. */
    public static ProxyConfig current() {
        AppProxySelector.State state = sState;
        return state == null ? null : state.upstream;
    }

    /**
     * {@code url.openConnection()} with the proxy decided explicitly; see the class comment for
     * why. Without an installed selector it behaves exactly like {@code url.openConnection()}.
     */
    public static URLConnection openConnection(URL url) throws IOException {
        AppProxySelector selector = sSelector;
        if (selector == null) {
            return url.openConnection();
        }
        URI uri;
        try {
            uri = url.toURI();
        } catch (URISyntaxException e) {
            uri = null;
        }
        if (uri == null) {
            // A URL that URI rejects; still keep it off the direct path when a proxy is set.
            return current() == null ? url.openConnection()
                    : url.openConnection(selector.bridgeProxy());
        }
        List<Proxy> proxies = selector.select(uri);
        Proxy proxy = proxies.isEmpty() ? Proxy.NO_PROXY : proxies.get(0);
        return url.openConnection(proxy);
    }

    /** Outcome of {@link #test}. */
    public static final class TestResult {
        public final boolean success;
        public final long elapsedMs;
        /** English, for logs and the web page; null on success. */
        public final String message;
        public final boolean authFailed;
        /** host:port the tunnel was opened to. */
        public final String target;

        TestResult(boolean success, long elapsedMs, String message, boolean authFailed,
                   String target) {
            this.success = success;
            this.elapsedMs = elapsedMs;
            this.message = message;
            this.authFailed = authFailed;
            this.target = target;
        }
    }

    /** The default test destination: the update host, which must be reachable anyway. */
    private static final String DEFAULT_TEST_HOST = "github.com";

    /**
     * Opens a tunnel through {@code proxy} to the playlist's host (or GitHub when there is no
     * playlist URL) and closes it again. No request is sent: a successful SOCKS5/CONNECT reply
     * already proves the proxy is reachable, accepted the credentials and reached the target.
     * Blocking; never call on the main thread.
     */
    public static TestResult test(ProxyConfig proxy) {
        String host = DEFAULT_TEST_HOST;
        int port = 443;
        String playlist = AppConfig.getM3uUrl();
        if (playlist != null && !playlist.isEmpty()) {
            try {
                URL url = new URL(playlist.trim());
                String protocol = url.getProtocol();
                if (("http".equals(protocol) || "https".equals(protocol))
                        && url.getHost() != null && !url.getHost().isEmpty()) {
                    host = url.getHost();
                    port = url.getPort() > 0 ? url.getPort() : url.getDefaultPort();
                }
            } catch (IOException ignored) {
                // Not a URL; test against the default host.
            }
        }
        String target = ProxyConfig.hostForUrl(host) + ":" + port;
        long start = System.nanoTime();
        Socket socket = null;
        try {
            socket = UpstreamConnector.openTunnel(proxy, host, port,
                    LocalProxyBridge.UPSTREAM_TIMEOUT_MS);
            long elapsed = (System.nanoTime() - start) / 1_000_000L;
            return new TestResult(true, elapsed, null, false, target);
        } catch (IOException e) {
            long elapsed = (System.nanoTime() - start) / 1_000_000L;
            String reason = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            Log.w(TAG, "Proxy test via " + proxy.endpoint() + " to " + host + ":" + port
                    + " failed: " + reason);
            return new TestResult(false, elapsed, target + " - " + reason,
                    e instanceof UpstreamConnector.ProxyAuthException, target);
        } finally {
            UpstreamConnector.closeQuietly(socket);
        }
    }
}
