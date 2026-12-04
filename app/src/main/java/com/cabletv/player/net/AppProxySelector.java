package com.cabletv.player.net;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * The process-wide {@link ProxySelector}: decides per request whether it goes through the
 * {@link LocalProxyBridge} (and from there to the user's proxy) or directly.
 *
 * <p>Installed once, before any HTTP client is built – OkHttp copies the default selector into
 * each client when the builder is created – and it reads the current settings on every call, so
 * a change applies to the next connection without rebuilding anything.
 *
 * <p>Only {@code http} and {@code https} are proxied. Raw sockets ({@code socket://}) and anything
 * else go direct: the bridge only speaks HTTP. When the proxy is off, the platform's own selector
 * (the system Wi-Fi proxy, if any) answers as before.
 *
 * <p>Fails closed: if the bridge cannot be started, requests that should be proxied are sent to a
 * loopback port nobody listens on, so they fail instead of quietly going out directly.
 */
public final class AppProxySelector extends ProxySelector {

    private static final Logger LOG = Logger.getLogger("AppProxySelector");
    /** Where requests go when the bridge is down; nothing listens there, so they fail. */
    private static final int DEAD_END_PORT = 1;

    /** What the selector needs to know about the settings, read on every call. */
    public static final class State {
        public final ProxyConfig upstream;
        public final ProxyBypass bypass;

        public State(ProxyConfig upstream, ProxyBypass bypass) {
            this.upstream = upstream;
            this.bypass = bypass;
        }
    }

    public interface StateSource {
        State state();
    }

    private final ProxySelector mFallback;
    private final StateSource mSource;
    private final LocalProxyBridge mBridge;

    public AppProxySelector(ProxySelector fallback, StateSource source, LocalProxyBridge bridge) {
        mFallback = fallback;
        mSource = source;
        mBridge = bridge;
    }

    @Override
    public List<Proxy> select(URI uri) {
        if (uri == null) {
            throw new IllegalArgumentException("uri == null");
        }
        State state = mSource.state();
        if (state == null || state.upstream == null) {
            return fallback(uri);
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.US);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return Collections.singletonList(Proxy.NO_PROXY);
        }
        String host = uri.getHost();
        if (host == null) {
            // URI could not split off a host (e.g. an underscore in it); fall back to the raw
            // authority so such hosts are still proxied rather than leaked.
            host = hostOfAuthority(uri.getRawAuthority());
        }
        if (state.bypass != null && state.bypass.shouldBypass(host)) {
            return Collections.singletonList(Proxy.NO_PROXY);
        }
        return Collections.singletonList(bridgeProxy());
    }

    /** The proxy that leads into the bridge, starting it on first use. */
    public Proxy bridgeProxy() {
        int port;
        try {
            port = mBridge.start();
        } catch (IOException e) {
            LOG.warning("Proxy bridge cannot start; blocking proxied requests: " + e);
            port = DEAD_END_PORT;
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(loopback(), port));
    }

    private List<Proxy> fallback(URI uri) {
        if (mFallback != null) {
            try {
                List<Proxy> proxies = mFallback.select(uri);
                if (proxies != null && !proxies.isEmpty()) {
                    return proxies;
                }
            } catch (RuntimeException e) {
                LOG.warning("System proxy selector failed: " + e);
            }
        }
        return Collections.singletonList(Proxy.NO_PROXY);
    }

    @Override
    public void connectFailed(URI uri, SocketAddress address, IOException e) {
        State state = mSource.state();
        if (state == null || state.upstream == null) {
            if (mFallback != null) {
                mFallback.connectFailed(uri, address, e);
            }
            return;
        }
        LOG.warning("Connection via proxy bridge failed for " + uri.getHost() + ": " + e);
    }

    static String hostOfAuthority(String authority) {
        if (authority == null) {
            return null;
        }
        String value = authority;
        int at = value.lastIndexOf('@');
        if (at >= 0) {
            value = value.substring(at + 1);
        }
        LocalProxyBridge.HostPort hostPort = LocalProxyBridge.HostPort.parseAuthority(value, 80);
        return hostPort == null ? null : hostPort.host;
    }

    private static InetAddress loopback() {
        try {
            return InetAddress.getByAddress("localhost", new byte[]{127, 0, 0, 1});
        } catch (UnknownHostException e) {
            throw new AssertionError(e); // four bytes are always a valid address
        }
    }
}
